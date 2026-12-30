package io.github.ikutakanpani.netplayer.source

import android.os.SystemClock
import android.net.Uri
import android.util.Log
import android.util.Xml
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.okhttp.OkHttpDataSource
import io.github.ikutakanpani.netplayer.AuthMode
import io.github.ikutakanpani.netplayer.Entry
import io.github.ikutakanpani.netplayer.FileSource
import io.github.ikutakanpani.netplayer.Server
import io.github.ikutakanpani.netplayer.SourceException
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.PortUnreachableException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.net.UnknownServiceException
import java.text.Normalizer
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlin.concurrent.thread
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException

/**
 * WebDAV のサーバ（仕様書 8.3 節）。第 1 版は Basic 認証と、http・https（端末が信頼する証明書）まで。
 *
 * Entry.path は、サーバが一覧で返した場所（href）のパスの部分を、返された形のまま持つ（例: "/dav/%E5%8B%95%E7%94%BB/"）。
 * 自分で組み立て直すと、文字の形の違い（NFC/NFD）や % の書き方の違いで 404 になるサーバがあるため。
 * ホストとポートは入れない（サーバのアドレスを書き換えても、再生位置の記録が同じファイルを指し続けるため）。
 * 最上位（""）は、登録のパス（Server.basePath）の場所。
 *
 * list と test は、呼び出したスレッドで通信する（呼ぶ側が画面でないスレッドで呼ぶ）。
 */
class WebDavSource(private val server: Server, password: String?) : FileSource {

    /**
     * Basic 認証のヘッダ。401 を待たずに最初から付ける（往復が 1 回減る。再生の入力は 401 のあとのやり直しをしない）。
     * 日本語の名前やパスワードが通るよう UTF-8 で作る（OkHttp の既定は ISO-8859-1）。
     */
    private val authHeader: String? =
        if (server.auth == AuthMode.USER && server.user.isNotEmpty()) {
            Credentials.basic(server.user, password ?: "", Charsets.UTF_8)
        } else {
            null
        }

    /** 最上位の URL。登録のホスト名が URL として成り立たないときは null（理由は rootError）。 */
    private val root: HttpUrl?
    private val rootError: IllegalArgumentException?

    /**
     * 最上位の場所（デコードした名前の並び）。parentOf が「ここより上へ出ない」と判断するのに使う。
     * サーバが最上位を別のパスへ転送したときは、転送先に置き換える（子の href は転送先のパスで返るため）。
     */
    @Volatile
    private var rootSegments: List<String>

    init {
        var url: HttpUrl? = null
        var error: IllegalArgumentException? = null
        try {
            val builder = HttpUrl.Builder()
                .scheme(if (server.https) "https" else "http")
                .host(server.host.trim())
            if (server.port in 1..65535) builder.port(server.port)
            val base = cleanBasePath(server.basePath)
            if (base.isNotEmpty()) {
                // 利用者が入れたパス。すでに % で書いてあればそのまま、日本語などはここで % に直す。
                // フォルダなので "/" で終える（"/" なしだと、転送を返すサーバがある）
                builder.addEncodedPathSegments(base).addPathSegment("")
            }
            url = builder.build()
        } catch (e: IllegalArgumentException) {
            // ホスト名に空白が入っている、空、など。ここでは投げず、list・test で理由つきで知らせる
            error = e
        }
        root = url
        rootError = error
        rootSegments = segmentsOf(url?.encodedPath ?: cleanBasePath(server.basePath))
    }

    /**
     * 一覧と再生で同じものを使う（接続を使い回す）。OkHttpClient は作るだけならネットワークに触らないが、
     * TLS の準備で少し時間がかかるので、ここ（画面でないスレッドで呼ばれる FileSources.open）で作っておく。
     */
    private val client: OkHttpClient = OkHttpClient.Builder()
        // 待ち時間（仕様書 7.9 節）: NAS のディスクが休止から起きる時間を待てる長さ
        .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        // OkHttp の自動の転送は、https から http へも、別のホストへも進む。転送は下の RedirectPolicy で自分で決める
        .followRedirects(false)
        .followSslRedirects(false)
        .addInterceptor(RedirectPolicy())
        .build()

