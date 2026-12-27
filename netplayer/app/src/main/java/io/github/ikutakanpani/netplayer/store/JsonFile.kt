package io.github.ikutakanpani.netplayer.store

import android.system.ErrnoException
import android.system.Os
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import org.json.JSONException
import org.json.JSONObject

/**
 * 小さな JSON ファイル 1 つの読み書き（store/ の中だけで使う）。
 *
 * 書き込みは、一時ファイルに書いて、ディスクまで届けてから名前を変える。
 * Fire TV Stick はテレビの USB から給電していることが多く、テレビを消すと前ぶれなく電源が切れる。
 * その瞬間に書いていても、残るのは「前の中身」か「新しい中身」のどちらかで、途中までのファイルにはならない。
 *
 * 排他はしない。同じファイルを扱う側（各 Store）が 1 つのロックの中で呼ぶ。
 */
internal class JsonFile(private val file: File) {

    private val temp = File(file.path + ".tmp")

    /**
     * 中身を返す。ファイルがまだない・読めない・壊れているときは null（呼ぶ側は空として扱う）。
     * 読めなかった理由は記録に残す（中身は出さない）。
     */
    fun read(): JSONObject? {
        if (!file.exists()) return null
        return try {
            JSONObject(file.readText(Charsets.UTF_8))
        } catch (e: IOException) {
            Log.w(TAG, "${file.name} を読めなかったので、空として扱う", e)
            null
        } catch (e: JSONException) {
            Log.w(TAG, "${file.name} の中身が壊れているので、空として扱う", e)
            null
        }
    }

    /** 書けなかったときは IOException。そのとき、元のファイルは前の中身のまま残る。 */
    @Throws(IOException::class)
    fun write(json: JSONObject) {
        val bytes = json.toString().toByteArray(Charsets.UTF_8)
        try {
            FileOutputStream(temp).use { out ->
                out.write(bytes)
                // 名前を変える前にディスクまで届ける。届ける前に名前だけ変わると、電源が切れたときに空のファイルが残ることがある
                out.fd.sync()
            }
            try {
                // rename(2) は、同じ名前のファイルがあれば 1 回の操作で置き換える（File.renameTo は失敗の理由が分からないので使わない）
                Os.rename(temp.path, file.path)
            } catch (e: ErrnoException) {
                throw IOException("${file.name} を置き換えられなかった", e)
            }
        } catch (e: IOException) {
            // 書きかけの一時ファイルは要らない。消せなくても、次の書き込みで上書きされるだけなので、結果は見ない
            temp.delete()
            throw e
        }
    }

    private companion object {
        const val TAG = "NetPlayer.store"
    }
}
