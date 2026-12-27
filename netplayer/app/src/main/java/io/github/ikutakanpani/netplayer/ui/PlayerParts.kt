package io.github.ikutakanpani.netplayer.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import io.github.ikutakanpani.netplayer.Entry
import io.github.ikutakanpani.netplayer.PlaybackState
import java.util.Locale

/*
 * 再生の画面で、映像の上に重ねる表示（シークバー、操作のバー、再生の情報、メニュー、ファイルの一覧、知らせ、エラー、診断）。
 *
 * どれも「見せるだけ」で、フォーカスは持たない。キーは PlayerScreen の 1 つの Box がまとめて受け、
 * どの行やボタンを選んでいるかは引数で受け取る（映像の上でフォーカスが動くと、キーの行き先が読めなくなるため）。
 */

/** 映像の上に置く板の地。下の映像が少し透ける濃さ。 */
private val PlayerPanelColor = Color(0xE61B222B)
private val PlayerPanelShape = RoundedCornerShape(12.dp)
private val PlayerRowShape = RoundedCornerShape(8.dp)

/** 選んでいる行（地が明るい）の上の、控えめな文字の色。 */
private val PlayerOnFocusDim = Color(0xFF46515C)

/** 選んでいる行（地が明るい）の上の、目立たせる文字の色（Common.kt のフォーカスのある項目と同じ）。 */
private val PlayerOnFocusAccent = Color(0xFF00629B)

/** ファイルの一覧の板の地。メニューの板より薄くして、後ろの映像が見えるようにする。 */
private val PlayerListColor = Color(0xCC10161C)

/** 操作のバーのボタンの地（選んでいないとき）。 */
private val PlayerControlColor = Color(0x99101418)

/** 押しても効かないボタン（前後のファイルがない）の、絵と名前の色。選んでいないときと、選んでいるとき。 */
private val PlayerControlDim = Color(0xFF5E6975)
private val PlayerControlOnFocusDim = Color(0xFF9AA4AE)

/** ファイルの一覧に、一度に出す行の数と、1 行の高さ。行の送り（どの行を先頭に出すか）は PlayerScreen の側で決める。 */
internal const val PLAYER_FILE_LIST_ROWS = 10
private val PlayerFileRowHeight = 38.dp

/*
 * メニューの行の高さの見積もり（dp）。行によって高さが違う（見出しが付く行、2 行目のある行）ので、
 * 行の数ではなく高さで、一度に出せる行を決める。文字の行の高さは、文字の大きさの 1.4 倍（Label の決まり）。
 */

/** 1 行: 18sp の文字 ＋ 上下の余白 6dp ずつ。 */
private const val PLAYER_MENU_ROW_DP = 37.2f

/** 2 行目（行き先のファイル名）: 14sp の文字。 */
private const val PLAYER_MENU_DETAIL_DP = 19.6f

/** 見出し: 14sp の文字 ＋ 上 6dp、下 2dp。 */
private const val PLAYER_MENU_HEADING_DP = 27.6f

/**
 * 行の並びに使える高さ。画面の高さ 540dp から、外側 5% の余白（上下 27dp ずつ）、板の余白（上下 16dp ずつ）を
 * 引いたもの（題と下の説明は出さない）。
 */
private const val PLAYER_MENU_ROWS_DP = 454f

/** 一部の行だけを出すときは、下に「何行目 / 全部で何行」を出すので、その分（24dp）だけ狭い。 */
private const val PLAYER_MENU_ROWS_WINDOWED_DP = 430f

private fun playerMenuRowHeight(row: PlayerMenuRow): Float =
    PLAYER_MENU_ROW_DP +
        (if (row.detail != null) PLAYER_MENU_DETAIL_DP else 0f) +
        (if (row.heading != null) PLAYER_MENU_HEADING_DP else 0f)

/**
 * メニューのうち、一度に出す行の範囲。すべてが収まるなら全部。収まらないときは、選んでいる行から
 * 下と上へ 1 行ずつ交互に広げ、収まるだけを出す（選んでいる行が、出す範囲の中ほどに来る）。
 */
