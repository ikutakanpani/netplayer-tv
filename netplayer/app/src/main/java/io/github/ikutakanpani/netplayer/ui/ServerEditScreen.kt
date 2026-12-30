package io.github.ikutakanpani.netplayer.ui

import android.net.Uri
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.ikutakanpani.netplayer.AppServices
import io.github.ikutakanpani.netplayer.AuthMode
import io.github.ikutakanpani.netplayer.Entry
import io.github.ikutakanpani.netplayer.FileSource
import io.github.ikutakanpani.netplayer.Server
import io.github.ikutakanpani.netplayer.ServerType
import io.github.ikutakanpani.netplayer.withHostSplit
import io.github.ikutakanpani.netplayer.source.FileSources
import java.io.IOException
import kotlin.concurrent.thread
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "NetPlayer.edit"

/** 文字で入力する項目。 */
private enum class EditField { NAME, HOST, PORT, PATH, USER, PASSWORD, DOMAIN }

private enum class EditConfirm { DELETE, DISCARD, SAVE_AFTER_FAILED_TEST }

private enum class EditStatusKind { BUSY, OK, ERROR }

/**
 * 「一覧から選ぶ」の 1 段（いまいる場所と、その下のフォルダ）。
 * current は共有パスの形（SMB は "共有/フォルダ/…"、WebDAV はパス）。いちばん上は ""。
 */
private class PathChoices(val current: String, val folders: List<Entry>)

/** 右の欄に出す、操作の結果。 */
private class EditStatus(val text: String, val kind: EditStatusKind, val hint: String? = null)

/**
 * サーバの登録・編集（仕様書 8.1 節の項目）。
 *
 * 左に項目、右に「接続を試す」「保存」「削除」と結果を置く（項目が多いので、どの項目からでも右キー 1 回でボタンへ行けるようにする。
 * 右キーの行き先は、どの項目からでも、いちばん上の「接続を試す」）。
 * 文字の項目は、決定を押すと入力の小窓が開く。
 *
 * @param server null なら新しいサーバ
 * @param onDone 保存した・削除した・やめた（前の画面へ戻る）
 */
