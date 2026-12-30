package io.github.ikutakanpani.netplayer.store

import android.content.Context
import android.util.Log
import io.github.ikutakanpani.netplayer.AuthMode
import io.github.ikutakanpani.netplayer.Server
import io.github.ikutakanpani.netplayer.ServerType
import io.github.ikutakanpani.netplayer.withHostSplit
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * サーバの登録と、そのパスワードの保存（仕様書 8.1 節）。
 *
 * - 同期の API。どのスレッドから呼んでもよい（中身はメモリに持ち、書き換えのときだけファイルへ書く。
 *   はじめの 1 回だけファイルを読む。[save] と [password] は Keystore を呼ぶので、数十ミリ秒かかることがある）。
 * - 登録とパスワード（暗号文）は 1 つのファイルに入れる。別々のファイルにすると、片方だけ書けた状態が残りうる。
 * - 平文のパスワードはメモリにも持たない。要るときに [password] で復号する。
 * - 書き込みに失敗したら IOException を投げ、メモリの中身も変えない
 *   （保存できていないのに「保存した」と見せると、次の起動で登録が消えていて、利用者には理由が分からない）。
 */
class ServerStore(context: Context) {

    private val file = JsonFile(File(context.filesDir, FILE_NAME))

    /** 登録した順。 */
    fun all(): List<Server> = synchronized(lock) { loaded().records.values.map { it.server } }

    fun get(id: Long): Server? = synchronized(lock) { loaded().records[id]?.server }

    /**
     * id が 0 なら新規で、新しい番号を振って返す。password: null = 変えない、"" = 消す。
     *
     * 0 でない id が登録にないときは、その番号のまま登録する（読み込みに失敗して空になったあとでも、画面が持っている登録を失わないため）。
     *
     * @throws IOException 保存できなかった（端末の空きがない、Keystore が使えない）。このとき登録もパスワードも前のまま
     */
    @Throws(IOException::class)
    fun save(server: Server, password: String?): Server {
        // 負の番号は読み込みのときに登録として認めないので、保存もしない（呼ぶ側の誤り）
        require(server.id >= 0) { "id: ${server.id}" }
        // Keystore の呼び出しは時間がかかることがあるので、ロックの外で先に済ませる（その間、一覧の読み出しを待たせない）
        val newPassword = if (password.isNullOrEmpty()) {
            null
        } else {
            try {
                Crypto.encrypt(password)
            } catch (e: GeneralSecurityException) {
                // パスワードだけ落として登録を保存すると、利用者は保存できたと思ったまま認証に失敗する。全体を失敗にして知らせる
                throw IOException("パスワードを保存できませんでした", e)
            }
        }
        return synchronized(lock) {
            val current = loaded()
            val saved = if (server.id == 0L) server.copy(id = current.nextId) else server
            val sealedPassword = if (password == null) current.records[saved.id]?.sealedPassword else newPassword

            val records = LinkedHashMap(current.records)
            records[saved.id] = Record(saved, sealedPassword)
            // 番号は使い回さない。消したサーバの番号を新しいサーバに振ると、再生位置の記録（番号で見分ける）が別のサーバに付いてしまう
            val next = State(maxOf(current.nextId, saved.id + 1), records)
            file.write(next.toJson())
            state = next
            saved
        }
    }

    /**
     * 登録とパスワードを消す。ない番号なら何もしない。
     * 再生位置の記録は ResumeStore.deleteServer で消す（呼ぶ側が両方を呼ぶ）。
     *
     * @throws IOException 保存できなかった。このとき登録は残ったまま
     */
    @Throws(IOException::class)
    fun delete(id: Long) {
        synchronized(lock) {
            val current = loaded()
            if (!current.records.containsKey(id)) return
            val records = LinkedHashMap(current.records)
            records.remove(id)
            val next = State(current.nextId, records)
            file.write(next.toJson())
            state = next
        }
    }

    /**
     * 保存したパスワードを復号して返す。保存していない、鍵が失われた、復号に失敗した、のどれでも null
     * （利用者に入れ直してもらう。理由は Crypto が記録に残す）。
     */
    fun password(id: Long): String? {
        val sealedPassword = synchronized(lock) { loaded().records[id]?.sealedPassword } ?: return null
        // 復号もロックの外で行う（理由は save と同じ）
        return Crypto.decrypt(sealedPassword)
    }