private fun playerMenuWindow(rows: List<PlayerMenuRow>, selected: Int): IntRange {
    if (rows.isEmpty()) return IntRange.EMPTY
    var total = 0f
    for (row in rows) total += playerMenuRowHeight(row)
    if (total <= PLAYER_MENU_ROWS_DP) return rows.indices
    var first = selected.coerceIn(0, rows.lastIndex)
    var last = first
    var used = playerMenuRowHeight(rows[first])
    var downNext = true
    while (true) {
        val canDown = last < rows.lastIndex && used + playerMenuRowHeight(rows[last + 1]) <= PLAYER_MENU_ROWS_WINDOWED_DP
        val canUp = first > 0 && used + playerMenuRowHeight(rows[first - 1]) <= PLAYER_MENU_ROWS_WINDOWED_DP
        if (!canDown && !canUp) break
        if (canDown && (downNext || !canUp)) {
            last++
            used += playerMenuRowHeight(rows[last])
        } else {
            first--
            used += playerMenuRowHeight(rows[first])
        }
        downNext = !downNext
    }
    return first..last
}

/** 時刻を「時:分:秒」にする（例: 0:03:45、1:23:45）。 */
internal fun playerClock(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    return String.format(Locale.US, "%d:%02d:%02d", total / 3600, total % 3600 / 60, total % 60)
}

/**
 * シークバー（位置を示すだけ。つまみを動かす操作は持たない。仕様書 7.6 節）。
 *
 * @param started 再生の準備が済んだか。済むまでは、長さやシークの可否がまだ分からない
 * @param paused 一時停止の印を出すか
 * @param controls 操作のバーのボタン（仕様書 9.4 節）。位置を見せるだけのときは null
 * @param controlIndex 選んでいるボタンの番号
 */
@Composable
internal fun PlayerSeekBar(
    name: String,
    state: PlaybackState,
    started: Boolean,
    paused: Boolean,
    modifier: Modifier = Modifier,
    controls: List<PlayerControlButton>? = null,
    controlIndex: Int = -1,
) {
    // まとめている途中のシークがあれば、行き先を先に示す
    val seeking = state.pendingSeekMs >= 0
    val position = if (seeking) state.pendingSeekMs else state.positionMs
    val known = state.durationMs > 0
    val fraction = if (known) (position.toFloat() / state.durationMs).coerceIn(0f, 1f) else 0f
    Column(
        modifier
            .fillMaxWidth()
            // 明るい場面でも文字が読めるよう、下へ向かって暗くする
            .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xE6000000))))
            .padding(start = SafeHorizontal, end = SafeHorizontal, top = 48.dp, bottom = SafeVertical),
    ) {
        Label(name, size = 18.sp, color = Palette.Text, maxLines = 1)
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(18.dp)) {
                when {
                    paused -> PlayerPauseGlyph(Palette.Text, Modifier.size(18.dp))
                    state.playing -> PlayerPlayGlyph(Palette.Text, Modifier.size(18.dp))
                    // 読み込み待ちのあいだは、画面の中央の待つ印にまかせる
                    else -> Unit
                }
            }
            Spacer(Modifier.width(12.dp))
            Label(
                playerClock(position),
                size = 20.sp,
                color = if (seeking) Palette.Accent else Palette.Text,
                weight = FontWeight.Bold,
                maxLines = 1,
            )
            Spacer(Modifier.width(12.dp))
            Box(
                Modifier
                    .weight(1f)
                    .height(6.dp)
                    .clip(RoundedCornerShape(3.dp))
                    .background(Color(0x66FFFFFF)),
            ) {
                if (known) {
                    Box(Modifier.fillMaxWidth(fraction).fillMaxHeight().background(Palette.Accent))
                }
            }
            Spacer(Modifier.width(12.dp))
            Label(if (known) playerClock(state.durationMs) else "-:--:--", size = 20.sp, color = Palette.TextDim, maxLines = 1)
        }
        val remark = when {
            !started -> "読み込み中です"
            !known -> "長さが分からないファイルです。シークはできません（先頭から再生し、続きの位置は記録しません）"
            !state.seekable -> "このファイルはシークできません"
            else -> null
        }
        if (remark != null) {
            Spacer(Modifier.height(6.dp))
            Label(remark, size = 16.sp, color = Palette.Warn, maxLines = 1)
        }
        if (controls != null) {
            Spacer(Modifier.height(12.dp))
            PlayerControlRow(controls, controlIndex, Modifier.align(Alignment.CenterHorizontally))
        }
    }
}