    /**
     * 一覧（PROPFIND）用。応答を長く待つ。数千件のフォルダや、外部のストレージをつないだ Nextcloud では、サーバが一覧を
     * 作るのに 15 秒以上かかることがある（実機で確認）。接続の束は client と共有する。
     */
    private val listClient: OkHttpClient = client.newBuilder()
        .readTimeout(LIST_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    override fun list(path: String): List<Entry> = guarded {
        val url = urlOf(path)
        val started = SystemClock.elapsedRealtime()
        propfind(url, depth = 1).use { response ->
            // 応答の見出しが届くまで = サーバが一覧を作る時間（とつなぐ時間）
            val headersMs = SystemClock.elapsedRealtime() - started
            checkStatus(response)
            // 転送されたときは、転送先の URL を基準に href を読む
            val requested = response.request.url
            if (path.isEmpty()) rootSegments = segmentsOf(requested.encodedPath)
            val entries = parse(bodyStream(response), requested)
            // 一覧が遅いとき、サーバの側か、転送と解析の側かを切り分けるための記録（場所や名前は出さない）
            Log.i(
                "NetPlayer",
                "webdav list: headers ${headersMs}ms, total ${SystemClock.elapsedRealtime() - started}ms, " +
                    "${entries.size} entries, ${response.protocol}",
            )
            entries
        }
    }

    override fun parentOf(path: String): String? {
        if (path.isEmpty()) return null
        val segments = segmentsOf(path)
        val top = rootSegments
        // 最上位を長い形（登録のパスそのもの）で渡されても、最上位として扱う
        if (segments == top) return null
        // 最上位より上へは出ない（登録のパスを書き換える前の記録が、いまの最上位の外を指していることがある）
        val inside = segments.size > top.size && segments.subList(0, top.size) == top
        if (!inside || segments.size == top.size + 1) return ""
        // サーバが返した形のまま、最後の名前だけを落とす（"/dav/a/b/" → "/dav/a/"）
        val trimmed = path.trimEnd('/')
        return trimmed.substring(0, trimmed.lastIndexOf('/') + 1)
    }

    override fun displayPath(path: String): String {
        val segments = if (path.isEmpty()) rootSegments else segmentsOf(path)
        return if (segments.isEmpty()) "/" else segments.joinToString("/")
    }

    /** http(s) の URL。パスは、サーバが返した形のまま。 */
    override fun mediaUri(entry: Entry): Uri {
        val base = root
        return if (base != null && entry.path.startsWith("/")) {
            Uri.parse(base.newBuilder().encodedPath(entry.path).build().toString())
        } else {
            // 登録のホスト名が URL として成り立たない、または記録のパスが壊れている。ここ（画面のスレッドで呼ばれる）では
            // 投げず、そのままの形で返す。再生の入力が開くところで失敗し、再生の画面に理由が出る
            Uri.parse((if (server.https) "https" else "http") + "://" + server.host.trim() + entry.path)
        }
    }

    /**
     * 位置を指定した読み取り（Range）にサーバが対応しているか。まだ確かめていなければ null。
     * このサーバのファイルをはじめて開くときに確かめる（仕様書 8.3 節）。
     */
    @Volatile
    private var rangeSupported: Boolean? = null

    /**
     * Media3 の OkHttp の入力に、一覧と同じ OkHttpClient（待ち時間、転送の決まり、接続の使い回し）と認証のヘッダを渡す。
     * 位置を指定した読み取り（Range）は Media3 の側が付ける。その前に、サーバが Range に対応しているかを確かめる。
     */
    override fun dataSourceFactory(): DataSource.Factory {
        val factory = OkHttpDataSource.Factory(client)
        // 付ける先は mediaUri の URL（登録したホスト）だけ。転送は RedirectPolicy が同じホストの中に限っている
        authHeader?.let { factory.setDefaultRequestProperties(mapOf("Authorization" to it)) }
        return DataSource.Factory { RangeCheckedDataSource(factory.createDataSource()) }
    }

    /**
     * 開く前に、サーバが Range に対応しているかを確かめる入力。読み取りそのものは、Media3 の OkHttp の入力にまかせる。
     *
     * Range を無視するサーバ（200 で全体を返す）では、Media3 の入力は、指定の位置まで本体を読み捨てる。
     * TS は開いた直後に末尾を読みに行くので、30GB のファイルなら先頭から読み捨てることになり、開く所で止まったように見える。
     * 第 1 版では、そういうサーバのファイルは再生せず、理由を知らせる（先頭からだけ再生する道は作っていない）。
     */
    private inner class RangeCheckedDataSource(private val upstream: DataSource) : DataSource {
        override fun addTransferListener(transferListener: TransferListener) = upstream.addTransferListener(transferListener)

        override fun open(dataSpec: DataSpec): Long {
            // 先頭から全部を読む最初の要求には、「先頭から最後まで」の範囲の指定を付ける。206 が返れば、サーバが Range に
            // 対応していると分かり、確かめるための別の要求（checkRange）を送らずに済む（応答の遅いサーバでは、要求 1 回が
            // 十数秒かかる。実機で確認）。200 が返ったときは、まだ分からないので、先頭以外を読む最初の要求の前に確かめる
            if (rangeSupported == null && dataSpec.position == 0L && dataSpec.length == C.LENGTH_UNSET.toLong()) {
                val length = upstream.open(dataSpec.withAdditionalHeaders(mapOf("Range" to "bytes=0-")))
                if ((upstream as? HttpDataSource)?.responseCode == 206) rangeSupported = true
                return length
            }
            if (dataSpec.position != 0L || rangeSupported == false) checkRange(dataSpec)
            return upstream.open(dataSpec)
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = upstream.read(buffer, offset, length)

        override fun getUri(): Uri? = upstream.uri

        override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

        override fun close() = upstream.close()
    }

    /**
     * Media3 の読み込みのスレッドで呼ばれる。先頭以外の位置（1 バイト目の 1 バイト）を要求して、206 が返るかを見る。
     * 分かった結果は覚えておき、2 回目からは通信しない。確かめられなかったとき（認証の失敗、ファイルがない、通信の失敗など）は
     * 決めずに進み、理由は、このあとの本当の読み取りが出す。
     */
    private fun checkRange(dataSpec: DataSpec) {
        if (rangeSupported == null) {
            // http(s) の URL として読めないものは、ここでは確かめない（本当の読み取りが理由を出す）
            val url = dataSpec.uri.toString().toHttpUrlOrNull() ?: return
            val builder = Request.Builder()
                .url(url)
                .header("Range", "bytes=1-1")
                // 圧縮して返されると、位置の指定の意味が変わる。Media3 の入力と同じく、そのままの形で頼む
                .header("Accept-Encoding", "identity")
            authHeader?.let { builder.header("Authorization", it) }
            val call = client.newCall(builder.build())
            try {
                call.execute().use { response ->
                    when (response.code) {
                        206 -> rangeSupported = true
                        200 -> {
                            rangeSupported = false
                            // 本体（ファイルの全体）を読まずに閉じる。閉じるだけだと、接続を使い回そうとして少し読み進めるので、先に取り消す
                            call.cancel()
                        }
                        // 416 は「その位置はない」（1 バイト以下のファイル）。ほかの番号も含めて、ここでは決めない
                        else -> Unit
                    }
                }
            } catch (e: IOException) {
                // Media3 の OkHttp の入力が出すものと同じ形にして渡す（再生の側の理由の見分けが変わらないように）
                throw HttpDataSource.HttpDataSourceException.createForIOException(
                    e, dataSpec, HttpDataSource.HttpDataSourceException.TYPE_OPEN,
                )
            }
        }
        if (rangeSupported == false) {
            // 理由（SourceException）を原因に入れる。再生の側が、原因をたどってこの文を画面に出す（SMB の入力と同じ形）
            val reason = SourceException(
                SourceException.Kind.OTHER,
                "このサーバはシークできません（位置を指定した読み取りに対応していないため、再生できません）",
            )
            throw DataSourceException(reason.message, reason, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
        }
    }

    override fun test() {
        guarded {
            // 最上位そのものだけを問い合わせる（Depth: 0）。つながるか、認証が通るか、パスがあるか、WebDAV かが分かる。
            // 中身までは取らない（数千件のフォルダでも、すぐ終わるように）
            propfind(urlOf(""), depth = 0).use { response ->
                checkStatus(response)
                rootSegments = segmentsOf(response.request.url.encodedPath)
            }
        }
    }

    override fun close() {
        // 使っていない接続を閉じる。https の接続は閉じるときにも通信するので、画面のスレッドから呼ばれても
        // 困らないよう別のスレッドで行う。再生中の接続は残り、閉じたあとに要求が来れば、つなぎ直す
        thread(name = "webdav-close") { client.connectionPool.evictAll() }
    }

    // ---------- 中身 ----------

    private fun urlOf(path: String): HttpUrl {
        val base = root ?: throw SourceException(SourceException.Kind.UNREACHABLE, "サーバのアドレスが正しくありません", rootError)
        if (path.isEmpty()) return base
        // "/" で始まらないものは、このクラスが作った path ではない（壊れた記録など）
        if (!path.startsWith("/")) throw SourceException(SourceException.Kind.NOT_FOUND, "フォルダがありません")
        // resolve() は使わない。"//ほかのホスト/…" の形のパスを渡すと宛先のホストが変わり、資格情報を別のホストへ送ってしまう。
        // encodedPath() はパスだけを差し替える（すでに % で書かれた部分は、そのまま残る）
        return base.newBuilder().encodedPath(path).build()
    }

    private fun propfind(url: HttpUrl, depth: Int): Response {
        val builder = Request.Builder()
            .url(url)
            .method("PROPFIND", PROPFIND_BODY.toRequestBody(XML))
            .header("Depth", depth.toString())
        authHeader?.let { builder.header("Authorization", it) }
        return listClient.newCall(builder.build()).execute()
    }

    /** 一覧の応答は 207（Multi-Status）。ほかは、理由ごとの文言に分ける（仕様書 7.9 節）。 */
    private fun checkStatus(response: Response) {
        val code = response.code
        if (code == 207) return
        throw when {
            code == 401 -> SourceException(SourceException.Kind.AUTH, authMessage(response))
            code == 403 -> SourceException(SourceException.Kind.DENIED, "権限がありません")
            code == 404 || code == 410 -> SourceException(SourceException.Kind.NOT_FOUND, "フォルダがありません")
            code in 300..399 -> {
                // RedirectPolicy が追わなかった転送（別のホスト、https から http、回数が多すぎる）
                val target = response.header("Location")?.let { response.request.url.resolve(it) }
                val where = if (target != null) "${target.scheme}://${target.host}" else "行き先なし"
                SourceException(
                    SourceException.Kind.OTHER,
                    "サーバが別の場所（$where）へ転送しようとしました。別のホストや、https から http への転送には対応していません",
                )
            }
            code == 405 || code == 501 ->
                SourceException(SourceException.Kind.OTHER, "このサーバ（またはこの共有パス）は WebDAV の一覧に対応していません（HTTP $code）")
            code in 200..299 ->
                SourceException(SourceException.Kind.OTHER, "WebDAV のサーバではないようです（HTTP $code）。共有パスを確かめてください")
            else -> SourceException(SourceException.Kind.OTHER, "サーバがエラーを返しました（HTTP $code）")
        }
    }

    private fun authMessage(response: Response): String {
        val challenges = response.headers("WWW-Authenticate")
        val basic = challenges.any { BASIC_CHALLENGE.containsMatchIn(it) }
        val digest = challenges.any { DIGEST_CHALLENGE.containsMatchIn(it) }
        return when {
            // 第 1 版は Basic だけ。Digest しか受け付けないサーバは、名前とパスワードが正しくても通らない
            digest && !basic -> "認証に失敗しました（このサーバは Digest 認証を求めています。Basic 認証にだけ対応しています）"
            authHeader == null -> "認証に失敗しました（このサーバは、ユーザー名とパスワードが要ります）"
            else -> "認証に失敗しました"
        }
    }

    private fun bodyStream(response: Response): InputStream {
        // OkHttp 5 では本体は必ずあるが、版によって null を返しうる型だったので、どちらでも通る書き方にしている
        val body: ResponseBody? = response.body
        return body?.byteStream() ?: throw SourceException(SourceException.Kind.OTHER, "サーバの応答が空でした")
    }

    /**
     * 一覧の応答（multistatus）を読む。名前空間の接頭辞（D:、d:、lp1: など）はサーバごとに違うので、
     * 名前空間の処理を有効にして、接頭辞を除いた名前で見分ける。
     * 全体をメモリに持たず、届いた順に読む（数千件のフォルダ）。
     * @param requested 要求した（転送されたなら転送先の）フォルダの URL
     */
    private fun parse(stream: InputStream, requested: HttpUrl): List<Entry> {
        val out = ArrayList<Entry>()
        val self = segmentsOf(requested.encodedPath)
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
        // 文字コードは、XML の宣言から決めさせる
        parser.setInput(stream, null)

        var responseDepth = -1
        var href: String? = null
        var collection = false
        var sawResourceType = false
        var size = -1L
        var modifiedMs = 0L
        val text = StringBuilder()

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    text.setLength(0)
                    when (parser.name.lowercase(Locale.ROOT)) {
                        "response" -> if (responseDepth < 0) {
                            responseDepth = parser.depth
                            href = null
                            collection = false
                            sawResourceType = false
                            size = -1L
                            modifiedMs = 0L
                        }
                        "resourcetype" -> sawResourceType = true
                        "collection" -> if (responseDepth >= 0) collection = true
                    }
                }
                XmlPullParser.TEXT -> text.append(parser.text)
                XmlPullParser.END_TAG -> if (responseDepth >= 0) {
                    val value = text.toString().trim()
                    when (parser.name.lowercase(Locale.ROOT)) {
                        // response の直下の href だけが、その項目の場所。プロパティの中にも href が入ることがある（所有者など）
                        "href" -> if (parser.depth == responseDepth + 1 && value.isNotEmpty()) href = value
                        // 「ない」と答えたプロパティは空で返るので、読めた値だけを採る
                        "getcontentlength" -> value.toLongOrNull()?.let { size = it }
                        "getlastmodified" -> if (value.isNotEmpty()) modifiedMs = parseHttpDate(value)
                        "response" -> if (parser.depth == responseDepth) {
                            responseDepth = -1
                            entryOf(href, collection, sawResourceType, size, modifiedMs, requested, self)?.let { out += it }
                        }
                    }
                    text.setLength(0)
                }
            }
            event = parser.next()
        }
        return out
    }

