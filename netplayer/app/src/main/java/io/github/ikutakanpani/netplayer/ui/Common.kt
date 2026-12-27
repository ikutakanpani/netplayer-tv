package io.github.ikutakanpani.netplayer.ui

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import android.os.Looper
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onClick as semanticsOnClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.LocalContentColor
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import androidx.tv.material3.darkColorScheme
import io.github.ikutakanpani.netplayer.Entry
import io.github.ikutakanpani.netplayer.Server
import io.github.ikutakanpani.netplayer.SourceException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/*
 * 画面で共通に使うもの: PlayRequest、色、フォーカスのある項目の見せ方、確認やメニューの小窓、
 * 文字の入力、エラーの文言、一覧の並べ替え、ネットワークの状態。
 */

// ---------- 再生の依頼 ----------

/** 一覧（またはホームの「続きを見る」）から再生の画面へ渡すもの。 */
data class PlayRequest(
    val server: Server,
    val entry: Entry,
    /** 同じフォルダのファイル(一覧の並び順。フォルダは含まない)。連続再生と、再生の画面の「前のファイル」「次のファイル」・ファイルの一覧に使う。 */
    val siblings: List<Entry>,
    /** true なら先頭から。false なら、続きの位置があれば続きから(設定「続きから再生」がオンのとき)。 */
    val fromStart: Boolean,
    /** true なら、続きの位置があれば設定にかかわらず続きから。 */
    val forceResume: Boolean = false,
)

// ---------- 色と寸法 ----------

internal object Palette {
    /** 画面の地。テレビでは明るい地がまぶしいので、暗い色にする。 */
    val Background = Color(0xFF0F1318)
    val Panel = Color(0xFF1B222B)
    val Outline = Color(0xFF3A4654)
    val Text = Color(0xFFE6EBF0)
    val TextDim = Color(0xFF9DA8B4)
    val Accent = Color(0xFF5CC8FF)
    val Error = Color(0xFFFF8A80)
    val Ok = Color(0xFF7BD88F)
    val Warn = Color(0xFFFFC857)

    /** フォーカスのある項目の地。離れて見ても、どこにいるかが一目で分かるよう、地ごと明るく反転させる。 */
    val Focus = Color(0xFFEAF0F6)
    val OnFocus = Color(0xFF0F1318)
}

/** 項目の中の文字の色の組。フォーカスのある項目は地が明るいので、文字を暗い色に替える。 */
internal class Tones(val text: Color, val dim: Color, val accent: Color)

private val NormalTones = Tones(Palette.Text, Palette.TextDim, Palette.Accent)
private val FocusedTones = Tones(Palette.OnFocus, Color(0xFF46515C), Color(0xFF00629B))
internal val LocalTones = compositionLocalOf { NormalTones }

/** 外側 5% には操作する物を置かない（960×540dp の 5% = 横 48dp、縦 27dp。テレビは縁が切れて映ることがある）。 */
internal val SafeHorizontal = 48.dp
internal val SafeVertical = 27.dp

private val RowShape = RoundedCornerShape(8.dp)
private val RowPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp)

@Composable
internal fun NetPlayerTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = darkColorScheme()) {
        // tv-material の文字の色の既定は黒で、暗い地では読めない。明るい色を既定にする
        CompositionLocalProvider(LocalContentColor provides Palette.Text, LocalTones provides NormalTones, content = content)
    }
}

/** 文字。大きさは必ず指定して出す（14sp より小さくしない）。 */
@Composable
internal fun Label(
    text: String,
    modifier: Modifier = Modifier,
    size: TextUnit = 18.sp,
    color: Color = Color.Unspecified,
    weight: FontWeight? = null,
    maxLines: Int = Int.MAX_VALUE,
) {
    Text(
        text = text,
        modifier = modifier,
        color = color,
        fontSize = size,
        fontWeight = weight,
        lineHeight = size * 1.4f,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
    )
}

/** 画面の枠（暗い地、外側 5% の余白、見出し）。 */
@Composable
internal fun ScreenFrame(title: String, subtitle: String? = null, content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier
            .fillMaxSize()
            .background(Palette.Background)
            .padding(horizontal = SafeHorizontal, vertical = SafeVertical),
    ) {
        Row(verticalAlignment = Alignment.Bottom) {
            Label(title, size = 26.sp, weight = FontWeight.Bold, maxLines = 1)
            if (subtitle != null) {
                Spacer(Modifier.width(16.dp))
                Label(subtitle, Modifier.weight(1f), size = 16.sp, color = Palette.TextDim, maxLines = 1)
            }
        }
        Spacer(Modifier.height(12.dp))
        content()
    }
}

// ---------- 起動時の画面の枠（上の帯・下のタブ） ----------

/** 下のタブ。 */
internal enum class MainTab(val label: String) { NETWORK("ネットワーク"), SETTINGS("設定") }

