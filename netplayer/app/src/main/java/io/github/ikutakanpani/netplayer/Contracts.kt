package io.github.ikutakanpani.netplayer

import android.net.Uri
import androidx.media3.datasource.DataSource
import java.io.IOException

/*
 * 部品どうしの取り決め（この形を変えるときは、使っている側もそろえて直す）。
 *
 *   ui/      画面（Compose for TV）。下の 3 つを使う
 *   source/  サーバのファイルを一覧し、読む（SMB、WebDAV）
 *   store/   サーバの登録・資格情報・再生位置・設定を保存する
 *   player/  再生（Media3）。実機で確かめた設定は、すべてここに入れる
 */

// ---------- サーバの登録（仕様書 8.1 節） ----------

enum class ServerType { SMB, WEBDAV }

/**
 * 認証の方法。画面に選択肢はなく、ユーザー名があれば USER、なければ ANONYMOUS（SMB は匿名、WebDAV は認証なし）。
 * GUEST は、前の版の登録を読むために残してある（SMB のゲスト。いまは、ユーザー名 "guest" でパスワードなしのときに同じつなぎ方になる）。
 */
enum class AuthMode { USER, GUEST, ANONYMOUS }

data class Server(
    /** 登録の番号。0 は「まだ保存していない」。保存したあとは変わらない。 */
    val id: Long = 0,
    /** 一覧に出す名前。 */
    val name: String = "",
    val type: ServerType = ServerType.SMB,
    /** ホスト（ホスト名か IP アドレス）。 */
    val host: String = "",
    /** 0 は既定（SMB 445、http 80、https 443）。 */
    val port: Int = 0,
    /** WebDAV だけ: https を使うか。 */
    val https: Boolean = false,
    /** SMB だけ: 共有の名前。空なら、最上位で共有の一覧を出す。 */
    val share: String = "",
    /** はじめのフォルダ（SMB）、または WebDAV のパス。区切りは "/"。先頭と末尾の "/" は付けない。なければ空。 */
    val basePath: String = "",
    val auth: AuthMode = AuthMode.USER,
    val user: String = "",
    /** SMB だけ: ドメイン（ワークグループ）。なければ空。 */
    val domain: String = "",
    /** 並び順: true = 更新日時の新しい順、false = 名前の順。 */
    val sortByDate: Boolean = false,
    /** 最後に開いていたフォルダ（次はここから始める）。なければ空。 */
    val lastPath: String = "",
)

// ---------- ファイルの口（仕様書 6 章、8 章） ----------

data class Entry(
    val name: String,
    /**
     * サーバの中での場所。FileSource が自分で決めた形で、画面は中身を解釈しない（list と mediaUri にそのまま渡す）。
     * 最上位は ""。
     */
    val path: String,
    val isDirectory: Boolean,
    /** バイト数。分からなければ -1。 */
    val size: Long,
    /** 更新日時（1970 年からのミリ秒）。分からなければ 0。 */
    val modifiedMs: Long,
    /**
     * 隠しファイルの類（サーバの「隠し」「システム」の印が付いたもの、"." で始まる名前、ごみ箱など）。
     * 決めるのは FileSource。出すか出さないか（設定「隠しファイルを表示する」）を決めるのは画面の側。
     */
    val hidden: Boolean = false,
)

class SourceException(val kind: Kind, message: String? = null, cause: Throwable? = null) : IOException(message, cause) {
    enum class Kind {
        /** サーバに届かない、名前が引けない。 */
        UNREACHABLE,
        /** 認証に失敗した。 */
        AUTH,
        /** 共有・フォルダ・ファイルがない。 */
        NOT_FOUND,
        /** 権限がない。 */
        DENIED,
        /** 応答がない。 */
        TIMEOUT,
        /** そのほか。 */
        OTHER,
    }
}

/**
 * 1 つのサーバのファイルを扱う。呼び出しは時間がかかるので、画面のスレッドからは呼ばない
 * （SMB のライブラリは、作る時点でもネットワークに触る。FileSources.open も画面のスレッドでは呼ばない）。
 */
interface FileSource : AutoCloseable {
    /**
     * フォルダの中身を返す（並べ替えはしない。フォルダと、再生できる拡張子のファイルだけに絞るのは画面の側）。
     * @param path Entry.path。最上位は ""（Server.basePath の場所。SMB で共有が空なら、共有の一覧）
     */
    @Throws(SourceException::class)
    fun list(path: String): List<Entry>

    /** 親フォルダの path。最上位なら null。 */
    fun parentOf(path: String): String?

    /** 画面に出す、いまの場所の表示（例: "共有名/動画/録画"）。 */
    fun displayPath(path: String): String

    /** 再生のために Media3 へ渡す URI。 */
    fun mediaUri(entry: Entry): Uri

    /** mediaUri の URI を読む入力。 */
    fun dataSourceFactory(): DataSource.Factory

    /** 接続を試す。だめなら SourceException。 */
    @Throws(SourceException::class)
    fun test()

    override fun close()
}

// ---------- 再生位置（仕様書 7.8 節） ----------

data class ResumeMark(
    /** 続きの位置（ミリ秒）。見終えたものは 0。 */
    val positionMs: Long,
    /** 見終えた印。 */
    val watched: Boolean,
    val updatedMs: Long,
)

/** ホームの「続きを見る」に出す、最後に位置を保存したファイル。 */
data class LastPlayed(val serverId: Long, val path: String, val name: String, val size: Long, val positionMs: Long)

// ---------- 再生（仕様書 7 章） ----------

data class PlaybackState(
    val playing: Boolean = false,
    /** 読み込み待ち。 */
    val buffering: Boolean = false,
    val positionMs: Long = 0,
    /** 長さ。取れていなければ -1。 */
    val durationMs: Long = -1,
    val seekable: Boolean = false,
    /** まとめている途中のシークの行き先（シークバーに先に示す）。なければ -1。 */
    val pendingSeekMs: Long = -1,
    /** 再生が最後まで終わった。 */
    val ended: Boolean = false,
    /** 止まった理由（利用者に見せる文）。なければ null。 */
    val error: String? = null,
    /** 数秒だけ出す知らせ（例: 「この音声（DTS）には対応していません」）。なければ null。 */
    val notice: String? = null,
)

data class AudioTrackInfo(
    /** selectAudio に渡す番号。 */
    val index: Int,
    /**
     * 画面に出す名前（例: "AAC 2ch"、"E-AC-3 5.1ch（保証外）"、"DTS-HD（非対応）"、"LPCM 2ch 24bit"、
     * "AC-3 5.1ch（保証外・TrueHD の中核）"）。
     */
    val label: String,
    val selected: Boolean,
    val playable: Boolean,
)