/** 操作のバーのボタンの種類。並べる順（左から）に書く。 */
internal enum class PlayerControl { PREVIOUS, REWIND, PLAY_PAUSE, FORWARD, NEXT }

/**
 * 操作のバーのボタン 1 つ。
 *
 * @param label 絵の下に小さく出す名前
 * @param dim 押しても効かない（前後のファイルがない）ので薄く出す
 */
internal class PlayerControlButton(val control: PlayerControl, val label: String, val dim: Boolean = false)

/** 操作のバーのボタンの行（仕様書 9.4 節）。selected は選んでいるボタンの番号。 */
@Composable
private fun PlayerControlRow(buttons: List<PlayerControlButton>, selected: Int, modifier: Modifier = Modifier) {
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        buttons.forEachIndexed { index, button ->
            val focused = index == selected
            // 選んでいるボタンは、ほかの画面のフォーカスと同じく、地ごと明るく反転させる
            val color = when {
                focused && button.dim -> PlayerControlOnFocusDim
                focused -> Palette.OnFocus
                button.dim -> PlayerControlDim
                else -> Palette.Text
            }
            Column(
                Modifier
                    .width(132.dp)
                    .clip(PlayerRowShape)
                    .background(if (focused) Palette.Focus else PlayerControlColor)
                    .then(if (focused) Modifier else Modifier.border(1.dp, Palette.Outline, PlayerRowShape))
                    .padding(vertical = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                PlayerControlGlyph(button.control, color, Modifier.size(width = 44.dp, height = 24.dp))
                Spacer(Modifier.height(4.dp))
                Label(button.label, size = 14.sp, color = color, maxLines = 1)
            }
        }
    }
}

/** 操作のバーのボタンの絵（|◀◀、◀◀、▶‖、▶▶、▶▶|）。文字ではなく図形で描く（端末の書体に左右されない）。 */
@Composable
private fun PlayerControlGlyph(control: PlayerControl, color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height

        fun triangle(left: Float, width: Float, toRight: Boolean) {
            val path = Path().apply {
                if (toRight) {
                    moveTo(left, 0f)
                    lineTo(left + width, h / 2f)
                    lineTo(left, h)
                } else {
                    moveTo(left + width, 0f)
                    lineTo(left, h / 2f)
                    lineTo(left + width, h)
                }
                close()
            }
            drawPath(path, color)
        }

        fun bar(left: Float, width: Float) {
            drawRect(color, topLeft = Offset(left, 0f), size = Size(width, h))
        }

        when (control) {
            PlayerControl.PREVIOUS -> {
                bar(0f, w * 0.11f)
                triangle(w * 0.16f, w * 0.42f, toRight = false)
                triangle(w * 0.58f, w * 0.42f, toRight = false)
            }

            PlayerControl.REWIND -> {
                triangle(w * 0.08f, w * 0.42f, toRight = false)
                triangle(w * 0.5f, w * 0.42f, toRight = false)
            }

            PlayerControl.PLAY_PAUSE -> {
                triangle(w * 0.06f, w * 0.44f, toRight = true)
                bar(w * 0.6f, w * 0.12f)
                bar(w * 0.82f, w * 0.12f)
            }

            PlayerControl.FORWARD -> {
                triangle(w * 0.08f, w * 0.42f, toRight = true)
                triangle(w * 0.5f, w * 0.42f, toRight = true)
            }

            PlayerControl.NEXT -> {
                triangle(0f, w * 0.42f, toRight = true)
                triangle(w * 0.42f, w * 0.42f, toRight = true)
                bar(w * 0.89f, w * 0.11f)
            }
        }
    }
}

/** 一時停止の印（シークバーを出していないあいだ、止めていることが分かるように隅に出す）。 */
@Composable
internal fun PlayerPausedChip(modifier: Modifier = Modifier) {
    Row(
        modifier
            .clip(PlayerRowShape)
            .background(PlayerPanelColor)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PlayerPauseGlyph(Palette.Text, Modifier.size(14.dp))
        Spacer(Modifier.width(8.dp))
        Label("一時停止", size = 16.sp, color = Palette.Text, maxLines = 1)
    }
}