@Composable
fun ServerEditScreen(app: AppServices, server: Server?, onDone: () -> Unit) {
    val initial = remember { server ?: Server() }
    val isNew = initial.id == 0L
    var draft by remember { mutableStateOf(initial) }

    // 入れ直したパスワード。null は「変えない」（保存してあるものを使う）、"" は「消す」
    var passwordInput by remember { mutableStateOf<String?>(null) }
    var hasStoredPassword by remember { mutableStateOf(false) }

    var editing by remember { mutableStateOf<EditField?>(null) }
    var confirm by remember { mutableStateOf<EditConfirm?>(null) }
    var pathChoices by remember { mutableStateOf<PathChoices?>(null) }
    // 「一覧から選ぶ」の小窓が、下の段の一覧を取っている途中
    var pathLoading by remember { mutableStateOf(false) }
    // 「一覧から選ぶ」のあいだ開いたままにする接続（段ごとにつなぎ直すと、そのたびに待つ）
    val picker = remember { PickerHolder() }
    DisposableEffect(Unit) { onDispose { picker.close() } }
    var status by remember { mutableStateOf<EditStatus?>(null) }

    // いまの内容で「接続を試す」をして、失敗した（保存の前に確かめる）
    var testFailed by remember { mutableStateOf(false) }

    // 保存・削除の途中（二重に押させない）
    var busy by remember { mutableStateOf(false) }

    // 進行中の「接続を試す」「共有の一覧を取る」
    var job by remember { mutableStateOf<Job?>(null) }

    val scope = rememberCoroutineScope()
    val registry = remember { FocusRegistry<String>() }
    var focusedKey by remember { mutableStateOf("type") }

    LaunchedEffect(Unit) {
        // 復号には Keystore を使い、時間がかかることがあるので、画面のスレッドでは読まない
        if (!isNew) hasStoredPassword = withContext(Dispatchers.IO) { app.servers.password(initial.id) != null }
    }

    // はじめと、小窓を閉じたあとに、項目へフォーカスを置く
    val dialogOpen = editing != null || confirm != null || pathChoices != null
    LaunchedEffect(dialogOpen) {
        if (!dialogOpen) registry.requestWhenReady(focusedKey)
    }

    fun stopJob() {
        job?.cancel()
        job = null
    }

    /** 「一覧から選ぶ」を終える（小窓を閉じ、開いたままにしていた接続を捨てる）。 */
    fun closePicker() {
        pathChoices = null
        pathLoading = false
        picker.close()
    }

    /** 項目を書き換える。前の試験の結果は、もういまの内容のものではないので消す。 */
    fun change(next: Server) {
        if (next == draft) return
        stopJob()
        draft = next
        testFailed = false
        status = null
    }

    /** 入力をそろえた登録。ホストが空なら、その旨を出して null。 */
    fun checked(): Server? {
        val next = normalized(draft, initial)
        if (next.host.isEmpty()) {
            status = EditStatus("ホストを入れてください", EditStatusKind.ERROR)
            return null
        }
        return next
    }

    fun test() {
        val next = checked() ?: return
        val typed = passwordInput
        stopJob()
        status = EditStatus("接続を試しています…", EditStatusKind.BUSY, "戻るキーで中止できます")
        job = scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val password = typed ?: if (next.id != 0L) app.servers.password(next.id) else null
                    // SMB のライブラリは作る時点でネットワークに触るので、作るのもここ（画面のスレッドの外）で行う
                    FileSources.open(next, password).use { it.test() }
                }
                testFailed = false
                status = EditStatus("つながりました", EditStatusKind.OK)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "接続の試験に失敗した", e)
                val text = describeError(e, ErrorTarget.SERVER)
                testFailed = true
                status = EditStatus(text.title, EditStatusKind.ERROR, text.hint)
            }
        }
    }

    /**
     * 共有パスを一覧から選ぶ。サーバのいちばん上（SMB は共有の一覧）から始め、小窓でフォルダを 1 段ずつ下りる。
     * いちばん上を一覧できないサーバ（匿名では共有の一覧を出さない SMB、いちばん上が WebDAV でないサーバ）では、
     * いま入っている共有パスの場所から始める。
     */
    fun openPicker() {
        val next = checked() ?: return
        val typed = passwordInput
        stopJob()
        closePicker()
        val owner = picker.begin()
        status = EditStatus("一覧を取っています…", EditStatusKind.BUSY, "戻るキーで中止できます")
        job = scope.launch {
            try {
                val first = withContext(Dispatchers.IO) {
                    val password = typed ?: if (next.id != 0L) app.servers.password(next.id) else null
                    val start = sharedPath(next)
                    // SMB のライブラリは作る時点でネットワークに触るので、作るのもここ（画面のスレッドの外）で行う
                    var source = FileSources.open(next.copy(share = "", basePath = ""), password)
                    try {
                        val choices = try {
                            PathChoices("", foldersOf(source.list("")))
                        } catch (e: Exception) {
                            if (start.isEmpty()) throw e
                            Log.w(TAG, "いちばん上を一覧できないので、いまの共有パスから始める", e)
                            if (next.type == ServerType.SMB) {
                                // 共有を決めていない SMB の場所は、共有パスと同じ形（"共有/フォルダ"）
                                PathChoices(start, foldersOf(source.list(start)))
                            } else {
                                source.close()
                                source = FileSources.open(next, password)
                                PathChoices(start, foldersOf(source.list("")))
                            }
                        }
                        // 待っている間に中止された・もう一度始められたときは、預からずに閉じる
                        // （閉じるのは、下の catch）
                        if (!picker.hold(owner, source)) throw CancellationException()
                        choices
                    } catch (e: Throwable) {
                        if (picker.source !== source) closeQuietly(source)
                        throw e
                    }
                }
                status = null
                pathChoices = first
            } catch (e: CancellationException) {
                picker.close()
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "共有パスの一覧を取れなかった", e)
                picker.close()
                val text = describeError(e, ErrorTarget.SERVER)
                // 匿名では一覧を取れないサーバがある。取れなくても、手で入れれば登録できる
                status = EditStatus(text.title, EditStatusKind.ERROR, "一覧を取れないときは、共有パスを手で入力してください。")
            }
        }
    }

    /** 小窓でフォルダを選んだ: その中へ下りる（小窓は出したまま、中身を入れ替える）。 */
    fun descend(entry: Entry) {
        val source = picker.source ?: return
        if (pathLoading) return
        val smbNow = draft.type == ServerType.SMB
        // 選んだ場所を、共有パスの形にしたもの。SMB は場所がそのまま共有パスの形。
        // WebDAV は、サーバが返した場所（% で書かれたパス）を読める形に直す
        val current = if (smbNow) entry.path else readableDavPath(entry.path)
        stopJob()
        pathLoading = true
        job = scope.launch {
            try {
                // 下りるときは、サーバが返した場所（Entry.path）をそのまま使う（名前から組み立て直さない）
                val folders = withContext(Dispatchers.IO) { foldersOf(source.list(entry.path)) }
                pathChoices = PathChoices(current, folders)
                pathLoading = false
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "選んだ場所の中の一覧を取れなかった", e)
                val text = describeError(e, ErrorTarget.SERVER)
                // 選んだ所の中を一覧できなかった（共有のいちばん上は見られないが、その下のフォルダは見られる、という
                // 権限の付け方がある）。選んだ所までは欄に入れて、続きを手で足せるようにする
                closePicker()
                draft = withPickedPath(draft, current)
                testFailed = false
                status = EditStatus(
                    "「$current」の中の一覧を取れませんでした（${text.title}）",
                    EditStatusKind.ERROR,
                    "共有パスには「$current」を入れました。続きがあれば、手で入力してください。",
                )
            }
        }
    }

    fun save(afterConfirm: Boolean) {
        if (busy) return
        val next = checked() ?: return
        if (testFailed && !afterConfirm) {
            // 試験に失敗していても保存できる（サーバが止まっているときに登録するため）。ただし、確かめてから
            confirm = EditConfirm.SAVE_AFTER_FAILED_TEST
            return
        }
        // ユーザー名がない（匿名）なら、入れかけたパスワードは保存しない（保存してあるものは残す。匿名では使わない）
        val password = if (next.auth == AuthMode.USER) passwordInput else null
        stopJob()
        busy = true
        status = EditStatus("保存しています…", EditStatusKind.BUSY)
        scope.launch {
            try {
                val saved = withContext(Dispatchers.IO) {
                    app.servers.save(next, password).also { app.listings.removeServer(it.id) }
                }
                // つなぎ方やパスワードが変わったかもしれないので、作ってある接続と一覧の控えを捨てる
                app.closeSource(saved.id)
                if (app.lastListing?.serverId == saved.id) app.lastListing = null
                onDone()
            } catch (e: IOException) {
                Log.w(TAG, "サーバの登録を保存できなかった", e)
                status = EditStatus(
                    "保存できませんでした（${e.message ?: "理由は分かりません"}）",
                    EditStatusKind.ERROR,
                    "端末の空き容量を確かめて、もう一度保存してください。",
                )
            } finally {
                busy = false
            }
        }
    }

    fun delete() {
        if (busy) return
        stopJob()
        busy = true
        status = EditStatus("削除しています…", EditStatusKind.BUSY)
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    app.servers.delete(initial.id)
                    // 登録を消せたら、そのサーバの再生位置の記録も消す（仕様書 7.8 節）
                    app.resume.deleteServer(initial.id)
                    app.boost.deleteServer(initial.id)
                    app.listings.removeServer(initial.id)
                }
                app.closeSource(initial.id)
                if (app.lastListing?.serverId == initial.id) app.lastListing = null
                onDone()
            } catch (e: IOException) {
                Log.w(TAG, "サーバの登録を削除できなかった", e)
                status = EditStatus("削除できませんでした（${e.message ?: "理由は分かりません"}）", EditStatusKind.ERROR)
            } finally {
                busy = false
            }
        }
    }

    BackHandler {
        val running = job
        when {
            // 試験や一覧の取得を待っている間は、まずそれを中止する
            running != null && running.isActive -> {
                stopJob()
                status = null
            }

            // 保存・削除の途中は、終わるのを待つ（すぐ終わる）
            busy -> Unit

            // リモコンでの入力は手間が大きいので、押し間違いで消えないよう確かめる
            draft != initial || passwordInput != null -> confirm = EditConfirm.DISCARD

            else -> onDone()
        }
    }

    val smb = draft.type == ServerType.SMB

    ScreenFrame(title = if (isNew) "サーバを追加" else "サーバを編集", subtitle = if (isNew) null else initial.name) {
        Row(Modifier.weight(1f).fillMaxWidth()) {
            // ---- 左: 項目 ----
            Column(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .onKeyEvent { event ->
                        // 右キーは、どの行からでも、いちばん上の「接続を試す」へ移す。
                        // 端末の既定の動き（いまの行の高さに近いボタンへ移る）にまかせると、下のほうの行からは
                        // 「削除」に移ってしまう（実機で確認）。左の列の行は右キーを使わないので、列でまとめて受ける
                        if (event.key == Key.DirectionRight) {
                            if (event.type == KeyEventType.KeyDown) registry.request("test")
                            true
                        } else {
                            false
                        }
                    }
                    .verticalScroll(rememberScrollState()),
            ) {
                ChoiceRow(
                    label = "種類",
                    options = listOf("SMB", "WebDAV"),
                    selected = if (smb) 0 else 1,
                    onSelect = { index ->
                        val type = if (index == 0) ServerType.SMB else ServerType.WEBDAV
                        // 既定のポートが違うので、ポートは既定に戻す。共有パスは、出している文字のまま、新しい種類の分け方で分け直す
                        // （SMB は「共有 + フォルダ」、WebDAV は全体がパス。分け直さないと、出ている文字と中身が食い違う）
                        change(withSharedPath(draft.copy(type = type, port = 0), sharedPath(draft)))
                    },
                    modifier = registry.entry("type"),
                    onFocus = { focusedKey = "type" },
                )
                ValueRow(
                    label = "名前",
                    value = draft.name,
                    onClick = { editing = EditField.NAME },
                    modifier = registry.entry("name"),
                    placeholder = "（空ならホストを使う）",
                    onFocus = { focusedKey = "name" },
                )
                ValueRow(
                    label = "ホスト",
                    value = draft.host,
                    onClick = { editing = EditField.HOST },
                    modifier = registry.entry("host"),
                    placeholder = "（例: 192.168.1.20）",
                    onFocus = { focusedKey = "host" },
                )
                ValueRow(
                    label = "ポート",
                    value = if (draft.port == 0) "" else draft.port.toString(),
                    onClick = { editing = EditField.PORT },
                    modifier = registry.entry("port"),
                    placeholder = "既定（${defaultPort(draft)}）",
                    onFocus = { focusedKey = "port" },
                )
                if (!smb) {
                    ChoiceRow(
                        label = "方式",
                        options = listOf("http", "https"),
                        selected = if (draft.https) 1 else 0,
                        onSelect = { change(draft.copy(https = it == 1)) },
                        modifier = registry.entry("https"),
                        onFocus = { focusedKey = "https" },
                    )
                }
                ValueRow(
                    label = "共有パス",
                    value = sharedPath(draft),
                    onClick = { editing = EditField.PATH },
                    modifier = registry.entry("path"),
                    placeholder = if (smb) "（例: 共有名/動画）" else "（例: dav/videos）",
                    onFocus = { focusedKey = "path" },
                )
                FocusRow(
                    onClick = { openPicker() },
                    modifier = registry.entry("pickPath").fillMaxWidth(),
                    onFocus = { focusedKey = "pickPath" },
                ) {
                    Spacer(Modifier.width(FormLabelWidth))
                    Label("一覧から選ぶ…", color = LocalTones.current.accent, maxLines = 1)
                }
                ValueRow(
                    label = "ユーザー名",
                    value = draft.user,
                    onClick = { editing = EditField.USER },
                    modifier = registry.entry("user"),
                    placeholder = if (smb) "（なし＝匿名）" else "（なし＝認証なし）",
                    onFocus = { focusedKey = "user" },
                )
                val typed = passwordInput
                val noUser = draft.user.isBlank()
                ValueRow(
                    label = "パスワード",
                    // 画面にパスワードを出さない（入れた長さだけを伏せ字で示す）。
                    // ユーザー名がない（匿名）あいだは使わないので、入れてあっても出さない
                    value = when {
                        noUser -> ""
                        typed != null -> "●".repeat(typed.length.coerceAtMost(16))
                        hasStoredPassword -> "保存済み（変えるときだけ入れ直す）"
                        else -> ""
                    },
                    onClick = { editing = EditField.PASSWORD },
                    modifier = registry.entry("password"),
                    placeholder = when {
                        noUser -> "（ユーザー名がないので使いません）"
                        typed != null && hasStoredPassword -> "（保存したものを消す）"
                        else -> "（なし）"
                    },
                    onFocus = { focusedKey = "password" },
                )
                if (smb) {
                    ValueRow(
                        label = "ドメイン",
                        value = draft.domain,
                        onClick = { editing = EditField.DOMAIN },
                        modifier = registry.entry("domain"),
                        placeholder = "（任意。ワークグループ）",
                        onFocus = { focusedKey = "domain" },
                    )
                }
                if (!smb && !draft.https && draft.user.isNotBlank()) {
                    Note("http では、ユーザー名とパスワードが暗号化されずに送られます。", Palette.Warn)
                }
                ChoiceRow(
                    label = "並び順",
                    options = listOf("名前", "更新日時の新しい順"),
                    selected = if (draft.sortByDate) 1 else 0,
                    onSelect = { change(draft.copy(sortByDate = it == 1)) },
                    modifier = registry.entry("sort"),
                    onFocus = { focusedKey = "sort" },
                )
            }

            Spacer(Modifier.width(24.dp))

            // ---- 右: 操作と結果 ----
            Column(Modifier.width(240.dp).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ActionButton(
                    "接続を試す",
                    onClick = { test() },
                    modifier = registry.entry("test").fillMaxWidth(),
                    onFocus = { focusedKey = "test" },
                )
                ActionButton(
                    "保存",
                    onClick = { save(afterConfirm = false) },
                    modifier = registry.entry("save").fillMaxWidth(),
                    onFocus = { focusedKey = "save" },
                )
                if (!isNew) {
                    ActionButton(
                        "削除",
                        onClick = { confirm = EditConfirm.DELETE },
                        modifier = registry.entry("delete").fillMaxWidth(),
                        onFocus = { focusedKey = "delete" },
                    )
                }
                Spacer(Modifier.height(4.dp))
                EditStatusView(status)
            }
        }
        Spacer(Modifier.height(6.dp))
        Label("決定: 入力・切り替え　右: 接続を試す・保存　戻る: やめる", size = 14.sp, color = Palette.TextDim, maxLines = 1)
    }

    // ---- 小窓 ----

    when (editing) {
        EditField.NAME -> TextInputDialog(
            title = "名前",
            initial = draft.name,
            note = "ホームの一覧に出す名前です。",
            onCommit = { change(draft.copy(name = it)) },
            onDismiss = { editing = null },
        )

        EditField.HOST -> TextInputDialog(
            title = "ホスト",
            initial = draft.host,
            latin = true,
            // アドレスの全体が入ったら、方式・ポート・共有パスへ分ける
            onCommit = { change(draft.copy(host = it).withHostSplit()) },
            onDismiss = { editing = null },
        )

        EditField.PORT -> TextInputDialog(
            title = "ポート",
            initial = if (draft.port == 0) "" else draft.port.toString(),
            note = "空にすると、既定のポート（${defaultPort(draft)}）を使います。",
            keyboardType = KeyboardType.Number,
            validate = { text ->
                val number = text.trim().toIntOrNull()
                if (text.isBlank() || (number != null && number in 1..65535)) null else "1〜65535 の数を入れてください（空なら既定のポート）"
            },
            onCommit = { change(draft.copy(port = it.trim().toIntOrNull() ?: 0)) },
            onDismiss = { editing = null },
        )

        EditField.PATH -> TextInputDialog(
            title = "共有パス",
            initial = sharedPath(draft),
            note = if (smb) "例: 共有名/動画" else "例: dav/videos",
            onCommit = { change(withSharedPath(draft, it)) },
            onDismiss = { editing = null },
        )

        EditField.USER -> TextInputDialog(
            title = "ユーザー名",
            initial = draft.user,
            latin = true,
            onCommit = { change(draft.copy(user = it)) },
            onDismiss = { editing = null },
        )

        EditField.PASSWORD -> TextInputDialog(
            title = "パスワード",
            // 保存してあるパスワードは出さない。いつも空から入れ直す
            initial = "",
            note = if (hasStoredPassword) "入れ直すと、保存してあるパスワードと入れ替わります（空で決定すると消します）。" else null,
            password = true,
            onCommit = {
                stopJob()
                passwordInput = it
                testFailed = false
                status = null
            },
            onDismiss = { editing = null },
        )

        EditField.DOMAIN -> TextInputDialog(
            title = "ドメイン（ワークグループ）",
            initial = draft.domain,
            note = "ふつうは空のままでかまいません。",
            onCommit = { change(draft.copy(domain = it)) },
            onDismiss = { editing = null },
        )

        null -> Unit
    }

    val choices = pathChoices
    if (choices != null) {
        PathPickDialog(
            choices = choices,
            title = choices.current.ifEmpty { if (smb) "共有を選ぶ" else "フォルダを選ぶ" },
            loading = pathLoading,
            onHere = {
                val picked = choices.current
                stopJob()
                closePicker()
                change(withPickedPath(draft, picked))
            },
            onFolder = { descend(it) },
            onDismiss = {
                stopJob()
                closePicker()
            },
        )
    }

    when (confirm) {
        EditConfirm.DELETE -> ConfirmDialog(
            title = "このサーバを削除しますか",
            message = "「${initial.name.ifEmpty { initial.host }}」の登録と、保存したパスワード、このサーバの再生位置の記録を消します。",
            confirmLabel = "削除する",
            onConfirm = { delete() },
            onDismiss = { confirm = null },
        )

        EditConfirm.DISCARD -> ConfirmDialog(
            title = "変更を保存していません",
            message = "保存しないで戻ると、入力した内容は消えます。",
            confirmLabel = "保存しないで戻る",
            cancelLabel = "編集を続ける",
            onConfirm = onDone,
            onDismiss = { confirm = null },
        )

        EditConfirm.SAVE_AFTER_FAILED_TEST -> ConfirmDialog(
            title = "接続の試験に失敗しています",
            message = "このまま保存しますか。サーバが止まっているだけなら、保存してかまいません。",
            confirmLabel = "保存する",
            cancelFirst = false,
            onConfirm = { save(afterConfirm = true) },
            onDismiss = { confirm = null },
        )

        null -> Unit
    }
}

