package io.github.ikutakanpani.netplayer.ui

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.SurfaceView
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.datasource.DataSource
import io.github.ikutakanpani.netplayer.AppServices
import io.github.ikutakanpani.netplayer.AudioTrackInfo
import io.github.ikutakanpani.netplayer.Entry
import io.github.ikutakanpani.netplayer.PlaybackState
import io.github.ikutakanpani.netplayer.player.PlayerController
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "NetPlayer.player"

/** 続きから再生するとき、保存した位置のどれだけ手前から始めるか（仕様書 7.8 節）。 */
private const val RESUME_BACK_MS = 5_000L

/** 再生中に位置を保存する間隔（仕様書 7.8 節）。 */
private const val SAVE_INTERVAL_MS = 30_000L

/**
 * 巻き戻し・早送りキーで動かす量（仕様書 9.4 節）。
 * 左右キーで動かす量は、設定（戻る量・進む量）から取る（PlayerSession の stepBackMs・stepForwardMs）。
 */
private const val JUMP_MS = 5 * 60_000L

/**
 * 左右を押し続けたときの、繰り返しの間隔。
 * 端末の繰り返しは 1 秒に約 20 回で、そのまま足すと 1 秒で 10 分進み、目的の場所で止められない。
 */
private const val REPEAT_INTERVAL_MS = 200L

/** 位置の表示（シークバー）を、最後の操作から何ミリ秒で消すか。 */
private const val BAR_MS = 4_000L

/**
 * 操作のバーを、再生中に操作がないまま何ミリ秒で消すか（仕様書 9.4 節）。
 * 一時停止中と読み込み待ち（ファイルを移っている途中を含む）のあいだは消さず、再生が始まった所から数え直す。
 */
private const val CONTROLS_MS = 5_000L

/** 「前のファイル」: 位置が先頭からこれを超えていたら、いまのファイルの先頭へ戻る。以内なら、前のファイルへ移る。 */
private const val PREVIOUS_RESTART_MS = 5_000L

/** いまのファイルの先頭へ戻るときに seekBy に渡す量（どの位置からでも先頭に届く。PlayerController が 0 で止める）。 */
private const val SEEK_TO_START_MS = Long.MIN_VALUE / 2

/** ファイルを移るとき、移る先のファイル名を何ミリ秒出すか。 */
private const val FLASH_MS = 2_000L

/** 音量ブーストの選択肢（dB）。決定を押すたびに、この順で替わる。 */
private val BOOST_STEPS = listOf(0, 6, 12)
/** 移動で開いたファイルを、この時間より短く見ただけで次へ移るときは、位置を保存しない。 */
private const val PASS_THROUGH_MS = 10_000L

/** 右上の「再生の情報」の板（幅は最大 460dp）の左に残る幅。画面 960dp から左右の余白と板と間を引いた値。 */
private val TOP_BESIDE_INFO_WIDTH = 388.dp

/** この画面が出す知らせと、一覧へ戻る前の理由の表示を、何ミリ秒出すか。 */
private const val NOTICE_MS = 5_000L

/** メニューの音声の一覧を取り直す間隔。診断と再生の情報は、この 2 回に 1 回（1 秒ごと）。 */
private const val PANEL_TICK_MS = 500L

/** 待つ印を、読み込み待ちが何ミリ秒続いたら出すか（シークのたびの短い待ちでは、ちらつかせない）。 */
private const val SPINNER_DELAY_MS = 300L

/**
 * 前の再生をやめたあと、表示モードが元へ戻りきるのを、やめた時刻から何ミリ秒まで待つか
 * （HDMI の切り替えは 1〜数秒かかる）。
 */
private const val DISPLAY_RESTORE_WAIT_MS = 5_000L
private const val DISPLAY_RESTORE_POLL_MS = 100L

/**
 * HDMI の出力が切れた知らせを受けてから、一時停止するまでの猶予。
 * 表示モードの切り替えでも、出力が短いあいだ切れてつながり直すことがあるので、すぐには止めない。
 */
private const val OUTPUT_LOST_GRACE_MS = 5_000L

/**
 * 最後に PlayerController.stop() を呼んだ時刻（SystemClock.elapsedRealtime）。再生の画面をまたいで持つ。
 * 画面のスレッドだけで読み書きする。
 */
private var lastControllerStopMs = 0L

/** この画面が受けるキー。ここにないキー（音量など）は素通しする。 */
private val PLAYER_KEYS = setOf(
    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE,
    KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
    KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_BACK,
)

/** 止まったときのボタン。先頭は「やり直す」（ほかの画面のエラーの表示と同じ並び）。 */
private val PLAYER_FAULT_BUTTONS = listOf("やり直す", "戻る")

/**
 * 再生の画面（仕様書 7.6〜7.9 節、9.4 節、9.5 節）。
 *
 * 映像は SurfaceView に直接出し、その上に Compose で操作の表示を重ねる。
 * onExit: 再生していたファイルの Entry.path を返す(一覧でそこへフォーカスを戻すため)。
 */
@Composable
fun PlayerScreen(app: AppServices, request: PlayRequest, onExit: (lastPath: String) -> Unit) {
    // 画面を残したまま別の依頼を渡されたら、前の再生を片づけて（位置の保存、表示モードの戻し）から作り直す
    key(request) {
        PlayerBody(app, request, onExit)
    }
}

@Composable
private fun PlayerBody(app: AppServices, request: PlayRequest, onExit: (lastPath: String) -> Unit) {
    val activity = checkNotNull(LocalContext.current.findPlayerActivity()) {
        "再生の画面は Activity の中でしか出せない（表示モードの切り替えと、画面を消さない指定に Activity の窓が要る）"
    }
    val scope = rememberCoroutineScope()
    val session = remember { PlayerSession(app, request, activity, scope, onExit) }
    SideEffect { session.onExit = onExit }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        // 登録した時点で画面が出ていれば、ON_START がすぐ届く。はじめに開くのも、戻ってきて開き直すのも、同じ道を通す
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> session.onForeground()
                Lifecycle.Event.ON_STOP -> session.onBackground()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    // 画面が片づけられるときは、どの道で外されても、位置を保存して再生を止める（表示モードを元へ戻す）
    DisposableEffect(Unit) {
        onDispose { session.dispose() }
    }
    LaunchedEffect(Unit) { session.runTimers() }

    // ネットワークがつながっていないことは、再生の画面が自分で出す（ほかの画面では AppRoot が出す）
    val online by rememberNetworkOnline()
    LaunchedEffect(online) { session.onNetwork(online) }

    // Fire OS 8（Android 11）では、戻るキーは下の Box にキーとして届く（そこで受ける）。
    // 新しい OS（Fire OS 16 など。仕様書 12 章）では戻る操作がキーとして届かないので、こちらで受ける。
    // 1 つの操作がどちらか片方にしか届かないので、二重には動かない
    BackHandler { session.back() }

    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }

    Box(
        Modifier
            .fillMaxSize()
            .focusRequester(focus)
            // キーは、フォーカスを持つこの Box だけで受ける（重ねた表示にはフォーカスを渡さない）
            .onPreviewKeyEvent { session.onKey(it.nativeKeyEvent) }
            .focusable(),
    ) {
        // 親は FrameLayout（PlayerController が、画素の比に合わせて SurfaceView の大きさを決めるときの前提）。地は黒
        AndroidView(factory = { session.frame }, modifier = Modifier.fillMaxSize())
        PlayerOverlays(session)
    }
}

