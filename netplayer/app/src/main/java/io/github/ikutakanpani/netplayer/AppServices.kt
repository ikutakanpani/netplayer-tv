package io.github.ikutakanpani.netplayer

import android.content.Context
import android.util.Log
import io.github.ikutakanpani.netplayer.source.FileSources
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import io.github.ikutakanpani.netplayer.store.BoostStore
import io.github.ikutakanpani.netplayer.store.ListingCache
import io.github.ikutakanpani.netplayer.store.ResumeStore
import io.github.ikutakanpani.netplayer.store.ServerStore
import io.github.ikutakanpani.netplayer.store.SettingsStore
import java.io.File
import java.io.IOException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * 画面が使う部品をまとめたもの（保存の 3 つと、サーバごとの FileSource）。
 *
 * アプリに 1 つだけ作る（[get]）。FileSource は接続を持つので、画面を作り直しても同じものを使い回すため。
 */
class AppServices(val context: Context) {
    val servers = ServerStore(context)
    val resume = ResumeStore(context)
    val settings = SettingsStore(context)
    val boost = BoostStore(context)

    /** アプリの更新（仕様書 13.1 節）。 */
    val updater = io.github.ikutakanpani.netplayer.update.Updater(context, settings)

    /** フォルダの一覧の控え（仕様書 9.3 節）。 */
    internal val listings = ListingCache(context)

    /**
     * 連続再生の「次のファイル」の先読みを置く所（仕様書 7.8 節）。アプリのキャッシュの置き場に、決まった大きさまで持つ
     * （古いものから消える）。同じ置き場を 2 つ開けないので、アプリで 1 つだけ作る。作るのは、はじめて使うとき
     * （画面でないスレッド）。
     */
    internal val mediaCache: Cache by lazy {
        SimpleCache(
            File(context.cacheDir, "preload"),
            LeastRecentlyUsedCacheEvictor(PRELOAD_CACHE_BYTES),
            StandaloneDatabaseProvider(context),
        )
    }

    /** 作った FileSource と、作ったときの登録（つなぎ方が変わったかを見分けるため）。 */
    private class Held(val server: Server, val source: FileSource)

    private val lock = Any()
    private val sources = HashMap<Long, Held>()

    /** [closeSource] のたびに進める。FileSource を作っている間に登録が変わったことを知るため。 */
    private var generation = 0L