    /** 1 件分を Entry にする。要求したフォルダ自身と、場所が読めないものは null。 */
    private fun entryOf(
        href: String?,
        collection: Boolean,
        sawResourceType: Boolean,
        size: Long,
        modifiedMs: Long,
        requested: HttpUrl,
        self: List<String>,
    ): Entry? {
        if (href == null) {
            Log.w(TAG, "場所（href）のない項目を飛ばしました")
            return null
        }
        // href は、絶対の URL、"/" で始まるパス、相対のパスのどれもある。要求した URL を基準にしてパスを取り出す。
        // ホストの部分は使わない（中継サーバの裏にいるサーバは、内側の名前を返すことがある。要求は登録したホストにだけ送る）。
        // すでに % で書かれた部分は、返された形のまま残る
        val resolved = requested.resolve(href)
        if (resolved == null) {
            Log.w(TAG, "場所（href）を読めない項目を飛ばしました")
            return null
        }
        val path = resolved.encodedPath
        val segments = segmentsOf(path)
        // 一覧には、要求したフォルダ自身も入っている
        if (segments.isEmpty() || segments == self) return null
        // 種類が返らなかったときだけ、"/" で終わるかどうかで見分ける
        val isDirectory = collection || (!sawResourceType && path.endsWith("/"))
        // 表示する名前だけ、読める形にする（デコードして NFC に正規化。segmentsOf がしている）
        val name = segments.last()
        return Entry(
            name = name,
            path = path,
            isDirectory = isDirectory,
            size = if (isDirectory) -1 else size,
            modifiedMs = modifiedMs,
            // WebDAV の一覧には「隠し」の印がないので、名前だけで決める（決まりは SMB と同じもの。SmbSource.kt）。
            // "$" で始まる名前は、SMB（Windows の共有）でだけ隠しファイルの類に数える
            hidden = isHiddenName(name, dollarPrefix = false),
        )
    }