@Composable
private fun PlayerPauseGlyph(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val bar = Size(size.width * 0.3f, size.height)
        drawRect(color, topLeft = Offset(size.width * 0.1f, 0f), size = bar)
        drawRect(color, topLeft = Offset(size.width * 0.6f, 0f), size = bar)
    }
}

@Composable
private fun PlayerPlayGlyph(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val triangle = Path().apply {
            moveTo(size.width * 0.15f, 0f)
            lineTo(size.width * 0.95f, size.height / 2f)
            lineTo(size.width * 0.15f, size.height)
            close()
        }
        drawPath(triangle, color)
    }
}

/** 再生の情報（仕様書 9.5 節）。rows は「見出し」と「中身」の組。 */
@Composable
internal fun PlayerInfoPanel(rows: List<Pair<String, String>>, modifier: Modifier = Modifier) {
    Column(
        modifier
            .widthIn(max = 460.dp)
            .clip(PlayerPanelShape)
            .background(PlayerPanelColor)
            .border(1.dp, Palette.Outline, PlayerPanelShape)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Label("再生情報", size = 18.sp, color = Palette.Text, weight = FontWeight.Bold, maxLines = 1)
        for ((head, body) in rows) {
            Row {
                Label(head, Modifier.width(72.dp), size = 16.sp, color = Palette.TextDim, maxLines = 1)
                Label(body, size = 16.sp, color = Palette.Text, maxLines = 3)
            }
        }
    }
}

/**
 * 再生中のメニューの 1 行。
 *
 * @param heading この行の上に出す見出し（まとまりの先頭の行だけ）
 * @param checked 丸の印（音声の選択）。印を出さない行は null
 * @param value 右に出す今の値（オン / オフ）
 * @param detail 2 行目に小さく添える文（「ファイルの一覧」の、何件のうちの何件目か）。なければ null
 * @param dim 選んでも効かない行（対応していない音声など）を薄く出す
 */
internal class PlayerMenuRow(
    val label: String,
    val heading: String? = null,
    val checked: Boolean? = null,
    val value: String? = null,
    val detail: String? = null,
    val dim: Boolean = false,
    val action: () -> Unit,
)

/** 再生中のメニュー（仕様書 9.2 節）。selected は選んでいる行の番号。 */
@Composable
internal fun PlayerMenuPanel(rows: List<PlayerMenuRow>, selected: Int, modifier: Modifier = Modifier) {
    Column(
        modifier
            // 音声のいちばん長い名前（「AC-3 5.1ch（保証外・TrueHD の中核）」。18sp で約 330〜340dp）が 1 行に収まる幅。
            // 名前に使えるのは、この幅から、板と行の余白・丸の印の分（83dp）を引いた残り
            .width(440.dp)
            .clip(PlayerPanelShape)
            .background(PlayerPanelColor)
            .border(1.dp, Palette.Outline, PlayerPanelShape)
            .padding(16.dp),
    ) {
        // 題名と操作の説明は出さない（利用者の指定）
        // 音声の数が多いファイルでも板が画面からはみ出さないよう、収まらないときは、選んでいる行のまわりだけを出す
        val window = playerMenuWindow(rows, selected)
        for (index in window) {
            val row = rows[index]
            val focused = index == selected
            if (row.heading != null) {
                Label(
                    row.heading,
                    Modifier.padding(start = 12.dp, top = 6.dp, bottom = 2.dp),
                    size = 14.sp,
                    color = Palette.TextDim,
                    maxLines = 1,
                )
            }
            val textColor = when {
                focused && row.dim -> PlayerOnFocusDim
                focused -> Palette.OnFocus
                row.dim -> Palette.TextDim
                else -> Palette.Text
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(PlayerRowShape)
                    .background(if (focused) Palette.Focus else Color.Transparent)
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (row.checked != null) {
                    Label(if (row.checked) "●" else "○", Modifier.width(26.dp), size = 16.sp, color = textColor, maxLines = 1)
                }
                Column(Modifier.weight(1f)) {
                    Label(row.label, size = 18.sp, color = textColor, maxLines = 1)
                    if (row.detail != null) {
                        // 長い文は、選んでいる行では横に流して全体が読めるようにする。ほかの行では、収まらない分を省く
                        Text(
                            text = row.detail,
                            modifier = if (focused) Modifier.basicMarquee(iterations = Int.MAX_VALUE, initialDelayMillis = 800) else Modifier,
                            color = if (focused) PlayerOnFocusDim else Palette.TextDim,
                            fontSize = 14.sp,
                            lineHeight = 14.sp * 1.4f,
                            maxLines = 1,
                            softWrap = false,
                            overflow = if (focused) TextOverflow.Clip else TextOverflow.Ellipsis,
                        )
                    }
                }
                if (row.value != null) {
                    Spacer(Modifier.width(12.dp))
                    Label(row.value, size = 18.sp, color = if (focused) PlayerOnFocusDim else Palette.Accent, maxLines = 1)
                }
            }
        }
        if (window.count() < rows.size) {
            Label(
                "${selected + 1} / ${rows.size}",
                Modifier.padding(start = 12.dp, top = 4.dp),
                size = 14.sp,
                color = Palette.TextDim,
                maxLines = 1,
            )
        }
    }
}

