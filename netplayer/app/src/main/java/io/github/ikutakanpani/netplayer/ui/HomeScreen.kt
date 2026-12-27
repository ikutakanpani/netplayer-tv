package io.github.ikutakanpani.netplayer.ui

import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import io.github.ikutakanpani.netplayer.AppServices
import io.github.ikutakanpani.netplayer.LastPlayed
import io.github.ikutakanpani.netplayer.Server
import io.github.ikutakanpani.netplayer.ServerType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val KEY_RESUME = "resume"
private const val KEY_ADD = "add"
private const val KEY_TAB_NETWORK = "tab:network"
private const val KEY_TAB_SETTINGS = "tab:settings"

private fun serverKey(id: Long) = "server:$id"
private fun infoKey(id: Long) = "info:$id"
private fun tabKey(tab: MainTab) = if (tab == MainTab.NETWORK) KEY_TAB_NETWORK else KEY_TAB_SETTINGS

/** ホームに出すもの（保存から読んだもの）。 */
private class HomeContents(val servers: List<Server>, val last: LastPlayed?)

/**
 * 起動時の画面（仕様書 9.2 節）。利用者の指定で、nPlayer の起動時の画面の骨組みにならう:
 * 上の帯に「ネットワーク」と「＋」（サーバを追加）、中にサーバの一覧（印・名前・種類、右に編集の「i」）、下にタブ（ネットワーク / 設定）。
 * 最後に見ていたファイルがあれば、一覧の上に「続きを見る」（利用者の指定で残した）。操作の説明の行は出さない。
 * 戻るキーは受けない（アプリを終える。端末の既定の動き）。
 *
 * @param onEditServer null は新しいサーバの追加
 */
