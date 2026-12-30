package io.github.ikutakanpani.netplayer.ui

import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import io.github.ikutakanpani.netplayer.AppServices
import io.github.ikutakanpani.netplayer.Entry
import io.github.ikutakanpani.netplayer.FolderListing
import io.github.ikutakanpani.netplayer.ResumeMark
import io.github.ikutakanpani.netplayer.Server
import io.github.ikutakanpani.netplayer.SourceException
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "NetPlayer.browser"

/** 一覧の 1 行の高さ。そろえておくと、1 画面分の送りが行の数で数えられる。 */
private val EntryRowHeight = 44.dp

/** 一覧の行の、右の欄の幅（どちらも右寄せ。名前との間も、この幅に含む）。大きさは「781.9 MB」、更新日時は「2020/11/22 22:12」が入る幅。 */
private val EntrySizeWidth = 80.dp
private val EntryDateWidth = 132.dp

/** 一覧の行の中の余白。更新日時を右の端へ寄せるので、右はほかの行（16dp）より狭い。 */
private val EntryRowPadding = PaddingValues(start = 16.dp, end = 10.dp, top = 6.dp, bottom = 6.dp)

/** フォーカスを当てる行の上に見せておく行の数（前後が見えるように、いちばん上には置かない）。 */
private const val ROWS_ABOVE = 3

/** 一覧が空のときに出す行の、フォーカスの台帳での名前（行の番号は 0 以上なので重ならない）。 */
private const val EMPTY_ROW = -1

/** どのフォルダを開くかの指示。新しく作るたびに、取得をやり直す。 */
private class BrowserNav(
    /** 開くフォルダ。null なら、focus の親（focus もなければ、最後に開いていたフォルダ）。 */
    val path: String?,
    /** 一覧を出したときにフォーカスを当てる Entry.path。なければ先頭。 */
    val focus: String?,
    /** 取得済みの一覧。あれば、サーバへ取りに行かずにこれを出す。 */
    val ready: FolderListing? = null,
    /**
     * いままで出していた一覧（子フォルダへ入ろうとしているときは親の一覧、親フォルダへ戻ろうとしているときは子の一覧）。
     * 取得中や失敗のときに、戻るキーで戻る先。
     */
    val back: FolderListing? = null,
    /** back の一覧へ戻ったときにフォーカスを当てる Entry.path（フォーカスがあった行）。なければ先頭。 */
    val backFocus: String? = null,
    /** 親フォルダへ戻ろうとしている（back は、いままでいた子の一覧）。 */
    val up: Boolean = false,
    /** 一覧の控えを使わずに、サーバから取り直す（やり直しのとき）。 */
    val force: Boolean = false,
)

private sealed interface BrowserView {
    data object Loading : BrowserView

    /** @param atTop 失敗したのが最上位のフォルダか（そうでなければ「最上位を開く」を出す） */
    class Failed(val error: ErrorText, val atTop: Boolean) : BrowserView

    /** @param focus フォーカスを当てる Entry.path。なければ先頭 */
    class Shown(val listing: FolderListing, val sorted: List<Entry>, val byDate: Boolean, val focus: String?) : BrowserView
}

/** メニューを開いている相手。entry が null なら、フォルダそのもの（一覧が空のとき）。 */
private class EntryMenuTarget(val entry: Entry?)

/** 一覧の取得の失敗。最上位での失敗かどうかを、元の例外に添えて運ぶ。 */
private class ListLoadFailure(val atTop: Boolean, cause: Exception) : Exception(cause)

/**
 * ファイル一覧（仕様書 9.3 節）。
 *
 * @param focusPath 再生から戻ったとき、再生していたファイルの Entry.path。そのフォルダを開き、そのファイルにフォーカスを置く。
 *   null なら、サーバごとに覚えた「最後に開いていたフォルダ」から始める
 * @param onExit 最上位で戻るキーを押した（ホームへ戻る）
 */
