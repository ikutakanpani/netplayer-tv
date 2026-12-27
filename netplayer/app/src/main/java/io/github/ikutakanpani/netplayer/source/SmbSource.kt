package io.github.ikutakanpani.netplayer.source

import android.net.Uri
import android.util.Log
import androidx.media3.datasource.DataSource
import io.github.ikutakanpani.netplayer.AuthMode
import io.github.ikutakanpani.netplayer.Entry
import io.github.ikutakanpani.netplayer.FileSource
import io.github.ikutakanpani.netplayer.Server
import io.github.ikutakanpani.netplayer.SourceException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.PortUnreachableException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
import java.util.Properties
import kotlin.concurrent.thread
import org.codelibs.jcifs.smb.CIFSContext
import org.codelibs.jcifs.smb.SmbConstants
import org.codelibs.jcifs.smb.config.PropertyConfiguration
import org.codelibs.jcifs.smb.context.BaseContext
import org.codelibs.jcifs.smb.impl.NtStatus
import org.codelibs.jcifs.smb.impl.NtlmPasswordAuthenticator
import org.codelibs.jcifs.smb.impl.SmbAuthException
import org.codelibs.jcifs.smb.impl.SmbException
import org.codelibs.jcifs.smb.impl.SmbFile
import org.codelibs.jcifs.smb.util.transport.ConnectionTimeoutException
import org.codelibs.jcifs.smb.util.transport.RequestTimeoutException
import org.codelibs.jcifs.smb.util.transport.TransportException

/**
 * SMB のライブラリ（jcifs）の設定を 1 か所にまとめる。一覧（SmbSource）と読み取り（SmbDataSource）が
 * 同じ設定・同じ接続を使うようにするため（接続・セッション・共有への接続を使い回す。仕様書 8.2 節）。
 */
internal object SmbContexts {
    /**
     * ライブラリは作る時点でネットワークに触る（自分のホスト名を引く）ので、画面のスレッドでは呼ばない。
     */
    fun create(auth: AuthMode, user: String, password: String?, domain: String): CIFSContext {
        // ゲスト: 画面に選択肢はないので、ユーザー名が "guest" でパスワードがないときを、ゲストとしてつなぐ
        val guest = isGuest(auth, user, password)
        // 資格情報を先に作る（作るだけならネットワークに触らない）。ドメインは、ユーザー名に
        // "名前@ドメイン" "ドメイン\名前" の形で入れても付くので、作ったものから読む
        val credentials =
            if (!guest && auth == AuthMode.USER && user.isNotEmpty()) NtlmPasswordAuthenticator(domain, user, password ?: "") else null
        val props = Properties().apply {
            // ライブラリの既定は SMB1 が有効なので、版を明示する。SMB1 は使わない（利用者の決定。設定の項目もない）
            setProperty("jcifs.client.minVersion", "SMB202")
            setProperty("jcifs.client.maxVersion", "SMB311")
            // SMB2 の形でだけ交渉を始める（SMB1 しか話せないサーバにはつながらない）
            setProperty("jcifs.client.useSMB2Negotiation", "true")
            // 待ち時間（仕様書 7.9 節）。既定は接続 35 秒・応答 30 秒で長い
            setProperty("jcifs.client.connTimeout", CONNECT_TIMEOUT_MS.toString())
            setProperty("jcifs.client.responseTimeout", RESPONSE_TIMEOUT_MS.toString())
            setProperty("jcifs.client.soTimeout", "35000")
            if (credentials == null) {
                // ライブラリの既定は、共有の一覧（IPC$）に署名を強制する。ゲストとして受け入れられたセッションは
                // 署名の鍵を持たないので、既定のままだと、共有の一覧が必ず
                // 「IPC signing is enforced, but no signing is available」で失敗する。
                // ゲストと匿名（どちらも署名の鍵がない）のときだけ強制を外す（ユーザー名とパスワードのときは、ライブラリの既定のまま）
                setProperty("jcifs.client.ipcSigningEnforced", "false")
            }
            if (credentials != null && !credentials.userDomain.isNullOrEmpty()) {
                // ドメインが入っていると、ライブラリの DFS の処理が、そのドメイン名をホスト名として引きに行く
                // （答える機器がなければ、NetBIOS の問い合わせで約 6 秒待つ。5 分ごとにくり返す）。
                // 家庭の NAS に DFS は要らないので、ドメインを入れたサーバでは DFS を止める。
                // ドメインが空のとき（実機で確かめた形）は、交渉の中身を変えないよう、既定のままにする
                setProperty("jcifs.client.dfs.disabled", "true")
            }
        }
        val base = BaseContext(PropertyConfiguration(props))
        return when {
            // ゲスト: 名前もパスワードも出まかせで入り、サーバがゲストとして受け入れる形（ライブラリの GUEST）
            guest -> base.withGuestCredentials()
            // 匿名: 資格情報なし（ライブラリの NULL）。ユーザー名が空のときも、空の名前で認証を試さず匿名にする
            credentials == null -> base.withAnonymousCredentials()
            else -> base.withCredentials(credentials)
        }
    }