@Composable
fun HomeScreen(
    app: AppServices,
    onOpenServer: (Server) -> Unit,
    onEditServer: (Server?) -> Unit,
    onSettings: () -> Unit,
    onResume: (LastPlayed) -> Unit,
) {
    var data by remember { mutableStateOf<HomeContents?>(null) }
    // ほかの画面から戻ってきたとき、出ていく前の項目にフォーカスを戻す（画面を出し直しても残るように覚える）
    var focusKey by rememberSaveable { mutableStateOf("") }
    val registry = remember { FocusRegistry<String>() }
    // はじめのフォーカスを置き終えたか。それまでは、端末が勝手に当てたフォーカス（組み立ての順で最初の「＋」）を覚えない
    var placed by remember { mutableStateOf(false) }

    /** フォーカスが移った項目を覚える（戻ってきたときに、そこへ戻す）。 */
    fun noteFocus(key: String) {
        if (placed) focusKey = key
    }

    LaunchedEffect(Unit) {
        // はじめの 1 回はファイルを読むので、画面のスレッドでは読まない
        val loaded = withContext(Dispatchers.IO) {
            val servers = app.servers.all()
            // 「続きを見る」は、登録の残っているサーバのものだけ出す
            val last = app.resume.last()?.takeIf { last -> servers.any { it.id == last.serverId } }
            HomeContents(servers, last)
        }
        data = loaded
        // はじめのフォーカスの候補（上から順）。サーバが 1 つもなければ「＋」
        val keys = buildList {
            if (loaded.last != null) add(KEY_RESUME)
            loaded.servers.forEach { add(serverKey(it.id)) }
            add(KEY_ADD)
        }
        val known = keys + loaded.servers.map { infoKey(it.id) } + listOf(KEY_TAB_NETWORK, KEY_TAB_SETTINGS)
        // 覚えていた項目がなくなっていたら（サーバを削除した、など）、先頭へ
        registry.requestWhenReady(if (focusKey in known) focusKey else keys.first())
        placed = true
    }

    // 上下左右の行き先のうち、端末の既定の探し方では素直に移らない所だけ、自分で決める
    val firstKey = data?.let { loaded ->
        if (loaded.last != null) KEY_RESUME else loaded.servers.firstOrNull()?.let { serverKey(it.id) }
    }

    TabFrame(
        tab = MainTab.NETWORK,
        onTab = { if (it == MainTab.SETTINGS) onSettings() },
        tabModifier = { registry.entry(tabKey(it)) },
        onTabFocus = { noteFocus(tabKey(it)) },
        action = {
            FocusRow(
                onClick = { onEditServer(null) },
                onFocus = { noteFocus(KEY_ADD) },
                modifier = registry.entry(KEY_ADD)
                    // 下キー: 一覧のいちばん上へ（既定の探し方だと、真下にある右端の「i」へ移る）。左右は使わない
                    .onPreviewKeyEvent { event ->
                        when (event.key) {
                            Key.DirectionDown -> {
                                if (event.type == KeyEventType.KeyDown && firstKey != null) registry.request(firstKey)
                                firstKey != null
                            }
                            Key.DirectionLeft, Key.DirectionRight -> true
                            else -> false
                        }
                    }
                    .size(44.dp),
                minHeight = 44.dp,
                padding = PaddingValues(0.dp),
            ) {
                Box(Modifier.weight(1f), contentAlignment = Alignment.Center) { PlusGlyph(LocalTones.current.accent) }
            }
        },
    ) {
        // 読み終えるまでは、枠だけを出す（数十ミリ秒）
        val loaded = data
        if (loaded != null) Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())) {
            val last = loaded.last
            if (last != null) {
                val serverName = loaded.servers.firstOrNull { it.id == last.serverId }?.name.orEmpty()
                FocusRow(
                    onClick = { onResume(last) },
                    onFocus = { noteFocus(KEY_RESUME) },
                    modifier = registry.entry(KEY_RESUME)
                        // 左右は使わない（既定の探し方だと、右キーで上の「＋」へ移る）
                        .onPreviewKeyEvent { it.key == Key.DirectionLeft || it.key == Key.DirectionRight }
                        .fillMaxWidth(),
                    minHeight = 60.dp,
                    outlined = true,
                ) { focused ->
                    Column(Modifier.weight(1f)) {
                        Label("続きを見る", size = 14.sp, color = LocalTones.current.accent, weight = FontWeight.Bold, maxLines = 1)
                        Text(
                            text = last.name,
                            modifier = if (focused) Modifier.basicMarquee(iterations = Int.MAX_VALUE, initialDelayMillis = 800) else Modifier,
                            fontSize = 20.sp,
                            maxLines = 1,
                            softWrap = false,
                            overflow = if (focused) TextOverflow.Clip else TextOverflow.Ellipsis,
                        )
                        Label(
                            "$serverName ・ ${formatPosition(last.positionMs)} のあたりから",
                            size = 14.sp,
                            color = LocalTones.current.dim,
                            maxLines = 1,
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
            }

            if (loaded.servers.isEmpty()) {
                Label(
                    "サーバがありません。右上の ＋ で追加します。",
                    Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    size = 16.sp,
                    color = Palette.TextDim,
                )
            }
            loaded.servers.forEach { server ->
                key(server.id) {
                    val itemKey = serverKey(server.id)
                    val editKey = infoKey(server.id)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        FocusRow(
                            onClick = { onOpenServer(server) },
                            // メニューキーか決定の長押しでも編集（右の「i」と同じ）
                            onLongClick = { onEditServer(server) },
                            onFocus = { noteFocus(itemKey) },
                            modifier = registry.entry(itemKey)
                                // 右キー: この行の「i」へ。左は使わない
                                .onPreviewKeyEvent { event ->
                                    when (event.key) {
                                        Key.DirectionRight -> {
                                            if (event.type == KeyEventType.KeyDown) registry.request(editKey)
                                            true
                                        }
                                        Key.DirectionLeft -> true
                                        else -> false
                                    }
                                }
                                .weight(1f),
                            minHeight = 60.dp,
                        ) { focused ->
                            val tones = LocalTones.current
                            // 印の中の点は、行の地の色で抜く
                            ServerGlyph(tones.accent, if (focused) Palette.Focus else Palette.Background)
                            Spacer(Modifier.width(16.dp))
                            Column(Modifier.weight(1f)) {
                                Label(server.name.ifEmpty { server.host }, size = 20.sp, maxLines = 1)
                                Row {
                                    Label(typeLabel(server), size = 14.sp, color = tones.accent, maxLines = 1)
                                    Spacer(Modifier.width(10.dp))
                                    Label(describeServer(server), Modifier.weight(1f), size = 14.sp, color = tones.dim, maxLines = 1)
                                }
                            }
                        }
                        Spacer(Modifier.width(6.dp))
                        // 「i」: サーバの編集（行から右キーで移る）
                        FocusRow(
                            onClick = { onEditServer(server) },
                            onFocus = { noteFocus(editKey) },
                            modifier = registry.entry(editKey)
                                // 左キー: この行へ戻る。右は使わない。上下は、行と同じ動き（上下の行へ移る）
                                .onPreviewKeyEvent { event ->
                                    val index = loaded.servers.indexOfFirst { it.id == server.id }
                                    val target = when (event.key) {
                                        Key.DirectionLeft -> itemKey
                                        Key.DirectionRight -> return@onPreviewKeyEvent true
                                        Key.DirectionUp -> when {
                                            index > 0 -> serverKey(loaded.servers[index - 1].id)
                                            loaded.last != null -> KEY_RESUME
                                            else -> KEY_ADD
                                        }
                                        Key.DirectionDown -> loaded.servers.getOrNull(index + 1)?.let { serverKey(it.id) } ?: KEY_TAB_NETWORK
                                        else -> return@onPreviewKeyEvent false
                                    }
                                    if (event.type == KeyEventType.KeyDown) registry.request(target)
                                    true
                                }
                                .size(44.dp),
                            minHeight = 44.dp,
                            padding = PaddingValues(0.dp),
                        ) {
                            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) { InfoGlyph(LocalTones.current.accent) }
                        }
                        Spacer(Modifier.width(8.dp))
                        ChevronGlyph(Palette.TextDim)
                        Spacer(Modifier.width(4.dp))
                    }
                }
            }
        }
    }
}

/** サーバの行の 2 行目の先頭（種類）。 */
private fun typeLabel(server: Server): String = if (server.type == ServerType.SMB) "SMB" else "WebDAV"

/** サーバの行の 2 行目の続き（接続先。資格情報は出さない）。 */
private fun describeServer(server: Server): String {
    val port = if (server.port != 0) ":${server.port}" else ""
    return when (server.type) {
        ServerType.SMB -> {
            val place = listOf(server.share, server.basePath).filter { it.isNotEmpty() }.joinToString("/")
            "${server.host}$port" + if (place.isEmpty()) "" else "/$place"
        }

        ServerType.WEBDAV -> {
            val scheme = if (server.https) "https" else "http"
            "$scheme://${server.host}$port/${server.basePath}"
        }
    }
}
