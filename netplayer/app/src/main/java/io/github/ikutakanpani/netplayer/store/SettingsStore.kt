package io.github.ikutakanpani.netplayer.store

import android.content.Context
import android.util.Log
import java.io.File
import java.io.IOException
import org.json.JSONObject

/**
 * アプリの設定（仕様書 10 章。第 1 版で作るものだけ）。
 *
 * - 同期の API。どのスレッドから呼んでもよい。値はメモリに持ち、はじめの 1 回だけファイルを読む。
 * - 値を変えると、すぐファイルへ書く。同じ値を入れたときは書かない。
 * - 書き込みに失敗しても例外は投げない（プロパティへの代入で例外が出ると、画面の切り替えの途中で落ちる）。
 *   記録に残し、メモリの値は変えておく。このアプリを終えるまではその値で動き、次に書けたときにまとめて保存される。
 */
class SettingsStore(context: Context) {

    private val file = JsonFile(File(context.filesDir, FILE_NAME))

    /** 続きから再生。既定 true */
    var resume: Boolean
        get() = read(KEY_RESUME, true)
        set(value) = write(KEY_RESUME, value)

    /** 連続再生。既定 false */
    var continuous: Boolean
        get() = read(KEY_CONTINUOUS, false)
        set(value) = write(KEY_CONTINUOUS, value)

    /** フレームレートを合わせる。既定 true */
    var matchFrameRate: Boolean
        get() = read(KEY_MATCH_FRAME_RATE, true)
        set(value) = write(KEY_MATCH_FRAME_RATE, value)

    /** 診断の表示。既定 false */
    var diagnostics: Boolean
        get() = read(KEY_DIAGNOSTICS, false)
        set(value) = write(KEY_DIAGNOSTICS, value)

    /** 隠しファイルの類（Entry.hidden）を一覧に出す。既定 false */
    var showHidden: Boolean
        get() = read(KEY_SHOW_HIDDEN, false)
        set(value) = write(KEY_SHOW_HIDDEN, value)

    /** 新しい版があるかを、起動のときに自動で確かめる（1 日 1 回まで）。既定 true */
    var updateCheck: Boolean
        get() = read(KEY_UPDATE_CHECK, true)
        set(value) = write(KEY_UPDATE_CHECK, value)

    /** 最後に更新を確かめた時刻（1970 年からのミリ秒）。まだなら 0。 */
    var lastUpdateCheckMs: Long
        get() = synchronized(lock) { loaded().optLong(KEY_LAST_UPDATE_CHECK, 0) }
        set(value) = synchronized(lock) {
            val values = loaded()
            values.put(KEY_LAST_UPDATE_CHECK, value)
            save(values)
        }

    /** 最後に確かめたときに見つけた最新の Release（Updater が決めた形の文字列）。なければ空。 */
    var updateFound: String
        get() = synchronized(lock) { loaded().optString(KEY_UPDATE_FOUND, "") }
        set(value) = synchronized(lock) {
            val values = loaded()
            if (values.optString(KEY_UPDATE_FOUND, "") == value) return
            values.put(KEY_UPDATE_FOUND, value)
            save(values)
        }

    /** 再生中の左キーで戻る秒数（[SEEK_SECONDS_CHOICES] のどれか）。既定 10 */
    var seekBackSeconds: Int
        get() = readSeconds(KEY_SEEK_BACK_SECONDS, DEFAULT_SEEK_BACK_SECONDS)
        set(value) = writeSeconds(KEY_SEEK_BACK_SECONDS, value)

    /** 再生中の右キーで進む秒数（[SEEK_SECONDS_CHOICES] のどれか）。既定 30 */
    var seekForwardSeconds: Int
        get() = readSeconds(KEY_SEEK_FORWARD_SECONDS, DEFAULT_SEEK_FORWARD_SECONDS)
        set(value) = writeSeconds(KEY_SEEK_FORWARD_SECONDS, value)

    private fun readSeconds(key: String, default: Int): Int = synchronized(lock) {
        // 選択肢にない値（ファイルが壊れている、選択肢を変える前の版が書いた値）は既定の値にする。
        // そのまま使うと、0 や負の数で左右キーが効かなくなったり、逆へ動いたりする
        loaded().optInt(key, default).takeIf { it in SEEK_SECONDS_CHOICES } ?: default
    }

    private fun writeSeconds(key: String, value: Int) {
        // 選択肢にない値は保存しない（画面は選択肢からしか選ばせないので、ふつうは起きない）
        if (value !in SEEK_SECONDS_CHOICES) {
            Log.w(TAG, "選択肢にない秒数は保存しない: $key = $value")
            return
        }
        synchronized(lock) {
            val values = loaded()
            if (values.has(key) && values.optInt(key, -1) == value) return
            values.put(key, value)
            save(values)
        }
    }

    private fun read(key: String, default: Boolean): Boolean = synchronized(lock) {
        // ファイルにない項目（利用者がまだ変えていない項目）は既定の値。値が真偽でない（壊れている）ときも既定の値になる
        loaded().optBoolean(key, default)
    }

    private fun write(key: String, value: Boolean) {
        synchronized(lock) {
            val values = loaded()
            if (values.has(key) && values.optBoolean(key, !value) == value) return
            values.put(key, value)
            save(values)
        }
    }

    /** ファイルへ書く。ロックの中で呼ぶ。 */
    private fun save(values: JSONObject) {
        try {
            file.write(values)
        } catch (e: IOException) {
            // 投げない理由はクラスの説明のとおり
            Log.w(TAG, "設定を保存できなかった（次の保存でやり直す）", e)
        }
    }

    /** いまの中身。はじめの 1 回だけファイルを読む。ロックの中で呼ぶ。 */
    private fun loaded(): JSONObject {
        cache?.let { return it }
        // 読めなければ空（すべて既定の値）
        return (file.read() ?: JSONObject()).also { cache = it }
    }

    companion object {
        /** 「戻る量」「進む量」に選べる秒数（設定の画面は、この順に並べて出す）。 */
        val SEEK_SECONDS_CHOICES: List<Int> = listOf(5, 10, 20, 30)

        // 設定の項目を足す前の動き（左 10 秒・右 30 秒）を、そのまま既定にする
        private const val DEFAULT_SEEK_BACK_SECONDS = 10
        private const val DEFAULT_SEEK_FORWARD_SECONDS = 30

        private const val TAG = "NetPlayer.store"
        private const val FILE_NAME = "settings.json"
        private const val KEY_RESUME = "resume"
        private const val KEY_CONTINUOUS = "continuous"
        private const val KEY_MATCH_FRAME_RATE = "matchFrameRate"
        private const val KEY_DIAGNOSTICS = "diagnostics"
        private const val KEY_SHOW_HIDDEN = "showHidden"
        private const val KEY_SEEK_BACK_SECONDS = "seekBackSeconds"
        private const val KEY_SEEK_FORWARD_SECONDS = "seekForwardSeconds"
        private const val KEY_UPDATE_CHECK = "updateCheck"
        private const val KEY_LAST_UPDATE_CHECK = "lastUpdateCheckMs"
        private const val KEY_UPDATE_FOUND = "updateFound"

        // ファイルはアプリに 1 つなので、ロックとメモリの中身もプロセスに 1 つにする
        // （SettingsStore を 2 つ作っても、片方で変えた値がもう片方でも読める）
        private val lock = Any()
        private var cache: JSONObject? = null
    }
}
