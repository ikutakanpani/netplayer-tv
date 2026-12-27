package io.github.ikutakanpani.netplayer.store

import android.content.Context
import android.util.Log
import io.github.ikutakanpani.netplayer.LastPlayed
import io.github.ikutakanpani.netplayer.ResumeMark
import java.io.File
import java.io.IOException
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * 再生位置と見終えた印の記録（仕様書 7.8 節）。
 *
 * - 1 つのファイルの記録は「続きの位置」か「見終えた印」のどちらか 1 つ（見終えたファイルを見直して途中でやめたら、位置の記録に替わる）。
 * - ファイルの見分けは「サーバの登録の番号 ＋ パス ＋ 大きさ」。大きさが変われば別のファイルとして扱う。
 * - 新しいものから [MAX_RECORDS] 件まで。新しさは時計ではなく、保存した順で決める
 *   （Fire TV は起動の直後など時計が合っていないことがあり、時刻で比べると古い記録が残って新しい記録が消えうる）。
 * - 同期の API。どのスレッドから呼んでもよい。中身はメモリに持ち、はじめの 1 回だけファイルを読む。
 *   書き換えのたびにファイル全体を書いてディスクまで届けるので、[save] は数十ミリ秒かかることがある。
 * - 書き込みに失敗しても例外は投げない。記録に残し、メモリの中身は進めておく（次の保存でまとめて書かれる）。
 *   再生の途中（30 秒ごと）や画面を閉じる途中で呼ばれるので、ここで投げると再生が止まる。失うのは続きの位置だけで、
 *   それより再生を続けるほうを取る。
 */
class ResumeStore(context: Context) {

    private val file = JsonFile(File(context.filesDir, FILE_NAME))

    fun get(serverId: Long, path: String, size: Long): ResumeMark? = synchronized(lock) {
        loaded()[fullKey(serverId, path, size)]?.mark()
    }

    /** そのサーバの記録すべて。キーは key(path, size)。一覧の印を出すのに使う。 */
    fun marks(serverId: Long): Map<String, ResumeMark> = synchronized(lock) {
        val result = HashMap<String, ResumeMark>()
        for (record in loaded().values) {
            if (record.serverId == serverId) result[key(record.path, record.size)] = record.mark()
        }
        result
    }

    /** [marks] のキー。大きさは数（分からなければ -1）なので、はじめの ":" までが大きさ、残りがパスと決まる（パスに ":" があっても混ざらない）。 */
    fun key(path: String, size: Long): String = "$size:$path"

    /**
     * 位置を保存する。durationMs が分かっていて、終わりの 3% に入っていたら、位置を消して見終えた印にする。新しいものから 1,000 件まで。
     *
     * positionMs が 0 以下のときは何もしない。再生が始まる前に止まった（開けなかった、すぐ戻った）ときに、
     * 前からある続きの位置や見終えた印を 0 で上書きして失わないため。
     *
     * @param durationMs 長さ。分からなければ 0 以下（そのときは、位置だけを保存する）
     */
    fun save(serverId: Long, path: String, name: String, size: Long, positionMs: Long, durationMs: Long) {
        if (positionMs <= 0) return
        // 「終わりの 3% に入った」= 残りが長さの 3% 以下
        val watched = durationMs > 0 && positionMs >= durationMs - durationMs * 3 / 100
        val fullKey = fullKey(serverId, path, size)
        synchronized(lock) {
            val records = loaded()
            val position = if (watched) 0 else positionMs
            val old = records[fullKey]
            if (old != null && old.positionMs == position && old.watched == watched && old.name == name &&
                records.values.last() === old
            ) {
                // 一時停止のまま 30 秒ごとに呼ばれたときなど。中身も順番も変わらないので、書かない
                return
            }
            // 入れ直して、並びの最後（いちばん新しい）へ移す
            records.remove(fullKey)
            records[fullKey] = Record(serverId, path, name, size, position, watched, System.currentTimeMillis())
            val eldest = records.values.iterator()
            while (records.size > MAX_RECORDS) {
                eldest.next()
                eldest.remove()
            }
            persist(records)
        }
    }

    /** そのファイルの位置と印を消す。 */
    fun clear(serverId: Long, path: String, size: Long) {
        synchronized(lock) {
            val records = loaded()
            if (records.remove(fullKey(serverId, path, size)) != null) persist(records)
        }
    }

