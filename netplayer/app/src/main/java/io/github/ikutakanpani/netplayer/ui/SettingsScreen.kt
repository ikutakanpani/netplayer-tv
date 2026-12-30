package io.github.ikutakanpani.netplayer.ui

import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.ikutakanpani.netplayer.AppServices
import io.github.ikutakanpani.netplayer.store.SettingsStore
import io.github.ikutakanpani.netplayer.update.UpdateException
import io.github.ikutakanpani.netplayer.update.UpdateInfo
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "NetPlayer.settings"

/** 設定の項目。右の欄に、フォーカスのある項目の説明を出す。 */
private enum class SettingItem(val title: String, val help: String) {
    RESUME(
        "続きから再生",
        "オンのとき、前に見ていたファイルを決定で開くと、やめた位置の少し手前から再生します。\n" +
            "オフのときも位置と印は記録します。決定は先頭から再生し、続きから見たいときは一覧のメニューで選びます。",
    ),
    CONTINUOUS(
        "連続再生",
        "オンのとき、最後まで再生したら、一覧の並び順で次のファイルを続けて再生します。",
    ),
    SEEK_BACK(
        "戻る量",
        "再生中に左キーを 1 回押したときに戻る長さです。決定を押すたびに、5 秒・10 秒・20 秒・30 秒と替わります。\n" +
            "巻き戻しキーは、この設定にかかわらず 5 分戻ります。",
    ),
    SEEK_FORWARD(
        "進む量",
        "再生中に右キーを 1 回押したときに進む長さです。決定を押すたびに、5 秒・10 秒・20 秒・30 秒と替わります。\n" +
            "早送りキーは、この設定にかかわらず 5 分進みます。",
    ),
    MATCH_FRAME_RATE(
        "フレームレートを合わせる",
        "映像のフレームレートに合わせて、テレビへの出力（表示モード）を切り替えます。\n" +
            "合う表示モードがある表示機器でだけ切り替わります。",
    ),
    SHOW_HIDDEN(
        "隠しファイルを表示する",
        "オフのとき、ファイルの一覧に、隠しファイルの類を出しません。\n" +
            "サーバで「隠し」「システム」の印が付いたもの、名前が . で始まるもの（SMB では \$ で始まるものも）、" +
            "NAS や Windows が自分のために置くもの（ごみ箱、@eaDir、System Volume Information など）です。",
    ),
    DIAGNOSTICS(
        "診断表示",
        "再生中、画面の隅に、使っているデコーダ、表示モード、コマ落ちの数などを重ねて出します。",
    ),
    UPDATE_CHECK(
        "更新を自動で確認する",
        "オンのとき、起動のときに、新しい版が公開されているかを確かめます（1 日に 1 回まで）。" +
            "新しい版があれば、起動時の画面のいちばん上に出ます。\n" +
            "確かめるために、このアプリを公開している GitHub へ通信します。送るのは、アプリの名前と版だけです。",
    ),
    CLEAR_RESUME(
        "再生位置の記録をすべて消す",
        "すべてのサーバの、続きの位置と「見終えた」の印を消します。サーバの登録は消えません。",
    ),
    UPDATE_NOW(
        "更新を確認",
        "新しい版が公開されているかを、いま確かめます。新しい版があれば、続けて更新できます。\n" +
            "更新は、端末のインストールの確認を通して入れます。" +
            "端末の設定で、このアプリにアプリのインストールを許可しておく必要があります。",
    ),
    ABOUT(
        "このアプリについて",
        "版、使っているライブラリ・ライセンス、この端末のデコーダの一覧を表示します。",
    ),
}

/** 画面に出す順（上から）。オンとオフの項目と、秒数の項目が混ざる。 */
private val VALUE_ITEMS = listOf(
    SettingItem.RESUME,
    SettingItem.CONTINUOUS,
    SettingItem.SEEK_BACK,
    SettingItem.SEEK_FORWARD,
    SettingItem.MATCH_FRAME_RATE,
    SettingItem.SHOW_HIDDEN,
    SettingItem.DIAGNOSTICS,
    SettingItem.UPDATE_CHECK,
)

/** 設定の値の写し（画面に出すためのもの。作ったあと変えず、変えるときは作り直す）。 */
private class SettingValues(
    /** オンとオフの項目。 */
    val toggles: Map<SettingItem, Boolean>,
    /** 秒数を選ぶ項目（戻る量、進む量）。 */
    val seconds: Map<SettingItem, Int>,
)