/** 上の帯と下のタブの帯の高さ。画面の端の 5%（テレビで切れることがある範囲）には、文字や印を置かない。 */
private val TopBarHeight = 64.dp
private val TabBarHeight = 76.dp

/**
 * 起動時の画面の枠（仕様書 9.2 節。利用者の指定で、nPlayer の起動時の画面の骨組みにならう）:
 * 上の帯（いまのタブの名前、右に操作）、中身、下のタブ（ネットワーク / 設定）。
 *
 * @param tab いま出しているタブ
 * @param onTab タブを決定で押した（いまのタブを押したときも呼ぶ）
 * @param tabModifier タブごとのフォーカスの印（FocusRegistry.entry など）
 * @param action 上の帯の右に置くもの（「＋」）
 */
@Composable
internal fun TabFrame(
    tab: MainTab,
    onTab: (MainTab) -> Unit,
    tabModifier: @Composable (MainTab) -> Modifier = { Modifier },
    onTabFocus: ((MainTab) -> Unit)? = null,
    action: (@Composable RowScope.() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(Modifier.fillMaxSize().background(Palette.Background)) {
        Row(
            Modifier
                .fillMaxWidth()
                .height(TopBarHeight)
                .background(Palette.Panel)
                .padding(start = SafeHorizontal, end = SafeHorizontal, top = 18.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TabGlyph(tab, Palette.Accent)
            Spacer(Modifier.width(14.dp))
            Label(tab.label, Modifier.weight(1f), size = 22.sp, weight = FontWeight.Bold, maxLines = 1)
            if (action != null) action()
        }
        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = SafeHorizontal, vertical = 10.dp),
            content = content,
        )
        Row(
            Modifier
                .fillMaxWidth()
                .height(TabBarHeight)
                .background(Palette.Panel)
                .padding(start = SafeHorizontal, end = SafeHorizontal, top = 4.dp, bottom = 18.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            for (item in MainTab.values()) {
                Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                    FocusRow(
                        onClick = { onTab(item) },
                        modifier = tabModifier(item).width(220.dp),
                        onFocus = onTabFocus?.let { notify -> { notify(item) } },
                        minHeight = 54.dp,
                        padding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    ) {
                        // いまのタブは強調の色、ほかは控えめな色
                        val tones = LocalTones.current
                        val color = if (item == tab) tones.accent else tones.dim
                        Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                            TabGlyph(item, color)
                            Spacer(Modifier.height(3.dp))
                            Label(item.label, size = 14.sp, color = color, weight = if (item == tab) FontWeight.Bold else null, maxLines = 1)
                        }
                    }
                }
            }
        }
    }
}

/** タブの印。ネットワークは、線でつないだ 3 つの点。設定は歯車。 */
@Composable
private fun TabGlyph(tab: MainTab, color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier.size(22.dp)) {
        val w = size.width
        val stroke = 1.8.dp.toPx()
        when (tab) {
            MainTab.NETWORK -> {
                val left = Offset(w * 0.2f, w * 0.5f)
                val top = Offset(w * 0.8f, w * 0.18f)
                val bottom = Offset(w * 0.8f, w * 0.82f)
                drawLine(color, left, top, stroke)
                drawLine(color, left, bottom, stroke)
                val r = w * 0.14f
                drawCircle(color, r, left)
                drawCircle(color, r, top)
                drawCircle(color, r, bottom)
            }

            MainTab.SETTINGS -> {
                val center = Offset(w / 2, w / 2)
                // 歯: 8 方向の短い線
                for (i in 0 until 8) {
                    val a = Math.PI / 4 * i
                    val dx = kotlin.math.cos(a).toFloat()
                    val dy = kotlin.math.sin(a).toFloat()
                    drawLine(
                        color,
                        Offset(center.x + dx * w * 0.30f, center.y + dy * w * 0.30f),
                        Offset(center.x + dx * w * 0.46f, center.y + dy * w * 0.46f),
                        strokeWidth = 3.2.dp.toPx(),
                    )
                }
                drawCircle(color, w * 0.30f, center, style = Stroke(stroke))
                drawCircle(color, w * 0.10f, center, style = Stroke(stroke))
            }
        }
    }
}

/** サーバの印（横長の箱を 3 段。箱ごとに、左に小さな点）。 */
@Composable
internal fun ServerGlyph(color: Color, dot: Color, modifier: Modifier = Modifier) {
    Canvas(modifier.size(width = 30.dp, height = 30.dp)) {
        val gap = size.height * 0.07f
        val h = (size.height - gap * 2) / 3
        val corner = CornerRadius(2.5.dp.toPx())
        for (i in 0 until 3) {
            val y = (h + gap) * i
            drawRoundRect(color, topLeft = Offset(0f, y), size = Size(size.width, h), cornerRadius = corner)
            drawCircle(dot, h * 0.18f, Offset(h * 0.55f, y + h / 2))
        }
    }
}

