package io.github.ikutakanpani.netplayer

import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import io.github.ikutakanpani.netplayer.ui.AppRoot

/**
 * 画面は 1 つの Activity の中で切り替える（ui/AppRoot）。
 *
 * 画面を消さない指定（FLAG_KEEP_SCREEN_ON）は、再生の画面が再生中だけ付ける。ここでは付けない
 * （一覧や設定を出したまま放置したときは、端末のスクリーンセーバーにまかせる）。
 */
class MainActivity : ComponentActivity() {
    private lateinit var app: AppServices

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 起動してから最初の画面が出るまでの間、明るい地が見えないようにする（画面の地と同じ暗い色）
        window.setBackgroundDrawable(ColorDrawable(Color.rgb(0x0F, 0x13, 0x18)))
        app = AppServices.get(this)
        setContent { AppRoot(app) }
    }

    override fun onDestroy() {
        // 戻るキーでアプリを終えたとき。プロセスはしばらく残るので、サーバへの接続を持ったままにしない。
        // 画面の作り直し（isFinishing が false）では閉じない（すぐ使い直すため）
        if (isFinishing) app.closeAllSources()
        super.onDestroy()
    }
}