@Composable
fun BrowserScreen(
    app: AppServices,
    server: Server,
    focusPath: String?,
    onPlay: (PlayRequest) -> Unit,
    onExit: () -> Unit,
) {
    // 並び順と「最後に開いていたフォルダ」を書き換えるので、いまの登録をここで持つ
    var current by remember { mutableStateOf(server) }
    var nav by remember {
        // 再生から戻ったときは、出していた一覧の控えがあればそれを出す（取り直すと、戻るたびに待たされる）
        val kept = app.lastListing?.takeIf { listing ->
            focusPath != null && listing.serverId == server.id && listing.entries.any { it.path == focusPath }
        }
        mutableStateOf(BrowserNav(path = kept?.path, focus = focusPath, ready = kept))
    }
    var view by remember { mutableStateOf<BrowserView>(BrowserView.Loading) }
    var marks by remember { mutableStateOf<Map<String, ResumeMark>>(emptyMap()) }
    var position by remember { mutableIntStateOf(0) }
    val online by rememberNetworkOnline()
    val scope = rememberCoroutineScope()

    /** 登録の書き換え（並び順、最後に開いていたフォルダ）を覚える。保存は裏で行う。 */
    fun updateServer(changed: Server) {
        current = changed
        app.saveServerLater(changed)
    }

    // 一覧を取って出す。nav を作り直すたびに動く（前の取得は取り消される。サーバとのやり取りそのものは
    // 途中で止めず、終わってから結果を捨てる。割り込んで止めると、使い回す接続が壊れる）
    LaunchedEffect(nav) {
        val target = nav
        val startedWith = current
        try {
            /** 一覧を並べ替えて出す。 */
            suspend fun show(listing: FolderListing, focus: String?) {
                // 数千件の並べ替えは、画面のスレッドでは行わない
                val byDate = current.sortByDate
                val sorted = withContext(Dispatchers.Default) { sortEntries(listing.entries, byDate) }
                marks = withContext(Dispatchers.IO) { app.resume.marks(server.id) }
                app.lastListing = listing
                position = 0
                view = BrowserView.Shown(listing, sorted, byDate, focus)
                // 次にこのサーバを開いたとき、ここから始める
                if (current.lastPath != listing.path) updateServer(current.copy(lastPath = listing.path))
            }

            // 前に取った一覧の控えがあれば、まずそれを出す（応答の遅いサーバで、開くたびに待たない。仕様書 9.3 節）。
            // 開くフォルダが決まっているときだけ（再生から戻ったときは、出していた一覧の控え ready を使う）
            val cachedPath = target.path ?: if (target.focus == null) startedWith.lastPath else null
            val cached = if (target.ready == null && !target.force && cachedPath != null) {
                withContext(Dispatchers.IO) { app.listings.get(server.id, cachedPath, app.settings.showHidden) }
            } else {
                null
            }
            val listing = target.ready ?: cached ?: run {
                view = BrowserView.Loading
                withContext(Dispatchers.IO) { load(app, startedWith, target) }
            }
            show(listing, target.focus)
            if (cached != null) {
                // 控えを出したあと、裏で取り直す。変わっていたら差し替える（フォーカスは、いまの行に残す）
                val fresh = try {
                    withContext(Dispatchers.IO) { load(app, startedWith, BrowserNav(path = cached.path, focus = null)) }
                } catch (e: ListLoadFailure) {
                    val gone = (e.cause as? SourceException)?.kind.let {
                        it == SourceException.Kind.NOT_FOUND || it == SourceException.Kind.DENIED
                    }
                    if (gone) {
                        // フォルダがなくなっていた。控えを捨てて、最上位から始める
                        withContext(Dispatchers.IO) { app.listings.remove(server.id, cached.path, app.settings.showHidden) }
                        if (cached.path.isNotEmpty()) {
                            nav = BrowserNav(path = "", focus = null, force = true)
                            return@LaunchedEffect
                        }
                    }
                    throw e
                }
                if (fresh.entries != cached.entries || fresh.hiddenOmitted != cached.hiddenOmitted) {
                    val focused = (view as? BrowserView.Shown)?.sorted?.getOrNull(position)?.path
                    show(fresh, focused)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ListLoadFailure) {
            Log.w(TAG, "一覧を取れなかった", e.cause)
            view = BrowserView.Failed(describeError(e.cause ?: e, ErrorTarget.FOLDER), e.atTop)
        }
    }

    fun retry(fromTop: Boolean = false) {
        // 切れた接続を使い回さないよう、捨てて作り直す
        app.closeSource(server.id)
        nav = if (fromTop) {
            BrowserNav(path = "", focus = null, force = true)
        } else {
            BrowserNav(nav.path, nav.focus, back = nav.back, backFocus = nav.backFocus, up = nav.up, force = true)
        }
    }

    // ネットワークがつながっていない間に失敗していたら、つながったときに自動でやり直す（仕様書 7.9 節）
    var wasOnline by remember { mutableStateOf(online) }
    LaunchedEffect(online) {
        if (online && !wasOnline && view is BrowserView.Failed) retry()
        wasOnline = online
    }

    // 戻るキー: 親フォルダ →（SMB で共有を決めていなければ）共有の一覧 → ホーム。
    // 親がどこかは FileSource が決める（共有の一覧も、最上位のフォルダの「親」として返ってくる）
    BackHandler {
        val shown = view as? BrowserView.Shown
        val parent = shown?.listing?.parent
        val back = nav.back
        // 親フォルダを開けなかったときは、子の一覧へ戻さずにホームへ出る
        // （子へ戻すと、戻るキーが「子 → 開けない親 → 子」をくり返し、ホームへ出られなくなる）
        val upFailed = nav.up && view is BrowserView.Failed
        when {
            // 親へ戻ったら、いままでいたフォルダにフォーカスを置く。
            // 親の取得中にもう一度戻るキーを押したとき（中止）は、いまの一覧の、いまの行へ戻す
            shown != null && parent != null -> nav = BrowserNav(
                path = parent,
                focus = shown.listing.path,
                back = shown.listing,
                backFocus = shown.sorted.getOrNull(position)?.path,
                up = true,
            )
            shown != null -> onExit()
            // 子フォルダの取得中や失敗のとき、親フォルダの取得中: 取り直さずに、出していた一覧へ戻る
            back != null && !upFailed -> nav = BrowserNav(path = back.path, focus = nav.backFocus, ready = back)
            else -> onExit()
        }
    }

    fun play(shown: BrowserView.Shown, entry: Entry, fromStart: Boolean, forceResume: Boolean) {
        onPlay(
            PlayRequest(
                server = current,
                entry = entry,
                siblings = shown.sorted.filter { !it.isDirectory },
                fromStart = fromStart,
                forceResume = forceResume,
            ),
        )
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(Palette.Background)
            .padding(horizontal = SafeHorizontal, vertical = SafeVertical),
    ) {
        val shown = view as? BrowserView.Shown
        Header(
            serverName = current.name,
            place = shown?.listing?.display,
            byDate = current.sortByDate,
            position = if (shown != null && shown.sorted.isNotEmpty()) "${position + 1} / ${shown.sorted.size}" else null,
        )
        Spacer(Modifier.height(8.dp))
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when (val v = view) {
                BrowserView.Loading -> LoadingPane(Modifier.fillMaxSize())

                is BrowserView.Failed -> ErrorPane(
                    error = v.error,
                    actions = buildList {
                        add(MenuItem("やり直す") { retry() })
                        // 最後に開いていたフォルダが開けなくなったとき、そこから出られるようにする。
                        // 親フォルダへ戻ろうとして開けなかったときも出す（戻るキーはホームへ出る）
                        if (!v.atTop && (nav.back == null || nav.up)) add(MenuItem("最上位のフォルダを開く") { retry(fromTop = true) })
                    },
                    modifier = Modifier.fillMaxSize(),
                )

                // 一覧が替わるたびに、送りの位置とフォーカスを作り直す
                is BrowserView.Shown -> key(v) {
                    EntryList(
                        shown = v,
                        marks = marks,
                        markKey = { app.resume.key(it.path, it.size) },
                        onOpen = { entry ->
                            if (entry.isDirectory) {
                                nav = BrowserNav(path = entry.path, focus = null, back = v.listing, backFocus = entry.path)
                            } else {
                                play(v, entry, fromStart = false, forceResume = false)
                            }
                        },
                        onPlay = { entry, fromStart, forceResume -> play(v, entry, fromStart, forceResume) },
                        onClearMark = { entry ->
                            scope.launch {
                                marks = withContext(Dispatchers.IO) {
                                    app.resume.clear(server.id, entry.path, entry.size)
                                    app.resume.marks(server.id)
                                }
                            }
                        },
                        onToggleSort = { focus ->
                            val changed = current.copy(sortByDate = !current.sortByDate)
                            updateServer(changed)
                            scope.launch {
                                val sorted = withContext(Dispatchers.Default) { sortEntries(v.listing.entries, changed.sortByDate) }
                                // 並べ替えている間に別のフォルダへ移っていたら、出さない
                                if (view === v) view = BrowserView.Shown(v.listing, sorted, changed.sortByDate, focus)
                            }
                        },
                        onPosition = { position = it },
                    )
                }
            }
        }
        // 下に操作の説明の行は置かない（その分を一覧に使う。ほかの画面にはある）
    }
}

/** フォルダの中身を取る（画面のスレッドでは呼ばない）。 */
private fun load(app: AppServices, server: Server, nav: BrowserNav): FolderListing {
    var atTop = true
    try {
        val source = app.source(server)
        var path = nav.path ?: nav.focus?.let { source.parentOf(it) ?: "" } ?: server.lastPath
        atTop = path.isEmpty()
        val raw = try {
            source.list(path)
        } catch (e: SourceException) {
            // 「最後に開いていたフォルダ」から始めようとして、なくなっていた・開けなくなっていたときは、最上位から始める
            // （サーバの側でフォルダを消したり、名前を変えたりすると起きる）
            val gone = e.kind == SourceException.Kind.NOT_FOUND || e.kind == SourceException.Kind.DENIED
            if (nav.path != null || nav.focus != null || path.isEmpty() || !gone) throw e
            Log.w(TAG, "最後に開いていたフォルダを開けないので、最上位から始める", e)
            path = ""
            atTop = true
            source.list(path)
        }
        // 隠しファイルの類は、設定「隠しファイルを表示する」がオフなら出さない（件数も、出すものだけで数える）。
        // 共有の一覧には当たらない（SmbSource は、共有には hidden を付けない。隠し共有は SmbSource が外している）
        val filtered = filterEntries(raw, showHidden = app.settings.showHidden)
        val listing = FolderListing(
            serverId = server.id,
            path = path,
            display = source.displayPath(path),
            parent = source.parentOf(path),
            entries = filtered.entries,
            hiddenOmitted = filtered.hiddenOmitted,
        )
        // 次に開くときのために、控えておく（この取得の結果を待つ画面が、もうなくなっていても控える）
        app.listings.put(listing, app.settings.showHidden)
        return listing
    } catch (e: Exception) {
        // 理由ごとの文言にして画面に出す（握りつぶさない）。FileSource の取り決めの外の例外も、ここで受けて見せる
        throw ListLoadFailure(atTop, e)
    }
}

@Composable
private fun Header(serverName: String, place: String?, byDate: Boolean, position: String?) {
    Row(verticalAlignment = Alignment.Bottom) {
        Column(Modifier.weight(1f)) {
            Label(serverName, size = 14.sp, color = Palette.TextDim, maxLines = 1)
            // いまの場所。最上位は表示が空のことがあるので、そのときは「最上位」と出す
            Label(place?.ifEmpty { "最上位" } ?: "", size = 22.sp, maxLines = 1)
        }
        Spacer(Modifier.width(16.dp))
        Column(horizontalAlignment = Alignment.End) {
            Label(if (byDate) "更新日時の新しい順" else "名前の順", size = 14.sp, color = Palette.TextDim, maxLines = 1)
            Label(position ?: "", size = 16.sp, color = Palette.TextDim, maxLines = 1)
        }
    }
}

/** 取得中の印。すぐ終わる取得でちらつかないよう、少し待ってから出す。 */
@Composable
private fun LoadingPane(modifier: Modifier = Modifier) {
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(300)
        visible = true
    }
    if (visible) {
        Column(modifier, verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
            Spinner()
            Spacer(Modifier.height(12.dp))
            Label("読み込んでいます…", size = 16.sp, color = Palette.TextDim)
            Label("戻るキーで中止できます", size = 14.sp, color = Palette.TextDim)
        }
    }
}