/** 項目の下に添える説明（選べない）。 */
@Composable
private fun Note(text: String, color: Color = Palette.TextDim) {
    Label(text, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 6.dp), size = 14.sp, color = color)
}

@Composable
private fun EditStatusView(status: EditStatus?) {
    if (status == null) return
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (status.kind == EditStatusKind.BUSY) {
            Spinner()
            Spacer(Modifier.width(10.dp))
        }
        Label(
            status.text,
            size = 16.sp,
            color = when (status.kind) {
                EditStatusKind.BUSY -> Palette.Text
                EditStatusKind.OK -> Palette.Ok
                EditStatusKind.ERROR -> Palette.Error
            },
        )
    }
    if (status.hint != null) Label(status.hint, size = 14.sp, color = Palette.TextDim)
}

/**
 * 「一覧から選ぶ」の小窓。フォルダを選んでも閉じず、中身が入れ替わる（下の段の一覧を取っている間は、その旨を出す）。
 * いちばん上（current が空）では「ここにする」を出さない（共有やフォルダを 1 つは選ぶ）。
 */
@Composable
private fun PathPickDialog(
    choices: PathChoices,
    title: String,
    loading: Boolean,
    onHere: () -> Unit,
    onFolder: (Entry) -> Unit,
    onDismiss: () -> Unit,
) {
    AppDialog(onDismiss = onDismiss, title = title) {
        val here = choices.current.isNotEmpty()
        when {
            loading -> Row(verticalAlignment = Alignment.CenterVertically) {
                Spinner()
                Spacer(Modifier.width(10.dp))
                Label("一覧を取っています…", size = 16.sp)
            }

            !here && choices.folders.isEmpty() ->
                Label("フォルダが見つかりませんでした。共有パスを手で入力してください。", size = 16.sp, color = Palette.TextDim)

            // 段が替わるたびに作り直して、フォーカスを先頭へ戻す
            else -> key(choices) {
                val registry = remember { FocusRegistry<Int>() }
                LaunchedEffect(Unit) { registry.requestWhenReady(0) }
                val offset = if (here) 1 else 0
                // 項目が多いときは、フォーカスの移動に合わせて送られる（MenuDialog と同じ形）
                Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                    if (here) {
                        FocusRow(onClick = onHere, modifier = registry.entry(0).fillMaxWidth()) {
                            Label("ここにする", color = LocalTones.current.accent, maxLines = 1)
                        }
                    }
                    choices.folders.forEachIndexed { index, folder ->
                        FocusRow(onClick = { onFolder(folder) }, modifier = registry.entry(index + offset).fillMaxWidth()) {
                            Label(folder.name, maxLines = 2)
                        }
                    }
                }
            }
        }
    }
}

