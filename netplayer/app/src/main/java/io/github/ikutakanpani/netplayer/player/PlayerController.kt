package io.github.ikutakanpani.netplayer.player

import android.app.Activity
import android.content.Context
import android.hardware.display.DisplayManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.SurfaceView
import android.widget.FrameLayout
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import io.github.ikutakanpani.netplayer.audio.FlacStreamInfoFix
import io.github.ikutakanpani.netplayer.mkv.LenientMatroskaExtractor
import io.github.ikutakanpani.netplayer.audio.LoudnessAudioProcessor
import androidx.media3.container.NalUnitUtil
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.BaseRenderer
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.RenderersFactory
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.extractor.ts.PesReader
import androidx.media3.extractor.ts.TsExtractor
import androidx.media3.extractor.ts.TsPayloadReader
import io.github.ikutakanpani.netplayer.AudioTrackInfo
import io.github.ikutakanpani.netplayer.PlaybackState
import io.github.ikutakanpani.netplayer.SourceException
import io.github.ikutakanpani.netplayer.source.TsPacketDataSource
import io.github.ikutakanpani.netplayer.ts.BroadcastAdtsReader
import io.github.ikutakanpani.netplayer.ts.BroadcastH262Reader
import io.github.ikutakanpani.netplayer.ts.HdmvDtsReader
import io.github.ikutakanpani.netplayer.ts.HdmvLpcmReader
import io.github.ikutakanpani.netplayer.ts.HdmvTrueHdCoreReader
import io.github.ikutakanpani.netplayer.ts.TsOpusReader
import java.util.Locale
import kotlin.math.abs

/**
 * 再生の中核。実機（Fire TV Stick 4K Max 第2世代）で確かめた設定を、ここ 1 か所にまとめる（仕様書 7 章）。
 *
 * - 映像は HW のデコーダだけを使う。SurfaceView へ直接出し、絵には手を加えない（デインターレースは端末まかせ）
 * - TS は、直した読み手（MPEG-2 のフィールドのまとめ、AAC の時刻）で読む。これがないと放送の録画は約 3 分で止まる
 * - 長さの探索幅は既定の 16 倍から始め、取れなければ 4 倍ずつ広げて開き直す
 * - 1 パケット 192 バイトの TS（M2TS。BD の形式）は、188 バイトの並びにそろえる入力を通して読む。
 *   192 バイトと分かったら BD の形式とみなし、ストリームの種類を BD の決まりで読む（DTS・DTS-HD・LPCM を鳴らす。
 *   TrueHD は、いっしょに入っている AC-3 の中核を鳴らす）
 * - 端末にデコーダがない音声（DTS）は、同梱の FFmpeg のデコーダで復号する
 * - 表示モードは、素材に合うものが一覧にあるときだけ切り替える（一般の配信アプリと同じ扱い）。
 *   切り替えたら、アプリが前面にいるうちに元のモードを明示して戻す（Fire OS 8 の不具合の回避）
 *
 * すべてのメソッドは画面のスレッドから呼ぶ。
 */