/** 「i」の印（丸の中に i）。 */
@Composable
internal fun InfoGlyph(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier.size(26.dp)) {
        val c = Offset(size.width / 2, size.height / 2)
        val stroke = 1.6.dp.toPx()
        drawCircle(color, size.width / 2 - stroke, c, style = Stroke(stroke))
        drawCircle(color, 1.5.dp.toPx(), Offset(c.x, size.height * 0.30f))
        drawLine(color, Offset(c.x, size.height * 0.43f), Offset(c.x, size.height * 0.72f), strokeWidth = 2.2.dp.toPx(), cap = StrokeCap.Round)
    }
}

/** 「＋」の印。 */
@Composable
internal fun PlusGlyph(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier.size(22.dp)) {
        val stroke = 2.2.dp.toPx()
        drawLine(color, Offset(size.width / 2, 2f), Offset(size.width / 2, size.height - 2f), stroke, StrokeCap.Round)
        drawLine(color, Offset(2f, size.height / 2), Offset(size.width - 2f, size.height / 2), stroke, StrokeCap.Round)
    }
}

/** 「›」の印（開くと先へ進む行の右に置く）。 */
@Composable
internal fun ChevronGlyph(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier.size(width = 10.dp, height = 18.dp)) {
        val stroke = 1.8.dp.toPx()
        val tip = Offset(size.width - 1f, size.height / 2)
        drawLine(color, Offset(1f, 1f), tip, stroke, StrokeCap.Round)
        drawLine(color, Offset(1f, size.height - 1f), tip, stroke, StrokeCap.Round)
    }
}

// ---------- フォーカスのある項目 ----------

/** 決定キーの押下の経過（1 つの項目の中で、押してから離すまで）。 */
private class PressState {
    /** この項目の上で押し始めた。 */
    var armed = false

    /** 押し続けて、長押しの動きをもう済ませた。 */
    var longFired = false

    fun reset() {
        armed = false
        longFired = false
    }
}

private fun isEnterKey(key: Key) = key == Key.DirectionCenter || key == Key.Enter || key == Key.NumPadEnter

/**
 * リモコンで選べる 1 行（ボタンや一覧の行）。
 *
 * - フォーカスがあると、地を明るく反転させる。
 * - 決定キーは、この項目の上で押し始めて離したときにだけ効く。
 *   長押しで開いたメニューや、決定で切り替わった先の画面では、同じ押下の続き（押しっぱなしの繰り返しや、離した合図）が
 *   新しくフォーカスを得た項目に届く。それを「決定」と数えると、開いたとたんに先頭の項目が選ばれてしまう。
 * - 長押し（押し続けて最初の繰り返しが来たとき）とメニューキーは、同じ [onLongClick] を呼ぶ。
 *
 * @param content 引数はフォーカスがあるか。文字の色は LocalContentColor と [LocalTones] から取る
 */
@Composable
internal fun FocusRow(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    onLongClick: (() -> Unit)? = null,
    onFocus: (() -> Unit)? = null,
    outlined: Boolean = false,
    minHeight: Dp = 44.dp,
    padding: PaddingValues = RowPadding,
    content: @Composable RowScope.(focused: Boolean) -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val press = remember { PressState() }
    val click by rememberUpdatedState(onClick)
    val longClick by rememberUpdatedState(onLongClick)
    val focusGained by rememberUpdatedState(onFocus)
    val tones = if (focused) FocusedTones else NormalTones

    Row(
        modifier = modifier
            .onFocusChanged { state ->
                if (state.isFocused != focused) {
                    focused = state.isFocused
                    if (state.isFocused) focusGained?.invoke() else press.reset()
                }
            }
            .onKeyEvent { event ->
                val native = event.nativeKeyEvent
                when {
                    isEnterKey(event.key) -> {
                        if (event.type == KeyEventType.KeyDown) {
                            if (native.repeatCount == 0) {
                                press.armed = true
                                press.longFired = false
                            } else if (press.armed && !press.longFired) {
                                val action = longClick
                                if (action != null) {
                                    press.longFired = true
                                    action()
                                }
                            }
                        } else if (event.type == KeyEventType.KeyUp) {
                            val fire = press.armed && !press.longFired && !native.isCanceled
                            press.reset()
                            if (fire) click()
                        }
                        true
                    }

                    event.key == Key.Menu -> {
                        val action = longClick
                        if (action == null) {
                            false
                        } else {
                            // 離したときに開く（押したときに開くと、離した合図が開いた先に届く）
                            if (event.type == KeyEventType.KeyUp && !native.isCanceled) action()
                            true
                        }
                    }

                    else -> false
                }
            }
            .focusable()
            .semantics(mergeDescendants = true) {
                // 画面の読み上げ（VoiceView）から選べるようにする
                role = Role.Button
                semanticsOnClick(label = null) {
                    click()
                    true
                }
            }
            .heightIn(min = minHeight)
            .clip(RowShape)
            .background(
                when {
                    focused -> Palette.Focus
                    outlined -> Palette.Panel
                    else -> Color.Transparent
                },
            )
            .then(if (outlined && !focused) Modifier.border(1.dp, Palette.Outline, RowShape) else Modifier)
            .padding(padding),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CompositionLocalProvider(LocalContentColor provides tones.text, LocalTones provides tones) {
            content(focused)
        }
    }
}