/**
 * 「一覧から選ぶ」のあいだ開いたままにする接続の入れ物（閉じるのは、画面でないスレッドで行う）。
 * 開くのに時間がかかるので、その間に中止されたり、もう一度始められたりする。始めた回ごとに印（[begin] の戻り値）を持ち、
 * 古い回が後から持ってきた接続は受け取らない。
 */
private class PickerHolder {
    private var token: Any? = null
    private var held: FileSource? = null

    val source: FileSource?
        @Synchronized get() = held

    /** 新しい回を始める（前の回の接続は捨てる）。 */
    fun begin(): Any {
        close()
        val next = Any()
        synchronized(this) { token = next }
        return next
    }

    /** その回の接続を預ける。もう終わった回のものなら受け取らない（false。呼んだ側が閉じる）。 */
    @Synchronized
    fun hold(owner: Any, next: FileSource): Boolean {
        if (token !== owner) return false
        held = next
        return true
    }

    /** いまの回を終える。どのスレッドから呼んでもよく、待たない。 */
    fun close() {
        val old = synchronized(this) {
            token = null
            held.also { held = null }
        } ?: return
        thread(name = "netplayer-picker-close") { closeQuietly(old) }
    }
}

private fun closeQuietly(source: FileSource) {
    try {
        source.close()
    } catch (e: RuntimeException) {
        // もう使わない接続の後始末なので、失敗しても続ける
        Log.w(TAG, "一覧の接続を閉じるときに失敗した", e)
    }
}