    /** ゲストとしてつなぐか（前の版の登録の GUEST か、ユーザー名が "guest" でパスワードがないとき）。 */
    fun isGuest(auth: AuthMode, user: String, password: String?): Boolean =
        auth == AuthMode.GUEST || (auth == AuthMode.USER && user.trim().equals("guest", ignoreCase = true) && password.isNullOrEmpty())

    const val CONNECT_TIMEOUT_MS = 10_000
    const val RESPONSE_TIMEOUT_MS = 20_000
}

/** 何をしようとして失敗したか（「ない」の文言を分けるため）。 */
internal enum class SmbTarget { SHARES, FOLDER, FILE }

/**
 * 名前だけで「隠しファイルの類」と分かるもの（Entry.hidden。SMB と WebDAV で同じ決まりを使う）。
 * NAS や OS が自分のために置くもので、利用者の動画ではない。大文字と小文字は区別しない。
 *
 * - "System Volume Information": Windows が、ドライブの最上位に置く
 * - "@eaDir" "#recycle": Synology の NAS が置く（サムネイルなどの控え、ごみ箱）
 * - "lost+found": Linux のファイルシステムが、最上位に置く
 * - "Thumbs.db" "desktop.ini": Windows のエクスプローラが置く
 */
private val HIDDEN_NAMES = setOf("system volume information", "@eadir", "#recycle", "lost+found", "thumbs.db", "desktop.ini")

/**
 * @param dollarPrefix "$" で始まる名前（"$RECYCLE.BIN" など、Windows が置くもの）も隠しファイルの類に数える
 */
internal fun isHiddenName(name: String, dollarPrefix: Boolean): Boolean =
    name.startsWith(".") || (dollarPrefix && name.startsWith("$")) || name.lowercase(Locale.ROOT) in HIDDEN_NAMES

/**
 * jcifs の例外を、理由ごとの SourceException に分ける（仕様書 7.9 節）。
 * jcifs は元の原因を何重にも包んで投げるので、原因をたどって最初に理由が分かったものを採る。
 * @param guestLike ゲストか匿名でつないでいるとき true（受け付けないサーバが多いので、文言で伝える）
 * @param connecting 一覧や接続の試験のとき true。SMB1 しか話せないサーバは、SMB2 の形の交渉に答えずに接続を閉じるので、
 *   「接続が切れた」で終わったときに、SMB1 は使えないことを文言で伝える（再生の途中で切れたときには出さない）
 */