@Composable
private fun BoxScope.PlayerOverlays(session: PlayerSession) {
    val state = session.playback
    val fault = session.fault
    val farewell = session.farewell

    if (session.diagnosticsOn && session.diagnosticsText.isNotEmpty()) {
        PlayerDiagnostics(
            session.diagnosticsText,
            Modifier.align(Alignment.TopStart).padding(start = SafeHorizontal, top = SafeVertical),
        )
    }

    val notices = if (fault == null && farewell == null) listOfNotNull(session.notice, state.notice) else emptyList()
    val flash = if (fault == null && farewell == null) session.flash else null
    if (!session.online || notices.isNotEmpty() || flash != null) {
        // 右上に「再生の情報」の板が出ているあいだは、重ならないように左へ寄せて幅を抑える
        val beside = fault == null && farewell == null &&
            session.infoPinned && !session.menuOpen && !session.listOpen
        Column(
            if (beside) {
                Modifier
                    .align(Alignment.TopStart)
                    .padding(start = SafeHorizontal, top = SafeVertical)
                    .widthIn(max = TOP_BESIDE_INFO_WIDTH)
            } else {
                Modifier.align(Alignment.TopCenter).padding(top = SafeVertical)
            },
            horizontalAlignment = if (beside) Alignment.Start else Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (!session.online) OfflineBanner()
            if (flash != null) PlayerFileFlash(flash)
            if (notices.isNotEmpty()) PlayerNotices(notices)
        }
    }

    when {
        farewell != null -> PlayerFarewell(farewell, Modifier.align(Alignment.Center))

        fault != null -> PlayerErrorPanel(
            title = fault.title,
            hint = fault.hint,
            buttons = PLAYER_FAULT_BUTTONS,
            selected = session.faultButton,
            modifier = Modifier.align(Alignment.Center),
        )

        else -> {
            var spinner by remember { mutableStateOf(false) }
            LaunchedEffect(state.buffering) {
                if (state.buffering) {
                    delay(SPINNER_DELAY_MS)
                    spinner = true
                } else {
                    spinner = false
                }
            }
            if (spinner) Spinner(Modifier.align(Alignment.Center))

            if (session.menuOpen) {
                PlayerMenuPanel(
                    rows = session.menuRows(),
                    selected = session.menuIndex,
                    modifier = Modifier.align(Alignment.CenterEnd).padding(end = SafeHorizontal),
                )
            } else if (session.listOpen) {
                PlayerFileListPanel(
                    files = session.siblingFiles,
                    selected = session.listIndex,
                    top = session.listTop,
                    playingPath = session.entry.path,
                    modifier = Modifier.align(Alignment.CenterEnd).padding(end = SafeHorizontal),
                )
            } else if (session.infoPinned) {
                PlayerInfoPanel(
                    rows = session.infoRows(),
                    modifier = Modifier.align(Alignment.TopEnd).padding(end = SafeHorizontal, top = SafeVertical),
                )
            }

            // ファイルの一覧が出ているあいだは、下のシークバーを出さない（一覧の下の行と重なるため）
            val controls = session.controlsVisible
            if (!session.listOpen && (controls || session.barVisible || session.infoPinned)) {
                PlayerSeekBar(
                    name = session.entry.name,
                    state = state,
                    started = session.started,
                    paused = session.paused,
                    modifier = Modifier.align(Alignment.BottomCenter),
                    controls = if (controls) session.controlButtons() else null,
                    controlIndex = session.controlIndex,
                )
            } else if (session.paused) {
                PlayerPausedChip(Modifier.align(Alignment.BottomStart).padding(start = SafeHorizontal, bottom = SafeVertical + 4.dp))
            }
        }
    }
}

private tailrec fun Context.findPlayerActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findPlayerActivity()
    else -> null
}

// ---------- 再生の進行 ----------

/** どこから再生を始めるか。 */
private sealed interface PlayerStartAt {
    /** 依頼のとおり（先頭から、または続きの位置の少し手前から）。 */
    data object ByRequest : PlayerStartAt

    /**
     * 先頭から（連続再生の次のファイル。操作のバーやファイルの一覧で、別のファイルへ移ったとき）。
     * 続きの位置があっても使わない。依頼の指定（一覧のメニューの「先頭から再生」「続きから再生」）も、
     * はじめに選んだファイルのためのものなので、使わない。
     */
    data object Beginning : PlayerStartAt

    /** 決まった位置から（画面へ戻ってきたとき、やり直すとき、シークできないファイルを先頭から開き直すとき）。 */
    class At(val ms: Long) : PlayerStartAt
}

/**
 * 1 回の「開く」の中身。
 *
 * @param paused 開いたあと、一時停止の状態で待つ（画面へ戻ってきたとき）
 * @param fresh サーバへの古い接続を捨てて、作り直してから開く
 */
private data class PlayerOpenPlan(val entry: Entry, val start: PlayerStartAt, val paused: Boolean, val fresh: Boolean)

/** 画面でないスレッドで用意した、PlayerController.open に渡すもの。 */
private class PlayerPrepared(
    val uri: Uri,
    val factory: DataSource.Factory,
    val startMs: Long,
    val matchFrameRate: Boolean,
    /** 先読みの置き場。作れなかったら null。 */
    val cache: androidx.media3.datasource.cache.Cache?,
)

/** 止まった理由（title が起きたこと、hint が確かめること）。 */
private class PlayerFault(val title: String, val hint: String?)

/**
 * 再生の画面 1 回分の進行（開く、キー、位置の保存、連続再生、画面から外れたときの扱い）。
 *
 * すべて画面のスレッドで動く（サーバに触る用意だけ、別のスレッドへ出す）。
 * 重ねる表示が読む値は Compose の状態にしてあり、変えると表示が組み立て直される。
 */
