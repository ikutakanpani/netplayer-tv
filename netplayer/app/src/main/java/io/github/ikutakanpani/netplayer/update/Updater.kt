package io.github.ikutakanpani.netplayer.update

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import io.github.ikutakanpani.netplayer.store.SettingsStore
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** 新しい版の知らせ（公開している Release の 1 つ）。 */
data class UpdateInfo(
    /** 版（"0.2.8" の形）。 */
    val version: String,
    val apkName: String,
    val apkUrl: String,
    val apkSize: Long,
    /** SHA256SUMS.txt の場所。 */
    val sumsUrl: String,
)

/** 更新できなかった理由（利用者に見せる文）。 */
class UpdateException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * アプリの更新（仕様書 13.1 節）。GitHub の Release を見て、新しい版があれば知らせ、APK を取ってきてインストールを始める。
 *
 * - 確かめる相手は、このアプリを公開しているリポジトリの「最新の Release」だけ。送るのは、アプリの名前と版（User-Agent）だけ
 * - 取ってきた APK は、同じ Release の SHA256SUMS.txt と照らす。合わなければ入れない
 * - インストールは端末の仕組み（PackageInstaller）に頼む。確認の画面は端末が出す（アプリからは飛ばせない）。
 *   同じ鍵で署名した APK でなければ、端末が入れ替えを断る
 *
 * check・download・install は時間がかかるので、画面のスレッドでは呼ばない。
 */
class Updater(private val context: Context, private val settings: SettingsStore) {

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    /** 自動の確認がうまくいかなかった時刻（アプリを開いている間だけ覚える）。続けて何度も確かめに行かないため。 */
    @Volatile
    private var lastFailureMs = 0L

    /** インストールの結果を待っている受け口（1 つだけ）。 */
    private var statusReceiver: BroadcastReceiver? = null

    /** いまの版（versionName）。取れなければ空。 */
    fun currentVersion(): String = try {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
    } catch (e: PackageManager.NameNotFoundException) {
        ""
    }

    /** 前に見つけた新しい版（いまの版より新しいときだけ）。通信しない。 */
    fun known(): UpdateInfo? = infoOf(settings.updateFound)?.takeIf { isNewer(it.version, currentVersion()) }

    /**
     * 新しい版があるかを確かめる。
     * @param force false なら、前に確かめてから 1 日たっていないときは通信せず、前に見つけたものを返す
     * @return 新しい版。なければ null
     * @throws UpdateException 確かめられなかった（force のときだけ投げる。自動の確認では、黙って前の結果を返す）
     */
    fun check(force: Boolean): UpdateInfo? {
        val now = System.currentTimeMillis()
        if (!force) {
            if (now - settings.lastUpdateCheckMs in 0 until CHECK_INTERVAL_MS) return known()
            // うまくいかなかったあとは、しばらく確かめに行かない（起動時の画面を開くたびに通信しない）
            if (lastFailureMs != 0L && now - lastFailureMs in 0 until RETRY_INTERVAL_MS) return known()
        }
        try {
            val latest = fetchLatest()
            lastFailureMs = 0
            settings.lastUpdateCheckMs = now
            settings.updateFound = latest?.let { jsonOf(it) }.orEmpty()
            // 更新するものがなければ、前に取ってきた APK は要らない（更新を終えたあとの残り）
            if (known() == null) clearDownloads()
        } catch (e: IOException) {
            lastFailureMs = now
            Log.w(TAG, "更新を確かめられなかった", e)
            if (force) throw e as? UpdateException ?: UpdateException("更新を確かめられませんでした（${e.message ?: "通信の失敗"}）", e)
        }
        return known()
    }