/**
 * フォルダの中身の一覧。画面に見えている行だけを組み立てるので、数千件でも固まらない。
 *
 * @param onOpen 決定を押した（フォルダなら開く、ファイルなら再生）
 * @param onToggleSort 引数は、並べ替えたあとにフォーカスを当てる Entry.path
 * @param onPosition フォーカスのある行の番号が変わった
 */
@Composable
private fun EntryList(
    shown: BrowserView.Shown,
    marks: Map<String, ResumeMark>,
    markKey: (Entry) -> String,
    onOpen: (Entry) -> Unit,
    onPlay: (entry: Entry, fromStart: Boolean, forceResume: Boolean) -> Unit,
    onClearMark: (Entry) -> Unit,
    onToggleSort: (focus: String?) -> Unit,
    onPosition: (Int) -> Unit,
) {
    val entries = shown.sorted
    val initialIndex = remember {
        val wanted = shown.focus
        if (wanted == null) 0 else entries.indexOfFirst { it.path == wanted }.coerceAtLeast(0)
    }
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = (initialIndex - ROWS_ABOVE).coerceAtLeast(0))
    val registry = remember { FocusRegistry<Int>() }
    val scope = rememberCoroutineScope()
    var focusedIndex by remember { mutableIntStateOf(initialIndex) }
    var moveJob by remember { mutableStateOf<Job?>(null) }

    var menu by remember { mutableStateOf<EntryMenuTarget?>(null) }
    var menuWasOpen by remember { mutableStateOf(false) }

    fun focusKey(): Int = if (entries.isEmpty()) EMPTY_ROW else focusedIndex.coerceIn(0, entries.lastIndex)

    // 一覧を出したら、目当ての行（なければ先頭）にフォーカスを当てる
    LaunchedEffect(Unit) {
        onPosition(focusKey().coerceAtLeast(0))
        if (!registry.requestWhenReady(focusKey())) Log.w(TAG, "一覧の行にフォーカスを当てられなかった")
    }

    // メニューを閉じたら、開く前の行にフォーカスを戻す
    LaunchedEffect(menu) {
        if (menu != null) {
            menuWasOpen = true
        } else if (menuWasOpen) {
            menuWasOpen = false
            registry.requestWhenReady(focusKey())
        }
    }

    /** 早送り・巻き戻しキー: 1 画面分を送る。フォーカスは画面の中の同じ高さに置く。 */
    fun page(direction: Int) {
        if (entries.isEmpty()) return
        val step = (listState.layoutInfo.visibleItemsInfo.size - 1).coerceAtLeast(1)
        val target = (focusedIndex + direction * step).coerceIn(0, entries.lastIndex)
        if (target == focusedIndex) return
        val rowsAbove = (focusedIndex - listState.firstVisibleItemIndex).coerceIn(0, step)
        // キーを押し続けたとき、次の送りがここから数えるよう、先に進めておく
        focusedIndex = target
        onPosition(target)
        moveJob?.cancel()
        moveJob = scope.launch {
            listState.scrollToItem((target - rowsAbove).coerceAtLeast(0))
            if (!registry.requestWhenReady(target)) Log.w(TAG, "送った先の行にフォーカスを当てられなかった")
        }
    }

    if (entries.isEmpty()) {
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
            // 行を 1 つ置いておく（フォーカスの置き場。メニューキーで並び順を変えられる）
            FocusRow(
                onClick = { menu = EntryMenuTarget(null) },
                onLongClick = { menu = EntryMenuTarget(null) },
                modifier = registry.entry(EMPTY_ROW),
            ) {
                Label("このフォルダには、再生できるファイルがありません", size = 18.sp)
            }
            Spacer(Modifier.height(8.dp))
            Label("出すのは、フォルダと、拡張子が $PLAYABLE_EXTENSIONS_TEXT のファイルです", size = 14.sp, color = Palette.TextDim)
            val omitted = shown.listing.hiddenOmitted
            if (omitted > 0) {
                // 何もないように見えるが、出していないものがある。出し方を伝える
                Label(
                    "隠しファイル・隠しフォルダが $omitted 件あります（設定の「隠しファイルを表示する」をオンにすると出ます）",
                    size = 14.sp,
                    color = Palette.TextDim,
                )
            }
        }
    } else {
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .onPreviewKeyEvent { event ->
                    when (event.key) {
                        Key.MediaFastForward -> {
                            if (event.type == KeyEventType.KeyDown) page(1)
                            true
                        }

                        Key.MediaRewind -> {
                            if (event.type == KeyEventType.KeyDown) page(-1)
                            true
                        }

                        Key.MediaPlayPause -> {
                            // 再生/一時停止キーでも、ファイルを再生できる
                            val entry = entries.getOrNull(focusedIndex)
                            if (entry == null || entry.isDirectory) {
                                false
                            } else {
                                if (event.type == KeyEventType.KeyUp && !event.nativeKeyEvent.isCanceled) onOpen(entry)
                                true
                            }
                        }

                        else -> false
                    }
                },
        ) {
            // キーは Entry.path（filterEntries で重なりを除いてある）
            itemsIndexed(entries, key = { _, entry -> entry.path }) { index, entry ->
                EntryRow(
                    entry = entry,
                    mark = if (entry.isDirectory) null else marks[markKey(entry)],
                    modifier = registry.entry(index),
                    onClick = { onOpen(entry) },
                    onMenu = { menu = EntryMenuTarget(entry) },
                    onFocus = {
                        focusedIndex = index
                        onPosition(index)
                    },
                )
            }
        }
    }

    val target = menu
    if (target != null) {
        val entry = target.entry
        val items = buildList {
            if (entry != null && !entry.isDirectory) {
                val mark = marks[markKey(entry)]
                add(MenuItem("先頭から再生") { onPlay(entry, true, false) })
                if (mark != null && !mark.watched && mark.positionMs > 0) {
                    add(MenuItem("続きから再生（${formatPosition(mark.positionMs)} のあたりから）") { onPlay(entry, false, true) })
                }
                if (mark != null) add(MenuItem("続きの位置と印を消す") { onClearMark(entry) })
            } else if (entry != null) {
                add(MenuItem("開く") { onOpen(entry) })
            }
            add(
                MenuItem(if (shown.byDate) "並び順を変える（名前の順にする）" else "並び順を変える（更新日時の新しい順にする）") {
                    onToggleSort(entry?.path)
                },
            )
        }
        MenuDialog(title = entry?.name ?: "このフォルダ", items = items, onDismiss = { menu = null })
    }
}