/** 文字だけのボタン。 */
@Composable
internal fun ActionButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    onFocus: (() -> Unit)? = null,
) {
    FocusRow(
        onClick = onClick,
        modifier = modifier,
        onFocus = onFocus,
        outlined = true,
        padding = PaddingValues(horizontal = 20.dp, vertical = 6.dp),
    ) {
        Label(label, size = 18.sp, maxLines = 1)
    }
}

/** 見出しと値の 1 行（決定で値を変える）。 */
@Composable
internal fun ValueRow(
    label: String,
    value: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "",
    onFocus: (() -> Unit)? = null,
) {
    FocusRow(onClick = onClick, modifier = modifier.fillMaxWidth(), onFocus = onFocus) {
        val tones = LocalTones.current
        Label(label, Modifier.width(FormLabelWidth), size = 16.sp, color = tones.dim, maxLines = 1)
        if (value.isEmpty()) {
            Label(placeholder, Modifier.weight(1f), color = tones.dim, maxLines = 1)
        } else {
            Label(value, Modifier.weight(1f), maxLines = 1)
        }
    }
}

/** いくつかの選択肢から 1 つを選ぶ 1 行。選択肢をすべて見せ、決定を押すたびに次へ移る。 */
@Composable
internal fun ChoiceRow(
    label: String,
    options: List<String>,
    selected: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    onFocus: (() -> Unit)? = null,
) {
    FocusRow(
        onClick = { onSelect((selected + 1) % options.size) },
        modifier = modifier.fillMaxWidth(),
        onFocus = onFocus,
    ) { focused ->
        val tones = LocalTones.current
        Label(label, Modifier.width(FormLabelWidth), size = 16.sp, color = tones.dim, maxLines = 1)
        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            options.forEachIndexed { index, option ->
                val chosen = index == selected
                Box(
                    Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(if (chosen) tones.accent else Color.Transparent)
                        .padding(horizontal = 10.dp, vertical = 2.dp),
                ) {
                    Label(
                        option,
                        size = 16.sp,
                        // 選んでいるものは、色を付けた地に、その行の地の色の文字で示す
                        color = if (chosen) (if (focused) Palette.Focus else Palette.Background) else tones.dim,
                        weight = if (chosen) FontWeight.Bold else null,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

/** オンとオフを切り替える 1 行。 */
@Composable
internal fun ToggleRow(
    label: String,
    checked: Boolean,
    onToggle: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    onFocus: (() -> Unit)? = null,
) {
    FocusRow(onClick = { onToggle(!checked) }, modifier = modifier.fillMaxWidth(), onFocus = onFocus) { focused ->
        val tones = LocalTones.current
        Label(label, Modifier.weight(1f), maxLines = 1)
        Label(if (checked) "オン" else "オフ", size = 16.sp, color = if (checked) tones.accent else tones.dim, maxLines = 1)
        Spacer(Modifier.width(10.dp))
        Box(
            Modifier
                .size(width = 36.dp, height = 20.dp)
                .clip(CircleShape)
                .background(if (checked) tones.accent else tones.dim)
                .padding(2.dp),
            contentAlignment = if (checked) Alignment.CenterEnd else Alignment.CenterStart,
        ) {
            Box(Modifier.size(16.dp).clip(CircleShape).background(if (focused) Palette.Focus else Palette.Background))
        }
    }
}

internal val FormLabelWidth = 200.dp

// ---------- フォーカスを当てる ----------

/**
 * 画面の中の項目に、名前を指定してフォーカスを当てるための台帳。
 *
 * FocusRequester は、どの項目にも付いていない状態で requestFocus を呼ぶと例外になる。
 * ここには組み立てが済んだ項目だけを載せ、載っているものにだけフォーカスを求める。
 */
internal class FocusRegistry<K : Any> {
    private val requesters = HashMap<K, FocusRequester>()

    /** 項目の Modifier の先頭に付ける。 */
    @Composable
    fun entry(key: K): Modifier {
        val requester = remember { FocusRequester() }
        DisposableEffect(key, requester) {
            requesters[key] = requester
            onDispose {
                if (requesters[key] === requester) requesters.remove(key)
            }
        }
        return Modifier.focusRequester(requester)
    }

    /** 項目が組み立てられていればフォーカスを求めて true。まだなら false。 */
    fun request(key: K): Boolean {
        val requester = requesters[key] ?: return false
        requester.requestFocus()
        return true
    }

    /**
     * 項目が組み立てられて配置されるのを待ってから、フォーカスを当てる（最大で約 0.5 秒待つ）。
     * 画面を出した直後や、一覧を送った直後は、まだ項目がないことがある。
     */
    suspend fun requestWhenReady(key: K): Boolean {
        repeat(30) {
            // 少なくとも 1 コマ待つ（組み立てた直後は、まだ配置されていない）
            withFrameNanos { }
            if (request(key)) return true
        }
        return false
    }
}

// ---------- 小窓（確認、メニュー、文字の入力） ----------

/** メニューやボタンの 1 項目。 */
internal class MenuItem(val label: String, val action: () -> Unit)

/**
 * 小窓の枠。別の窓として出るので、開いている間、下の画面の項目にフォーカスが移ることはない。戻るキーで閉じる。
 */
@Composable
internal fun AppDialog(
    onDismiss: () -> Unit,
    title: String?,
    width: Dp = 460.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(
            Modifier
                .width(width)
                .clip(RoundedCornerShape(12.dp))
                .background(Palette.Panel)
                .border(1.dp, Palette.Outline, RoundedCornerShape(12.dp))
                .padding(20.dp),
        ) {
            if (title != null) {
                Label(title, size = 20.sp, weight = FontWeight.Bold, maxLines = 2)
                Spacer(Modifier.height(12.dp))
            }
            content()
        }
    }
}

/** 項目を縦に並べたメニュー。はじめのフォーカスは先頭。項目を選ぶと、閉じてから動く。 */
@Composable
internal fun MenuDialog(title: String?, items: List<MenuItem>, onDismiss: () -> Unit, note: String? = null) {
    AppDialog(onDismiss = onDismiss, title = title) {
        if (note != null) {
            Label(note, size = 16.sp, color = Palette.TextDim)
            Spacer(Modifier.height(8.dp))
        }
        val registry = remember { FocusRegistry<Int>() }
        LaunchedEffect(Unit) { registry.requestWhenReady(0) }
        // 項目が多いとき（共有の一覧など）は、フォーカスの移動に合わせて送られる
        Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
            items.forEachIndexed { index, item ->
                FocusRow(
                    onClick = {
                        onDismiss()
                        item.action()
                    },
                    modifier = registry.entry(index).fillMaxWidth(),
                ) {
                    Label(item.label, maxLines = 2)
                }
            }
        }
    }
}

/**
 * 確認の小窓。
 * @param cancelFirst true なら、はじめのフォーカスを「やめる」の側に置く（取り返しのつかない操作を、押し間違いで進めないため）
 */
@Composable
internal fun ConfirmDialog(
    title: String,
    message: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    cancelLabel: String = "やめる",
    cancelFirst: Boolean = true,
) {
    AppDialog(onDismiss = onDismiss, title = title) {
        Label(message, size = 16.sp, color = Palette.TextDim)
        Spacer(Modifier.height(16.dp))
        val registry = remember { FocusRegistry<String>() }
        LaunchedEffect(Unit) { registry.requestWhenReady(if (cancelFirst) "cancel" else "confirm") }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ActionButton(cancelLabel, onClick = onDismiss, modifier = registry.entry("cancel"))
            ActionButton(
                confirmLabel,
                onClick = {
                    onDismiss()
                    onConfirm()
                },
                modifier = registry.entry("confirm"),
            )
        }
    }
}

/**
 * 文字を入力する小窓。
 *
 * 入力欄を画面の表に直接置くと、十字キーで通り過ぎるたびに端末のソフトキーボードが開いてしまう。
 * 表には値だけを出し、決定を押したときにこの小窓を開いて入力してもらう。
 * キーボードの「完了」か、下の「決定」で確定する。戻るキー（キーボードを閉じたあと、もう一度）でやめる。
 *
 * @param validate 受け付けられない値なら、理由の文を返す（確定しない）。よければ null
 */
@Composable
internal fun TextInputDialog(
    title: String,
    initial: String,
    onCommit: (String) -> Unit,
    onDismiss: () -> Unit,
    note: String? = null,
    password: Boolean = false,
    keyboardType: KeyboardType = KeyboardType.Text,
    /**
     * 英数字だけの欄（ホスト名、ユーザー名）。Fire TV の日本語のキーボードは、URL 用や ASCII 用の指定を無視して
     * かな入力で開く（実機で確認）。パスワード用の種類を指定すると英数字で開くので、文字は伏せずにそれを使う。
     */
    latin: Boolean = false,
    validate: (String) -> String? = { null },
) {
    AppDialog(onDismiss = onDismiss, title = title, width = 560.dp) {
        var value by remember { mutableStateOf(TextFieldValue(initial, selection = TextRange(initial.length))) }
        var problem by remember { mutableStateOf<String?>(null) }
        var fieldFocused by remember { mutableStateOf(false) }
        val fieldFocus = remember { FocusRequester() }
        val keyboard = LocalSoftwareKeyboardController.current
        val focusManager = LocalFocusManager.current

        fun commit() {
            val reason = validate(value.text)
            if (reason != null) {
                problem = reason
            } else {
                onDismiss()
                onCommit(value.text)
            }
        }

        LaunchedEffect(Unit) {
            // 窓が出てからフォーカスを当てる（当たるとキーボードが開く）
            withFrameNanos { }
            fieldFocus.requestFocus()
        }

        if (note != null) {
            Label(note, size = 16.sp, color = Palette.TextDim)
            Spacer(Modifier.height(8.dp))
        }
        BasicTextField(
            value = value,
            onValueChange = {
                value = it
                problem = null
            },
            modifier = Modifier
                .fillMaxWidth()
                .focusRequester(fieldFocus)
                .onFocusChanged { fieldFocused = it.isFocused }
                .onPreviewKeyEvent { event ->
                    // キーボードを閉じたあとのリモコンの操作。入力欄は上下キーをカーソルの移動に使ってしまい、
                    // 欄から出られなくなることがあるので、ここで受ける
                    when {
                        event.key == Key.DirectionDown -> {
                            if (event.type == KeyEventType.KeyDown) focusManager.moveFocus(FocusDirection.Down)
                            true
                        }

                        event.key == Key.DirectionUp -> true

                        isEnterKey(event.key) && event.nativeKeyEvent.keyCode != android.view.KeyEvent.KEYCODE_ENTER -> {
                            // 決定キーで、キーボードを開き直す（キーボードの Enter は「完了」として欄に渡す）
                            if (event.type == KeyEventType.KeyUp) keyboard?.show()
                            true
                        }

                        else -> false
                    }
                },
            singleLine = true,
            textStyle = TextStyle(color = Palette.Text, fontSize = 20.sp),
            cursorBrush = SolidColor(Palette.Accent),
            visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None,
            keyboardOptions = KeyboardOptions(
                autoCorrectEnabled = false,
                keyboardType = if (password || latin) KeyboardType.Password else keyboardType,
                imeAction = ImeAction.Done,
            ),
            keyboardActions = KeyboardActions(onDone = { commit() }),
            decorationBox = { field ->
                Box(
                    Modifier
                        .fillMaxWidth()
                        .clip(RowShape)
                        .background(Palette.Background)
                        .border(2.dp, if (fieldFocused) Palette.Accent else Palette.Outline, RowShape)
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                ) {
                    field()
                }
            },
        )
        val reason = problem
        if (reason != null) {
            Spacer(Modifier.height(8.dp))
            Label(reason, size = 16.sp, color = Palette.Error)
        }
        Spacer(Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ActionButton("決定", onClick = { commit() })
            ActionButton("やめる", onClick = onDismiss)
        }
    }
}

// ---------- 取得中の印、エラー ----------

/** 取得中の印（回る弧）。 */
@Composable
internal fun Spinner(modifier: Modifier = Modifier, color: Color = Palette.Accent) {
    val transition = rememberInfiniteTransition(label = "spinner")
    val angle by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(durationMillis = 900, easing = LinearEasing)),
        label = "angle",
    )
    Canvas(modifier.size(36.dp)) {
        drawArc(
            color = color,
            startAngle = angle,
            sweepAngle = 270f,
            useCenter = false,
            style = Stroke(width = 4.dp.toPx(), cap = StrokeCap.Round),
        )
    }
}