internal fun smbFailure(e: Throwable, target: SmbTarget, guestLike: Boolean = false, connecting: Boolean = false): SourceException {
    val hint = if (guestLike) "（ユーザー名なし（匿名）や guest の接続を受け付けないサーバかもしれません。Windows 11 は既定で受け付けません）" else ""
    val smb1Hint = if (connecting) "（SMB1 にしか対応していない古い NAS には、つながりません）" else ""
    var sawAuth = false
    var sawTransport = false
    var t: Throwable? = e
    var depth = 0
    while (t != null && depth < 16) {
        when (t) {
            is SourceException -> return t
            is UnknownHostException ->
                return SourceException(SourceException.Kind.UNREACHABLE, "サーバに届きません（名前を引けません）", e)
            // SocketTimeoutException は接続のときにしか上がってこない（応答待ちは RequestTimeoutException）
            is ConnectException, is NoRouteToHostException, is PortUnreachableException,
            is ConnectionTimeoutException, is SocketTimeoutException ->
                return SourceException(SourceException.Kind.UNREACHABLE, "サーバに届きません", e)
            is RequestTimeoutException ->
                return SourceException(SourceException.Kind.TIMEOUT, "サーバから応答がありません", e)
            is SmbException -> {
                val known = byStatus(t.ntStatus, target, hint, e)
                if (known != null) return known
                // 状態の番号がない認証の例外（"Login failed" など）は、中の原因を先に見る
                if (t is SmbAuthException) sawAuth = true
            }
            is TransportException, is SocketException -> sawTransport = true
        }
        t = t.cause
        depth++
    }
    return when {
        sawAuth -> SourceException(SourceException.Kind.AUTH, "認証に失敗しました$hint", e)
        sawTransport -> SourceException(SourceException.Kind.UNREACHABLE, "サーバとの接続が切れました$smb1Hint", e)
        else -> SourceException(SourceException.Kind.OTHER, "サーバとのやり取りに失敗しました（${brief(e)}）$hint", e)
    }
}

private fun byStatus(status: Int, target: SmbTarget, hint: String, cause: Throwable): SourceException? = when (status) {
    // jcifs は「アクセス拒否」も SmbAuthException で投げるが、認証の失敗とは文言を分ける
    NtStatus.NT_STATUS_ACCESS_DENIED,
    NtStatus.NT_STATUS_NETWORK_ACCESS_DENIED,
    NtStatus.NT_STATUS_SHARING_VIOLATION ->
        SourceException(
            SourceException.Kind.DENIED,
            if (target == SmbTarget.SHARES) "共有の一覧を取る権限がありません。共有パスを入力してください$hint"
            else "権限がありません$hint",
            cause,
        )

    NtStatus.NT_STATUS_WRONG_PASSWORD,
    NtStatus.NT_STATUS_LOGON_FAILURE,
    NtStatus.NT_STATUS_NO_SUCH_USER,
    NtStatus.NT_STATUS_ACCOUNT_RESTRICTION,
    NtStatus.NT_STATUS_INVALID_LOGON_HOURS,
    NtStatus.NT_STATUS_INVALID_WORKSTATION,
    NtStatus.NT_STATUS_PASSWORD_EXPIRED,
    NtStatus.NT_STATUS_PASSWORD_MUST_CHANGE,
    NtStatus.NT_STATUS_ACCOUNT_DISABLED,
    NtStatus.NT_STATUS_ACCOUNT_LOCKED_OUT,
    NtStatus.NT_STATUS_LOGON_TYPE_NOT_GRANTED,
    NtStatus.NT_STATUS_TRUSTED_DOMAIN_FAILURE ->
        SourceException(SourceException.Kind.AUTH, "認証に失敗しました$hint", cause)

    NtStatus.NT_STATUS_BAD_NETWORK_NAME,
    NtStatus.NT_STATUS_NETWORK_NAME_DELETED ->
        SourceException(SourceException.Kind.NOT_FOUND, "共有がありません", cause)

    NtStatus.NT_STATUS_OBJECT_PATH_NOT_FOUND,
    NtStatus.NT_STATUS_OBJECT_PATH_INVALID,
    NtStatus.NT_STATUS_NOT_A_DIRECTORY ->
        SourceException(SourceException.Kind.NOT_FOUND, "フォルダがありません", cause)

    NtStatus.NT_STATUS_OBJECT_NAME_NOT_FOUND,
    NtStatus.NT_STATUS_OBJECT_NAME_INVALID,
    NtStatus.NT_STATUS_NO_SUCH_FILE,
    NtStatus.NT_STATUS_NOT_FOUND,
    NtStatus.NT_STATUS_DELETE_PENDING,
    NtStatus.NT_STATUS_FILE_IS_A_DIRECTORY ->
        SourceException(
            SourceException.Kind.NOT_FOUND,
            if (target == SmbTarget.FILE) "ファイルがありません" else "フォルダがありません",
            cause,
        )

    else -> null
}

