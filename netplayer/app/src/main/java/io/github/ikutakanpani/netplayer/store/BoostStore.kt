package io.github.ikutakanpani.netplayer.store

import android.content.Context
import android.util.Log
import java.io.File
import java.io.IOException
import org.json.JSONObject

/**
 * ファイルごとの「音量ブースト」の値（dB）を覚える（仕様書 9.4 節）。0（オフ）は覚えない。新しいものから 500 件まで。
 *
 * ファイルの見分けは、続きの位置（ResumeStore）と同じ「サーバの登録の番号 ＋ 場所 ＋ 大きさ」。
 * 同期の API。はじめの 1 回だけファイルを読む。書き込みに失敗したら、記録に残して、メモリの値だけを変える
 * （次に起動したときに元へ戻るだけで、再生は続けられる）。
 */
class BoostStore(context: Context) {

    private val file = JsonFile(File(context.filesDir, FILE_NAME))
    private var values: LinkedHashMap<String, Int>? = null

    fun get(serverId: Long, path: String, size: Long): Int = synchronized(this) {
        loaded()[key(serverId, path, size)] ?: 0
    }

    fun set(serverId: Long, path: String, size: Long, db: Int) {
        synchronized(this) {
            val map = loaded()
            val k = key(serverId, path, size)
            // 入れ直すと、並びの最後（いちばん新しい）になる
            map.remove(k)
            if (db != 0) map[k] = db
            while (map.size > MAX_ENTRIES) map.remove(map.keys.first())
            val json = JSONObject()
            for ((name, value) in map) json.put(name, value)
            try {
                file.write(JSONObject().put("version", 1).put("values", json))
            } catch (e: IOException) {
                Log.w(TAG, "音量ブーストの値を保存できなかった", e)
            }
        }
    }

    /** そのサーバのファイルの値を消す（サーバの登録を消したとき）。 */
    fun deleteServer(serverId: Long) {
        synchronized(this) {
            val map = loaded()
            val prefix = "$serverId/"
            if (!map.keys.removeAll { it.startsWith(prefix) }) return
            val json = JSONObject()
            for ((name, value) in map) json.put(name, value)
            try {
                file.write(JSONObject().put("version", 1).put("values", json))
            } catch (e: IOException) {
                Log.w(TAG, "音量ブーストの値を保存できなかった", e)
            }
        }
    }

    private fun loaded(): LinkedHashMap<String, Int> {
        values?.let { return it }
        val map = LinkedHashMap<String, Int>()
        val json = file.read()?.optJSONObject("values")
        if (json != null) {
            for (name in json.keys()) {
                val db = json.optInt(name, 0)
                if (db != 0) map[name] = db
            }
        }
        values = map
        return map
    }

    private companion object {
        const val TAG = "NetPlayer.store"
        const val FILE_NAME = "boost.json"
        const val MAX_ENTRIES = 500

        fun key(serverId: Long, path: String, size: Long) = "$serverId/$size:$path"
    }
}
