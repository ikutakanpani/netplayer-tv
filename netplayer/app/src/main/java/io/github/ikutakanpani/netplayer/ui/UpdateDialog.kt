package io.github.ikutakanpani.netplayer.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.ikutakanpani.netplayer.AppServices
import io.github.ikutakanpani.netplayer.update.UpdateException
import io.github.ikutakanpani.netplayer.update.UpdateInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

/** 更新の小窓の段階。 */
private sealed interface UpdateStep {
    /** 更新するかを尋ねている。 */
    data object Ask : UpdateStep

    /** 端末の設定で、このアプリからのインストールが許可されていない。 */
    data object NeedPermission : UpdateStep

    class Downloading(val percent: Int) : UpdateStep

    /** 端末にインストールを頼んだ（端末の確認の画面が出る）。 */
    data object Installing : UpdateStep

    class Failed(val message: String) : UpdateStep
}

private const val FOCUS_FIRST = "first"

/**
 * 更新の小窓（仕様書 13.1 節）。「更新する」で、APK を取ってきて照らし、端末にインストールを頼む。
 * 端末の確認の画面で認めると、アプリが入れ替わる（このアプリはそこで終わる）。
 * 戻るキーで閉じると、取ってきている途中のものはやめる。
 */
@Composable
internal fun UpdateDialog(app: AppServices, info: UpdateInfo, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val registry = remember { FocusRegistry<String>() }
    var step by remember { mutableStateOf<UpdateStep>(UpdateStep.Ask) }

    fun start() {
        if (!context.packageManager.canRequestPackageInstalls()) {
            step = UpdateStep.NeedPermission
            return
        }
        step = UpdateStep.Downloading(0)
        scope.launch {
            try {
                // 小窓を閉じたら、読んでいる途中でもやめられるようにする
                val file = runInterruptible(Dispatchers.IO) {
                    app.updater.download(info) { percent -> step = UpdateStep.Downloading(percent) }
                }
                step = UpdateStep.Installing
                withContext(Dispatchers.IO) { app.updater.install(file) { message -> step = UpdateStep.Failed(message) } }
            } catch (e: UpdateException) {
                step = UpdateStep.Failed(e.message ?: "更新できませんでした")
            }
        }
    }

    // 段階が替わると、ボタンが入れ替わる。先頭のボタンへフォーカスを置く
    val current = step
    LaunchedEffect(current::class) { registry.requestWhenReady(FOCUS_FIRST) }

    AppDialog(onDismiss = onDismiss, title = "NetPlayer の更新") {
        val message = when (current) {
            UpdateStep.Ask -> "版 ${app.updater.currentVersion()} → ${info.version}　${formatSize(info.apkSize)}"
            UpdateStep.NeedPermission -> "端末の設定で、NetPlayer にアプリのインストールを許可してください。"
            is UpdateStep.Downloading -> "ダウンロード中　${current.percent}%"
            UpdateStep.Installing -> "端末のインストールの確認を待っています。"
            is UpdateStep.Failed -> current.message
        }
        Label(message, size = 16.sp, color = if (current is UpdateStep.Failed) Palette.Error else Palette.TextDim)
        if (current is UpdateStep.Downloading) {
            Spacer(Modifier.height(10.dp))
            Box(Modifier.fillMaxWidth().height(6.dp).clip(CircleShape).background(Palette.Outline)) {
                Box(Modifier.fillMaxWidth(current.percent / 100f).fillMaxHeight().background(Palette.Accent))
            }
        }
        Spacer(Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            val first = registry.entry(FOCUS_FIRST)
            when (current) {
                UpdateStep.Ask -> {
                    ActionButton("更新する", onClick = { start() }, modifier = first)
                    ActionButton("閉じる", onClick = onDismiss)
                }

                UpdateStep.NeedPermission -> {
                    ActionButton(
                        "設定を開く",
                        onClick = {
                            openInstallSettings(context)
                            // 戻ってきたら、もう一度「更新する」から（許可を変えると、端末がアプリを終わらせることが多い。
                            // そのときは、起動時の画面から開き直しになる）
                            step = UpdateStep.Ask
                        },
                        modifier = first,
                    )
                    ActionButton("閉じる", onClick = onDismiss)
                }

                is UpdateStep.Downloading -> ActionButton("やめる", onClick = onDismiss, modifier = first)
                UpdateStep.Installing -> ActionButton("閉じる", onClick = onDismiss, modifier = first)
                is UpdateStep.Failed -> {
                    ActionButton("やり直す", onClick = { start() }, modifier = first)
                    ActionButton("閉じる", onClick = onDismiss)
                }
            }
        }
    }
}

/**
 * このアプリからのインストールを許可する設定（「不明なアプリのインストール」「未知のアプリをインストール」など。名前は端末による）の画面を開く。
 * この画面のない端末では、開発者向けの設定、それもなければ設定の入口を開く。
 */
private fun openInstallSettings(context: Context) {
    val candidates = listOf(
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")),
        Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS),
        Intent(Settings.ACTION_SETTINGS),
    )
    for (intent in candidates) {
        try {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        } catch (e: RuntimeException) {
            // 次の候補へ（この画面がない、開くことを許されていない）
        }
    }
}