    /**
     * 転送の決まり（仕様書 8.3 節）: 同じホストの中と、http から https へだけ追う。
     * 別のホストへは追わない（資格情報のヘッダを別のホストへ送らないため）。https から http へも追わない
     * （Basic 認証を平文で送ることになるため）。追わなかった転送は、そのまま 3xx の応答として返す。
     * 一覧（PROPFIND）は、転送先でも同じメソッドと本体で送り直す。
     */
    private class RedirectPolicy : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            var request = chain.request()
            var hops = 0
            while (true) {
                val response = chain.proceed(request)
                if (!isRedirect(response.code, request.method)) return response
                val location = response.header("Location") ?: return response
                val from = request.url
                val to = from.resolve(location) ?: return response
                val sameHost = to.host.equals(from.host, ignoreCase = true)
                val downgrade = from.isHttps && !to.isHttps
                if (!sameHost || downgrade || hops >= MAX_REDIRECTS) return response
                hops++
                // 次の要求を送る前に、前の応答を閉じる（接続を返す）
                response.close()
                request = request.newBuilder().url(to).build()
            }
        }

        private fun isRedirect(code: Int, method: String): Boolean = when (code) {
            301, 302, 307, 308 -> true
            // 303 は「GET で取り直せ」の意味なので、一覧（PROPFIND）では追わない
            303 -> method == "GET" || method == "HEAD"
            else -> false
        }
    }

    private inline fun <T> guarded(block: () -> T): T =
        try {
            block()
        } catch (e: SourceException) {
            throw e
        } catch (e: XmlPullParserException) {
            throw SourceException(SourceException.Kind.OTHER, "サーバの応答を読めませんでした（WebDAV の一覧の形ではありません）", e)
        } catch (e: IOException) {
            throw httpFailure(e)
        }

    private companion object {
        const val TAG = "WebDavSource"
        const val CONNECT_TIMEOUT_SECONDS = 10L
        const val READ_TIMEOUT_SECONDS = 20L
        const val LIST_READ_TIMEOUT_SECONDS = 60L
        const val MAX_REDIRECTS = 5

        val XML = "application/xml; charset=utf-8".toMediaType()

        /** 一覧に要るものだけを頼む（種類、大きさ、更新日時）。全部（allprop）を頼むと、遅いサーバがある。 */
        const val PROPFIND_BODY =
            "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
                "<D:propfind xmlns:D=\"DAV:\"><D:prop>" +
                "<D:resourcetype/><D:getcontentlength/><D:getlastmodified/>" +
                "</D:prop></D:propfind>"

        // WWW-Authenticate は、1 行に複数の方式がカンマで並ぶことがある
        val BASIC_CHALLENGE = Regex("(^|,)\\s*basic\\b", RegexOption.IGNORE_CASE)
        val DIGEST_CHALLENGE = Regex("(^|,)\\s*digest\\b", RegexOption.IGNORE_CASE)

        /** 区切りを "/" にそろえ、前後の区切りと空白を落とす。 */
        fun cleanBasePath(path: String): String = path.replace('\\', '/').trim().trim('/')

        /**
         * % で書かれたパスを、読める名前の並びにする（デコードして NFC に正規化。空の区切りは落とす）。
         * 表示と、場所が同じかどうかの比較にだけ使う。サーバへの要求には使わない。
         */
        fun segmentsOf(encodedPath: String): List<String> =
            encodedPath.split('/').filter { it.isNotEmpty() }.map { Normalizer.normalize(Uri.decode(it), Normalizer.Form.NFC) }

        /** 更新日時（例: "Sat, 26 Dec 2026 12:34:56 GMT"）。読めない形なら 0（取り決めの「分からない」）。 */
        fun parseHttpDate(text: String): Long =
            try {
                ZonedDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
            } catch (e: DateTimeParseException) {
                Log.w(TAG, "更新日時を読めませんでした: $text")
                0L
            }
    }
}