/** 画面に添える短い手がかり（パスワードは例外の文に入らない。URL に資格情報を入れていないため）。 */
private fun brief(e: Throwable): String {
    val text = e.message?.lineSequence()?.firstOrNull()?.take(120)
    return if (text.isNullOrBlank()) e.javaClass.simpleName else "${e.javaClass.simpleName}: $text"
}

/**
 * SMB のサーバ（仕様書 8.2 節）。
 *
 * Entry.path は、登録の「共有」「はじめのフォルダ」にかかわらず、いつも "共有名/フォルダ/ファイル" の形にする
 * （登録のはじめのフォルダを書き換えても、再生位置の記録が同じファイルを指し続けるため）。
 * 最上位（""）は、共有が登録してあれば "共有/はじめのフォルダ"、なければ共有の一覧。
 *
 * list と test は、呼び出したスレッドで jcifs を呼ぶ（呼ぶ側が画面でないスレッドで呼ぶ）。
 */
class SmbSource(private val server: Server, password: String?) : FileSource {

    // 作るのは最初に使うとき（画面でないスレッド）。読み取りの入力（SmbDataSource）と同じものを使い回す
    private val context: Lazy<CIFSContext> = lazy {
        SmbContexts.create(server.auth, server.user, password, server.domain)
    }

    private val guestLike = server.auth != AuthMode.USER || server.user.isEmpty() ||
        SmbContexts.isGuest(server.auth, server.user, password)
    private val host = server.host.trim()

    /** "ホスト" か "ホスト:ポート"。IPv6 のアドレスは URL の決まりで [] に入れる。 */
    private val authority: String = buildString {
        if (host.contains(':') && !host.startsWith("[")) append('[').append(host).append(']') else append(host)
        if (server.port in 1..65535 && server.port != SmbConstants.DEFAULT_PORT) append(':').append(server.port)
    }

    /** 最上位の場所（"共有" か "共有/はじめのフォルダ"）。共有を登録していなければ ""。 */
    private val rootPath: String = run {
        val share = clean(server.share)
        val base = clean(server.basePath)
        when {
            share.isEmpty() -> ""
            base.isEmpty() -> share
            else -> "$share/$base"
        }
    }

    override fun list(path: String): List<Entry> {
        val full = fullPath(path)
        return if (full.isEmpty()) listShares() else listFolder(full)
    }

    private fun listShares(): List<Entry> = guarded(SmbTarget.SHARES) {
        val out = ArrayList<Entry>()
        SmbFile(url("", directory = true), context.value).use { root ->
            root.children().use { shares ->
                while (shares.hasNext()) {
                    shares.next().use { share ->
                        val name = share.name.trimEnd('/')
                        // 隠し共有（$ で終わる）、IPC、プリンタは出さない。
                        // 種類は一覧の応答に入っている値を見る（SmbFile.getType() は共有へつなぎに行くので使わない）
                        if (name.isNotEmpty() && !name.endsWith("$") && share.locator.type == SmbConstants.TYPE_SHARE) {
                            out += Entry(name = name, path = name, isDirectory = true, size = -1, modifiedMs = 0)
                        }
                    }
                }
            }
        }
        out
    }