/** フォルダの印。 */
@Composable
internal fun FolderGlyph(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier.size(width = 22.dp, height = 18.dp)) {
        val corner = CornerRadius(2.dp.toPx())
        // つまみ
        drawRoundRect(color, topLeft = Offset.Zero, size = Size(size.width * 0.45f, size.height * 0.4f), cornerRadius = corner)
        // 本体
        drawRoundRect(
            color,
            topLeft = Offset(0f, size.height * 0.2f),
            size = Size(size.width, size.height * 0.8f),
            cornerRadius = corner,
        )
    }
}

/** 利用者に見せるエラーの文。title が起きたこと、hint が確かめること。 */
internal class ErrorText(val title: String, val hint: String?)

/** 何をしようとして失敗したか（「ない」の文言を分けるため）。 */
internal enum class ErrorTarget { SERVER, FOLDER, FILE }

/**
 * 例外を、理由ごとの文言にする（仕様書 7.9 節: サーバに届かない、認証に失敗、共有やパスがない、ファイルがない、権限がない）。
 * FileSource が理由の文を付けていれば（SourceException.message）、それを起きたこととして出す。
 */
internal fun describeError(e: Throwable, target: ErrorTarget): ErrorText {
    if (e !is SourceException) {
        // FileSource の取り決めの外の例外。握りつぶさず、種類と中身をそのまま見せる
        return ErrorText("読み込めませんでした（${e.javaClass.simpleName}: ${e.message ?: "理由は分かりません"}）", null)
    }
    val given = e.message?.takeIf { it.isNotBlank() }
    return when (e.kind) {
        SourceException.Kind.UNREACHABLE -> ErrorText(
            given ?: "サーバに届きません",
            "サーバの電源とネットワーク、登録したホストを確かめてください。",
        )

        SourceException.Kind.AUTH -> ErrorText(
            given ?: "認証に失敗しました",
            "ユーザー名とパスワードを確かめてください。",
        )

        SourceException.Kind.NOT_FOUND -> ErrorText(
            given ?: when (target) {
                ErrorTarget.FILE -> "ファイルがありません"
                ErrorTarget.FOLDER -> "フォルダがありません"
                ErrorTarget.SERVER -> "共有パスがありません"
            },
            "名前が変わったか、消されたか、登録した共有パスが違っています。",
        )

        SourceException.Kind.DENIED -> ErrorText(
            given ?: "権限がありません",
            "このユーザーでは開けません。サーバの側のアクセス権を確かめてください。",
        )

        SourceException.Kind.TIMEOUT -> ErrorText(
            given ?: "サーバから応答がありません",
            "NAS のディスクが休止から起きるまで、時間がかかることがあります。少し待ってから、やり直してください。",
        )

        SourceException.Kind.OTHER -> ErrorText(given ?: "サーバとのやり取りに失敗しました", null)
    }
}