/** 一覧のうち、選べるもの（隠しでないフォルダ）を、名前の順で。 */
private fun foldersOf(entries: List<Entry>): List<Entry> =
    entries.filter { it.isDirectory && !it.hidden }.sortedWith { a, b -> naturalCompare(a.name, b.name) }

/**
 * WebDAV のサーバが返した場所（% で書かれたパス。例: "/dav/%E5%8B%95%E7%94%BB/"）を、共有パスの欄に入れる読める形にする。
 * 文字の形（NFC/NFD）は変えない（変えると、サーバにない名前になる）。名前の中の "%" は "%25" と書く
 * （共有パスは「すでに % で書いてあればそのまま」と読まれるので、そのままの "%" は別の文字の符号と取られる）。
 */
private fun readableDavPath(encodedPath: String): String =
    encodedPath.split('/').filter { it.isNotEmpty() }.joinToString("/") { Uri.decode(it).replace("%", "%25") }

/** 画面に出す「共有パス」。SMB は "共有/はじめのフォルダ"、WebDAV はパス。 */
private fun sharedPath(server: Server): String =
    if (server.type == ServerType.SMB) {
        listOf(server.share, server.basePath).filter { it.isNotEmpty() }.joinToString("/")
    } else {
        server.basePath
    }

/**
 * 手で入力した「共有パス」を登録の項目へ分ける。区切りは "/"（SMB では "\\" も受ける）。先頭と末尾の区切り、空の区切りは落とす。
 * SMB は、はじめの 1 つが共有の名前、残りがはじめのフォルダ。
 * 全角の「／」は区切りにしない（名前に「／」を使ったフォルダがある）。
 */