private class PlayerSession(
    private val app: AppServices,
    private val request: PlayRequest,
    private val activity: Activity,
    private val scope: CoroutineScope,
    var onExit: (lastPath: String) -> Unit,
) {
    private val server = request.server

    /**
     * 左キー・右キーと、操作のバーの ◀◀・▶▶ で動かす量（設定の「戻る量」「進む量」）。再生の画面を開いたときの値を使う
     * （再生中に設定の画面は開けないので、途中で変わることはない）。
     */
    private val backSeconds = app.settings.seekBackSeconds
    private val forwardSeconds = app.settings.seekForwardSeconds
    private val stepBackMs = -backSeconds * 1000L
    private val stepForwardMs = forwardSeconds * 1000L

    /** 同じフォルダのファイル（一覧の並び順）。操作のバーの「前のファイル」「次のファイル」と、ファイルの一覧に使う。 */
    val siblingFiles: List<Entry> = request.siblings.filter { !it.isDirectory }

    private val surface = SurfaceView(activity)

    /** 映像を出す View。黒い地の FrameLayout の中央に SurfaceView を置く。 */
    val frame: FrameLayout = FrameLayout(activity).apply {
        setBackgroundColor(android.graphics.Color.BLACK)
        addView(
            surface,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER),
        )
    }

    private val controller = PlayerController(activity, surface, ::onState)

    // ----- 表示が読む値 -----

    /** いま再生しているファイル（連続再生で次へ進むと変わる）。 */
    var entry by mutableStateOf(request.entry)
        private set

    var playback by mutableStateOf(PlaybackState(buffering = true))
        private set

    /**
     * 再生の準備が済んだ（PlayerController が自分で再生を始める所まで進んだ）。
     * それまでは一時停止/再開を受けない。準備の途中で再生を始めさせると、表示モードを決める前に絵が出てしまうため。
     */
    var started by mutableStateOf(false)
        private set

    /** 止まった理由。出ているあいだは「やり直す」「戻る」だけを受ける。 */
    var fault by mutableStateOf<PlayerFault?>(null)
        private set
    var faultButton by mutableStateOf(0)
        private set

    /** 一覧へ戻る前に見せる理由。出ているあいだは、数秒たつか、決定・戻るで戻る。 */
    var farewell by mutableStateOf<String?>(null)
        private set

    /** この画面が出す知らせ（PlaybackState.notice とは別。数秒で消す）。 */
    var notice by mutableStateOf<String?>(null)
        private set

    /** 位置の表示（シークバー・時刻・ファイル名。操作のあと数秒だけ）。 */
    var barVisible by mutableStateOf(false)
        private set

    /**
     * 操作のバー（位置の表示の下に、ボタンの行。仕様書 9.4 節）。出ているあいだ、左右キーはボタンを選ぶのに使う。
     * controlIndex は選んでいるボタンの番号（PlayerControl の並び順）。Compose のフォーカスは動かさない。
     */
    var controlsVisible by mutableStateOf(false)
        private set
    var controlIndex by mutableStateOf(PlayerControl.PLAY_PAUSE.ordinal)
        private set

    /** シークバーと再生の情報を出したままにする（上キー、メニュー）。 */
    var infoPinned by mutableStateOf(false)
        private set

    var menuOpen by mutableStateOf(false)
        private set
    var menuIndex by mutableStateOf(0)
        private set

    /** ファイルの一覧。listIndex は選んでいる行、listTop はいちばん上に出す行（どちらも siblingFiles の番号）。 */
    var listOpen by mutableStateOf(false)
        private set
    var listIndex by mutableStateOf(0)
        private set
    var listTop by mutableStateOf(0)
        private set

    /** ファイルを移るときに短く出す、移る先のファイル名。 */
    var flash by mutableStateOf<String?>(null)
        private set

    /** 音量ブースト（dB。0 = オフ）。再生中のメニューで選ぶ。ファイルごとに覚える。 */
    var boostDb by mutableStateOf(0)

    /** 診断の表示。はじめは設定の値。メニューでの切り替えはこの画面のあいだだけ効く（設定は書き換えない）。 */
    var diagnosticsOn by mutableStateOf(app.settings.diagnostics)
        private set
    var diagnosticsText by mutableStateOf("")
        private set

    private var audioTracks by mutableStateOf<List<AudioTrackInfo>>(emptyList())
    private var mediaInfo by mutableStateOf<List<Pair<String, String>>>(emptyList())

    /** ネットワーク（有線か Wi-Fi）がつながっているか。つながっていなければ、その旨を出す。 */
    var online by mutableStateOf(true)
        private set

    /** 一時停止している（読み込み待ちや、開いている途中は含めない）。 */
    val paused: Boolean
        get() = started && !playback.playing && !playback.buffering && !playback.ended && playback.error == null

    // ----- 中で持つ値 -----

    /** いまの「開く」の中身（やり直すときに使う）。 */
    private var current = PlayerOpenPlan(request.entry, PlayerStartAt.ByRequest, paused = false, fresh = false)

    /** 画面が出たら開くもの。はじめは依頼のファイル。画面から外れたときは、戻ってきたら開き直すもの。 */
    private var pending: PlayerOpenPlan? = current

    /** 画面が出ていない（ON_START の前、ON_STOP の後）。 */
    private var inBackground = true

    /**
     * 保存に使える、最後の位置と長さ。
     * エラーで止まると PlayerController は再生の部品を放すので、そのあとの位置は 0、長さは不明に戻る。
     * 止まる前の値をここに持っておく。長さが取れていないあいだは更新しない（長さが取れないファイルは保存しない）。
     */
    private var lastPositionMs = 0L
    private var lastDurationMs = -1L

    /** 開いたあと、PlayerController が再生を始めたらすぐ止める（一時停止の状態で待つため）。 */
    private var pauseOnFirstPlay = false

    /** 連続再生で次へ進んだファイルで、まだ再生が始まっていない（開けなければ、理由を見せて一覧へ戻る）。 */
    private var autoAdvanced = false

    /** 最後に再生が始まったファイルの path（一覧へ戻るときに返す。開けなかった「次のファイル」は数えない）。 */
    private var lastPlayedPath = request.entry.path

    /** ネットワークがつながっていないあいだに止まった。つながったら、自動でやり直す（仕様書 7.9 節）。 */
    private var retryWhenOnline = false

    private var endHandled = false
    private var errorHandled = false
    private var exited = false
    private var screenKept = false

    /**
     * open() を呼んでから、PlayerController.open() を呼ぶまでのあいだ true。
     * そのあいだ PlayerController は、まだ前のファイルの状態を知らせてくる（連続再生で次へ進むときは「終わった」のまま、
     * 0.5 秒ごとに届く）。これを次のファイルの状態として受け取ると、次のファイルを再生せずに見終えた印を付けて
     * 飛ばしてしまうので、捨てる。用意に失敗したときも true のままにする（次に開くまで、前のファイルの状態は要らない）。
     */
    private var awaitingController = false

    /** HDMI の出力が切れた知らせを受ける口と、止めるまでの猶予の待ち（仕様書 7.9 節）。 */
    private var outputWatcher: BroadcastReceiver? = null
    private var outputLostJob: Job? = null

    /** 戻る・決定を、この画面の上で押し始めたか（前の画面で押したキーの「離した合図」で動かないようにする）。 */
    private var backPressed = false
    private var confirmPressed = false
    private var lastRepeatMs = 0L
    private var tickEven = false

    /**
     * 操作のバーの上で、決定を押し始めたボタン（離すまで）。押し続けたときの繰り返しは、同じボタンの上でだけ効かせる
     * （バーを出した決定や、ほかの表示の上で押し始めた決定の続きで、◀◀・▶▶ が動かないようにする）。
     */
    private var heldControl: PlayerControl? = null

    private var loadJob: Job? = null
    private var barJob: Job? = null
    private var controlsJob: Job? = null
    private var noticeJob: Job? = null
    private var flashJob: Job? = null
    private var farewellJob: Job? = null

    // ---------- 開く ----------

    private fun open(plan: PlayerOpenPlan) {
        if (exited) return
        if (inBackground) {
            // 画面が出ていないあいだは開かない（デコーダをほかのアプリに空けておく）。戻ってきたら、一時停止の状態で開く
            pending = plan.copy(paused = true, fresh = true)
            return
        }
        loadJob?.cancel()
        if (plan.entry.path != entry.path) {
            // 別のファイル。前のファイルの位置と長さを持ち越さない
            lastPositionMs = 0
            lastDurationMs = -1
        }
        if (plan.start is PlayerStartAt.At) lastPositionMs = plan.start.ms
        current = plan
        entry = plan.entry
        // 音量ブーストは、ファイルごとに覚えた値にする（覚えていなければオフ）
        boostDb = app.boost.get(server.id, plan.entry.path, plan.entry.size)
        controller.boostDb = boostDb
        started = false
        fault = null
        retryWhenOnline = false
        endHandled = false
        errorHandled = false
        pauseOnFirstPlay = plan.paused
        // 前のファイルの状態（終わった、エラー、知らせ）を残さない。開くまでは待つ印を出す
        playback = PlaybackState(buffering = true)
        awaitingController = true
        loadJob = scope.launch {
            val prepared = try {
                // FileSource を作る・取るのは時間がかかり、SMB のライブラリはその時点でネットワークに触る。画面のスレッドではしない
                withContext(Dispatchers.IO) { prepare(plan) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "再生するファイルを開く用意ができなかった", e)
                val text = describeError(e, ErrorTarget.FILE)
                stopWith(text.title, text.hint)
                return@launch
            }
            awaitDisplayRestored()
            awaitingController = false
            controller.cache = prepared.cache
            controller.open(prepared.uri, prepared.factory, prepared.startMs, prepared.matchFrameRate, cacheKeyOf(plan.entry))
        }
    }

    /**
     * 前の再生が表示モードを切り替えていたとき、元のモードへ戻りきるのを待つ（待つあいだは、読み込み中の印のまま）。
     *
     * PlayerController は、はじめて開くときの表示モードを「元のモード」として覚える。再生の画面ごとに作り直すので、
     * 前の再生をやめた直後（元へ戻す指定は出したが、まだ切り替わっていないあいだ）に次を開くと、
     * 切り替え後のモードを「元」と覚えてしまい、再生をやめても一覧やホームがそのモードのまま残る。
     *
     * 待つのは、最後に再生をやめてから DISPLAY_RESTORE_WAIT_MS のあいだだけ
     * （アプリの外で表示の設定が変わり、窓の指定と合わなくなったときに、開くたびに待たされないように）。
     */
    private suspend fun awaitDisplayRestored() {
        val deadline = lastControllerStopMs + DISPLAY_RESTORE_WAIT_MS
        while (SystemClock.elapsedRealtime() < deadline) {
            val wanted = activity.window.attributes.preferredDisplayModeId
            @Suppress("DEPRECATION") // PlayerController と同じ所から読む
            val now = activity.windowManager.defaultDisplay.mode.modeId
            if (wanted == 0 || wanted == now) return
            delay(DISPLAY_RESTORE_POLL_MS)
        }
    }

    /** 画面でないスレッドで呼ぶ。 */
    private fun prepare(plan: PlayerOpenPlan): PlayerPrepared {
        if (plan.fresh) app.closeSource(server.id)
        val source = app.source(server)
        val startMs = when (val start = plan.start) {
            PlayerStartAt.ByRequest -> requestedStartMs(plan.entry)
            PlayerStartAt.Beginning -> 0L
            is PlayerStartAt.At -> start.ms
        }
        // 先読みの置き場は、はじめて使うときに作る（ファイルを開くので、画面のスレッドではしない）。作れなければ、なしで進む
        val cache = runCatching { app.mediaCache }.onFailure { Log.w(TAG, "先読みの置き場を作れなかった", it) }.getOrNull()
        return PlayerPrepared(source.mediaUri(plan.entry), source.dataSourceFactory(), startMs, app.settings.matchFrameRate, cache)
    }

    /** 依頼のとおりの始める位置（仕様書 7.8 節）。 */
    private fun requestedStartMs(target: Entry): Long {
        if (request.fromStart) return 0
        // 設定「続きから再生」がオフのときは、一覧のメニューで「続きから再生」を選んだときだけ続きから
        if (!app.settings.resume && !request.forceResume) return 0
        return markedStartMs(target)
    }

    /** 記録してある続きの位置の、少し手前。記録がない・見終えているなら 0（先頭から）。 */
    private fun markedStartMs(target: Entry): Long {
        val mark = app.resume.get(server.id, target.path, target.size) ?: return 0
        if (mark.watched) return 0
        return (mark.positionMs - RESUME_BACK_MS).coerceAtLeast(0)
    }

    // ---------- PlayerController からの知らせ ----------

    private fun onState(state: PlaybackState) {
        // 開く用意をしているあいだに届くのは、前のファイルの状態（awaitingController の説明）
        if (exited || awaitingController) return
        val wasPlaying = playback.playing
        playback = state
        maybePreloadNext(state)
        // 操作のバーは、再生が始まった（再開した、読み込み待ちが明けた、移った先のファイルが始まった）所から数え直して消す
        if (state.playing && !wasPlaying && controlsVisible) keepControls()
        if (state.error == null && state.durationMs > 0) {
            lastDurationMs = state.durationMs
            // まとめている途中のシークがあれば、その行き先が利用者の見たい位置
            lastPositionMs = if (state.pendingSeekMs >= 0) state.pendingSeekMs else state.positionMs
        }
        if (!started && !state.buffering && !state.ended && state.error == null) {
            started = true
            autoAdvanced = false
            lastPlayedPath = entry.path
        }
        if (state.playing && pauseOnFirstPlay) {
            // PlayerController は開くと自分で再生を始める（表示モードを決めたあと）。始めた所で止めて、一時停止で待つ。
            // ここで呼ぶ playPause は、止めたあとの状態でもう一度 onState を呼ぶので、続きはそちらにまかせる
            pauseOnFirstPlay = false
            showPosition()
            controller.playPause()
            return
        }
        keepScreenOn(state.playing)
        val error = state.error
        if (error != null) {
            if (!errorHandled) {
                errorHandled = true
                stopWith(error, null)
            }
            return
        }
        if (state.ended && !endHandled) {
            endHandled = true
            // PlayerController の知らせの中から再生の部品を放さないよう、いったん抜けてから進める
            scope.launch { onEnded() }
        }
    }

    /** 止まった（開けなかった、再生の途中でエラーになった）。位置を保存して、理由を出す。 */
    private fun stopWith(title: String, hint: String?) {
        if (exited) return
        savePosition()
        keepScreenOn(false)
        closePanels()
        if (autoAdvanced && !started) {
            // 連続再生の次のファイルが再生できない: 理由を表示して一覧へ戻る（仕様書 7.8 節）
            leaveWith("次のファイル「${entry.name}」を再生できませんでした。$title")
        } else {
            fault = PlayerFault(title, hint)
            faultButton = 0
            retryWhenOnline = !online
        }
    }

    /** ネットワークの状態が変わった（はじめの 1 回も呼ばれる）。 */
    fun onNetwork(nowOnline: Boolean) {
        if (exited) return
        val was = online
        online = nowOnline
        if (!nowOnline) {
            // 止まった知らせのほうが、切れた知らせより先に届くことがある。止まっている最中に切れたと分かったときも、やり直す対象にする
            if (fault != null) retryWhenOnline = true
            return
        }
        if (!was && retryWhenOnline && fault != null && !inBackground) {
            say("ネットワークがつながったので、やり直します")
            retry()
        }
    }

    /** 先読みの置き場でのファイルの名前。サーバの側でファイルが替わったら（大きさか更新日時が変われば）、別のものとして扱う。 */
    private fun cacheKeyOf(target: Entry): String = "${server.id}|${target.path}|${target.size}|${target.modifiedMs}"

    /** 先読みを頼んだファイル（Entry.path）。同じファイルを二度は頼まない。 */
    private var preloadAskedFor: String? = null

    /**
     * 連続再生で、いまのファイルの後半に入ったら、次のファイルの先読みを始める（仕様書 7.8 節）。
     * 長さが取れないファイル、並びの最後のファイル、連続再生がオフのときは、しない。
     */
    private fun maybePreloadNext(state: PlaybackState) {
        if (!app.settings.continuous || !state.playing || state.durationMs <= 0) return
        if (state.positionMs < state.durationMs / 2) return
        val now = entry
        if (preloadAskedFor == now.path) return
        val files = request.siblings.filter { !it.isDirectory }
        val index = files.indexOfFirst { it.path == now.path }
        val next = if (index >= 0) files.getOrNull(index + 1) else null
        preloadAskedFor = now.path
        if (next == null) return
        scope.launch {
            try {
                val prepared = withContext(Dispatchers.IO) {
                    val source = app.source(server)
                    source.mediaUri(next) to source.dataSourceFactory()
                }
                // 待っている間に、別のファイルへ移った・画面を出た・止まったなら、しない
                if (exited || inBackground || fault != null || entry.path != now.path) return@launch
                controller.preload(prepared.first, prepared.second, cacheKeyOf(next))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "次のファイルの先読みを始められなかった", e)
            }
        }
    }

    private fun onEnded() {
        if (exited || fault != null || farewell != null) return
        // 最後まで再生した。位置を消して、見終えた印にする（長さが取れないファイルは記録しない）
        if (lastDurationMs > 0) {
            // 位置を長さにそろえておく。TS の長さは見積もりなので、終わったときの位置が長さの 97% に届いていないことがあり、
            // そのまま後でもう一度保存すると、見終えた印が続きの位置に戻ってしまう
            lastPositionMs = lastDurationMs
            app.resume.save(server.id, entry.path, entry.name, entry.size, lastDurationMs, lastDurationMs)
        }
        if (!app.settings.continuous) {
            exit()
            return
        }
        val files = request.siblings.filter { !it.isDirectory }
        val index = files.indexOfFirst { it.path == entry.path }
        if (index < 0) {
            // 並びの中にいない（「続きを見る」から開いたときなど）。続けるものがないので、そのまま戻る
            exit()
            return
        }
        val next = files.getOrNull(index + 1)
        if (next == null) {
            leaveWith("最後のファイルまで再生しました。")
            return
        }
        autoAdvanced = true
        say("次のファイルを再生します: ${next.name}")
        // 表示モードは戻さずに、そのまま次を開く（同じ種類の録画が続くとき、ファイルごとに画面が暗転しないように）
        open(PlayerOpenPlan(next, PlayerStartAt.Beginning, paused = false, fresh = false))
    }

    // ---------- 位置の保存 ----------

    /** いまの位置を保存する（画面のスレッドで、書き終えるまで待つ。やめるとき・止まったとき・画面から外れたとき）。 */
    /** いまのファイルは、前後のファイルや一覧での移動で（先頭から）開いたものか。 */
    private var arrivedByMove = false

    private fun savePosition() {
        if (lastDurationMs <= 0 || lastPositionMs <= 0) return
        app.resume.save(server.id, entry.path, entry.name, entry.size, lastPositionMs, lastDurationMs)
    }

    /** 画面が出ているあいだ動かし続けるもの（30 秒ごとの位置の保存、重ねる表示の取り直し）。 */
    suspend fun runTimers() {
        coroutineScope {
            launch {
                while (true) {
                    delay(SAVE_INTERVAL_MS)
                    if (playback.playing && lastDurationMs > 0 && lastPositionMs > 0) {
                        val target = entry
                        val position = lastPositionMs
                        val duration = lastDurationMs
                        // ファイルに書いてディスクまで届けるのに数十ミリ秒かかることがあるので、再生中の保存は画面のスレッドでしない
                        withContext(Dispatchers.IO) {
                            app.resume.save(server.id, target.path, target.name, target.size, position, duration)
                        }
                    }
                }
            }
            launch {
                while (true) {
                    delay(PANEL_TICK_MS)
                    tickEven = !tickEven
                    refreshPanels(all = tickEven)
                }
            }
        }
    }

    private fun refreshPanels(all: Boolean) {
        if (exited || inBackground) return
        // 音声を切り替えた結果は少し遅れて反映されるので、メニューが出ているあいだは取り直し続ける
        if (menuOpen) audioTracks = controller.audioTracks()
        if (all) {
            if (diagnosticsOn) diagnosticsText = controller.diagnostics()
            if (infoPinned) mediaInfo = controller.mediaInfo()
        }
    }

    // ---------- 画面から外れた・戻ってきた（仕様書 7.9 節、9.4 節） ----------

    fun onForeground() {
        if (exited) return
        inBackground = false
        watchOutput()
        val plan = pending ?: return
        pending = null
        open(plan)
    }

    fun onBackground() {
        if (exited || inBackground) return
        inBackground = true
        loadJob?.cancel()
        unwatchOutput()
        savePosition()
        // デコーダを放す（ほかのアプリが使えるようにする）。表示モードも元へ戻る
        stopController()
        keepScreenOn(false)
        diagnosticsText = ""
        if (fault != null || farewell != null) return
        // 戻ってきたら、保存した位置で、一時停止の状態で開き直す。サーバへの古い接続は捨てて作り直す。
        // 長さが取れる前に外れたときは位置が分からないので、同じ始め方でもう一度開く
        pending = if (lastDurationMs > 0) {
            PlayerOpenPlan(entry, PlayerStartAt.At(lastPositionMs), paused = true, fresh = true)
        } else {
            current.copy(paused = true, fresh = true)
        }
        started = false
        playback = PlaybackState(buffering = true)
    }

    // ---------- やめる ----------

    /** 理由を数秒見せてから、一覧へ戻る。 */
    private fun leaveWith(text: String) {
        loadJob?.cancel()
        stopController()
        keepScreenOn(false)
        closePanels()
        playback = PlaybackState()
        farewell = text
        farewellJob?.cancel()
        farewellJob = scope.launch {
            delay(NOTICE_MS)
            exit()
        }
    }

    /** 再生をやめて、一覧へ戻る。 */
    fun exit() {
        if (exited) return
        savePosition()
        exited = true
        cancelJobs()
        unwatchOutput()
        // 表示モードを元へ戻す処理が入っているので、必ず呼ぶ
        stopController()
        keepScreenOn(false)
        onExit(lastPlayedPath)
    }

    /** 画面が片づけられた（exit を通らずに外された場合も含む）。 */
    fun dispose() {
        if (!exited) {
            savePosition()
            exited = true
        }
        cancelJobs()
        unwatchOutput()
        stopController()
        keepScreenOn(false)
    }

    private fun cancelJobs() {
        loadJob?.cancel()
        barJob?.cancel()
        controlsJob?.cancel()
        noticeJob?.cancel()
        flashJob?.cancel()
        farewellJob?.cancel()
    }

    /** 再生の部品を止める（表示モードを変えていたら、元へ戻す指定が出る）。止めた時刻を、次の再生のために覚える。 */
    private fun stopController() {
        controller.stop()
        lastControllerStopMs = SystemClock.elapsedRealtime()
    }

    // ---------- テレビの電源や入力が切り替わった（仕様書 7.9 節） ----------

    /**
     * 画面が出ているあいだ、HDMI の出力（音声の出力先としての HDMI）が切れた知らせを受ける。
     * 端末は、テレビの電源を切っても動き続ける。そのまま再生を続けると、終わりまで進んで見終えた印が付き、
     * 連続再生なら残りのファイルも次々に進んでしまう。
     * 知らせが届くかは表示機器による（届かない機器では効かない）。
     */
    private fun watchOutput() {
        if (outputWatcher != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                // 登録した直後に届く「いまの状態」では動かない（音声を受けない表示機器は、はじめから「切れている」になる）
                if (isInitialStickyBroadcast) return
                if (intent.action != AudioManager.ACTION_HDMI_AUDIO_PLUG) return
                onOutputPlug(intent.getIntExtra(AudioManager.EXTRA_AUDIO_PLUG_STATE, 1) != 0)
            }
        }
        val filter = IntentFilter(AudioManager.ACTION_HDMI_AUDIO_PLUG)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // 受けるのはシステムの知らせだけ。ほかのアプリからは受けない
            activity.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            activity.registerReceiver(receiver, filter)
        }
        outputWatcher = receiver
    }

    private fun unwatchOutput() {
        outputLostJob?.cancel()
        outputLostJob = null
        val receiver = outputWatcher ?: return
        outputWatcher = null
        activity.unregisterReceiver(receiver)
    }

    private fun onOutputPlug(connected: Boolean) {
        outputLostJob?.cancel()
        outputLostJob = null
        if (connected || exited || inBackground) return
        // 表示モードの切り替えでも短いあいだ切れることがあるので、切れたままのときだけ止める
        outputLostJob = scope.launch {
            delay(OUTPUT_LOST_GRACE_MS)
            outputLostJob = null
            pauseForOutputLost()
        }
    }

    /** 一時停止して、位置を保存する。利用者が自分で再生を押すまで、再生を始めない。 */
    private fun pauseForOutputLost() {
        if (exited || inBackground || fault != null || farewell != null) return
        Log.i(TAG, "HDMI の出力が切れたので、一時停止する")
        when {
            // ここで呼ぶ playPause は、止めたあとの状態で onState を呼ぶ
            playback.playing -> controller.playPause()
            // 開いている途中・読み込み待ち: 再生が始まった所で止める（一時停止中の読み込み待ちなら、何も変わらない）
            !paused && !playback.ended -> pauseOnFirstPlay = true
        }
        savePosition()
        say("テレビへの出力が切れたので、一時停止しました")
    }

    /** 再生中だけ、画面を消さない指定を付ける（一時停止のまま放置したときは、端末のスクリーンセーバーにまかせる）。 */
    private fun keepScreenOn(on: Boolean) {
        if (on == screenKept) return
        screenKept = on
        if (on) {
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    // ---------- キー（仕様書 9.4 節） ----------

    /**
     * Fire TV のリモコンが送るキー: 決定 = DPAD_CENTER、十字 = DPAD_*、戻る = BACK、メニュー = MENU、
     * 再生/一時停止 = MEDIA_PLAY_PAUSE、巻き戻し = MEDIA_REWIND、早送り = MEDIA_FAST_FORWARD。
     * テレビのリモコン（HDMI-CEC）は、再生と一時停止を別のキー（MEDIA_PLAY、MEDIA_PAUSE）で送ることがある。
     *
     * @return この画面で受けたら true
     */
    fun onKey(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (code !in PLAYER_KEYS) return false
        if (exited) return true
        val confirm = isConfirm(code)
        if (event.action == KeyEvent.ACTION_UP) {
            // 画面を出ていく動き（戻る、エラーの表示のボタン）は、離したときに動かす。
            // 押したときに動かすと、離した合図が、戻った先の画面に届いてしまう
            if (code == KeyEvent.KEYCODE_BACK) {
                val fire = backPressed && !event.isCanceled
                backPressed = false
                if (fire) back()
            } else if (confirm) {
                val fire = confirmPressed && !event.isCanceled
                confirmPressed = false
                heldControl = null
                if (fire) confirmReleased()
            }
            return true
        }
        if (event.action != KeyEvent.ACTION_DOWN) return true
        val first = event.repeatCount == 0
        if (code == KeyEvent.KEYCODE_BACK) {
            if (first) backPressed = true
            return true
        }
        when {
            farewell != null || fault != null -> {
                if (confirm && first) confirmPressed = true
                if (fault != null) {
                    if (code == KeyEvent.KEYCODE_DPAD_LEFT) faultButton = 0
                    if (code == KeyEvent.KEYCODE_DPAD_RIGHT) faultButton = PLAYER_FAULT_BUTTONS.lastIndex
                }
            }

            menuOpen -> menuKey(code, first)
            listOpen -> listKey(code, first)
            else -> playKey(code, first, event.eventTime)
        }
        return true
    }

    private fun isConfirm(code: Int) =
        code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_NUMPAD_ENTER

    /** 戻る: メニューや一覧が出ていれば閉じる。操作のバーや表示が出ていれば消す。出ていなければ、再生をやめて一覧へ戻る。 */
    fun back() {
        when {
            exited -> Unit
            farewell != null || fault != null -> exit()
            menuOpen -> menuOpen = false
            listOpen -> listOpen = false
            controlsVisible || infoPinned || barVisible -> {
                infoPinned = false
                hideControls()
                hideBar()
            }

            else -> exit()
        }
    }

    /** 理由の表示・エラーの表示の上で、決定を押して離した。 */
    private fun confirmReleased() {
        when {
            farewell != null -> exit()
            fault != null -> if (faultButton == 0) retry() else exit()
            else -> Unit
        }
    }

    private fun retry() {
        autoAdvanced = false
        // 止まる前の位置が分かっていれば、そこから。サーバへの接続は作り直す（切れた接続を使い回さない）
        val plan = if (lastDurationMs > 0 && lastPositionMs > 0) {
            PlayerOpenPlan(entry, PlayerStartAt.At(lastPositionMs), paused = false, fresh = true)
        } else {
            current.copy(paused = false, fresh = true)
        }
        open(plan)
    }

    private fun playKey(code: Int, first: Boolean, eventTimeMs: Long) {
        val controls = controlsVisible
        // 操作のバーが出ているあいだは、どのキーでも、消すまでの時間を数え直す
        if (controls) keepControls()
        when (code) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> when {
                controls -> pressControl(first, eventTimeMs)
                // バーが出ていないとき: バーを出して ▶‖ を選ぶだけ（一時停止はしない）。
                // もう一度決定を押すと、選んでいる ▶‖ が押されて一時停止する（利用者の指摘: いきなり止まらないよう 2 段階に）
                first -> showControls()
            }

            // 操作のバーが出ているあいだ、左右はボタンを選ぶ（シークはしない）
            KeyEvent.KEYCODE_DPAD_LEFT ->
                if (controls) moveControl(-1, first, eventTimeMs) else stepSeek(stepBackMs, first, eventTimeMs)

            KeyEvent.KEYCODE_DPAD_RIGHT ->
                if (controls) moveControl(1, first, eventTimeMs) else stepSeek(stepForwardMs, first, eventTimeMs)

            KeyEvent.KEYCODE_DPAD_UP -> if (first) {
                if (infoPinned) {
                    infoPinned = false
                    // 操作のバーが出ているときは、再生の情報だけを消す（バーは残す）
                    if (!controls) hideBar()
                } else {
                    mediaInfo = controller.mediaInfo()
                    infoPinned = true
                    // 上キーでも、操作のバー（シークのボタン）を一緒に出す（利用者の指摘）
                    if (!controls) showControls()
                }
            }

            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_MENU -> if (first) openMenu()
            else -> mediaKey(code, first)
        }
    }

    // ---------- 操作のバー（仕様書 9.4 節） ----------

    /** 操作のバーのボタン（表示が使う）。前後のファイルがない側は、薄く出す。 */
    fun controlButtons(): List<PlayerControlButton> {
        val index = siblingIndex()
        return listOf(
            PlayerControlButton(PlayerControl.PREVIOUS, "前のファイル", dim = index <= 0),
            PlayerControlButton(PlayerControl.REWIND, "$backSeconds 秒戻る"),
            PlayerControlButton(PlayerControl.PLAY_PAUSE, if (paused) "再生" else "一時停止"),
            PlayerControlButton(PlayerControl.FORWARD, "$forwardSeconds 秒進む"),
            PlayerControlButton(PlayerControl.NEXT, "次のファイル", dim = index < 0 || index >= siblingFiles.lastIndex),
        )
    }

    /** 同じフォルダの並びの中での、いまのファイルの番号。並びの中にいなければ -1（「続きを見る」から開いたときなど）。 */
    private fun siblingIndex(): Int = siblingFiles.indexOfFirst { it.path == entry.path }

    /** 操作のバーを出して、中央の ▶‖ を選ぶ。 */
    private fun showControls() {
        controlIndex = PlayerControl.PLAY_PAUSE.ordinal
        heldControl = null
        controlsVisible = true
        // 位置の表示は、操作のバーの中に出る
        hideBar()
        keepControls()
    }

    /**
     * 操作のバーを消すまでの時間を、数え直す。
     * 時間が来たときに再生していなければ（一時停止中、読み込み待ち）、消さない。そのあと再生が始まった所で、
     * onState がもう一度これを呼ぶ。
     */
    private fun keepControls() {
        controlsJob?.cancel()
        controlsJob = scope.launch {
            delay(CONTROLS_MS)
            if (playback.playing) controlsVisible = false
        }
    }

    private fun hideControls() {
        controlsJob?.cancel()
        controlsVisible = false
    }

    /** 左右: ボタンの選択を移す（端で止まる）。押し続けたときの繰り返しは、左右のシークと同じ間隔にする。 */
    private fun moveControl(step: Int, first: Boolean, eventTimeMs: Long) {
        if (!first && eventTimeMs - lastRepeatMs < REPEAT_INTERVAL_MS) return
        lastRepeatMs = eventTimeMs
        controlIndex = (controlIndex + step).coerceIn(0, PlayerControl.entries.lastIndex)
    }

    /** 操作のバーの上で決定を押した: 選んでいるボタンを押す。◀◀・▶▶ は、押し続けると繰り返す。 */
    private fun pressControl(first: Boolean, eventTimeMs: Long) {
        val control = PlayerControl.entries.getOrNull(controlIndex) ?: return
        if (first) heldControl = control else if (heldControl != control) return
        when (control) {
            PlayerControl.PREVIOUS -> if (first) previousFile()
            PlayerControl.REWIND -> stepSeek(stepBackMs, first, eventTimeMs)
            PlayerControl.PLAY_PAUSE -> if (first) togglePlay()
            PlayerControl.FORWARD -> stepSeek(stepForwardMs, first, eventTimeMs)
            PlayerControl.NEXT -> if (first) nextFile()
        }
    }

    /** 「次のファイル」: 同じフォルダの並びで、いまのファイルの次へ移る。 */
    private fun nextFile() {
        val index = siblingIndex()
        val next = if (index < 0) null else siblingFiles.getOrNull(index + 1)
        if (next != null) switchFile(next) else say("次のファイルはありません")
    }

    /**
     * 「前のファイル」: 位置が先頭から PREVIOUS_RESTART_MS を超えていたら、いまのファイルの先頭へ戻る（ファイルは替えない）。
     * 以内なら、前のファイルへ移る。先頭へ戻った直後にもう一度押すと、前のファイルへ移る。
     *
     * 前のファイルがないとき（ボタンを薄く出しているとき。並びの先頭のファイル、並びの中にいないファイル）は、
     * 位置がどこでも、知らせを出すだけで位置は動かさない。効かないように見えるボタンで、見ていた位置を失わないため。
     */
    private fun previousFile() {
        val index = siblingIndex()
        val previous = if (index <= 0) null else siblingFiles[index - 1]
        if (previous == null) {
            say("前のファイルはありません")
            return
        }
        // まとめている途中のシークがあれば、その行き先で決める（先頭へ戻るシークを出した直後は、もう先頭にいるものとする）
        val position = if (playback.pendingSeekMs >= 0) playback.pendingSeekMs else playback.positionMs
        if (started && position > PREVIOUS_RESTART_MS) restartFile() else switchFile(previous)
    }

    /** いまのファイルの先頭へ戻る。 */
    private fun restartFile() {
        if (exited || endHandled || fault != null || farewell != null) return
        if (playback.seekable) {
            seek(SEEK_TO_START_MS)
            return
        }
        // シークできないファイルは、先頭から開き直す。一時停止していたら、開いたあとも一時停止で待つ
        val wasPaused = paused
        if (playback.playing) controller.playPause()
        autoAdvanced = false
        open(PlayerOpenPlan(entry, PlayerStartAt.At(0), paused = wasPaused, fresh = false))
        showPosition()
    }

    /** 再生/一時停止、巻き戻し、早送り。メニューが出ていても同じ動きをする。 */
    private fun mediaKey(code: Int, first: Boolean) {
        if (!first) return
        when (code) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> togglePlay()
            // 読み込み待ちのあいだは、再生するつもりなのか止めているのかを状態から見分けられないので、動かさない
            KeyEvent.KEYCODE_MEDIA_PLAY -> if (paused) togglePlay()
            KeyEvent.KEYCODE_MEDIA_PAUSE -> if (playback.playing) togglePlay()
            KeyEvent.KEYCODE_MEDIA_REWIND -> seek(-JUMP_MS)
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> seek(JUMP_MS)
        }
    }

    private fun togglePlay() {
        if (!started || playback.ended) return
        // 利用者が自分で操作したら、「開いたあと一時停止で待つ」はもう要らない
        pauseOnFirstPlay = false
        controller.playPause()
    }

    /** 左右。押し続けると繰り返す（間隔は REPEAT_INTERVAL_MS）。 */
    private fun stepSeek(deltaMs: Long, first: Boolean, eventTimeMs: Long) {
        if (!first && eventTimeMs - lastRepeatMs < REPEAT_INTERVAL_MS) return
        lastRepeatMs = eventTimeMs
        seek(deltaMs)
    }

    private fun seek(deltaMs: Long) {
        // シークできないファイルでも、シークバーは出す（できない旨がそこに出る）
        showPosition()
        if (!started) return
        // 続けて押した分をまとめて 1 回だけシークするのは、PlayerController の側（行き先は pendingSeekMs で届く）
        controller.seekBy(deltaMs)
    }

    /** 位置を見せる。操作のバーが出ていれば、それを残す（消すまでの時間を数え直す）。出ていなければ、位置の表示を数秒出す。 */
    private fun showPosition() {
        if (controlsVisible) keepControls() else showBar()
    }

    private fun showBar() {
        barVisible = true
        barJob?.cancel()
        barJob = scope.launch {
            delay(BAR_MS)
            barVisible = false
        }
    }

    private fun hideBar() {
        barJob?.cancel()
        barVisible = false
    }

    /** この画面からの知らせを、数秒だけ出す。 */
    private fun say(text: String) {
        notice = text
        noticeJob?.cancel()
        noticeJob = scope.launch {
            delay(NOTICE_MS)
            notice = null
        }
    }

    /** メニュー・ファイルの一覧・操作のバーを閉じる（止まったとき、一覧へ戻る前の理由を見せるとき）。 */
    private fun closePanels() {
        menuOpen = false
        listOpen = false
        hideControls()
    }

    // ---------- 再生中のメニュー ----------

    private fun openMenu() {
        // メニューを出すあいだ、操作のバーは消す
        hideControls()
        audioTracks = controller.audioTracks()
        // はじめは、いま選んでいる音声の行に置く（その上に「ファイルの一覧」の行があれば、その分を足す。
        // 上キー 1 回で「ファイルの一覧」に届く）
        menuIndex = fileRows().size + audioTracks.indexOfFirst { it.selected }.coerceAtLeast(0)
        menuOpen = true
    }

    /** 「ファイルの一覧」の行。同じフォルダのファイルが分からないとき（並びが空）は、行そのものを出さない。 */
    private fun fileRows(): List<PlayerMenuRow> {
        if (siblingFiles.isEmpty()) return emptyList()
        val index = siblingIndex()
        return listOf(
            PlayerMenuRow(
                label = "フォルダ内ファイル一覧",
                heading = "ファイル",
                detail = if (index >= 0) "${siblingFiles.size} 件のうち ${index + 1} 件目" else "${siblingFiles.size} 件",
                action = { openList() },
            ),
        )
    }

    /**
     * 別のファイルへ移る（操作のバーの「前のファイル」「次のファイル」、ファイルの一覧）。
     * いまの位置を保存して、そのファイルを先頭から開く（続きの位置があっても使わない。連続再生で次へ進むときと同じ）。
     */
    private fun switchFile(target: Entry) {
        // 最後まで再生した直後は、終わりの処理（見終えた印、連続再生）が次へ進める。ここで別のファイルを開くと、
        // その処理が、開いたばかりのファイルを相手に動いてしまう
        if (exited || endHandled || fault != null || farewell != null) return
        // open は、位置と長さを次のファイルのものに替える。その前に、いまのファイルの位置を保存する。
        // ただし、前後のファイルや一覧で移ってきて、ほとんど見ずに通り過ぎるだけのファイルは保存しない
        // （「次のファイル」を続けて押したとき、通り過ぎたファイルの「途中」や「見終えた」の印を、数秒の位置で上書きしないため）
        if (!(arrivedByMove && lastPositionMs < PASS_THROUGH_MS)) savePosition()
        menuOpen = false
        listOpen = false
        // 次のファイルの用意ができるまで、いまのファイルを止めておく（再生したままにすると、用意に失敗したとき、
        // 理由の表示の後ろで前のファイルが進み続ける）。再生の部品は止めない（表示モードを戻さずに、そのまま次を開く。
        // 連続再生と同じ）。ここで呼ぶ playPause は、止めたあとの状態で onState を呼ぶ
        if (playback.playing) controller.playPause()
        // 自分で選んだファイルなので、開けなければ理由と「やり直す」を出す（連続再生のように、一覧へは戻さない）
        autoAdvanced = false
        open(PlayerOpenPlan(target, PlayerStartAt.Beginning, paused = false, fresh = false))
        arrivedByMove = true
        // 移った先のファイル名を、短いあいだ出す
        flash = target.name
        flashJob?.cancel()
        flashJob = scope.launch {
            delay(FLASH_MS)
            flash = null
        }
        // 操作のバーから移ったときは、バーを出したままにする（選んでいるボタンもそのまま。続けて押せる）。
        // 一覧から移ったときは、位置の表示を数秒出す
        showPosition()
    }

    // ---------- ファイルの一覧（仕様書 9.4 節） ----------

    /** いちばん上に出す行の番号の上限（最後の行が、出す範囲のいちばん下に来るとき）。 */
    private val listTopMax: Int
        get() = (siblingFiles.size - PLAYER_FILE_LIST_ROWS).coerceAtLeast(0)

    /** ファイルの一覧を出す。はじめは再生中のファイルを選び、出す範囲の中ほどに置く。 */
    private fun openList() {
        if (siblingFiles.isEmpty()) return
        val index = siblingIndex().coerceAtLeast(0)
        listIndex = index
        listTop = (index - PLAYER_FILE_LIST_ROWS / 2).coerceIn(0, listTopMax)
        menuOpen = false
        listOpen = true
    }

    private fun listKey(code: Int, first: Boolean) {
        when (code) {
            KeyEvent.KEYCODE_DPAD_UP -> moveList(listIndex - 1)
            KeyEvent.KEYCODE_DPAD_DOWN -> moveList(listIndex + 1)
            // 早送り / 巻き戻しキー: 1 画面分を送る（ファイルを選ぶ画面の一覧と同じ）
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> pageList(1)
            KeyEvent.KEYCODE_MEDIA_REWIND -> pageList(-1)
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> if (first) {
                val target = siblingFiles.getOrNull(listIndex)
                // 再生中のファイルを選んだら、何もせずに閉じる
                if (target == null || target.path == entry.path) listOpen = false else switchFile(target)
            }

            KeyEvent.KEYCODE_MENU -> if (first) listOpen = false
            // 一覧が出ているあいだ、左右では動かさない（メニューと同じ）
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> Unit
            // 再生/一時停止キーは、いつもの動き（後ろの再生は続いている）
            else -> mediaKey(code, first)
        }
    }

    /** 上下: 選ぶ行を移す（端で止まる）。出す範囲から外れるときだけ、1 行ずつ送る。 */
    private fun moveList(target: Int) {
        val index = target.coerceIn(0, siblingFiles.lastIndex)
        listIndex = index
        listTop = when {
            index < listTop -> index
            index >= listTop + PLAYER_FILE_LIST_ROWS -> index - PLAYER_FILE_LIST_ROWS + 1
            else -> listTop
        }
    }

    /** 1 画面分を送る。選ぶ行は、画面の中の同じ高さに置く。 */
    private fun pageList(direction: Int) {
        val step = PLAYER_FILE_LIST_ROWS - 1
        val target = (listIndex + direction * step).coerceIn(0, siblingFiles.lastIndex)
        if (target == listIndex) return
        val rowsAbove = (listIndex - listTop).coerceIn(0, step)
        listIndex = target
        listTop = (target - rowsAbove).coerceIn(0, listTopMax)
    }

    /** メニューの行（表示と、決定キーの両方がこれを使う）。 */
    fun menuRows(): List<PlayerMenuRow> {
        val rows = ArrayList<PlayerMenuRow>()
        rows += fileRows()
        val tracks = audioTracks
        if (tracks.isEmpty()) {
            rows += PlayerMenuRow(
                label = if (started) "（音声はありません）" else "（読み込み中です）",
                heading = "音声",
                dim = true,
                action = {},
            )
        }
        tracks.forEachIndexed { index, track ->
            rows += PlayerMenuRow(
                label = track.label,
                heading = if (index == 0) "音声" else null,
                checked = track.selected,
                dim = !track.playable,
                action = { chooseAudio(track) },
            )
        }
        // 音量ブースト: 決定を押すたびに、オフ → +6dB → +12dB → オフ。ファイルごとに覚える。
        // 上限を超える分はリミッターが抑えるので、上げても音は割れない
        rows += PlayerMenuRow(
            label = "音量ブースト",
            value = if (boostDb == 0) "オフ" else "+${boostDb}dB",
            action = {
                val next = BOOST_STEPS[(BOOST_STEPS.indexOf(boostDb) + 1) % BOOST_STEPS.size]
                boostDb = next
                controller.boostDb = next
                val target = entry
                app.writeLater { app.boost.set(server.id, target.path, target.size, next) }
            },
        )
        rows += PlayerMenuRow(
            label = "再生情報",
            heading = "表示",
            value = if (infoPinned) "オン" else "オフ",
            action = {
                if (infoPinned) {
                    infoPinned = false
                    hideBar()
                } else {
                    mediaInfo = controller.mediaInfo()
                    infoPinned = true
                }
                // 再生の情報はメニューと同じ側に出るので、切り替えたらメニューを閉じて見えるようにする
                menuOpen = false
            },
        )
        rows += PlayerMenuRow(
            label = "診断表示",
            value = if (diagnosticsOn) "オン" else "オフ",
            action = {
                diagnosticsOn = !diagnosticsOn
                diagnosticsText = if (diagnosticsOn) controller.diagnostics() else ""
            },
        )
        return rows
    }

    private fun chooseAudio(track: AudioTrackInfo) {
        when {
            !track.playable -> say("この音声（${track.label}）は再生できません")
            track.selected -> Unit
            // 切り替わった結果（丸の印）は、次の取り直しで出る
            else -> controller.selectAudio(track.index)
        }
    }

    private fun menuKey(code: Int, first: Boolean) {
        val rows = menuRows()
        when (code) {
            KeyEvent.KEYCODE_DPAD_UP -> menuIndex = (menuIndex - 1).coerceIn(0, rows.lastIndex)
            KeyEvent.KEYCODE_DPAD_DOWN -> menuIndex = (menuIndex + 1).coerceIn(0, rows.lastIndex)
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER ->
                if (first) rows.getOrNull(menuIndex)?.action?.invoke()

            KeyEvent.KEYCODE_MENU -> if (first) menuOpen = false
            // メニューが出ているあいだ、左右では動かさない（行の選択と紛れるため）
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> Unit
            else -> mediaKey(code, first)
        }
    }

    /** 再生の情報の中身（仕様書 9.5 節）。 */
    fun infoRows(): List<Pair<String, String>> {
        val duration = playback.durationMs
        val length = when {
            duration > 0 -> playerClock(duration)
            started -> "分かりません"
            else -> "読み込み中です"
        }
        return listOf("ファイル" to entry.name, "長さ" to length) + mediaInfo
    }
}
