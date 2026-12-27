package io.github.ikutakanpani.netplayer.ui

import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.ikutakanpani.netplayer.AppServices
import io.github.ikutakanpani.netplayer.LastPlayed
import io.github.ikutakanpani.netplayer.Server
import io.github.ikutakanpani.netplayer.SourceException
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "NetPlayer.root"

/**
 * 積み重ねる画面。いちばん上の 1 つだけを出す。
 * 同じ種類の画面を出し直したときに前の状態が混ざらないよう、1 つずつ違う番号（id）を持つ。
 */
private sealed class AppScreen {
    val id: Int = nextScreenId++

    class Home : AppScreen()

    /** @param server null なら新しいサーバの追加 */
    class ServerEdit(val server: Server?) : AppScreen()

    /** @param focusPath 再生から戻ったとき、再生していたファイルの Entry.path */
    class Browser(val serverId: Long, val focusPath: String?) : AppScreen()

    class Settings : AppScreen()

    class Player(val request: PlayRequest) : AppScreen()
}

// 画面のスレッドだけで使う
private var nextScreenId = 0

/** ホームの「続きを見る」を開いている途中の状態。 */
private sealed interface ResumeOpenState {
    class Opening(val last: LastPlayed) : ResumeOpenState

    class Failed(val last: LastPlayed, val error: ErrorText) : ResumeOpenState
}

/**
 * 画面の切り替え。画面の積み重ねを、ここの状態として持つ（ライブラリは使わない）。
 *
 * 戻るキー: 各画面が自分の中の戻り（親フォルダへ、など）を受け、いちばん外まで戻ったら、ここで 1 つ前の画面へ戻す。
 * ホームでは何も受けないので、端末の既定の動き（アプリを終える）になる。
 */