private fun withSharedPath(server: Server, text: String): Server {
    val smb = server.type == ServerType.SMB
    val parts = (if (smb) text.replace('\\', '/') else text).trim().split('/').filter { it.isNotBlank() }
    return if (smb) {
        server.copy(share = parts.firstOrNull() ?: "", basePath = parts.drop(1).joinToString("/"))
    } else {
        server.copy(share = "", basePath = parts.joinToString("/"))
    }
}

/** 一覧で選んだ場所（共有パスの形）を登録の項目へ入れる。サーバが返した名前なので、文字は変えない。 */
private fun withPickedPath(server: Server, picked: String): Server =
    if (server.type == ServerType.SMB) {
        server.copy(share = picked.substringBefore('/'), basePath = picked.substringAfter('/', ""))
    } else {
        server.copy(share = "", basePath = picked)
    }

private fun defaultPort(server: Server): Int = when {
    server.type == ServerType.SMB -> 445
    server.https -> 443
    else -> 80
}

/**
 * 入力をそろえる（前後の空白や区切りを落とす。その種類で使わない項目を既定に戻す）。
 * 接続先が変わったら、前の接続先で覚えた「最後に開いていたフォルダ」は使えないので消す。
 */
private fun normalized(entered: Server, initial: Server): Server {
    // 前の版で、ホストの欄にアドレスの全体を入れて保存した登録は、ここで分け直す
    val draft = entered.withHostSplit()
    val smb = draft.type == ServerType.SMB
    val host = draft.host.trim().trim('/', '\\')
    // 共有が空で、はじめのフォルダだけがある登録（前の版で作れた）は、画面には「共有/フォルダ」と見えているので、そのとおりに分け直す
    val split = if (smb && draft.share.isEmpty() && draft.basePath.isNotEmpty()) withSharedPath(draft, sharedPath(draft)) else draft
    val next = split.copy(
        name = draft.name.trim().ifEmpty { host },
        host = host,
        https = !smb && draft.https,
        share = if (smb) split.share.trim().trim('/', '\\') else "",
        // Entry.path の取り決めに合わせて、区切りは "/"、先頭と末尾には付けない
        basePath = split.basePath.trim().replace('\\', '/').trim('/'),
        // 認証の選択肢はない。ユーザー名がなければ匿名（WebDAV では認証なし）
        auth = if (draft.user.isBlank()) AuthMode.ANONYMOUS else AuthMode.USER,
        user = draft.user.trim(),
        domain = if (smb) draft.domain.trim() else "",
    )
    val samePlace = next.type == initial.type && next.host == initial.host &&
        next.share == initial.share && next.basePath == initial.basePath
    return if (samePlace) next else next.copy(lastPath = "")
}