    /** 最新の Release を読む。APK か SHA256SUMS.txt が付いていない Release は、ないものとして扱う。 */
    private fun fetchLatest(): UpdateInfo? {
        val body = get(LATEST_URL, "application/vnd.github+json") { response ->
            // 1 つも Release がないリポジトリは 404
            if (response.code == 404) return null
            if (!response.isSuccessful) throw UpdateException("更新を確かめられませんでした（HTTP ${response.code}）")
            response.body?.string().orEmpty()
        }
        return try {
            val json = JSONObject(body)
            val version = json.getString("tag_name").removePrefix("v")
            // 版の形でないタグ（ファイルの名前に使えない字を含む、など）の Release は、ないものとして扱う
            if (!VERSION_FORM.matches(version)) return null
            val assets = json.getJSONArray("assets")
            var apk: JSONObject? = null
            var sums: JSONObject? = null
            for (i in 0 until assets.length()) {
                val asset = assets.getJSONObject(i)
                when (asset.getString("name")) {
                    "netplayer-$version.apk" -> apk = asset
                    SUMS_NAME -> sums = asset
                }
            }
            if (apk == null || sums == null) return null
            UpdateInfo(
                version = version,
                apkName = apk.getString("name"),
                apkUrl = apk.getString("browser_download_url"),
                apkSize = apk.getLong("size"),
                sumsUrl = sums.getString("browser_download_url"),
            )
        } catch (e: org.json.JSONException) {
            throw UpdateException("更新の知らせを読めませんでした", e)
        }
    }