@Composable
fun AppRoot(app: AppServices) {
    NetPlayerTheme {
        val stack = remember { mutableStateListOf<AppScreen>(AppScreen.Home()) }
        // 上に別の画面を重ねている間も、下の画面が覚えたもの（ホームのフォーカスの位置など）を残す
        val holder = rememberSaveableStateHolder()
        val scope = rememberCoroutineScope()
        val online by rememberNetworkOnline()
        var resumeState by remember { mutableStateOf<ResumeOpenState?>(null) }
        var resumeJob by remember { mutableStateOf<Job?>(null) }

        /** いちばん上が screen のときだけ、それを外す（戻るの合図が 2 回届いても、2 つ外さない）。 */
        fun pop(screen: AppScreen): Boolean {
            if (stack.size <= 1 || stack.last() !== screen) return false
            stack.removeAt(stack.lastIndex)
            holder.removeState(screen.id)
            return true
        }

        fun openResume(last: LastPlayed) {
            resumeJob?.cancel()
            resumeState = ResumeOpenState.Opening(last)
            resumeJob = scope.launch {
                try {
                    val request = withContext(Dispatchers.IO) { resumeRequest(app, last) }
                    resumeState = null
                    stack.add(AppScreen.Player(request))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // 開けないときは、理由を表示してホームに残る（仕様書 7.8 節）
                    Log.w(TAG, "「続きを見る」のファイルを開けなかった", e)
                    resumeState = ResumeOpenState.Failed(last, describeError(e, ErrorTarget.FILE))
                }
            }
        }

        fun cancelResume() {
            resumeJob?.cancel()
            resumeJob = null
            resumeState = null
        }

        val top = stack.last()
        Box(Modifier.fillMaxSize().background(Palette.Background)) {
            holder.SaveableStateProvider(top.id) {
                when (top) {
                    is AppScreen.Home -> HomeScreen(
                        app = app,
                        onOpenServer = { server -> stack.add(AppScreen.Browser(server.id, focusPath = null)) },
                        onEditServer = { server -> stack.add(AppScreen.ServerEdit(server)) },
                        onSettings = { stack.add(AppScreen.Settings()) },
                        onResume = { last -> openResume(last) },
                    )

                    is AppScreen.ServerEdit -> ServerEditScreen(app = app, server = top.server, onDone = { pop(top) })

                    is AppScreen.Settings -> SettingsScreen(app = app, onDone = { pop(top) })

                    is AppScreen.Browser -> {
                        // 並び順や「最後に開いていたフォルダ」は一覧の中で書き換わるので、出すたびに、いまの登録を読む
                        val server = remember(top) { app.servers.get(top.serverId) }
                        if (server == null) {
                            // 登録がなくなっていた（ふつうは起きない）。ホームへ戻る
                            LaunchedEffect(top) { pop(top) }
                        } else {
                            BrowserScreen(
                                app = app,
                                server = server,
                                focusPath = top.focusPath,
                                onPlay = { request -> if (stack.last() === top) stack.add(AppScreen.Player(request)) },
                                onExit = { pop(top) },
                            )
                        }
                    }

                    is AppScreen.Player -> PlayerScreen(
                        app = app,
                        request = top.request,
                        onExit = { lastPath ->
                            if (pop(top)) {
                                // 一覧から再生していたなら、再生していたファイルにフォーカスを戻して出し直す
                                // （連続再生で先へ進んでいれば、最後に再生していたファイル）
                                val below = stack.last()
                                if (below is AppScreen.Browser) {
                                    holder.removeState(below.id)
                                    stack[stack.lastIndex] = AppScreen.Browser(below.serverId, focusPath = lastPath)
                                }
                            }
                        },
                    )
                }
            }

            // ネットワークがつながっていないときは、その旨を出す。再生の画面には重ねない（再生の画面が自分で扱う）
            if (!online && top !is AppScreen.Player) {
                OfflineBanner(Modifier.align(Alignment.BottomCenter).padding(bottom = SafeVertical + 26.dp))
            }
        }

        when (val state = resumeState) {
            is ResumeOpenState.Opening -> AppDialog(onDismiss = { cancelResume() }, title = "続きを見る") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Spinner()
                    Spacer(Modifier.width(12.dp))
                    Label("開いています…", size = 18.sp)
                }
                Spacer(Modifier.height(6.dp))
                Label(state.last.name, size = 16.sp, color = Palette.TextDim, maxLines = 2)
                Spacer(Modifier.height(16.dp))
                val registry = remember { FocusRegistry<String>() }
                LaunchedEffect(Unit) { registry.requestWhenReady("cancel") }
                ActionButton("やめる", onClick = { cancelResume() }, modifier = registry.entry("cancel"))
            }

            is ResumeOpenState.Failed -> AppDialog(onDismiss = { cancelResume() }, title = "開けませんでした") {
                Label(state.last.name, size = 16.sp, color = Palette.TextDim, maxLines = 2)
                Spacer(Modifier.height(8.dp))
                Label(state.error.title, size = 18.sp, color = Palette.Error)
                if (state.error.hint != null) {
                    Spacer(Modifier.height(6.dp))
                    Label(state.error.hint, size = 16.sp, color = Palette.TextDim)
                }
                Spacer(Modifier.height(16.dp))
                val registry = remember { FocusRegistry<String>() }
                LaunchedEffect(Unit) { registry.requestWhenReady("retry") }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    ActionButton(
                        "やり直す",
                        onClick = {
                            // 切れた接続を使い回さないよう、捨てて作り直す
                            app.closeSource(state.last.serverId)
                            openResume(state.last)
                        },
                        modifier = registry.entry("retry"),
                    )
                    ActionButton("閉じる", onClick = { cancelResume() })
                }
            }

            null -> Unit
        }
    }
}

/**
 * 「続きを見る」のファイルを確かめて、再生の依頼を作る（画面のスレッドでは呼ばない）。
 * 同じフォルダの一覧を取るのは、ファイルがいまもあるかを確かめるためと、連続再生や再生中のメニューで
 * 前後のファイルへ移れるようにするため。
 */
private fun resumeRequest(app: AppServices, last: LastPlayed): PlayRequest {
    val server = app.servers.get(last.serverId)
        ?: throw SourceException(SourceException.Kind.NOT_FOUND, "サーバの登録がありません")
    val source = app.source(server)
    val folder = source.parentOf(last.path) ?: ""
    // 並びは、ファイル一覧の画面で見えるものと同じにする（隠しファイルの類は、設定がオフなら入れない）。開くファイルそのものは残す
    val visible = filterEntries(source.list(folder), showHidden = app.settings.showHidden, keepPath = last.path).entries
    val files = sortEntries(visible, server.sortByDate).filter { !it.isDirectory }
    // 大きさが変わっていたら別のファイルとして扱う取り決めだが、同じ場所にあるなら再生はする（続きの位置は使われず、先頭から）
    val entry = files.firstOrNull { it.path == last.path && it.size == last.size }
        ?: files.firstOrNull { it.path == last.path }
        ?: throw SourceException(SourceException.Kind.NOT_FOUND, "ファイルがありません")
    return PlayRequest(server = server, entry = entry, siblings = files, fromStart = false, forceResume = true)
}