/**
 * 設定（仕様書 10 章。第 1 版で作るものだけ）。
 * @param onDone 戻るキーを押した（前の画面へ戻る）
 */
@Composable
fun SettingsScreen(app: AppServices, onDone: () -> Unit) {
    var showAbout by remember { mutableStateOf(false) }

    // 設定の値。はじめの 1 回はファイルを読むので、読み終えるまで項目を出さない
    var values by remember { mutableStateOf<SettingValues?>(null) }
    var focused by remember { mutableStateOf(SettingItem.RESUME) }
    var confirmClear by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    // notice が、うまくいかなかった知らせか（色を替える）
    var noticeIsError by remember { mutableStateOf(false) }
    // 「更新を確認」: 確かめている最中か、見つけた新しい版（小窓を開いている間だけ）
    var checkingUpdate by remember { mutableStateOf(false) }
    var foundUpdate by remember { mutableStateOf<UpdateInfo?>(null) }
    val registry = remember { FocusRegistry<SettingItem>() }
    val scope = rememberCoroutineScope()

    LaunchedEffect(Unit) {
        values = withContext(Dispatchers.IO) {
            SettingValues(
                toggles = mapOf(
                    SettingItem.RESUME to app.settings.resume,
                    SettingItem.CONTINUOUS to app.settings.continuous,
                    SettingItem.MATCH_FRAME_RATE to app.settings.matchFrameRate,
                    SettingItem.SHOW_HIDDEN to app.settings.showHidden,
                    SettingItem.DIAGNOSTICS to app.settings.diagnostics,
                    SettingItem.UPDATE_CHECK to app.settings.updateCheck,
                ),
                seconds = mapOf(
                    SettingItem.SEEK_BACK to app.settings.seekBackSeconds,
                    SettingItem.SEEK_FORWARD to app.settings.seekForwardSeconds,
                ),
            )
        }
    }

    // はじめ、「このアプリについて」から戻ったとき、確認の小窓を閉じたときに、項目へフォーカスを置く
    LaunchedEffect(values != null, confirmClear, showAbout, foundUpdate != null) {
        if (values != null && !confirmClear && !showAbout && foundUpdate == null) registry.requestWhenReady(focused)
    }

    if (showAbout) {
        AboutPane(onBack = { showAbout = false })
        return
    }

    BackHandler(onBack = onDone)

    fun update(item: SettingItem, value: Boolean) {
        val current = values ?: return
        values = SettingValues(current.toggles + (item to value), current.seconds)
        // 値を変えるとすぐファイルへ書くので、画面のスレッドでは書かない。
        // 続けて切り替えたときに古い値が後から書かれないよう、頼んだ順に書く
        app.writeLater {
            when (item) {
                SettingItem.RESUME -> app.settings.resume = value
                SettingItem.CONTINUOUS -> app.settings.continuous = value
                SettingItem.MATCH_FRAME_RATE -> app.settings.matchFrameRate = value
                SettingItem.SHOW_HIDDEN -> app.settings.showHidden = value
                SettingItem.DIAGNOSTICS -> app.settings.diagnostics = value
                SettingItem.UPDATE_CHECK -> app.settings.updateCheck = value
                // オンとオフの項目ではない
                SettingItem.SEEK_BACK, SettingItem.SEEK_FORWARD, SettingItem.CLEAR_RESUME, SettingItem.UPDATE_NOW,
                SettingItem.ABOUT -> Unit
            }
        }
    }

    fun updateSeconds(item: SettingItem, value: Int) {
        val current = values ?: return
        values = SettingValues(current.toggles, current.seconds + (item to value))
        // 画面のスレッドで書かない・頼んだ順に書くのは、上と同じ
        app.writeLater {
            when (item) {
                SettingItem.SEEK_BACK -> app.settings.seekBackSeconds = value
                SettingItem.SEEK_FORWARD -> app.settings.seekForwardSeconds = value
                // 秒数の項目ではない
                else -> Unit
            }
        }
    }

    /** 「更新を確認」: いま確かめて、新しい版があれば更新の小窓を開く。 */
    fun checkUpdateNow() {
        if (checkingUpdate) return
        checkingUpdate = true
        notice = null
        scope.launch {
            try {
                val found = withContext(Dispatchers.IO) { app.updater.check(force = true) }
                if (found != null) {
                    foundUpdate = found
                } else {
                    noticeIsError = false
                    notice = "最新の版です（${app.updater.currentVersion()}）"
                }
            } catch (e: UpdateException) {
                noticeIsError = true
                notice = e.message
            } finally {
                checkingUpdate = false
            }
        }
    }

    // 起動時の画面と同じ枠（下のタブ）。「ネットワーク」のタブを押すと、起動時の画面へ戻る
    TabFrame(tab = MainTab.SETTINGS, onTab = { if (it == MainTab.NETWORK) onDone() }) {
        val loaded = values
        Row(Modifier.weight(1f).fillMaxWidth()) {
            Column(Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState())) {
                if (loaded != null) {
                    VALUE_ITEMS.forEach { item ->
                        val seconds = loaded.seconds[item]
                        if (seconds != null) {
                            SecondsRow(
                                label = item.title,
                                selected = seconds,
                                onSelect = { updateSeconds(item, it) },
                                modifier = registry.entry(item),
                                onFocus = { focused = item },
                            )
                        } else {
                            ToggleRow(
                                label = item.title,
                                checked = loaded.toggles[item] == true,
                                onToggle = { update(item, it) },
                                modifier = registry.entry(item),
                                onFocus = { focused = item },
                            )
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    FocusRow(
                        onClick = { confirmClear = true },
                        modifier = registry.entry(SettingItem.CLEAR_RESUME).fillMaxWidth(),
                        onFocus = { focused = SettingItem.CLEAR_RESUME },
                    ) {
                        Label(SettingItem.CLEAR_RESUME.title, maxLines = 1)
                    }
                    FocusRow(
                        onClick = { checkUpdateNow() },
                        modifier = registry.entry(SettingItem.UPDATE_NOW).fillMaxWidth(),
                        onFocus = { focused = SettingItem.UPDATE_NOW },
                    ) {
                        Label(SettingItem.UPDATE_NOW.title, Modifier.weight(1f), maxLines = 1)
                        if (checkingUpdate) Label("確認中", size = 16.sp, color = LocalTones.current.dim, maxLines = 1)
                    }
                    FocusRow(
                        onClick = { showAbout = true },
                        modifier = registry.entry(SettingItem.ABOUT).fillMaxWidth(),
                        onFocus = { focused = SettingItem.ABOUT },
                    ) {
                        Label(SettingItem.ABOUT.title, maxLines = 1)
                    }
                }
            }
            Spacer(Modifier.width(24.dp))
            // 右: フォーカスのある項目の説明
            Column(Modifier.width(320.dp).fillMaxHeight().padding(top = 6.dp)) {
                Label(focused.title, size = 18.sp, weight = FontWeight.Bold)
                Spacer(Modifier.height(8.dp))
                Label(focused.help, size = 16.sp, color = Palette.TextDim)
                val text = notice
                if (text != null) {
                    Spacer(Modifier.height(16.dp))
                    Label(text, size = 16.sp, color = if (noticeIsError) Palette.Error else Palette.Ok)
                }
            }
        }
    }

    if (confirmClear) {
        ConfirmDialog(
            title = "再生位置の記録をすべて消しますか",
            message = "すべてのサーバの、続きの位置と「見終えた」の印を消します。元には戻せません。",
            confirmLabel = "すべて消す",
            onConfirm = {
                scope.launch {
                    withContext(Dispatchers.IO) { app.resume.clearAll() }
                    noticeIsError = false
                    notice = "再生位置の記録を消しました"
                }
            },
            onDismiss = { confirmClear = false },
        )
    }

    foundUpdate?.let { found -> UpdateDialog(app, found, onDismiss = { foundUpdate = null }) }
}

/**
 * 秒数を選ぶ 1 行（戻る量、進む量）。選択肢をすべて見せ、いまの値に色を付ける。決定を押すたびに次の値へ移る
 * （サーバの登録の画面の、選択肢の行と同じ操作。左右キーは使わない）。
 */
@Composable
private fun SecondsRow(
    label: String,
    selected: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    onFocus: (() -> Unit)? = null,
) {
    val choices = SettingsStore.SEEK_SECONDS_CHOICES
    FocusRow(
        // いまの値が選択肢になければ（ふつうは起きない）、先頭の値から始める
        onClick = { onSelect(choices[(choices.indexOf(selected) + 1) % choices.size]) },
        modifier = modifier.fillMaxWidth(),
        onFocus = onFocus,
    ) { focused ->
        val tones = LocalTones.current
        Label(label, Modifier.weight(1f), maxLines = 1)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            choices.forEach { choice ->
                val chosen = choice == selected
                Box(
                    Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(if (chosen) tones.accent else Color.Transparent)
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Label(
                        "$choice 秒",
                        size = 16.sp,
                        // 選んでいるものは、色を付けた地に、その行の地の色の文字で示す（オンとオフの行の「オン」と同じ色）
                        color = if (chosen) (if (focused) Palette.Focus else Palette.Background) else tones.dim,
                        weight = if (chosen) FontWeight.Bold else null,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

// ---------- このアプリについて ----------

/** ソースを公開しているリポジトリ（FFmpeg のソースの取得とビルドの手順も、ここにある）。 */
private const val REPOSITORY_URL = "https://github.com/ikutakanpani/netplayer-tv"

/**
 * ライセンスの全文。APK の assets/licenses/ に入れてある（リポジトリの最上位の licenses/ と同じ中身）。
 * @param title 全文を読む画面の見出し
 * @param asset assets/licenses/ の下のファイル名
 */
private enum class LicenseText(val title: String, val asset: String) {
    APACHE_2_0("Apache License 2.0", "Apache-2.0.txt"),
    LGPL_2_1("GNU Lesser General Public License 2.1", "LGPL-2.1.txt"),
    BOUNCY_CASTLE("Bouncy Castle Licence", "BouncyCastle.txt"),
    SLF4J("MIT License（SLF4J）", "SLF4J.txt"),
}

/**
 * 一覧の 1 行ぶん（アプリ自身か、使っているライブラリ）。名前、ライセンス、入手先。
 * @param copyright 著作権表示
 * @param text 決定で開くライセンスの全文。全文をアプリに入れていないものは null
 */
private class LibraryNotice(
    val name: String,
    val license: String,
    val url: String,
    val copyright: String? = null,
    val note: String? = null,
    val text: LicenseText? = null,
)

/**
 * APK に入るライブラリ（リポジトリの THIRD-PARTY-NOTICES.md と合わせる）。LGPL のものと、その連れを先に置く。
 * 版は、ビルドの定義で決めているものだけを書く（ほかの部品が連れてくるものの版は、Gradle が決める）。
 */
private val LIBRARIES = listOf(
    LibraryNotice(
        "FFmpeg（release/6.0、コミット 573f2b8）",
        "GNU LGPL 2.1 以降",
        "https://ffmpeg.org/",
        copyright = "Copyright (c) the FFmpeg developers",
        note = "DTS、MPEG 音声（MP2）、Dolby TrueHD の音声のデコードに使っています（音声のデコーダだけを、LGPL の構成でビルドしたもの）。ソースは変更していません。" +
            "ソースの入手とビルドの手順は、$REPOSITORY_URL の README と ffmpeg-ext/README.md にあります。",
        text = LicenseText.LGPL_2_1,
    ),
    LibraryNotice(
        "codelibs/jcifs 3.0.6",
        "GNU LGPL 2.1",
        // ソースの場所（この版のタグ）
        "https://github.com/codelibs/jcifs/tree/jcifs-3.0.6",
        copyright = "Copyright (C) Michael B. Allen、AgNO3 Gmbh & Co. KG ほか（それぞれのソースの見出し）",
        note = "SMB の接続に使っています。変更していません。",
        text = LicenseText.LGPL_2_1,
    ),
    LibraryNotice(
        "Bouncy Castle 1.85",
        "Bouncy Castle Licence（MIT License の文）",
        "https://www.bouncycastle.org/",
        copyright = "Copyright (c) 2000-2026 The Legion of the Bouncy Castle Inc.",
        note = "jcifs が暗号の処理に使います。",
        text = LicenseText.BOUNCY_CASTLE,
    ),
    LibraryNotice(
        "SLF4J 2.0.17",
        "MIT License",
        "https://www.slf4j.org/",
        copyright = "Copyright (c) 2004-2022 QOS.ch Sarl (Switzerland)",
        text = LicenseText.SLF4J,
    ),
    LibraryNotice(
        "AndroidX Media3 1.11.2",
        "Apache License 2.0",
        "https://github.com/androidx/media",
        copyright = "Copyright (C) The Android Open Source Project",
        note = "TS の読み取りの一部（MPEG-2 映像、AAC、DTS）は、Media3 のソースを写して直したものです。" +
            "FFmpeg の音声デコーダの組み込みにも、Media3 のソースを含みます（1 か所を直しています）。",
        text = LicenseText.APACHE_2_0,
    ),
    LibraryNotice(
        "Jetpack Compose、Compose for TV（tv-material 1.1.0）、そのほかの AndroidX",
        "Apache License 2.0",
        "https://developer.android.com/jetpack/androidx",
        text = LicenseText.APACHE_2_0,
    ),
    LibraryNotice("Kotlin（標準ライブラリ）", "Apache License 2.0", "https://github.com/JetBrains/kotlin", text = LicenseText.APACHE_2_0),
    LibraryNotice(
        "kotlinx.coroutines 1.10.2、kotlinx.serialization",
        "Apache License 2.0",
        "https://github.com/Kotlin",
        text = LicenseText.APACHE_2_0,
    ),
    LibraryNotice("OkHttp 5.5.1", "Apache License 2.0", "https://github.com/lysine-dev/okhttp", text = LicenseText.APACHE_2_0),
    LibraryNotice("Okio", "Apache License 2.0", "https://github.com/lysine-dev/okio", text = LicenseText.APACHE_2_0),
    LibraryNotice("Guava", "Apache License 2.0", "https://github.com/google/guava", text = LicenseText.APACHE_2_0),
    LibraryNotice("JSpecify", "Apache License 2.0", "https://github.com/jspecify/jspecify", text = LicenseText.APACHE_2_0),
    LibraryNotice(
        "JetBrains annotations",
        "Apache License 2.0",
        "https://github.com/JetBrains/java-annotations",
        text = LicenseText.APACHE_2_0,
    ),
    LibraryNotice(
        "Public Suffix List",
        "Mozilla Public License 2.0（https://mozilla.org/MPL/2.0/）",
        // 元の形の入手先
        "https://publicsuffix.org/list/public_suffix_list.dat",
        note = "OkHttp と Guava が持つ、ドメイン名の末尾の一覧です。",
    ),
)

/** 全文を読む画面の 1 行にまとめる行数の上限（1 行が画面より高くならないよう、長い段落は分ける）。 */
private const val LICENSE_BLOCK_LINES = 12

/**
 * ライセンスの文を、全文を読む画面の行（空行で区切った段落）に分ける。
 * 行末の空白、CRLF の CR、改ページの文字は、表示のためにここで落とす（assets のファイルは元のまま）。
 */
private fun splitLicenseText(text: String): List<String> {
    val blocks = ArrayList<String>()
    val current = ArrayList<String>()

    fun flush() {
        if (current.isNotEmpty()) {
            blocks.add(current.joinToString("\n"))
            current.clear()
        }
    }

    for (raw in text.lines()) {
        val line = raw.replace("\u000C", "").trimEnd()
        if (line.isEmpty()) {
            flush()
        } else {
            current.add(line)
            if (current.size >= LICENSE_BLOCK_LINES) flush()
        }
    }
    flush()
    return blocks
}

/** assets のライセンスの文を読んで、段落に分ける。ファイルを読むので、画面のスレッドでは呼ばない。読めなければ null。 */
private fun readLicenseBlocks(context: Context, license: LicenseText): List<String>? =
    try {
        val text = context.assets.open("licenses/${license.asset}").bufferedReader(Charsets.UTF_8).use { it.readText() }
        splitLicenseText(text)
    } catch (e: IOException) {
        // APK に入れてあるファイルなので、ふつうは起きない。画面には「読めませんでした」と出し、原因は記録に残す
        Log.w(TAG, "ライセンスの文を読めなかった: ${license.asset}", e)
        null
    }

/** アプリの版（versionName）。取れなければ null。 */
private fun appVersion(context: Context): String? =
    try {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(context.packageName, 0).versionName
    } catch (e: PackageManager.NameNotFoundException) {
        // 自分自身のパッケージなので、ふつうは起きない。起きたら版を「不明」と出し、原因は記録に残す
        Log.w(TAG, "アプリの版を取れなかった", e)
        null
    }

/** 端末のデコーダ 1 つ分。 */
private class DecoderRow(val name: String, val types: String, val video: Boolean, val hardware: Boolean)

/**
 * 端末のデコーダの一覧（映像を先に、次に音声。それぞれ HW を先に）。数十ミリ秒かかることがあるので、画面のスレッドでは呼ばない。
 * 取れなければ null。
 */
private fun deviceDecoders(): List<DecoderRow>? =
    try {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            // 別名（同じデコーダの、もう 1 つの名前。Android 10 以降）は出さない
            .filter { !it.isEncoder && !(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && it.isAlias) }
            .mapNotNull { info ->
                val types = info.supportedTypes.filter { it.startsWith("video/") || it.startsWith("audio/") }
                if (types.isEmpty()) {
                    null
                } else {
                    DecoderRow(
                        name = info.name,
                        types = types.joinToString("、"),
                        video = types.any { it.startsWith("video/") },
                        hardware = isHardwareDecoder(info),
                    )
                }
            }
            .sortedWith(compareByDescending<DecoderRow> { it.video }.thenByDescending { it.hardware }.thenBy { it.name })
    } catch (e: RuntimeException) {
        // 端末の側の不具合で一覧が取れないことがある。画面には「取れませんでした」と出し、原因は記録に残す
        Log.w(TAG, "デコーダの一覧を取れなかった", e)
        null
    }

private fun isHardwareDecoder(info: MediaCodecInfo): Boolean =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        info.isHardwareAccelerated
    } else {
        // Android 9 には問い合わせる口がない。Android が持つソフトウェアのデコーダは、名前で見分けられる
        val name = info.name.lowercase()
        !(name.startsWith("omx.google.") || name.startsWith("c2.android.") || name.startsWith("c2.google."))
    }

/**
 * 一覧の 1 行（アプリ自身か、ライブラリ）。ライセンスの全文を開ける行は、右に「›」を出す。
 * 全文のない行は、選んでも何も起きない（十字キーで一覧を送れるよう、行にフォーカスが移るようにしてある）。
 */
@Composable
private fun NoticeRow(notice: LibraryNotice, onOpen: (LicenseText) -> Unit, modifier: Modifier = Modifier) {
    val text = notice.text
    FocusRow(onClick = { if (text != null) onOpen(text) }, modifier = modifier.fillMaxWidth(), minHeight = 60.dp) {
        val dim = LocalTones.current.dim
        Column(Modifier.weight(1f)) {
            Label(notice.name, size = 18.sp, maxLines = 1)
            Label("${notice.license}　${notice.url}", size = 14.sp, color = dim, maxLines = 1)
            if (notice.copyright != null) Label(notice.copyright, size = 14.sp, color = dim, maxLines = 1)
            if (notice.note != null) Label(notice.note, size = 14.sp, color = dim)
        }
        if (text != null) {
            Spacer(Modifier.width(12.dp))
            ChevronGlyph(dim)
        }
    }
}

/**
 * ライセンスの全文を読む画面。段落にフォーカスを移すと、文が送られる（端末のデコーダの一覧と同じ出し方）。
 * @param onBack 戻るキーを押した（一覧へ戻る）
 */
@Composable
private fun LicensePane(license: LicenseText, onBack: () -> Unit) {
    val context = LocalContext.current
    val registry = remember { FocusRegistry<Int>() }
    BackHandler(onBack = onBack)

    // 文は assets から読む。読めてから出す（loaded が false のあいだは「読み込んでいます」）
    var loaded by remember { mutableStateOf(false) }
    var blocks by remember { mutableStateOf<List<String>?>(null) }
    LaunchedEffect(license) {
        val read = withContext(Dispatchers.IO) { readLicenseBlocks(context, license) }
        blocks = read
        loaded = true
        if (!read.isNullOrEmpty()) registry.requestWhenReady(0)
    }

    ScreenFrame(title = license.title) {
        val found = blocks
        when {
            !loaded -> Box(Modifier.weight(1f).fillMaxWidth()) {
                Label("読み込んでいます…", size = 16.sp, color = Palette.TextDim)
            }

            found == null || found.isEmpty() -> Box(Modifier.weight(1f).fillMaxWidth()) {
                Label("ライセンスの文を読めませんでした", size = 16.sp, color = Palette.TextDim)
            }

            else -> Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())) {
                found.forEachIndexed { index, block ->
                    // 選んでも何も起きない。十字キーで文を送れるよう、段落にフォーカスが移るようにしてある
                    FocusRow(onClick = {}, modifier = registry.entry(index).fillMaxWidth(), minHeight = 28.dp) {
                        Label(block, Modifier.weight(1f), size = 14.sp)
                    }
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Label("上下: 送る　戻る: 一覧へ", size = 14.sp, color = Palette.TextDim, maxLines = 1)
    }
}

/**
 * 版とライセンス、ライブラリの一覧、端末のデコーダの一覧（仕様書 10 章）。行にフォーカスを移すと、一覧が送られる。
 * 右に「›」のある行は、決定でライセンスの全文を開く。
 */
@Composable
private fun AboutPane(onBack: () -> Unit) {
    val context = LocalContext.current
    val version = remember { appVersion(context) ?: "不明" }
    val registry = remember { FocusRegistry<Int>() }
    // 一覧の送りの位置。ライセンスの全文から戻ったときに、もとの位置のままにする
    val scroll = rememberScrollState()

    // 開いているライセンスの全文（null なら一覧）と、開いたときの行（戻ったときに、そこへフォーカスを置く）
    var shownLicense by remember { mutableStateOf<LicenseText?>(null) }
    var returnTo by remember { mutableIntStateOf(0) }

    // 端末のデコーダ。取れてから出す（decodersLoaded が false のあいだは「調べています」）
    var decodersLoaded by remember { mutableStateOf(false) }
    var decoders by remember { mutableStateOf<List<DecoderRow>?>(null) }
    LaunchedEffect(Unit) {
        decoders = withContext(Dispatchers.Default) { deviceDecoders() }
        decodersLoaded = true
    }

    // はじめと、ライセンスの全文から戻ったときに、行へフォーカスを置く
    LaunchedEffect(shownLicense) {
        if (shownLicense == null) registry.requestWhenReady(returnTo)
    }

    val shown = shownLicense
    if (shown != null) {
        LicensePane(shown, onBack = { shownLicense = null })
        return
    }

    BackHandler(onBack = onBack)

    // 行の番号: 0 がアプリ自身、次にライブラリ、その続きが端末のデコーダ
    val app = remember(version) {
        LibraryNotice("NetPlayer　版 $version", "Apache License 2.0", REPOSITORY_URL, text = LicenseText.APACHE_2_0)
    }

    ScreenFrame(title = "このアプリについて") {
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(scroll)) {
            NoticeRow(
                app,
                onOpen = {
                    returnTo = 0
                    shownLicense = it
                },
                modifier = registry.entry(0),
            )
            Spacer(Modifier.height(12.dp))
            Label("使っているライブラリ", Modifier.padding(horizontal = 16.dp), size = 16.sp, color = Palette.TextDim)
            Spacer(Modifier.height(4.dp))
            LIBRARIES.forEachIndexed { index, library ->
                NoticeRow(
                    library,
                    onOpen = {
                        returnTo = 1 + index
                        shownLicense = it
                    },
                    modifier = registry.entry(1 + index),
                )
            }
            Spacer(Modifier.height(12.dp))
            Label(
                "この端末のデコーダ（映像は、HW のものだけを再生に使います）",
                Modifier.padding(horizontal = 16.dp),
                size = 16.sp,
                color = Palette.TextDim,
            )
            Spacer(Modifier.height(4.dp))
            val found = decoders
            when {
                !decodersLoaded -> Label("調べています…", Modifier.padding(horizontal = 16.dp), size = 16.sp, color = Palette.TextDim)
                found == null -> Label("一覧を取れませんでした", Modifier.padding(horizontal = 16.dp), size = 16.sp, color = Palette.TextDim)
                found.isEmpty() -> Label("デコーダがありません", Modifier.padding(horizontal = 16.dp), size = 16.sp, color = Palette.TextDim)
                else -> found.forEachIndexed { index, decoder ->
                    // ライブラリの行の続きの番号にする（十字キーで、そのまま下へ送れる）
                    FocusRow(onClick = {}, modifier = registry.entry(1 + LIBRARIES.size + index).fillMaxWidth()) {
                        Column(Modifier.weight(1f)) {
                            Label(decoder.name, size = 16.sp, maxLines = 1)
                            Label(
                                (if (decoder.video) "映像" else "音声") + "　" + decoder.types,
                                size = 14.sp,
                                color = LocalTones.current.dim,
                                maxLines = 1,
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Label(if (decoder.hardware) "HW" else "SW", size = 14.sp, color = LocalTones.current.dim, maxLines = 1)
                    }
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Label("上下: 送る　決定: ライセンスの全文（› の行）　戻る: 設定へ", size = 14.sp, color = Palette.TextDim, maxLines = 1)
    }
}