/** エラーの表示と、その下のボタン（先頭にフォーカスを置く。先頭は「やり直す」にする）。 */
@Composable
internal fun ErrorPane(error: ErrorText, actions: List<MenuItem>, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Label(error.title, size = 20.sp, color = Palette.Error)
        if (error.hint != null) {
            Spacer(Modifier.height(8.dp))
            Label(error.hint, size = 16.sp, color = Palette.TextDim)
        }
        Spacer(Modifier.height(20.dp))
        val registry = remember { FocusRegistry<Int>() }
        LaunchedEffect(Unit) { registry.requestWhenReady(0) }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            actions.forEachIndexed { index, item ->
                ActionButton(item.label, onClick = item.action, modifier = registry.entry(index))
            }
        }
    }
}

// ---------- 表示の形 ----------

internal fun formatSize(bytes: Long): String = when {
    bytes < 0 -> ""
    bytes < 1024L -> "$bytes B"
    bytes < 1024L * 1024 -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
    bytes < 1024L * 1024 * 1024 -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024))
    else -> String.format(Locale.US, "%.1f GB", bytes / (1024.0 * 1024 * 1024))
}

private val dateFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm", Locale.US)

/** 更新日時（端末の時間帯で）。分からなければ空。 */
internal fun formatDate(epochMs: Long): String =
    if (epochMs <= 0) "" else dateFormat.format(Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()))