@Composable
private fun EntryRow(
    entry: Entry,
    mark: ResumeMark?,
    modifier: Modifier,
    onClick: () -> Unit,
    onMenu: () -> Unit,
    onFocus: () -> Unit,
) {
    FocusRow(
        onClick = onClick,
        onLongClick = onMenu,
        onFocus = onFocus,
        modifier = modifier.fillMaxWidth().height(EntryRowHeight),
        minHeight = EntryRowHeight,
        padding = EntryRowPadding,
    ) { focused ->
        val tones = LocalTones.current
        Box(Modifier.width(34.dp)) {
            if (entry.isDirectory) FolderGlyph(if (focused) tones.accent else Palette.Warn)
        }
        // 長い名前（録画の番組名は長い）は、フォーカスを当てると横に流れて全体が読める
        Text(
            text = entry.name,
            modifier = Modifier
                .weight(1f)
                .then(if (focused) Modifier.basicMarquee(iterations = Int.MAX_VALUE, initialDelayMillis = 800) else Modifier),
            fontSize = 18.sp,
            maxLines = 1,
            softWrap = false,
            overflow = if (focused) TextOverflow.Clip else TextOverflow.Ellipsis,
        )
        // 名前の欄をできるだけ広く取る（利用者の指定）: 印は、あるときだけ、その文字の幅で出す。
        // 大きさの欄はファイルの行だけ。更新日時は右の端に寄せる
        // 印: 途中まで見た／見終えた
        val markText = when {
            mark == null -> ""
            mark.watched -> "見終えた"
            mark.positionMs > 0 -> "途中 ${formatPosition(mark.positionMs)}"
            else -> ""
        }
        if (markText.isNotEmpty()) {
            Spacer(Modifier.width(12.dp))
            Label(
                markText,
                size = 14.sp,
                color = if (mark?.watched == true) tones.dim else tones.accent,
                maxLines = 1,
            )
        }
        if (!entry.isDirectory) {
            Text(
                text = formatSize(entry.size),
                modifier = Modifier.width(EntrySizeWidth),
                fontSize = 14.sp,
                color = tones.dim,
                textAlign = TextAlign.End,
                maxLines = 1,
            )
        }
        Text(
            text = formatDate(entry.modifiedMs),
            modifier = Modifier.width(EntryDateWidth),
            fontSize = 14.sp,
            color = tones.dim,
            textAlign = TextAlign.End,
            maxLines = 1,
            softWrap = false,
        )
    }
}