    /**
     * APK を取ってきて、SHA256SUMS.txt と照らす。
     * @param onProgress 取った割合（0〜100）。別のスレッドから呼ばれる
     * @return 取ってきた APK（アプリのキャッシュの置き場）
     */
    fun download(info: UpdateInfo, onProgress: (Int) -> Unit): File {
        val expected = get(info.sumsUrl, "*/*") { response ->
            if (!response.isSuccessful) throw UpdateException("チェックサムを取れませんでした（HTTP ${response.code}）")
            val line = response.body?.string().orEmpty().lineSequence()
                .map { it.trim().split(Regex("\\s+"), limit = 2) }
                .firstOrNull { it.size == 2 && it[1].removePrefix("*") == info.apkName }
            line?.get(0)?.lowercase() ?: throw UpdateException("チェックサムの一覧に ${info.apkName} がありません")
        }
        clearDownloads()
        val dir = downloadDir()
        dir.mkdirs()
        // 名前は Release の添付の名前（"netplayer-0.2.8.apk" の形だけを受ける。fetchLatest）
        val file = File(dir, info.apkName)
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            get(info.apkUrl, "*/*") { response ->
                if (!response.isSuccessful) throw UpdateException("ダウンロードできませんでした（HTTP ${response.code}）")
                val source = response.body?.byteStream() ?: throw UpdateException("ダウンロードできませんでした")
                val total = response.body?.contentLength()?.takeIf { it > 0 } ?: info.apkSize
                var done = 0L
                var shown = -1
                file.outputStream().use { out ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = source.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        digest.update(buffer, 0, n)
                        done += n
                        val percent = if (total > 0) (done * 100 / total).toInt().coerceIn(0, 100) else 0
                        if (percent != shown) {
                            shown = percent
                            onProgress(percent)
                        }
                    }
                }
            }
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            if (actual != expected) throw UpdateException("ダウンロードしたファイルが、チェックサムと合いません")
            return file
        } catch (e: IOException) {
            file.delete()
            throw e as? UpdateException ?: UpdateException("ダウンロードできませんでした（${e.message ?: "通信の失敗"}）", e)
        }
    }

    /**
     * インストールを始める。端末が確認の画面を出し、利用者が認めると入れ替わる（そのとき、このアプリは終わる）。
     * @param onFailure 入れられなかったとき、理由の文。画面のスレッドで呼ばれる
     */
    @Synchronized
    fun install(file: File, onFailure: (String) -> Unit) {
        val main = Handler(Looper.getMainLooper())
        val fail = { message: String -> main.post { onFailure(message) }; Unit }
        val installer = context.packageManager.packageInstaller
        val action = context.packageName + ".UPDATE_STATUS"
        // 前のやりかけ（確認の画面を出したまま、やり直した）は捨てる
        statusReceiver?.let { old -> runCatching { context.unregisterReceiver(old) } }
        statusReceiver = null
        runCatching { installer.mySessions.forEach { installer.abandonSession(it.sessionId) } }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(received: Context, intent: Intent) {
                when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                    PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                        // 端末の確認の画面を出す
                        @Suppress("DEPRECATION")
                        val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                        if (confirm != null) {
                            runCatching { context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                                .onFailure { fail("端末のインストールの画面を開けませんでした") }
                        }
                    }
                    PackageInstaller.STATUS_SUCCESS -> runCatching { context.unregisterReceiver(this) }
                    else -> {
                        runCatching { context.unregisterReceiver(this) }
                        val detail = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
                        Log.w(TAG, "インストールできなかった: status=$status $detail")
                        fail(
                            when (status) {
                                PackageInstaller.STATUS_FAILURE_ABORTED -> "インストールをやめました"
                                PackageInstaller.STATUS_FAILURE_BLOCKED ->
                                    "端末がインストールを止めました。端末の設定で、このアプリにアプリのインストールを許可してください"
                                PackageInstaller.STATUS_FAILURE_STORAGE -> "端末の空きが足りません"
                                else -> "インストールできませんでした${if (detail.isEmpty()) "" else "（$detail）"}"
                            },
                        )
                    }
                }
            }
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
        statusReceiver = receiver
        try {
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            params.setAppPackageName(context.packageName)
            val sessionId = installer.createSession(params)
            installer.openSession(sessionId).use { session ->
                session.openWrite("base.apk", 0, file.length()).use { out ->
                    file.inputStream().use { it.copyTo(out) }
                    session.fsync(out)
                }
                // 端末が結果を書き込むので、書き換えられる形で渡す
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                val status = PendingIntent.getBroadcast(
                    context, sessionId, Intent(action).setPackage(context.packageName), flags,
                )
                session.commit(status.intentSender)
            }
        } catch (e: Exception) {
            runCatching { context.unregisterReceiver(receiver) }
            Log.w(TAG, "インストールを始められなかった", e)
            fail("インストールを始められませんでした（${e.message ?: "理由は分かりません"}）")
        }
    }

    private fun downloadDir() = File(context.cacheDir, "update")

    private fun clearDownloads() {
        downloadDir().listFiles()?.forEach { it.delete() }
    }

    private inline fun <T> get(url: String, accept: String, read: (okhttp3.Response) -> T): T {
        val request = Request.Builder()
            .url(url)
            .header("Accept", accept)
            .header("User-Agent", "NetPlayer/${currentVersion()}")
            .build()
        return client.newCall(request).execute().use(read)
    }

    companion object {
        private const val TAG = "NetPlayer.update"
        private const val LATEST_URL = "https://api.github.com/repos/ikutakanpani/netplayer-tv/releases/latest"
        private const val SUMS_NAME = "SHA256SUMS.txt"
        private const val CHECK_INTERVAL_MS = 24L * 60 * 60 * 1000
        private const val RETRY_INTERVAL_MS = 60L * 60 * 1000
        private val VERSION_FORM = Regex("[0-9]+(\\.[0-9]+)*([-+][0-9A-Za-z.]+)?")

        /** 版を数の並びにして比べる（"0.2.10" は "0.2.9" より新しい）。数でない部分は見ない。 */
        fun isNewer(candidate: String, current: String): Boolean {
            val a = numbers(candidate)
            val b = numbers(current)
            if (a.isEmpty() || b.isEmpty()) return false
            for (i in 0 until maxOf(a.size, b.size)) {
                val x = a.getOrElse(i) { 0 }
                val y = b.getOrElse(i) { 0 }
                if (x != y) return x > y
            }
            return false
        }

        private fun numbers(version: String): List<Int> =
            version.removePrefix("v").split('.', '-', '+').mapNotNull { it.toIntOrNull() }

        private fun jsonOf(info: UpdateInfo): String = JSONObject()
            .put("version", info.version).put("apkName", info.apkName).put("apkUrl", info.apkUrl)
            .put("apkSize", info.apkSize).put("sumsUrl", info.sumsUrl).toString()

        private fun infoOf(text: String): UpdateInfo? = try {
            if (text.isEmpty()) null else JSONObject(text).let {
                UpdateInfo(
                    it.getString("version"), it.getString("apkName"), it.getString("apkUrl"),
                    it.getLong("apkSize"), it.getString("sumsUrl"),
                )
            }
        } catch (e: org.json.JSONException) {
            null
        }
    }
}