class PlayerController(
    private val activity: Activity,
    private val surface: SurfaceView,
    private val onState: (PlaybackState) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private var player: ExoPlayer? = null

    /** 多チャンネルの混ぜ・増幅・リミッター。プレーヤーを作り直しても、同じものを使い回す（増幅の値を引き継ぐ）。 */
    private val loudness = LoudnessAudioProcessor { outputIsStereoOnly() }

    private var uri: Uri? = null
    private var cacheKey: String? = null

    /** 先読みの置き場（AppServices.mediaCache）。なければ、先読みも、置き場からの読み取りもしない。 */
    var cache: Cache? = null

    /** 次のファイルを先読みしているプレーヤー（音も絵も出さない）。 */
    private var preloader: ExoPlayer? = null
    private var sourceFactory: DataSource.Factory? = null
    private var isTs = false
    private var tsFacts = TsFacts()
    private var matchFrameRate = true
    private var startPositionMs = 0L
    private var searchMultiplier = FIRST_SEARCH_MULTIPLIER

    private var everReady = false
    private var waitingForDisplay = false
    private var displayDecided = false
    private var pendingSeekMs = -1L
    private var error: String? = null
    private var notice: String? = null
    private var noticeUntilMs = 0L
    private var ended = false

    private var videoDecoderName = ""
    private var audioDecoderName = ""
    private var videoFormat: Format? = null
    private var audioFormat: Format? = null
    private var originalModeId = 0

    // ---------- 外から使うもの ----------

    /**
     * ファイルを開いて再生を始める。
     * @param startMs 続きから再生する位置。先頭からなら 0
     * @param matchFrameRate 素材に合う表示モードがあれば切り替える（設定）
     */
    fun open(uri: Uri, factory: DataSource.Factory, startMs: Long, matchFrameRate: Boolean, cacheKey: String? = null) {
        // 先読みは、ここで終わらせる（書きかけの分を置き場に確定させてから、同じファイルを開く）
        cancelPreload()
        this.uri = uri
        this.cacheKey = cacheKey
        this.startPositionMs = startMs
        this.matchFrameRate = matchFrameRate
        this.isTs = TS_EXTENSIONS.any { uri.toString().lowercase(Locale.ROOT).endsWith(it) }
        // TS は、パケット長を見分けて 188 バイトの並びにそろえる入力で包む（188 バイトのファイルはそのまま通る）。
        // 包んだ入力は、探索幅を広げて開き直す間も使い回す（見分けは最初の 1 回だけで済む）。
        // 分かったパケット長は、このファイル用の入れ物（facts）に書かせる
        val facts = TsFacts()
        this.tsFacts = facts
        // 入力が開くのを待っている間は、準備の見張り（watchdog）を止める（transferWatch）
        val watched = DataSource.Factory { factory.createDataSource().also { it.addTransferListener(transferWatch) } }
        // 先読みの置き場にある分は、そこから読む（置き場へは書かない。書くのは先読みだけ）。TS のパケットの詰め替えは、その外側
        val cached = cache?.let { readThroughCache(it, watched) } ?: watched
        this.sourceFactory =
            if (isTs) TsPacketDataSource.Factory(cached) { facts.packetSize = it.size } else cached
        this.searchMultiplier = FIRST_SEARCH_MULTIPLIER
        // 前のファイルの形式とデコーダの名前を残さない。この部品は再生の画面 1 回分で使い回すので、残すと、
        // 音声や映像のトラックがないファイルへ移ったときに、前のファイルのものが再生の情報と診断に出続け、
        // 表示モードも前のファイルの映像で選んでしまう。
        // start() では戻さない（探索幅を広げて開き直すときは同じファイルなので、残してよい）
        videoFormat = null
        audioFormat = null
        videoDecoderName = ""
        audioDecoderName = ""
        if (originalModeId == 0) originalModeId = currentMode().modeId
        activity.getSystemService(DisplayManager::class.java).registerDisplayListener(displayListener, main)
        start()
    }

    /**
     * 音量ブースト（dB。0 = オフ）。再生中に変えると、すぐ効く。上限を超える分はリミッターが抑えるので、音は割れない。
     */
    var boostDb: Int
        get() = loudness.boostDb
        set(value) {
            loudness.boostDb = value
        }

    /**
     * 5.1ch・7.1ch の PCM が、2ch に落とされて出ていくか（そのときだけ、アプリの中で 2ch に混ぜる。仕様書 7.5 節）。
     *
     * 端末に「5.1ch の PCM を、ミキサーを通さずに出せるか」を聞いて決める。出せるなら、受ける機器へ 5.1ch のまま
     * 届くので混ぜない。出せないなら、端末のミキサー（確認した機種では 2ch 固定）が 2ch に落とすので、その前に
     * アプリの中で混ぜる（端末にまかせると、混ぜたあと全体が半分に下がる）。
     *
     * 受ける機器の申告（HDMI の出力のチャンネル数）では決めない。確認した機種で、機器が 8ch までの PCM を受けると
     * 申告していても、端末は 5.1ch を直接は出せず、ミキサーで 2ch に落としていた（版 1.12。実機で確認）。
     * 申告は、記録に出すだけ。
     */
    private fun outputIsStereoOnly(): Boolean {
        val surround = android.media.AudioFormat.Builder()
            .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(48_000)
            .setChannelMask(android.media.AudioFormat.CHANNEL_OUT_5POINT1)
            .build()
        val media = android.media.AudioAttributes.Builder()
            .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
            .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MOVIE)
            .build()
        val direct = Build.VERSION.SDK_INT >= 29 && AudioTrack.isDirectPlaybackSupported(surround, media)
        val declared = activity.getSystemService(AudioManager::class.java)
            .getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .filter { it.type in HDMI_DEVICE_TYPES }
            .flatMap { it.channelCounts.toList() }
        android.util.Log.i("NetPlayer", "output: direct 5.1 PCM=$direct, hdmi declares channels=$declared")
        return !direct
    }

    fun playPause() {
        val p = player ?: return
        if (p.isPlaying || p.playWhenReady) p.pause() else p.play()
        publish()
    }

    /** 決まった秒数だけ動かす。続けて押された分をまとめ、最後の入力から 0.4 秒後に 1 回だけシークする。 */
    fun seekBy(deltaMs: Long) {
        val p = player ?: return
        if (!p.isCurrentMediaItemSeekable) return
        val base = if (pendingSeekMs >= 0) pendingSeekMs else p.currentPosition
        val duration = p.duration.takeIf { it != C.TIME_UNSET } ?: Long.MAX_VALUE
        pendingSeekMs = (base + deltaMs).coerceIn(0, maxOf(0, duration - 1000))
        main.removeCallbacks(commitSeek)
        main.postDelayed(commitSeek, SEEK_DEBOUNCE_MS)
        publish()
    }

    fun audioTracks(): List<AudioTrackInfo> {
        val p = player ?: return emptyList()
        return audioEntries(p).mapIndexed { index, (group, i) ->
            val supported = playable(group, i)
            AudioTrackInfo(
                index = index,
                label = audioLabel(group.getTrackFormat(i), supported, exceeds = exceedsCapabilities(group, i)),
                selected = group.isTrackSelected(i),
                playable = supported,
            )
        }
    }

    fun selectAudio(index: Int) {
        val p = player ?: return
        val (group, i) = audioEntries(p).getOrNull(index) ?: return
        if (!playable(group, i)) return
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, i))
            .build()
    }

    /**
     * 音声のストリームを、ファイルに書かれた順で返す（まとまりと、その中の番号の組）。
     *
     * Media3 の currentTracks は、受け持つレンダラの順（端末のデコーダと PCM が先、同梱の FFmpeg が後）に
     * まとまりを並べるので、そのままだと DTS がいつも最後になる。まとまりの名前は、読み手がトラックを作った順の
     * 番号（ProgressiveMediaPeriod が付ける "0"、"1"、…）なので、その順に並べ直す。
     */
    private fun audioEntries(p: ExoPlayer): List<Pair<Tracks.Group, Int>> {
        val entries = ArrayList<Pair<Tracks.Group, Int>>()
        for (group in p.currentTracks.groups) {
            if (group.type != C.TRACK_TYPE_AUDIO) continue
            for (i in 0 until group.length) entries += group to i
        }
        // sortedBy は、同じ値どうしの順を変えない。番号として読めない名前は、後ろへ回す
        return entries.sortedBy { it.first.mediaTrackGroup.id.toIntOrNull() ?: Int.MAX_VALUE }
    }

    /** 再生の情報（画面に出す）。 */
    fun mediaInfo(): List<Pair<String, String>> {
        val v = videoFormat
        val a = audioFormat
        val rows = ArrayList<Pair<String, String>>()
        if (v != null) {
            rows += "映像" to "${codecName(v.sampleMimeType)} ${v.width}×${v.height} ${scanLabel(v)}"
        }
        if (a != null) rows += "音声" to audioLabel(a, true)
        return rows
    }

    /** 診断の表示（仕様書 9.5 節）。 */
    fun diagnostics(): String {
        val p = player ?: return ""
        val c = p.videoDecoderCounters
        c?.ensureUpdated()
        val m = currentMode()
        return buildString {
            append("映像 $videoDecoderName\n")
            // PCM（LPCM）はデコーダを通らない。デコーダを用意した知らせも来ないので、名前は形式から決める
            // （音声を切り替えたあとに、前の音声のデコーダの名前を出さない）
            val pcm = audioFormat?.sampleMimeType == MimeTypes.AUDIO_RAW
            append("音声 ${if (pcm) "デコーダなし（PCM）" else audioDecoderName}\n")
            append("表示 ${m.physicalWidth}×${m.physicalHeight} ${"%.2f".format(m.refreshRate)}Hz\n")
            append("描画 ${c?.renderedOutputBufferCount ?: 0}  コマ落ち ${c?.droppedBufferCount ?: 0}\n")
            append("バッファ ${p.totalBufferedDuration / 1000} 秒")
            // 音声の処理（混ぜ・増幅）が働いているときだけ、その中身と、リミッターがいちばん深く下げた幅を出す
            if (loudness.isMixing() || loudness.boostDb != 0) {
                append("\n音量 ")
                if (loudness.isMixing()) append("2ch に混ぜる ")
                if (loudness.boostDb != 0) append("ブースト +${loudness.boostDb}dB ")
                append("抑えた幅 ${"%.1f".format(loudness.deepestReductionDb())}dB")
            }
            // 188 バイトでない TS のときだけ、見分けた結果を出す（詰め替えが効いているかを実機で確かめるため）
            val packetSize = tsFacts.packetSize
            if (isTs && packetSize != TS_PACKET_SIZE) {
                append("\n入力 TS ${packetSize} バイト")
                if (packetSize == M2TS_PACKET_SIZE) append("（BD の形式として読む）")
            }
        }
    }

    /** 再生をやめる。表示モードを変えていたら、元へ明示して戻す。 */
    fun stop() {
        cancelPreload()
        release()
        restoreDisplayMode()
        runCatching {
            activity.getSystemService(DisplayManager::class.java).unregisterDisplayListener(displayListener)
        }
    }

    val positionMs: Long get() = player?.currentPosition ?: 0
    val durationMs: Long get() = player?.duration?.takeIf { it != C.TIME_UNSET } ?: -1
    val isSeekable: Boolean get() = player?.isCurrentMediaItemSeekable ?: false

    // ---------- 中身 ----------

    private fun start() {
        release()
        val uri = uri ?: return
        val factory = sourceFactory ?: return
        everReady = false
        displayDecided = false
        waitingForDisplay = false
        error = null
        ended = false

        // 映像は HW のデコーダだけ。音声はソフトウェアのデコーダが普通なので絞らない
        val selector = MediaCodecSelector { mime, secure, tunneling ->
            val all = MediaCodecUtil.getDecoderInfos(mime, secure, tunneling)
            if (MimeTypes.isVideo(mime)) all.filter { it.hardwareAccelerated } else all
        }
        // 音声の出力の手前に、多チャンネルの混ぜ・増幅・リミッターの処理を差し込む（audio/LoudnessAudioProcessor）
        val renderers = object : DefaultRenderersFactory(activity) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioOutputPlaybackParams: Boolean,
            ): AudioSink = DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(enableFloatOutput)
                .setEnableAudioOutputPlaybackParameters(enableAudioOutputPlaybackParams)
                .setAudioProcessors(arrayOf<AudioProcessor>(loudness))
                .build()

        }
            .setMediaCodecSelector(selector)
            .setEnableDecoderFallback(false)
            // 端末のデコーダが先。なければ同梱の FFmpeg（DTS）
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)

        // TS のほか（MP4、MKV）は Media3 の標準の読み手。FLAC の見出しの「全体のサンプル数」だけ、0 に書き換える
        // （つないで作った MKV で、端末のデコーダが途中で復号をやめるのを防ぐ。audio/FlacStreamInfoFix）
        // MKV は、読めない形で圧縮されたトラック（zlib の字幕など）だけを読み飛ばす（mkv/LenientMatroskaExtractor）
        val extractors: ExtractorsFactory =
            if (isTs) tsExtractors(tsFacts, searchMultiplier) else otherExtractors()

        // Media3 の既定（最大 約 144MB）は 32 ビットの端末には大きい。実機では 48MB で足りた
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(15_000, 50_000, 1_500, 3_000)
            .setTargetBufferBytes(BUFFER_BYTES)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()

        val trackSelector = DefaultTrackSelector(activity)
        // アプリが自分で鳴らせる形式を、この並びの順で先に選ぶ（仕様書 4.4 節）: AAC、DTS 系と TrueHD（同梱の FFmpeg）、
        // PCM（BD の LPCM。デコーダが要らない）、MPEG 音声の Layer 2（同梱の FFmpeg）。どれもないときだけ、再生できる
        // ほかの形式（AC-3 など。端末まかせ）。
        // 同じ形式が何本もあるときは、チャンネル数の多いもの、その次にファイルに書かれた順で先のものになる
        trackSelector.setParameters(
            trackSelector.buildUponParameters().setPreferredAudioMimeTypes(
                MimeTypes.AUDIO_AAC,
                MimeTypes.AUDIO_DTS_HD,
                MimeTypes.AUDIO_DTS,
                MimeTypes.AUDIO_DTS_EXPRESS,
                MimeTypes.AUDIO_TRUEHD,
                MimeTypes.AUDIO_RAW,
                MimeTypes.AUDIO_MPEG_L2,
            )
        )

        val p = ExoPlayer.Builder(activity, renderers)
            .setMediaSourceFactory(DefaultMediaSourceFactory(factory, extractors))
            .setLoadControl(loadControl)
            .setTrackSelector(trackSelector)
            .build()
        // 表示モードは自分で選ぶので、Media3 の自動の切り替えは止める
        p.videoChangeFrameRateStrategy = C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF
        p.setAudioAttributes(AudioAttributes.DEFAULT, /* handleAudioFocus= */ true)
        p.setVideoSurfaceView(surface)
        p.addListener(listener)
        p.addAnalyticsListener(analytics)
        p.setMediaItem(mediaItemOf(uri, cacheKey))
        if (startPositionMs > 0) p.seekTo(startPositionMs)
        // 表示モードを決めるまでは、再生を始めない
        p.playWhenReady = false
        p.prepare()
        player = p
        main.postDelayed(tick, TICK_MS)
        main.postDelayed(watchdog, PREPARE_TIMEOUT_MS)
        publish()
    }

    /** TS のほか（MP4、MKV）の読み手。 */
    private fun otherExtractors(): ExtractorsFactory =
        FlacStreamInfoFix.wrap(LenientMatroskaExtractor.wrap(DefaultExtractorsFactory()))

    private fun mediaItemOf(uri: Uri, cacheKey: String?): MediaItem =
        MediaItem.Builder().setUri(uri).setCustomCacheKey(cacheKey).build()

    /** 置き場にある分は置き場から、ない分は上流から読む入力（置き場へは書かない）。 */
    private fun readThroughCache(cache: Cache, upstream: DataSource.Factory): DataSource.Factory =
        CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(upstream)
            .setCacheWriteDataSinkFactory(null)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)

    // ---------- 次のファイルの先読み（仕様書 7.8 節） ----------

    /**
     * 次のファイルを、音も絵も出さないプレーヤーで開き、開くときに読む所（先頭、索引、末尾）と、はじめの数十秒分を、
     * 置き場に書いておく。そのファイルを本当に開くとき、置き場にある分はサーバへ取りに行かずに読める
     * （応答の遅いサーバでは、開くたびの待ちがなくなる）。
     *
     * デコーダは使わない（映像と音声の「何もしない」レンダラーを渡す。端末の HW デコーダは 1 つしか使えないことがある）。
     * 失敗しても、いまの再生には何も知らせない（先読みがないだけで、あとで普通に開ける）。
     */
    fun preload(uri: Uri, factory: DataSource.Factory, cacheKey: String) {
        cancelPreload()
        val cache = cache ?: return
        val ts = TS_EXTENSIONS.any { uri.toString().lowercase(Locale.ROOT).endsWith(it) }
        val writing: DataSource.Factory = CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(factory)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        val facts = TsFacts()
        val source = if (ts) TsPacketDataSource.Factory(writing) { facts.packetSize = it.size } else writing
        val extractors = if (ts) tsExtractors(facts, FIRST_SEARCH_MULTIPLIER) else otherExtractors()
        val renderers = RenderersFactory { _, _, _, _, _ ->
            arrayOf<Renderer>(IdleRenderer(C.TRACK_TYPE_VIDEO), IdleRenderer(C.TRACK_TYPE_AUDIO))
        }
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(PRELOAD_MS, PRELOAD_MS, 1_000, 1_000)
            .setTargetBufferBytes(PRELOAD_BYTES)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()
        val p = ExoPlayer.Builder(activity, renderers)
            .setMediaSourceFactory(DefaultMediaSourceFactory(source, extractors))
            .setLoadControl(loadControl)
            .build()
        p.addListener(object : Player.Listener {
            override fun onIsLoadingChanged(isLoading: Boolean) {
                // 決めた量まで読み終えた（または、ファイルの終わりまで読んだ）。プレーヤーは片付ける。置き場の分は残る
                if (!isLoading && preloader === p && p.totalBufferedDuration > 0) {
                    Log.i(TAG, "preload: done, ${p.totalBufferedDuration / 1000} s buffered")
                    cancelPreload()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.w(TAG, "preload: failed (${error.errorCodeName})")
                if (preloader === p) cancelPreload()
            }
        })
        p.setMediaItem(mediaItemOf(uri, cacheKey))
        p.playWhenReady = false
        p.prepare()
        preloader = p
        Log.i(TAG, "preload: started")
    }

    /** 先読みをやめる（読んだ分は置き場に残る）。 */
    fun cancelPreload() {
        preloader?.release()
        preloader = null
    }

    /** 何もしないレンダラー。トラックを選ばせて、読み込みだけを進めるためのもの（デコーダを作らない）。 */
    private class IdleRenderer(type: Int) : BaseRenderer(type) {
        override fun getName(): String = "idle"

        override fun render(positionUs: Long, elapsedRealtimeUs: Long) = Unit

        override fun isReady(): Boolean = false

        override fun isEnded(): Boolean = false

        override fun supportsFormat(format: Format): Int = RendererCapabilities.create(
            if (MimeTypes.getTrackType(format.sampleMimeType) == trackType) C.FORMAT_HANDLED else C.FORMAT_UNSUPPORTED_TYPE,
        )
    }

    private fun tsExtractors(facts: TsFacts, searchMultiplier: Int): ExtractorsFactory {
        val flags = DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES or
            DefaultTsPayloadReaderFactory.FLAG_ENABLE_HDMV_DTS_AUDIO_STREAMS
        val searchBytes = TsExtractor.DEFAULT_TIMESTAMP_SEARCH_BYTES * searchMultiplier
        val base = DefaultTsPayloadReaderFactory(flags)
        val readers = object : TsPayloadReader.Factory {
            override fun createInitialPayloadReaders() = base.createInitialPayloadReaders()

            override fun createPayloadReader(streamType: Int, esInfo: TsPayloadReader.EsInfo): TsPayloadReader? {
                // 192 バイトのパケットなら BD の形式とみなす。BD の印（番組の登録記述子 "HDMV"）は、ここからは見えない。
                // パケット長は、入力を開いた時点（TsPacketDataSource）で分かっている。ここが呼ばれるのは、同じ読み込みの
                // スレッドが、そのあとで PMT まで読み進めたときなので、必ず間に合う
                if (facts.packetSize == M2TS_PACKET_SIZE) {
                    when (streamType) {
                        // DTS。中核だけ
                        0x82 -> return PesReader(
                            HdmvDtsReader(esInfo.language, esInfo.roleFlags, MimeTypes.AUDIO_DTS, MimeTypes.VIDEO_MP2T)
                        )
                        // DTS-HD（0x85: High Resolution、0x86: Master Audio）。中核と拡張が別の PES で届くので、
                        // 1 つのサンプルにまとめる読み手で読む。Media3 の既定は 0x86 を別のもの（SCTE-35）として扱う
                        0x85, 0x86 -> return PesReader(
                            HdmvDtsReader(esInfo.language, esInfo.roleFlags, MimeTypes.AUDIO_DTS_HD, MimeTypes.VIDEO_MP2T)
                        )
                        // LPCM。PCM のまま渡す（デコーダは通らない）。Media3 の既定は 0x80 を MPEG-2 の映像として
                        // 読もうとし、形式が出ないまま準備が終わらなくなる。
                        // PesReader で包むのは読み手の側（形式が出ないまま流れが続いたら、非対応の形式を出すため）
                        0x80 -> return HdmvLpcmReader.createPayloadReader(
                            esInfo.language, esInfo.roleFlags, MimeTypes.VIDEO_MP2T
                        )
                        // TrueHD。Dolby はアプリでは復号しない。BD では同じ流れに AC-3 の中核が入っているので、
                        // それだけを取り出して、端末の AC-3 のデコーダで鳴らす
                        0x83 -> return HdmvTrueHdCoreReader(esInfo.language, esInfo.roleFlags, MimeTypes.VIDEO_MP2T)
                        // 字幕（PGS）、メニューの絵（IG）、文字の字幕。第 1 版では読まない
                        0x90, 0x91, 0x92 -> return null
                    }
                }
                // Opus（PES のプライベートデータ + 登録記述子 "Opus"）。Media3 の既定は読まない。
                // Media3 は、プライベートデータ（0x06）のストリームの種類を記述子から決め直してから、ここを呼ぶ。
                // Opus の記述子は知らないので、種類は「不明」で届く。種類ではなく、記述子で見分ける
                TsOpusReader.create(esInfo.descriptorBytes, esInfo.language, esInfo.roleFlags, MimeTypes.VIDEO_MP2T)
                    ?.let { return PesReader(it) }
                return when (streamType) {
                    // MPEG-2 の映像: フィールド 2 枚の絵を 1 つにまとめる読み手
                    0x02 -> PesReader(BroadcastH262Reader(MimeTypes.VIDEO_MP2T))
                    // AAC（ADTS）: 時刻のない PES で止まらない読み手
                    0x0F -> PesReader(BroadcastAdtsReader(false, esInfo.language, esInfo.roleFlags, MimeTypes.VIDEO_MP2T))
                    else -> base.createPayloadReader(streamType, esInfo)
                }
            }
        }
        return ExtractorsFactory {
            arrayOf<Extractor>(TsExtractor(TsExtractor.MODE_SINGLE_PMT, TimestampAdjuster(0), readers, searchBytes))
        }
    }

    private fun release() {
        main.removeCallbacks(tick)
        main.removeCallbacks(watchdog)
        main.removeCallbacks(commitSeek)
        main.removeCallbacks(displayTimeout)
        pendingSeekMs = -1
        player?.release()
        player = null
    }

    private val commitSeek = Runnable {
        val target = pendingSeekMs
        pendingSeekMs = -1
        if (target >= 0) player?.seekTo(target)
        publish()
    }

    private val tick = object : Runnable {
        override fun run() {
            if (player == null) return
            publish()
            main.postDelayed(this, TICK_MS)
        }
    }

    /**
     * 入力の開き方を見て、準備の見張りの時計を動かす（仕様書 7.1 節）。サーバへ要求を出して応答を待っている間は、時計を
     * 止める。応答が来たら、そこから数え直す。応答の遅いサーバ（要求 1 回に十数秒）では、MKV の準備に要求が 3 回要り、
     * 止めないと、ファイルに問題がなくても見張りが切れる（実機で確認）。応答が来ないときの時間切れは、入力の部品が出す。
     * 呼ばれるのは Media3 の読み込みのスレッド。
     */
    private val transferWatch = object : TransferListener {
        override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
            main.post { main.removeCallbacks(watchdog) }
        }

        override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
            main.post {
                main.removeCallbacks(watchdog)
                if (player != null && !everReady && error == null) main.postDelayed(watchdog, PREPARE_TIMEOUT_MS)
            }
        }

        override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) = Unit

        override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
    }

    /** 準備が終わらないファイルを、待ち続けないための見張り。 */
    private val watchdog = Runnable {
        if (player != null && !everReady && error == null) {
            fail("このファイルは開けませんでした（準備が終わりません）")
        }
    }

    private fun fail(message: String) {
        error = message
        release()
        publish()
    }

    private fun notify(text: String) {
        notice = text
        noticeUntilMs = SystemClock.elapsedRealtime() + NOTICE_MS
    }

    private fun publish() {
        val p = player
        if (notice != null && SystemClock.elapsedRealtime() > noticeUntilMs) notice = null
        onState(
            PlaybackState(
                playing = p?.isPlaying ?: false,
                buffering = p != null && (p.playbackState == Player.STATE_BUFFERING || waitingForDisplay),
                positionMs = p?.currentPosition ?: 0,
                durationMs = p?.duration?.takeIf { it != C.TIME_UNSET } ?: -1,
                seekable = p?.isCurrentMediaItemSeekable ?: false,
                pendingSeekMs = pendingSeekMs,
                ended = ended,
                error = error,
                notice = notice,
            )
        )
    }

    private val listener = object : Player.Listener {
        override fun onPlaybackStateChanged(state: Int) {
            val p = player ?: return
            when (state) {
                Player.STATE_READY -> {
                    everReady = true
                    if (isTs && p.duration == C.TIME_UNSET && searchMultiplier < MAX_SEARCH_MULTIPLIER) {
                        // 長さが取れなかった。探索幅を広げて開き直す
                        searchMultiplier *= 4
                        main.post { start() }
                        return
                    }
                    if (!displayDecided) decideDisplayMode()
                }
                Player.STATE_ENDED -> {
                    ended = true
                }
                else -> Unit
            }
            publish()
        }

        override fun onTracksChanged(tracks: Tracks) {
            var hasAudio = false
            var playableAudio = false
            var firstUnsupported: Format? = null
            for (group in tracks.groups) {
                if (group.type != C.TRACK_TYPE_AUDIO) continue
                for (i in 0 until group.length) {
                    hasAudio = true
                    if (playable(group, i)) playableAudio = true
                    else if (firstUnsupported == null) firstUnsupported = group.getTrackFormat(i)
                }
            }
            if (hasAudio && !playableAudio) {
                // BD の形式の TS の、中核のない TrueHD や見出しの読めない LPCM も、非対応の音声のトラックとしてここに出る
                // （読み手が、非対応の形式を出す）。
                // TrueHD から取り出した AC-3 の中核を端末が復号できないときは、元が TrueHD だと分かる名前にする
                val name = codecName(firstUnsupported?.sampleMimeType).let {
                    if (firstUnsupported?.label == HdmvTrueHdCoreReader.LABEL_TRUEHD_CORE) "TrueHD の中の $it" else it
                }
                notify("このファイルの音声（$name）には対応していません")
            }
            publish()
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) = fit(videoSize)

        override fun onPlayerError(e: PlaybackException) {
            fail(describe(e))
        }
    }

    private val analytics = object : androidx.media3.exoplayer.analytics.AnalyticsListener {
        override fun onVideoDecoderInitialized(
            eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
            decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long,
        ) {
            videoDecoderName = decoderName
        }

        override fun onAudioDecoderInitialized(
            eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
            decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long,
        ) {
            audioDecoderName = decoderName
        }

        override fun onVideoInputFormatChanged(
            eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
            format: Format, decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?,
        ) {
            videoFormat = format
        }

        override fun onAudioInputFormatChanged(
            eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
            format: Format, decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?,
        ) {
            audioFormat = format
        }
    }

    // ---------- 表示モード（仕様書 7.4 節） ----------

    @Suppress("DEPRECATION")
    private fun currentMode(): Display.Mode = activity.windowManager.defaultDisplay.mode

    /**
     * 素材に合う表示モードを選ぶ。合うものが一覧になければ、何もしない
     * （24Hz 系を受けない表示機器では、59.94Hz のまま 3:2 で出す。一般の配信アプリと同じ扱い）。
     *
     * ただし、同じ再生の画面で前のファイルに合わせて切り替えていたときは、切り替える前のモードへ戻す
     * （仕様書 7.4 節）。戻さないと、たとえば 50Hz に切り替えたまま、23.976p のファイルを再生してしまう
     * （はじめからそのファイルを開けば 59.94Hz で出るのに、前後のファイルへ移ったときだけかくつく）。
     */
    private fun decideDisplayMode() {
        displayDecided = true
        val p = player ?: return
        val target = if (matchFrameRate) pickMode() else null
        if (target != null) {
            if (target.modeId == currentMode().modeId) {
                p.play()
                return
            }
            waitingForDisplay = true
            activity.window.attributes = activity.window.attributes.apply { preferredDisplayModeId = target.modeId }
            // 切り替わった知らせが来なければ、そのままのモードで再生する
            main.postDelayed(displayTimeout, DISPLAY_SWITCH_TIMEOUT_MS)
            return
        }
        // 合うモードがない・フレームレートが分からない。前のファイルで切り替えていなければ
        // （窓の指定が 0 か、元のモードのまま）、何もしないで再生する
        val requested = activity.window.attributes.preferredDisplayModeId
        if (originalModeId == 0 || requested == 0 || requested == originalModeId) {
            p.play()
            return
        }
        // 前のファイルで切り替えている。元のモードを明示して指定し直す（再生をやめるときの戻し方と同じ）
        val alreadyBack = currentMode().modeId == originalModeId
        if (!alreadyBack) waitingForDisplay = true
        activity.window.attributes = activity.window.attributes.apply { preferredDisplayModeId = originalModeId }
        if (alreadyBack) {
            // いまがもう元のモード（前の切り替えが効いていなかった）。切り替わった知らせは来ないので、待たない
            p.play()
            return
        }
        // 切り替えのときと同じ待ちを通してから再生する。知らせが来なければ、そのままのモードで再生する
        main.postDelayed(displayTimeout, DISPLAY_SWITCH_TIMEOUT_MS)
    }

    @Suppress("DEPRECATION")
    private fun pickMode(): Display.Mode? {
        val rate = contentRate() ?: return null
        val now = currentMode()
        val candidates = activity.windowManager.defaultDisplay.supportedModes.filter {
            it.physicalWidth == now.physicalWidth && it.physicalHeight == now.physicalHeight
        }
        // 素材のコマ数（インターレースはフィールドの数）の 1 倍か 2 倍に合うモード。倍のほうを優先する。
        // 許す差は 0.02%。59.94Hz と 60Hz、23.976Hz と 24Hz の差はちょうど 0.1% なので、
        // 0.1% まで許すと区別がつかなくなる（別のモードとして扱う）
        for (multiple in intArrayOf(2, 1)) {
            val wanted = rate * multiple
            candidates.firstOrNull { abs(it.refreshRate - wanted) / wanted < MODE_TOLERANCE }?.let { return it }
        }
        return null
    }

    /** 素材の、1 秒あたりの絵の数。インターレースはフィールドの数（59.94i なら 59.94）。分からなければ null。 */
    private fun contentRate(): Float? {
        val f = videoFormat ?: return null
        if (f.sampleMimeType == MimeTypes.VIDEO_MPEG2) {
            val (frameRate, interlaced) = mpeg2Info(f) ?: return null
            return if (interlaced) frameRate * 2 else frameRate
        }
        if (f.frameRate > 0) {
            val interlaced = f.sampleMimeType == MimeTypes.VIDEO_H264 && h264Interlaced(f)
            return if (interlaced) f.frameRate * 2 else f.frameRate
        }
        return null
    }

    private val displayTimeout = Runnable { resumeAfterDisplaySwitch() }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (!waitingForDisplay) return
            // 切り替わった直後は絵が出ないことがあるので、少し待ってから再生する
            main.removeCallbacks(displayTimeout)
            main.postDelayed(displayTimeout, DISPLAY_SETTLE_MS)
        }
    }

    private fun resumeAfterDisplaySwitch() {
        if (!waitingForDisplay) return
        waitingForDisplay = false
        player?.play()
        publish()
    }

    /**
     * 表示モードを、変える前のものへ明示して戻す。
     * システムまかせで戻すと、Fire OS 8 では画面更新の周期が前のモードの値のまま残り、ホーム画面がかくつく。
     */
    private fun restoreDisplayMode() {
        val requested = activity.window.attributes.preferredDisplayModeId
        if (originalModeId != 0 && requested != 0 && requested != originalModeId) {
            activity.window.attributes = activity.window.attributes.apply { preferredDisplayModeId = originalModeId }
        }
    }

    // ---------- 表示の補助 ----------

    /** 画素のアスペクト比を守って、画面に収める（1440×1080 は横に引き伸ばして 16:9）。 */
    private fun fit(size: VideoSize) {
        if (size.width == 0 || size.height == 0) return
        val parent = surface.parent as? FrameLayout ?: return
        if (parent.width == 0 || parent.height == 0) return
        val aspect = size.width * size.pixelWidthHeightRatio / size.height
        var w = parent.width
        var h = (w / aspect).toInt()
        if (h > parent.height) {
            h = parent.height
            w = (h * aspect).toInt()
        }
        surface.layoutParams = FrameLayout.LayoutParams(w, h, Gravity.CENTER)
    }

    private fun scanLabel(f: Format): String = when (f.sampleMimeType) {
        MimeTypes.VIDEO_MPEG2 -> mpeg2Info(f)?.let { (rate, interlaced) ->
            if (interlaced) "%.2fi".format(rate * 2) else "%.2fp".format(rate)
        } ?: ""
        else -> if (f.frameRate > 0) "%.3fp".format(f.frameRate) else ""
    }

    /** MPEG-2 のシーケンスヘッダと拡張から、(フレームレート, インターレースか) を読む。 */
    private fun mpeg2Info(f: Format): Pair<Float, Boolean>? {
        val csd = f.initializationData.firstOrNull() ?: return null
        var rateCode = -1
        var progressive = -1
        var i = 0
        while (i + 7 < csd.size) {
            if (csd[i].toInt() == 0 && csd[i + 1].toInt() == 0 && csd[i + 2].toInt() == 1) {
                val code = csd[i + 3].toInt() and 0xFF
                if (code == 0xB3) rateCode = csd[i + 7].toInt() and 0x0F
                if (code == 0xB5 && (csd[i + 4].toInt() and 0xF0) == 0x10) progressive = (csd[i + 5].toInt() shr 3) and 1
            }
            i++
        }
        val rate = MPEG2_FRAME_RATES.getOrNull(rateCode - 1) ?: return null
        return rate to (progressive == 0)
    }

    private fun h264Interlaced(f: Format): Boolean = runCatching {
        val csd = f.initializationData.firstOrNull() ?: return false
        var off = 0
        while (off + 3 < csd.size && !(csd[off].toInt() == 0 && csd[off + 1].toInt() == 0 && csd[off + 2].toInt() == 1)) off++
        !NalUnitUtil.parseSpsNalUnit(csd, off + 3, csd.size).frameMbsOnlyFlag
    }.getOrDefault(false)

    /**
     * そのトラックを再生できるとみなすか。
     *
     * 端末のデコーダが申告する範囲を超える形式（例: AAC の 96kHz。申告は 48kHz まで）は、Media3 が
     * 「申告の範囲を超える」と判定するが、ほかに再生できるトラックがなければ選んで再生を試み、実際には鳴ることが多い。
     * これを「非対応」と扱うと、鳴っているのに「対応していません」と出る（利用者の報告）。再生を試みるものは、再生できるものに数える。
     */
    private fun playable(group: Tracks.Group, index: Int): Boolean =
        group.isTrackSupported(index, /* allowExceedsCapabilities= */ true)

    /** デコーダの申告の範囲を超える形式か（再生は試みる。鳴るかは保証しない）。 */
    private fun exceedsCapabilities(group: Tracks.Group, index: Int): Boolean =
        group.getTrackSupport(index) == C.FORMAT_EXCEEDS_CAPABILITIES

    /** 選ばれている映像のトラックが、デコーダの申告（プロファイル、レベル、大きさ）を超えているか。 */
    private fun videoExceedsCapabilities(): Boolean {
        val groups = player?.currentTracks?.groups ?: return false
        return groups.any { g ->
            g.type == C.TRACK_TYPE_VIDEO && (0 until g.length).any { g.isTrackSelected(it) && exceedsCapabilities(g, it) }
        }
    }

    private fun audioLabel(f: Format, supported: Boolean, exceeds: Boolean = false): String {
        val name = codecName(f.sampleMimeType)
        val channels = when (f.channelCount) {
            1 -> "モノラル"
            2 -> "2ch"
            6 -> "5.1ch"
            8 -> "7.1ch"
            Format.NO_VALUE -> ""
            else -> "${f.channelCount}ch"
        }
        // PCM は、1 サンプルのビット数も出す（例: 「LPCM 2ch 24bit」）。BD の 20 ビットは 24 ビットの器で届くので、
        // 読み手が付けた印で見分ける
        val bits = when {
            f.sampleMimeType != MimeTypes.AUDIO_RAW -> ""
            f.label == HdmvLpcmReader.LABEL_20_BIT -> "20bit"
            else -> when (f.pcmEncoding) {
                C.ENCODING_PCM_8BIT -> "8bit"
                C.ENCODING_PCM_16BIT, C.ENCODING_PCM_16BIT_BIG_ENDIAN -> "16bit"
                C.ENCODING_PCM_24BIT, C.ENCODING_PCM_24BIT_BIG_ENDIAN -> "24bit"
                C.ENCODING_PCM_32BIT, C.ENCODING_PCM_32BIT_BIG_ENDIAN -> "32bit"
                else -> ""
            }
        }
        val language = f.language?.takeIf { it != "und" }?.let { " [$it]" } ?: ""
        // 括弧の中の添え書き。TrueHD の流れから取り出した AC-3 の中核は、その旨を出す
        // （例: 「AC-3 5.1ch（保証外・TrueHD の中核）」）。
        // 「非対応」「保証外」を先に置く。再生中のメニューでは名前は 1 行で、収まらない分は末尾が省かれるので、
        // 省かれても状態の印が残るようにする
        val notes = ArrayList<String>()
        when {
            !supported -> notes += "非対応"
            // デコーダの申告の範囲を超える形式（96kHz の AAC など）も、鳴るかを保証しない
            exceeds || f.sampleMimeType !in GUARANTEED_AUDIO -> notes += "保証外"
        }
        if (f.label == HdmvTrueHdCoreReader.LABEL_TRUEHD_CORE) notes += "TrueHD の中核"
        val mark = if (notes.isEmpty()) "" else "（${notes.joinToString("・")}）"
        // 分からない項目（非対応の形式のチャンネル数など）は飛ばして、空白を余らせない
        // 48kHz を超えるサンプリング周波数は出す（例: 「AAC 2ch 96kHz」。端末のデコーダの申告を超えることがある）
        val rate = if (f.sampleRate > 48_000) "${f.sampleRate / 1000}kHz" else ""
        val head = listOf(name, channels, bits, rate).filter { it.isNotEmpty() }.joinToString(" ")
        return "$head$language$mark"
    }

    private fun codecName(mime: String?): String = when (mime) {
        MimeTypes.VIDEO_MPEG2 -> "MPEG-2"
        MimeTypes.VIDEO_H264 -> "H.264"
        MimeTypes.VIDEO_H265 -> "HEVC"
        MimeTypes.AUDIO_AAC -> "AAC"
        MimeTypes.AUDIO_AC3 -> "AC-3"
        MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_E_AC3_JOC -> "E-AC-3"
        MimeTypes.AUDIO_DTS -> "DTS"
        MimeTypes.AUDIO_DTS_HD, MimeTypes.AUDIO_DTS_EXPRESS -> "DTS-HD"
        // 2 つ目は、BD の形式の TS で AC-3 の中核が入っていなかった TrueHD（読み手が出す、非対応の形式）
        MimeTypes.AUDIO_TRUEHD, HdmvTrueHdCoreReader.MIME_NO_CORE -> "TrueHD"
        // 2 つ目は、BD の形式の TS で見出しが読めなかった LPCM（読み手が出す、非対応の形式）
        MimeTypes.AUDIO_RAW, HdmvLpcmReader.MIME_UNSUPPORTED -> "LPCM"
        MimeTypes.AUDIO_MPEG, MimeTypes.AUDIO_MPEG_L2 -> "MPEG Audio"
        MimeTypes.AUDIO_FLAC -> "FLAC"
        MimeTypes.AUDIO_OPUS -> "Opus"
        MimeTypes.AUDIO_VORBIS -> "Vorbis"
        null -> "不明"
        else -> mime.substringAfter('/')
    }

    /**
     * 入力（SMB、WebDAV）の側で起きた失敗の理由（利用者に見せる文）。
     * 原因をたどって、理由の文（SourceException。SmbDataSource が入れる）か HTTP の応答の番号（WebDAV）があれば、それを採る。
     * なければ null（Media3 のエラーの番号で決める）。
     */
    private fun sourceReason(e: PlaybackException): String? {
        var t: Throwable? = e.cause
        var depth = 0
        while (t != null && depth < 8) {
            if (t is SourceException) t.message?.takeIf { it.isNotBlank() }?.let { return it }
            if (t is HttpDataSource.InvalidResponseCodeException) {
                return when (t.responseCode) {
                    401 -> "認証に失敗しました"
                    403 -> "権限がありません"
                    404, 410 -> "ファイルがありません"
                    else -> "サーバがエラーを返しました（HTTP ${t.responseCode}）"
                }
            }
            t = t.cause
            depth++
        }
        return null
    }

    private fun describe(e: PlaybackException): String = sourceReason(e) ?: when (e.errorCode) {
        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES ->
            "この機種は、この映像（${codecName(videoFormat?.sampleMimeType)}）のハードウェアデコードに対応していません"
        PlaybackException.ERROR_CODE_DECODING_FAILED,
        PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED ->
            // 端末のデコーダの申告を超える映像（HEVC の 4:4:4 など）は、デコーダが途中で異常を返す。理由が分かるように言い分ける
            if (videoExceedsCapabilities()) {
                "この映像の形式（${codecName(videoFormat?.sampleMimeType)}）は、この機種のデコーダの対応の範囲を超えています"
            } else {
                "デコーダが異常を返したため、再生を止めました"
            }
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ->
            "サーバに届きません"
        PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND -> "ファイルがありません"
        // Media3 が「再生中なのに位置が 10 秒進まない」と判定して止めた（デコーダが出力をやめた、など）
        PlaybackException.ERROR_CODE_TIMEOUT -> "再生が進まなくなったため、止めました"
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ->
            "このファイルの形式は読めません"
        else -> "再生できませんでした（${e.errorCodeName}）"
    }

    /**
     * 開いている TS のファイルについて、読み込みの途中で分かったこと。Media3 の読み込みのスレッドが書き、画面のスレッドも読む。
     * open のたびに作り直す（前のファイルの読み込みのスレッドが遅れて書いても、いまのファイルの判断に混ざらない）。
     */
    private class TsFacts {
        /** 1 パケットの長さ。見分ける前と、見分けられなかったときは 188。 */
        @Volatile var packetSize = TS_PACKET_SIZE
    }

    companion object {
        // .m2ts と .mts は、1 パケット 192 バイトの TS（BD やビデオカメラのもの）
        private val TS_EXTENSIONS = listOf(".ts", ".m2t", ".m2ts", ".mts")
        private const val TS_PACKET_SIZE = 188
        private const val M2TS_PACKET_SIZE = 192
        // 「保証外」と付けない音声（画面の名前にだけ使う。音声の選び方には使わない）。
        // PCM（BD の LPCM など）は、端末のデコーダに頼らず、そのまま出力へ渡すので、ここに入れる
        private val GUARANTEED_AUDIO = setOf(
            MimeTypes.AUDIO_AAC, MimeTypes.AUDIO_DTS, MimeTypes.AUDIO_DTS_HD, MimeTypes.AUDIO_DTS_EXPRESS, MimeTypes.AUDIO_RAW,
            // 同梱の FFmpeg で復号するもの（版 1.12）
            MimeTypes.AUDIO_TRUEHD, MimeTypes.AUDIO_MPEG_L2,
        )
        // 正確な値（24000/1001 など）で持つ。丸めた値だと、表示モードとの比べ方がずれる
        private val MPEG2_FRAME_RATES = listOf(24000f / 1001, 24f, 25f, 30000f / 1001, 30f, 50f, 60000f / 1001, 60f)
        private const val MODE_TOLERANCE = 0.0002f

        private const val FIRST_SEARCH_MULTIPLIER = 16
        private const val MAX_SEARCH_MULTIPLIER = 256
        private const val BUFFER_BYTES = 48 shl 20
        private const val SEEK_DEBOUNCE_MS = 400L
        private const val TICK_MS = 500L
        private const val TAG = "NetPlayer"
        private const val PREPARE_TIMEOUT_MS = 20_000L
        // 先読みする量: 30 秒分か 24MB の、先に届いた方まで（メモリに持つのは、読み終えるまでの間だけ）
        private const val PRELOAD_MS = 30_000
        private const val PRELOAD_BYTES = 24 * 1024 * 1024

        /** HDMI の出力の種類（HDMI、HDMI ARC、HDMI eARC = 29。eARC の定数は API 31 からなので、数で書く）。 */
        private val HDMI_DEVICE_TYPES = setOf(AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_HDMI_ARC, 29)
        private const val NOTICE_MS = 5_000L
        private const val DISPLAY_SWITCH_TIMEOUT_MS = 5_000L
        private const val DISPLAY_SETTLE_MS = 1_500L
    }
}