    fun clearAll() {
        synchronized(lock) {
            val records = loaded()
            if (records.isNotEmpty()) {
                records.clear()
                persist(records)
            }
        }
    }

    /** サーバを削除したときに呼ぶ。そのサーバの記録をすべて消す。 */
    fun deleteServer(serverId: Long) {
        synchronized(lock) {
            val records = loaded()
            if (records.values.removeAll { it.serverId == serverId }) persist(records)
        }
    }

    /** 最後に位置を保存したファイル(見終えていないもの)。 */
    fun last(): LastPlayed? = synchronized(lock) {
        loaded().values.lastOrNull { !it.watched }
            ?.let { LastPlayed(it.serverId, it.path, it.name, it.size, it.positionMs) }
    }

    /** いまの中身（古い順）。はじめの 1 回だけファイルを読む。ロックの中で呼ぶ。 */
    private fun loaded(): LinkedHashMap<String, Record> {
        cache?.let { return it }
        return load().also { cache = it }
    }

    private fun load(): LinkedHashMap<String, Record> {
        val result = LinkedHashMap<String, Record>()
        val array = file.read()?.optJSONArray(KEY_RECORDS) ?: return result
        for (i in 0 until array.length()) {
            // 1 件が読めなくても、ほかの記録は生かす
            try {
                val record = recordOf(array.getJSONObject(i))
                result[fullKey(record.serverId, record.path, record.size)] = record
            } catch (e: JSONException) {
                Log.w(TAG, "再生位置の記録の ${i + 1} 件めを読めなかったので飛ばす", e)
            }
        }
        return result
    }

    private fun persist(records: Map<String, Record>) {
        val array = JSONArray()
        for (record in records.values) array.put(jsonOf(record))
        try {
            file.write(JSONObject().put(KEY_VERSION, 1).put(KEY_RECORDS, array))
        } catch (e: IOException) {
            // 投げない理由はクラスの説明のとおり。メモリの中身は進めてあるので、次に書けたときにまとめて保存される
            Log.w(TAG, "再生位置の記録を保存できなかった（次の保存でやり直す）", e)
        }
    }

    private class Record(
        val serverId: Long,
        val path: String,
        /** 表示用のファイル名（ホームの「続きを見る」に出す）。 */
        val name: String,
        val size: Long,
        /** 続きの位置。見終えたものは 0。 */
        val positionMs: Long,
        val watched: Boolean,
        val updatedMs: Long,
    ) {
        fun mark() = ResumeMark(positionMs, watched, updatedMs)
    }

    private companion object {
        const val TAG = "NetPlayer.store"
        const val FILE_NAME = "resume.json"
        const val MAX_RECORDS = 1000
        const val KEY_VERSION = "version"
        const val KEY_RECORDS = "records"

        // ファイルはアプリに 1 つなので、ロックとメモリの中身もプロセスに 1 つにする
        // （ResumeStore を 2 つ作っても、互いの書き込みを古い中身で上書きしない）
        val lock = Any()

        /** 並びは保存した順（古い → 新しい）。ファイルの配列も同じ順で、この順番そのものが「新しさ」の記録になる。 */
        var cache: LinkedHashMap<String, Record>? = null

        /** サーバの番号は数字だけなので、はじめの "/" までが番号と決まる。 */
        fun fullKey(serverId: Long, path: String, size: Long) = "$serverId/$size:$path"

        fun jsonOf(record: Record): JSONObject = JSONObject()
            .put("server", record.serverId)
            .put("path", record.path)
            .put("name", record.name)
            .put("size", record.size)
            .put("positionMs", record.positionMs)
            .put("watched", record.watched)
            .put("updatedMs", record.updatedMs)

        fun recordOf(json: JSONObject): Record {
            val watched = json.optBoolean("watched", false)
            return Record(
                serverId = json.getLong("server"),
                path = json.getString("path"),
                name = json.optString("name", ""),
                size = json.getLong("size"),
                // 見終えたものの位置は 0 にそろえる（ResumeMark の取り決め）
                positionMs = if (watched) 0 else json.getLong("positionMs"),
                watched = watched,
                updatedMs = json.optLong("updatedMs", 0),
            )
        }
    }
}