/**
 * ファイルの一覧（仕様書 9.4 節。同じフォルダのファイルを、映像の上に重ねて出す）。
 *
 * 組み立てるのは、出ている行だけ（数百件あっても固まらない）。行の送りは自分では決めず、[top] の行を先頭に出す。
 *
 * @param selected 選んでいる行の番号
 * @param top いちばん上に出す行の番号
 * @param playingPath 再生中のファイルの Entry.path（その行に印を付ける）
 */
@Composable
internal fun PlayerFileListPanel(
    files: List<Entry>,
    selected: Int,
    top: Int,
    playingPath: String,
    modifier: Modifier = Modifier,
) {
    // 出す行は、top から決まる分だけを、その場で並べる（メニューと同じ）。LazyColumn を後から送る形にすると、
    // 送るのが 1 フレーム遅れて、選んでいる行が枠の外にある絵が一瞬出る
    val first = top.coerceIn(0, (files.size - PLAYER_FILE_LIST_ROWS).coerceAtLeast(0))
    val last = minOf(first + PLAYER_FILE_LIST_ROWS, files.size)
    Column(
        modifier
            .width(540.dp)
            .clip(PlayerPanelShape)
            .background(PlayerListColor)
            .border(1.dp, Palette.Outline, PlayerPanelShape)
            .padding(16.dp),
    ) {
        Row(verticalAlignment = Alignment.Bottom) {
            Label("フォルダ内ファイル一覧", Modifier.weight(1f), size = 20.sp, color = Palette.Text, weight = FontWeight.Bold, maxLines = 1)
            Label("${selected + 1} / ${files.size}", size = 14.sp, color = Palette.TextDim, maxLines = 1)
        }
        Spacer(Modifier.height(8.dp))
        Column(Modifier.fillMaxWidth().height(PlayerFileRowHeight * minOf(files.size, PLAYER_FILE_LIST_ROWS))) {
            for (index in first until last) {
                val file = files[index]
                // 行を送っても、行ごとの状態（横に流す動き）がファイルに付いたままになるように、番号で見分ける
                key(index) {
                    val focused = index == selected
                    val playing = file.path == playingPath
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .height(PlayerFileRowHeight)
                            .clip(PlayerRowShape)
                            .background(if (focused) Palette.Focus else Color.Transparent)
                            .padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val accent = if (focused) PlayerOnFocusAccent else Palette.Accent
                        Box(Modifier.width(24.dp)) {
                            if (playing) PlayerPlayGlyph(accent, Modifier.size(14.dp))
                        }
                        // 長い名前（録画の番組名は長く、話数は終わりのほうにある）は、選んでいる行だけ横に流して全体が読めるようにする
                        Text(
                            text = file.name,
                            modifier = Modifier
                                .weight(1f)
                                .then(if (focused) Modifier.basicMarquee(iterations = Int.MAX_VALUE, initialDelayMillis = 800) else Modifier),
                            color = if (focused) Palette.OnFocus else Palette.Text,
                            fontSize = 18.sp,
                            lineHeight = 18.sp * 1.4f,
                            maxLines = 1,
                            softWrap = false,
                            overflow = if (focused) TextOverflow.Clip else TextOverflow.Ellipsis,
                        )
                        if (playing) {
                            Spacer(Modifier.width(12.dp))
                            Label("再生中", size = 14.sp, color = accent, weight = FontWeight.Bold, maxLines = 1)
                        }
                    }
                }
            }
        }
    }
}