    private fun listFolder(full: String): List<Entry> = guarded(SmbTarget.FOLDER) {
        val out = ArrayList<Entry>()
        SmbFile(url(full, directory = true), context.value).use { dir ->
            // 配列で受け取らず、届いた順に読む。種類・大きさ・日時は一覧の応答に入っていて、
            // ライブラリが覚えている間（5 秒）に読めば、ファイルごとの問い合わせが起きない
            dir.children().use { children ->
                while (children.hasNext()) {
                    children.next().use { child ->
                        val name = child.name.trimEnd('/')
                        if (name.isNotEmpty()) {
                            val isDirectory = child.isDirectory
                            // 「隠し」「システム」の印も、同じ一覧の応答に入っている（覚えている間に読むので、問い合わせは増えない）。
                            // 名前でも見る: Linux の NAS（Samba）は、"." で始まる名前やごみ箱に印を付けないことがある
                            val marked = (child.attributes and (SmbConstants.ATTR_HIDDEN or SmbConstants.ATTR_SYSTEM)) != 0
                            out += Entry(
                                name = name,
                                path = "$full/$name",
                                isDirectory = isDirectory,
                                size = if (isDirectory) -1 else child.length(),
                                modifiedMs = child.lastModified(),
                                hidden = marked || isHiddenName(name, dollarPrefix = true),
                            )
                        }
                    }
                }
            }
        }
        out
    }

    override fun parentOf(path: String): String? {
        val full = clean(path)
        // 最上位は ""。最上位を長い形（"共有/はじめのフォルダ"）で渡されても同じに扱う
        if (full.isEmpty() || full.equals(rootPath, ignoreCase = true)) return null
        val parent = full.substringBeforeLast('/', "")
        // 最上位より上へは出ない（登録を書き換える前の記録が、いまの最上位の外を指していることがある）
        val inside = rootPath.isEmpty() || parent.startsWith("$rootPath/", ignoreCase = true)
        return if (inside && parent.isNotEmpty()) parent else ""
    }

    override fun displayPath(path: String): String = fullPath(path).ifEmpty { "共有の一覧" }

    /**
     * smb://ホスト[:ポート]/共有/パス。日本語や全角の記号は、そのまま入れる
     * （ライブラリは URL のパスをデコードせずに使うので、% で書き換えると別の名前になる）。
     */
    override fun mediaUri(entry: Entry): Uri = Uri.parse(url(clean(entry.path), directory = false))

    override fun dataSourceFactory(): DataSource.Factory = SmbDataSource.Factory(context)

    override fun test() {
        val full = rootPath
        guarded(if (full.isEmpty()) SmbTarget.SHARES else SmbTarget.FOLDER) {
            // 一覧の最初の応答を受けるところまで進める。つながるか、認証が通るか、共有とフォルダがあるか、
            // 読む権限があるかが、これで分かる（SmbFile.exists() は「名前が引けない」を「ない」と区別しない）
            SmbFile(url(full, directory = true), context.value).use { dir ->
                dir.children().use { it.hasNext() }
            }
        }
    }

    override fun close() {
        if (!context.isInitialized()) return
        val ctx = context.value
        // 接続を閉じるときもサーバとやり取りするので、画面のスレッドから呼ばれても困らないよう別のスレッドで行う。
        // 閉じたあとに読み取りが来ても、ライブラリはつなぎ直す
        thread(name = "smb-close") {
            try {
                ctx.close()
            } catch (e: Exception) {
                Log.w(TAG, "SMB の接続を閉じるときに失敗しました", e)
            }
        }
    }

    private fun fullPath(path: String): String = clean(path).ifEmpty { rootPath }

    private fun url(full: String, directory: Boolean): String {
        if (host.isEmpty()) throw SourceException(SourceException.Kind.UNREACHABLE, "サーバのアドレスが登録されていません")
        // フォルダは "/" で終える（ライブラリの一覧は、"/" で終わらない URL を受け付けない）
        return "smb://$authority/$full" + if (directory && full.isNotEmpty()) "/" else ""
    }

    private inline fun <T> guarded(target: SmbTarget, block: () -> T): T =
        try {
            block()
        } catch (e: SourceException) {
            throw e
        } catch (e: Exception) {
            // 一覧の途中の失敗は、検査されない例外（RuntimeCIFSException）で来るので、Exception で受ける
            throw smbFailure(e, target, guestLike, connecting = true)
        }

    private companion object {
        const val TAG = "SmbSource"

        /** 区切りを "/" にそろえ、前後の区切りと空白を落とす。 */
        fun clean(path: String): String = path.replace('\\', '/').trim().trim('/')
    }
}