    // 閉じるときもサーバとやり取りする（数秒かかることがある）ので、画面のスレッドでは閉じない
    private val closer: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "netplayer-source-close").apply { isDaemon = true }
    }

    // 登録の書き換え（並び順、最後に開いていたフォルダ）を、頼まれた順に 1 つずつ書く。
    // 別々のスレッドで書くと、古い内容が後から書かれて新しい内容を消すことがある
    private val writer: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "netplayer-store-write").apply { isDaemon = true }
    }

    /**
     * 再生から一覧へ戻ったときに、一覧を取り直さずに出すための控え（最後に出した 1 フォルダ分）。
     * 画面のスレッドだけで読み書きする。
     * 使うのは再生から戻ったときだけなので、その間に設定「隠しファイルを表示する」が変わることはない
     * （設定の画面へは、一覧を閉じてホームからしか行けない）。
     */
    internal var lastListing: FolderListing? = null

    /**
     * そのサーバの FileSource を返す（作ったものは使い回す。サーバの登録が変わったら作り直す）。画面のスレッドでは呼ばない。
     *
     * 名前・並び順・最後に開いていたフォルダだけが違う登録は、同じつなぎ方として使い回す。
     * パスワードだけを変えたときは登録からは見分けられないので、保存した側が [closeSource] を呼ぶ。
     */
    fun source(server: Server): FileSource {
        // 番号のない（まだ保存していない）登録は、閉じる機会がないので預からない。
        // 登録の画面の「接続を試す」は FileSources.open を自分で呼び、自分で閉じる
        require(server.id != 0L) { "保存していないサーバの FileSource は預かれない" }
        while (true) {
            val startedAt = synchronized(lock) {
                val held = sources[server.id]
                if (held != null && sameConnection(held.server, server)) return held.source
                generation
            }
            // 作るのはロックの外（SMB のライブラリは作る時点でネットワークに触り、数秒かかることがある。
            // その間、ほかのサーバの取得や closeSource を待たせない）
            val created = FileSources.open(server, servers.password(server.id))
            var discard: FileSource? = null
            var result: FileSource? = null
            synchronized(lock) {
                if (generation != startedAt) {
                    // 作っている間に closeSource が呼ばれた（登録やパスワードが変わった）。古い内容で作ったものは使わない
                    discard = created
                } else {
                    val held = sources[server.id]
                    if (held != null && sameConnection(held.server, server)) {
                        // ほかのスレッドが先に作った。接続を 2 本持たないよう、そちらを使う
                        discard = created
                        result = held.source
                    } else {
                        // つなぎ方の違う古いものが残っていれば、入れ替えて閉じる
                        discard = held?.source
                        sources[server.id] = Held(server, created)
                        result = created
                    }
                }
            }
            discard?.let { closeLater(it) }
            result?.let { return it }
        }
    }

    /** そのサーバの FileSource を捨てる（次の [source] で作り直す）。どのスレッドから呼んでもよく、待たない。 */
    fun closeSource(serverId: Long) {
        val held = synchronized(lock) {
            generation++
            sources.remove(serverId)
        }
        held?.let { closeLater(it.source) }
    }

    /** すべての FileSource を捨てる（アプリを終えるとき）。 */
    internal fun closeAllSources() {
        val all = synchronized(lock) {
            generation++
            val copy = sources.values.toList()
            sources.clear()
            copy
        }
        all.forEach { closeLater(it.source) }
    }

    /**
     * 登録の書き換え（並び順、最後に開いていたフォルダ）を、画面を待たせずに保存する。パスワードは変えない。
     * 画面を閉じた直後でも書き終える（画面のコルーチンで書くと、閉じたときに取り消されて保存されないことがある）。
     */
    internal fun saveServerLater(server: Server) {
        writeLater {
            try {
                servers.save(server, null)
            } catch (e: IOException) {
                // 失うのは並び順と「最後に開いていたフォルダ」だけ。利用者の操作を止めるほどではないので、記録に残して続ける
                Log.w(TAG, "サーバの登録（並び順・最後のフォルダ）を保存できなかった", e)
            }
        }
    }

    /** 保存への小さな書き込みを、画面を待たせずに、頼まれた順に行う。 */
    internal fun writeLater(write: () -> Unit) {
        writer.execute { write() }
    }

    private fun closeLater(source: FileSource) {
        closer.execute {
            try {
                source.close()
            } catch (e: RuntimeException) {
                // もう使わない接続の後始末なので、失敗しても続ける。原因を追えるよう記録には残す
                Log.w(TAG, "FileSource を閉じるときに失敗した", e)
            }
        }
    }

    /** つなぎ方（接続先と資格情報）が同じか。名前・並び順・最後に開いていたフォルダは、つなぎ方に関わらない。 */
    private fun sameConnection(a: Server, b: Server): Boolean =
        a.copy(name = "", sortByDate = false, lastPath = "") == b.copy(name = "", sortByDate = false, lastPath = "")

    companion object {
        private const val TAG = "NetPlayer.app"

        /** 先読みの置き場の大きさの上限。次のファイル 1 本分（最大 約 24MB と、開くときに読む先頭・末尾）が、数本入る。 */
        private const val PRELOAD_CACHE_BYTES = 96L * 1024 * 1024

        @Volatile
        private var instance: AppServices? = null

        /** アプリに 1 つの AppServices。Activity が作り直されても、接続と控えを引き継ぐ。 */
        fun get(context: Context): AppServices =
            instance ?: synchronized(this) {
                instance ?: AppServices(context.applicationContext).also { instance = it }
            }
    }
}

/**
 * 1 つのフォルダの一覧（フォルダと、再生できる拡張子のファイルだけに絞ったもの。並べ替えの前）。
 * 設定「隠しファイルを表示する」がオフのときに取ったものには、隠しファイルの類（Entry.hidden）が入っていない。
 * 画面どうしで受け渡すので、中身は作ったあと変えない。
 */
internal class FolderListing(
    val serverId: Long,
    /** FileSource.list に渡した path。 */
    val path: String,
    /** FileSource.displayPath の結果。 */
    val display: String,
    /** FileSource.parentOf の結果。最上位なら null。 */
    val parent: String?,
    val entries: List<Entry>,
    /** 隠しファイルの類なので entries に入れなかった数（一覧が空のときに、その旨を出す）。 */
    val hiddenOmitted: Int = 0,
)