/** 再生位置（1:23:45、または 3:45）。 */
internal fun formatPosition(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    val h = total / 3600
    val m = total % 3600 / 60
    val s = total % 60
    return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s) else String.format(Locale.US, "%d:%02d", m, s)
}

// ---------- 一覧の絞り込みと並べ替え ----------

/**
 * 一覧に出す拡張子（大文字小文字を区別しない。仕様書 9.3 節）。画面の側で拡張子を見るのは、ここだけにする
 * （一覧の絞り込みも、「出すのは…」の説明の文も、これから作る）。
 * .m2ts と .mts は、1 パケット 192 バイトの TS（BD やビデオカメラのもの）。
 */
private val PLAYABLE_EXTENSIONS = listOf("ts", "m2t", "m2ts", "mts", "mp4", "mkv")

/** 説明の文に入れる形（".ts .m2t …"）。 */
internal val PLAYABLE_EXTENSIONS_TEXT: String = PLAYABLE_EXTENSIONS.joinToString(" ") { ".$it" }

internal fun isPlayable(name: String): Boolean {
    val dot = name.lastIndexOf('.')
    return dot >= 0 && name.substring(dot + 1).lowercase(Locale.ROOT) in PLAYABLE_EXTENSIONS
}

/** [filterEntries] の結果。 */
internal class FilteredEntries(
    val entries: List<Entry>,
    /** 隠しファイルの類なので出さなかった数（フォルダと、再生できる拡張子のファイルのうち）。 */
    val hiddenOmitted: Int,
)

/**
 * フォルダと、再生できる拡張子のファイルだけに絞る。同じ path が 2 つあれば、後のものを落とす（一覧のキーに使うため）。
 *
 * @param showHidden 設定「隠しファイルを表示する」。false なら、隠しファイルの類（Entry.hidden）を出さない
 * @param keepPath この path のものは、隠しファイルの類でも残す（「続きを見る」で開くファイル。
 *   隠しファイルを表示していたときに再生したものを、設定をオフに戻したあとでも開けるようにする）
 */
