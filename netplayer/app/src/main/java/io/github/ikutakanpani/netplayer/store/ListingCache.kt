package io.github.ikutakanpani.netplayer.store

import android.content.Context
import android.util.Log
import io.github.ikutakanpani.netplayer.Entry
import io.github.ikutakanpani.netplayer.FolderListing
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * フォルダの一覧の控え（仕様書 9.3 節）。一度取った一覧を覚えておき、次に同じフォルダを開いたときは、まず控えを出す
 * （そのあと、画面の側が裏で取り直して、変わっていれば差し替える）。応答の遅いサーバで、フォルダを開くたびに待たないため。
 *
 * メモリと、アプリのキャッシュの置き場（端末の「キャッシュを消去」で消える）の両方に持つ。アプリを開き直したあとも使える。
 * 隠しファイルを出す・出さないで中身が変わるので、設定の値ごとに別々に覚える。
 * 呼ぶのは画面でないスレッド（ファイルを読み書きする）。
 */
internal class ListingCache(context: Context) {
    private val dir = File(context.cacheDir, "listings")
    private val lock = Any()
    private val memory = object : LinkedHashMap<String, FolderListing>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, FolderListing>?): Boolean = size > MEMORY_MAX
    }

    fun get(serverId: Long, path: String, showHidden: Boolean): FolderListing? {
        val key = keyOf(serverId, path, showHidden)
        synchronized(lock) { memory[key] }?.let { return it }
        val file = fileOf(serverId, key)
        if (!file.isFile) return null
        return try {
            val listing = listingOf(JSONObject(file.readText(Charsets.UTF_8)))
            // 同じ名前（要約）の別のフォルダ、別のサーバのものを出さない
            if (listing.serverId != serverId || listing.path != path) return null
            synchronized(lock) { memory[key] = listing }
            listing
        } catch (e: Exception) {
            Log.w(TAG, "一覧の控えを読めないので捨てる", e)
            file.delete()
            null
        }
    }

    fun put(listing: FolderListing, showHidden: Boolean) {
        val key = keyOf(listing.serverId, listing.path, showHidden)
        synchronized(lock) { memory[key] = listing }
        try {
            dir.mkdirs()
            val file = fileOf(listing.serverId, key)
            val temp = File(dir, file.name + ".tmp")
            temp.writeText(jsonOf(listing).toString(), Charsets.UTF_8)
            if (!temp.renameTo(file)) temp.delete()
            trim()
        } catch (e: Exception) {
            Log.w(TAG, "一覧の控えを書けなかった", e)
        }
    }

    /** そのフォルダの控えを捨てる（フォルダがなくなっていたとき）。 */
    fun remove(serverId: Long, path: String, showHidden: Boolean) {
        val key = keyOf(serverId, path, showHidden)
        synchronized(lock) { memory.remove(key) }
        fileOf(serverId, key).delete()
    }

    /** そのサーバの控えを全部捨てる（登録を変えた・消したとき）。 */
    fun removeServer(serverId: Long) {
        synchronized(lock) { memory.values.removeAll { it.serverId == serverId } }
        dir.listFiles { f -> f.name.startsWith("$serverId-") }?.forEach { it.delete() }
    }

    /** 置き場の数が上限を超えたら、古いものから消す。 */
    private fun trim() {
        val files = dir.listFiles { f -> f.name.endsWith(".json") } ?: return
        if (files.size <= DISK_MAX) return
        files.sortedBy { it.lastModified() }.take(files.size - DISK_MAX).forEach { it.delete() }
    }

    private fun fileOf(serverId: Long, key: String): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
        val hex = digest.take(12).joinToString("") { "%02x".format(it) }
        return File(dir, "$serverId-$hex.json")
    }

    private companion object {
        const val TAG = "NetPlayer.listings"
        const val MEMORY_MAX = 48
        const val DISK_MAX = 300

        fun keyOf(serverId: Long, path: String, showHidden: Boolean) = "$serverId|${if (showHidden) 1 else 0}|$path"

        fun jsonOf(listing: FolderListing): JSONObject {
            val entries = JSONArray()
            for (e in listing.entries) {
                entries.put(
                    JSONObject().put("n", e.name).put("p", e.path).put("d", e.isDirectory)
                        .put("s", e.size).put("m", e.modifiedMs).put("h", e.hidden),
                )
            }
            return JSONObject()
                .put("v", 1)
                .put("serverId", listing.serverId)
                .put("path", listing.path)
                .put("display", listing.display)
                .put("parent", listing.parent ?: JSONObject.NULL)
                .put("hiddenOmitted", listing.hiddenOmitted)
                .put("entries", entries)
        }

        fun listingOf(json: JSONObject): FolderListing {
            if (json.getInt("v") != 1) throw IllegalArgumentException("v")
            val array = json.getJSONArray("entries")
            val entries = ArrayList<Entry>(array.length())
            for (i in 0 until array.length()) {
                val e = array.getJSONObject(i)
                entries += Entry(
                    name = e.getString("n"),
                    path = e.getString("p"),
                    isDirectory = e.getBoolean("d"),
                    size = e.getLong("s"),
                    modifiedMs = e.getLong("m"),
                    hidden = e.optBoolean("h", false),
                )
            }
            return FolderListing(
                serverId = json.getLong("serverId"),
                path = json.getString("path"),
                display = json.getString("display"),
                parent = if (json.isNull("parent")) null else json.getString("parent"),
                entries = entries,
                hiddenOmitted = json.optInt("hiddenOmitted", 0),
            )
        }
    }
}