/**
 * 通信の例外を、理由ごとの SourceException に分ける（仕様書 7.9 節。文言は SMB の側とそろえる）。
 * OkHttp は元の原因を包んで投げることがあるので、原因をたどって最初に理由が分かったものを採る。
 */
internal fun httpFailure(e: Throwable): SourceException {
    var t: Throwable? = e
    var depth = 0
    while (t != null && depth < 8) {
        when (t) {
            is SourceException -> return t
            is UnknownHostException ->
                return SourceException(SourceException.Kind.UNREACHABLE, "サーバに届きません（名前を引けません）", e)
            is SocketTimeoutException -> {
                // 接続の待ち時間切れも、応答の待ち時間切れも、同じ型で来る。接続のときの文には "connect" が入っている
                // （Android: "failed to connect to …"）。見分けられなければ「応答がない」にする
                val connecting = t.message?.contains("connect", ignoreCase = true) == true
                return if (connecting) {
                    SourceException(SourceException.Kind.UNREACHABLE, "サーバに届きません", e)
                } else {
                    SourceException(SourceException.Kind.TIMEOUT, "サーバから応答がありません", e)
                }
            }
            is ConnectException, is NoRouteToHostException, is PortUnreachableException ->
                return SourceException(SourceException.Kind.UNREACHABLE, "サーバに届きません", e)
            is SSLHandshakeException, is SSLPeerUnverifiedException ->
                return SourceException(
                    SourceException.Kind.OTHER,
                    "サーバの証明書を確かめられませんでした（端末が信頼する証明書にだけ対応しています。自己署名の証明書は使えません）",
                    e,
                )
            is SSLException ->
                return SourceException(
                    SourceException.Kind.OTHER,
                    "https で接続できませんでした（サーバが https に対応していないか、古い方式の TLS しか使えないのかもしれません）",
                    e,
                )
            is UnknownServiceException ->
                // 平文の HTTP が、アプリの設定（usesCleartextTraffic）で止められているときに来る
                return SourceException(SourceException.Kind.OTHER, "http の接続がアプリの設定で止められています", e)
        }
        t = t.cause
        depth++
    }
    return when (e) {
        // 待ち時間切れ（上で処理済み）ではない中断。読み込みのスレッドへの割り込み（画面を離れた、など）
        is InterruptedIOException -> SourceException(SourceException.Kind.OTHER, "中止しました", e)
        is SocketException, is EOFException ->
            SourceException(SourceException.Kind.UNREACHABLE, "サーバとの接続が切れました", e)
        else -> {
            // 画面に添える短い手がかり（パスワードは例外の文に入らない。URL に資格情報を入れていないため）
            val text = e.message?.lineSequence()?.firstOrNull()?.take(120)
            val hint = if (text.isNullOrBlank()) e.javaClass.simpleName else "${e.javaClass.simpleName}: $text"
            SourceException(SourceException.Kind.OTHER, "サーバとのやり取りに失敗しました（$hint）", e)
        }
    }
}