internal fun filterEntries(raw: List<Entry>, showHidden: Boolean, keepPath: String? = null): FilteredEntries {
    val seen = HashSet<String>()
    var hiddenOmitted = 0
    val entries = raw.filter { entry ->
        when {
            !(entry.isDirectory || isPlayable(entry.name)) -> false
            !seen.add(entry.path) -> false
            entry.hidden && !showHidden && entry.path != keepPath -> {
                hiddenOmitted++
                false
            }

            else -> true
        }
    }
    return FilteredEntries(entries, hiddenOmitted)
}

/** フォルダを先、次にファイル。その中を、名前の自然順か、更新日時の新しい順（同じ日時なら名前の順）に並べる。 */
internal fun sortEntries(entries: List<Entry>, byDate: Boolean): List<Entry> {
    val byName = Comparator<Entry> { a, b -> naturalCompare(a.name, b.name) }
    val order = if (byDate) compareByDescending<Entry> { it.modifiedMs }.then(byName) else byName
    return entries.sortedWith(compareBy<Entry> { !it.isDirectory }.then(order))
}

/**
 * 自然順の比較（数字の並びを数として比べる。「第2話」は「第10話」より前）。大文字と小文字は区別しない。
 *
 * 名前を「数」と「数字でない 1 文字」の並びとみなし、先頭から順に比べる。数は、数字でない文字より前に置く
 * （数字の文字コードで文字と比べると、全角の数字が混ざったときに順序が一貫しなくなり、並べ替えが例外を出すことがある）。
 */
internal fun naturalCompare(a: String, b: String): Int {
    var i = 0
    var j = 0
    while (i < a.length && j < b.length) {
        val ca = a[i]
        val cb = b[j]
        val da = Character.isDigit(ca)
        val db = Character.isDigit(cb)
        if (da && db) {
            var endA = i
            while (endA < a.length && Character.isDigit(a[endA])) endA++
            var endB = j
            while (endB < b.length && Character.isDigit(b[endB])) endB++
            // 先頭の 0 を飛ばし、桁数、次に上の桁から比べる（桁数に上限を置かないため、数に直さない）
            while (i < endA - 1 && Character.digit(a[i], 10) == 0) i++
            while (j < endB - 1 && Character.digit(b[j], 10) == 0) j++
            if (endA - i != endB - j) return (endA - i).compareTo(endB - j)
            while (i < endA) {
                val diff = Character.digit(a[i], 10) - Character.digit(b[j], 10)
                if (diff != 0) return diff
                i++
                j++
            }
        } else if (da != db) {
            return if (da) -1 else 1
        } else {
            val diff = Character.toLowerCase(ca).compareTo(Character.toLowerCase(cb))
            if (diff != 0) return diff
            i++
            j++
        }
    }
    val rest = (a.length - i).compareTo(b.length - j)
    // 自然順で同じ（"01" と "1"、"A" と "a"）なら、文字どおりの比較で順序を決める
    return if (rest != 0) rest else a.compareTo(b)
}

// ---------- ネットワークの状態 ----------

private fun isOnlineNow(context: Context): Boolean =
    context.getSystemService(ConnectivityManager::class.java).activeNetwork != null

/**
 * ネットワーク（有線か Wi-Fi）がつながっているか。変わると組み立て直される。
 * LAN の中の NAS が相手なので、インターネットに出られるかは見ない。
 */
@Composable
internal fun rememberNetworkOnline(): State<Boolean> {
    val context = LocalContext.current.applicationContext
    val online = remember { mutableStateOf(isOnlineNow(context)) }
    DisposableEffect(context) {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                online.value = true
            }

            override fun onLost(network: Network) {
                // 有線から Wi-Fi へ移ったときなど、別のネットワークがもう使えるなら「つながっている」のまま
                val active = manager.activeNetwork
                online.value = active != null && active != network
            }
        }
        // 通知は画面のスレッドで受ける
        manager.registerDefaultNetworkCallback(callback, Handler(Looper.getMainLooper()))
        // 登録するまでの間に変わっていたときのために、もう一度読む
        online.value = isOnlineNow(context)
        onDispose { manager.unregisterNetworkCallback(callback) }
    }
    return online
}

/** ネットワークがつながっていないときの知らせ（画面の上に重ねる。操作はできない）。 */
@Composable
internal fun OfflineBanner(modifier: Modifier = Modifier) {
    Box(
        modifier
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0xFF5A1F1F))
            .padding(horizontal = 16.dp, vertical = 6.dp),
    ) {
        Label("ネットワークにつながっていません。有線 LAN か Wi-Fi の接続を確かめてください。", size = 16.sp, color = Palette.Text)
    }
}