    /** いまの中身。はじめの 1 回だけファイルを読む。ロックの中で呼ぶ。 */
    private fun loaded(): State {
        state?.let { return it }
        return load().also { state = it }
    }

    private fun load(): State {
        val json = file.read() ?: return State(1, LinkedHashMap<Long, Record>())
        val records = LinkedHashMap<Long, Record>()
        val array = json.optJSONArray(KEY_SERVERS) ?: JSONArray()
        for (i in 0 until array.length()) {
            // 1 件が読めなくても、ほかの登録は生かす
            try {
                val record = recordOf(array.getJSONObject(i))
                records[record.server.id] = record
            } catch (e: JSONException) {
                Log.w(TAG, "サーバの登録の ${i + 1} 件めを読めなかったので飛ばす", e)
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "サーバの登録の ${i + 1} 件めに知らない値があるので飛ばす", e)
            }
        }
        // ファイルの nextId が欠けていても、いまある番号より小さい番号は振らない
        val floor = (records.keys.maxOrNull() ?: 0L) + 1
        return State(maxOf(json.optLong(KEY_NEXT_ID, 1), floor), records)
    }

    private class Record(val server: Server, /** Crypto の暗号文。保存していなければ null。 */ val sealedPassword: String?)

    /** 中身は作ったあと変えない（書き換えるときは写しを作って丸ごと入れ替える。書き込みに失敗したら入れ替えない）。 */
    private class State(val nextId: Long, val records: Map<Long, Record>) {
        fun toJson(): JSONObject {
            val array = JSONArray()
            for (record in records.values) array.put(jsonOf(record))
            return JSONObject().put(KEY_VERSION, 1).put(KEY_NEXT_ID, nextId).put(KEY_SERVERS, array)
        }
    }

    private companion object {
        const val TAG = "NetPlayer.store"
        const val FILE_NAME = "servers.json"
        const val KEY_VERSION = "version"
        const val KEY_NEXT_ID = "nextId"
        const val KEY_SERVERS = "servers"
        const val KEY_PASSWORD = "password"

        // ファイルはアプリに 1 つなので、ロックとメモリの中身もプロセスに 1 つにする
        // （ServerStore を 2 つ作っても、互いの書き込みを古い中身で上書きしない）
        val lock = Any()
        var state: State? = null

        fun jsonOf(record: Record): JSONObject {
            val s = record.server
            val json = JSONObject()
                .put("id", s.id)
                .put("name", s.name)
                .put("type", s.type.name)
                .put("host", s.host)
                .put("port", s.port)
                .put("https", s.https)
                .put("share", s.share)
                .put("basePath", s.basePath)
                .put("auth", s.auth.name)
                .put("user", s.user)
                .put("domain", s.domain)
                .put("sortByDate", s.sortByDate)
                .put("lastPath", s.lastPath)
            if (record.sealedPassword != null) json.put(KEY_PASSWORD, record.sealedPassword)
            return json
        }

        /** id・type・auth は、なければ（知らない値なら）その 1 件を読めないものとする。ほかの項目は、なければ既定の値。 */
        fun recordOf(json: JSONObject): Record {
            val defaults = Server()
            val id = json.getLong("id")
            if (id <= 0) throw IllegalArgumentException("id: $id")
            val server = Server(
                id = id,
                name = json.optString("name", defaults.name),
                type = ServerType.valueOf(json.getString("type")),
                host = json.optString("host", defaults.host),
                port = json.optInt("port", defaults.port),
                https = json.optBoolean("https", defaults.https),
                share = json.optString("share", defaults.share),
                basePath = json.optString("basePath", defaults.basePath),
                auth = AuthMode.valueOf(json.getString("auth")),
                user = json.optString("user", defaults.user),
                domain = json.optString("domain", defaults.domain),
                sortByDate = json.optBoolean("sortByDate", defaults.sortByDate),
                lastPath = json.optString("lastPath", defaults.lastPath),
            )
                // 前の版で、ホストの欄にアドレスの全体を入れて保存した登録は、読むときに分け直す（保存し直すまでは、ファイルは元のまま）
                .withHostSplit()
            val sealedPassword = if (json.has(KEY_PASSWORD)) json.getString(KEY_PASSWORD) else null
            return Record(server, sealedPassword)
        }
    }
}