/** 前後のファイルや、一覧で選んだファイルへ移るときに、移る先のファイル名を短いあいだ出す表示。 */
@Composable
internal fun PlayerFileFlash(name: String, modifier: Modifier = Modifier) {
    Box(
        modifier
            .widthIn(max = 760.dp)
            .clip(PlayerPanelShape)
            .background(PlayerPanelColor)
            .border(1.dp, Palette.Outline, PlayerPanelShape)
            .padding(horizontal = 20.dp, vertical = 10.dp),
    ) {
        Label(name, size = 22.sp, color = Palette.Text, weight = FontWeight.Bold, maxLines = 2)
    }
}

/** 数秒だけ出す知らせ（複数あれば縦に並べる）。 */
@Composable
internal fun PlayerNotices(texts: List<String>, modifier: Modifier = Modifier) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (text in texts) {
            Box(
                Modifier
                    .widthIn(max = 720.dp)
                    .clip(PlayerRowShape)
                    .background(PlayerPanelColor)
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                Label(text, size = 18.sp, color = Palette.Text, maxLines = 2)
            }
        }
    }
}

/**
 * 止まったときの表示（仕様書 7.9 節）。理由の文と、その下のボタン。
 *
 * @param hint 確かめること。なければ null
 * @param selected 選んでいるボタンの番号
 */
@Composable
internal fun PlayerErrorPanel(
    title: String,
    hint: String?,
    buttons: List<String>,
    selected: Int,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier
            .widthIn(max = 720.dp)
            .clip(PlayerPanelShape)
            .background(PlayerPanelColor)
            .border(1.dp, Palette.Outline, PlayerPanelShape)
            .padding(horizontal = 28.dp, vertical = 22.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Label(title, size = 20.sp, color = Palette.Error, maxLines = 4)
        if (hint != null) {
            Spacer(Modifier.height(8.dp))
            Label(hint, size = 16.sp, color = Palette.TextDim, maxLines = 3)
        }
        Spacer(Modifier.height(20.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            buttons.forEachIndexed { index, label ->
                val focused = index == selected
                Box(
                    Modifier
                        .clip(PlayerRowShape)
                        .background(if (focused) Palette.Focus else Palette.Panel)
                        .then(if (focused) Modifier else Modifier.border(1.dp, Palette.Outline, PlayerRowShape))
                        .padding(horizontal = 24.dp, vertical = 8.dp),
                ) {
                    Label(label, size = 18.sp, color = if (focused) Palette.OnFocus else Palette.Text, maxLines = 1)
                }
            }
        }
    }
}

/** 一覧へ戻る前に、理由を見せる表示（連続再生の終わりなど）。 */
@Composable
internal fun PlayerFarewell(text: String, modifier: Modifier = Modifier) {
    Column(
        modifier
            .widthIn(max = 720.dp)
            .clip(PlayerPanelShape)
            .background(PlayerPanelColor)
            .border(1.dp, Palette.Outline, PlayerPanelShape)
            .padding(horizontal = 28.dp, vertical = 22.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Label(text, size = 20.sp, color = Palette.Text, maxLines = 5)
        Spacer(Modifier.height(10.dp))
        Label("一覧へ戻ります", size = 16.sp, color = Palette.TextDim, maxLines = 1)
    }
}

/** 診断の表示（仕様書 9.5 節。画面の隅に重ねる）。 */
@Composable
internal fun PlayerDiagnostics(text: String, modifier: Modifier = Modifier) {
    Box(
        modifier
            .clip(PlayerRowShape)
            .background(Color(0xB3000000))
            .padding(horizontal = 10.dp, vertical = 6.dp),
    ) {
        Label(text, size = 14.sp, color = Palette.Text)
    }
}
