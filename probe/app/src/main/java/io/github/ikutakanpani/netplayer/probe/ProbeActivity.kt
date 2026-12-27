package io.github.ikutakanpani.netplayer.probe

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.hardware.display.DisplayManager
import android.media.MediaCodecInfo.CodecCapabilities
import android.media.MediaCodecList
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import android.view.Gravity
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.container.NalUnitUtil
import androidx.media3.datasource.DataSource
import androidx.media3.decoder.ffmpeg.FfmpegLibrary
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.extractor.ts.PesReader
import io.github.ikutakanpani.netplayer.probe.ts.BroadcastAdtsReader
import io.github.ikutakanpani.netplayer.probe.ts.BroadcastH262Reader
import androidx.media3.extractor.ts.TsExtractor
import androidx.media3.extractor.ts.TsPayloadReader
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * 実機の確認用の試験アプリ（仕様書 15.2 節の段階 0b）。
 * adb から起動し、結果を logcat のタグ PROBE に 1 行ずつ出す。画面の隅にも同じ内容を出す。
 *
 *   端末の情報:  am start -n io.github.ikutakanpani.netplayer.probe/.ProbeActivity
 *   再生:        am start -n ... --es url http://host/file.ts [--es user U --es pass P]
 *                  [--ez tunnel true] [--es async on|off] [--ei search 16] [--ei mode 3]
 *                  [--el start 60000] [--ez hwonly false] [--ez strip false] [--ei bufmb 48]
 *                  [--ez overlay false] [--ez loop true] [--ez ts false] [--ef speed 1.0427083 --ez pitch true]
 *   引数の型に注意: --es 文字列、--ez 真偽、--ei 整数、--el 長整数（型が違うと既定の値が黙って使われる）
 *   操作:        am start -n ... --es cmd seek --el pos 600000   （ほかに pause / resume / stop）
 */
class ProbeActivity : Activity() {
    private lateinit var surface: SurfaceView
    private lateinit var overlay: TextView
    private val main = Handler(Looper.getMainLooper())
    private val lines = ArrayDeque<String>()
    private var player: ExoPlayer? = null
    private var args = Bundle()
    private var searchMul = 1
    private var lastRendered = 0
    private var lastNetBytes = 0L
    private var lastTickMs = 0L
    private var seekStartMs = 0L
    private var startMs = 0L
    private var firstStartMs = 0L
    private var originalModeId = 0
    private var everReady = false
    private var pendingStart: Runnable? = null
    private var watchdog: Runnable? = null
    private val ptsDeltaMs = ConcurrentHashMap<Int, Int>()

    @Volatile private var packetSize = 188
    @Volatile private var lastPtsUs = Long.MIN_VALUE
    @Volatile private var lastOutFormat = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        surface = SurfaceView(this)
        root.addView(surface, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER))
        overlay = TextView(this).apply {
            setTextColor(Color.WHITE)
            setBackgroundColor(0x99000000.toInt())
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setPadding(20, 12, 20, 12)
        }
        root.addView(
            overlay,
            FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.START)
                .apply { setMargins(60, 34, 60, 0) },
        )
        setContentView(root)
        getSystemService(DisplayManager::class.java).registerDisplayListener(displayListener, main)
        @Suppress("DEPRECATION")
        originalModeId = windowManager.defaultDisplay.mode.modeId
        handle(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handle(intent)
    }

    override fun onStop() {
        super.onStop()
        release()
    }

    override fun onDestroy() {
        getSystemService(DisplayManager::class.java).unregisterDisplayListener(displayListener)
        super.onDestroy()
    }

    private fun handle(intent: Intent) {
        val extras = intent.extras ?: Bundle()
        when (extras.getString("cmd") ?: if (extras.containsKey("url")) "play" else "info") {
            "info" -> dumpDevice()
            "play" -> {
                args = extras
                searchMul = extras.getInt("search", 16)
                overlay.visibility = if (extras.getBoolean("overlay", true)) View.VISIBLE else View.GONE
                firstStartMs = 0
                // 表示モードの指定は毎回入れ直す（0 = 指定なし）。前の回の指定を残さない
                val mode = extras.getInt("mode", 0)
                val changed = window.attributes.preferredDisplayModeId != mode
                window.attributes = window.attributes.apply { preferredDisplayModeId = mode }
                if (changed) log("display request mode=$mode")
                scheduleStart(if (changed) 3000 else 0)
            }
            "seek" -> player?.let {
                seekStartMs = SystemClock.elapsedRealtime()
                val pos = extras.getLong("pos", 0)
                log("seek request pos=$pos")
                it.seekTo(pos)
            }
            "dump" -> dump(extras)
            "pause" -> player?.pause()
            "resume" -> player?.play()
            "stop" -> {
                release()
                restoreDisplayMode()
            }
        }
    }

    // ---- 端末の情報 ----

    @Suppress("DEPRECATION")
    private fun dumpDevice() {
        val rt = Runtime.getRuntime()
        log(
            "device model=${Build.MODEL} product=${Build.PRODUCT} sdk=${Build.VERSION.SDK_INT} " +
                "release=${Build.VERSION.RELEASE} abis=${Build.SUPPORTED_ABIS.joinToString("/")} " +
                "maxMemMB=${rt.maxMemory() shr 20} tvScreen=${packageManager.hasSystemFeature("com.amazon.hardware.tv_screen")}"
        )
        val display = windowManager.defaultDisplay
        display.supportedModes.forEach {
            log("displaymode id=${it.modeId} ${it.physicalWidth}x${it.physicalHeight} hz=${it.refreshRate}")
        }
        log("displaymode current=${display.mode.modeId} hdr=${display.hdrCapabilities?.supportedHdrTypes?.joinToString("/")}")
        for (info in MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos) {
            if (info.isEncoder) continue
            for (type in info.supportedTypes) {
                if (type.lowercase(Locale.ROOT) !in INTERESTING) continue
                val caps = runCatching { info.getCapabilitiesForType(type) }.getOrNull() ?: continue
                val hw = if (Build.VERSION.SDK_INT >= 29) info.isHardwareAccelerated.toString() else "?"
                val sb = StringBuilder("codec name=${info.name} type=$type hw=$hw")
                caps.videoCapabilities?.let { v ->
                    sb.append(" w=${v.supportedWidths} h=${v.supportedHeights} bitrate=${v.bitrateRange}")
                    sb.append(" fps=${v.supportedFrameRates}")
                    sb.append(" 1080p60=${runCatching { v.areSizeAndRateSupported(1920, 1080, 60.0) }.getOrNull()}")
                    sb.append(" 2160p60=${runCatching { v.areSizeAndRateSupported(3840, 2160, 60.0) }.getOrNull()}")
                    sb.append(" tunnel=${caps.isFeatureSupported(CodecCapabilities.FEATURE_TunneledPlayback)}")
                    sb.append(" profiles=${caps.profileLevels.joinToString(",") { "${it.profile}/${it.level}" }}")
                }
                caps.audioCapabilities?.let { a ->
                    sb.append(" ch=${a.maxInputChannelCount} bitrate=${a.bitrateRange}")
                }
                log(sb.toString())
            }
        }
        log("info done")
    }

    /** ファイルの一部を、そのまま端末の中に書き出す（中身を開発機で調べるため）。 */
    private fun dump(extras: Bundle) {
        val url = extras.getString("url") ?: return
        val pos = extras.getLong("pos", 0)
        val len = extras.getInt("len", 16 shl 20)
        val out = java.io.File(filesDir, "dump.bin")
        log("dump start pos=$pos len=$len")
        Thread {
            val result = runCatching {
                val source = SmbDataSource.Factory(extras.getString("user"), extras.getString("pass"), extras.getString("domain")).createDataSource()
                source.open(androidx.media3.datasource.DataSpec.Builder().setUri(url).setPosition(pos).build())
                val buf = ByteArray(1 shl 16)
                var total = 0
                out.outputStream().use { o ->
                    while (total < len) {
                        val n = source.read(buf, 0, minOf(buf.size, len - total))
                        if (n < 0) break
                        o.write(buf, 0, n)
                        total += n
                    }
                }
                source.close()
                total
            }
            main.post { log("dump done bytes=${result.getOrNull()} error=${result.exceptionOrNull()} path=${out.absolutePath}") }
        }.start()
    }

    /**
     * 表示モードを、変える前のものへ明示して戻す。
     * Fire OS 8 では、アプリが消えてシステムが勝手に戻した場合、画面更新の周期が前のモードの値のまま残り、
     * ホーム画面がかくつく。アプリが前面にいるうちに、元のモードを指定して戻すと残らない（実機で確認）。
     */
    private fun restoreDisplayMode() {
        val requested = window.attributes.preferredDisplayModeId
        if (originalModeId != 0 && requested != 0 && requested != originalModeId) {
            log("display restore mode=$originalModeId")
            window.attributes = window.attributes.apply { preferredDisplayModeId = originalModeId }
        }
    }

    // ---- 再生 ----

    private fun scheduleStart(delayMs: Long) {
        pendingStart?.let(main::removeCallbacks)
        val r = Runnable { start() }
        pendingStart = r
        main.postDelayed(r, delayMs)
    }

    private fun start() {
        release()
        val url = args.getString("url") ?: return
        packetSize = 188
        everReady = false
        lastPtsUs = Long.MIN_VALUE
        lastOutFormat = ""
        ptsDeltaMs.clear()
        val http = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(10_000)
            .setReadTimeoutMs(20_000)
        args.getString("user")?.let { user ->
            val token = Base64.encodeToString("$user:${args.getString("pass") ?: ""}".toByteArray(), Base64.NO_WRAP)
            http.setDefaultRequestProperties(mapOf("Authorization" to "Basic $token"))
        }
        val upstream: DataSource.Factory =
            if (url.startsWith("smb://")) {
                SmbDataSource.Factory(args.getString("user"), args.getString("pass"), args.getString("domain"))
            } else {
                http
            }
        val source: DataSource.Factory =
            if (args.getBoolean("strip", true)) {
                TsPacketDataSource.Factory(upstream) {
                    packetSize = it.size
                    main.post { log("packet size=${it.size} lead=${it.lead}") }
                }
            } else {
                upstream
            }

        val hwOnly = args.getBoolean("hwonly", true)
        val selector = MediaCodecSelector { mime, secure, tunneling ->
            val all = MediaCodecUtil.getDecoderInfos(mime, secure, tunneling)
            if (hwOnly && MimeTypes.isVideo(mime)) all.filter { it.hardwareAccelerated } else all
        }
        val renderers = DefaultRenderersFactory(this)
            .setMediaCodecSelector(selector)
            .setEnableDecoderFallback(false)
        // 端末にデコーダがない音声（DTS）は、同梱した FFmpeg のデコーダで復号する（端末のデコーダが先）
        if (args.getBoolean("ffmpeg", true)) {
            renderers.setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
        }
        when (args.getString("async", "default")) {
            "on" -> renderers.forceEnableMediaCodecAsynchronousQueueing()
            "off" -> renderers.forceDisableMediaCodecAsynchronousQueueing()
        }
        val adtsFix = args.getBoolean("adtsfix", true)
        val h262Fix = args.getBoolean("h262fix", true)
        BroadcastH262Reader.mergedFieldPairs = 0
        BroadcastH262Reader.formatChanges = 0
        BroadcastAdtsReader.listener = BroadcastAdtsReader.Listener { hz, ch, changed ->
            main.post { log("audioconfig hz=$hz channelConfig=$ch changed=$changed") }
        }
        val tsFlags = DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES or
            DefaultTsPayloadReaderFactory.FLAG_ENABLE_HDMV_DTS_AUDIO_STREAMS
        val searchBytes = TsExtractor.DEFAULT_TIMESTAMP_SEARCH_BYTES * searchMul
        val extractors: ExtractorsFactory =
            if (args.getBoolean("ts", TS_EXTENSIONS.any { url.lowercase(Locale.ROOT).endsWith(it) })) {
                val base = DefaultTsPayloadReaderFactory(tsFlags)
                val readers = object : TsPayloadReader.Factory {
                    override fun createInitialPayloadReaders() = base.createInitialPayloadReaders()

                    override fun createPayloadReader(streamType: Int, esInfo: TsPayloadReader.EsInfo): TsPayloadReader? {
                        // BD の形式（192 バイト）の 0x80 は LPCM の音声。Media3 は MPEG-2 の映像として読もうとし、
                        // 形式が出ないまま準備が終わらなくなるので、読み手を割り当てない（仕様書 7.2 節 g）
                        val reader =
                            if (streamType == 0x80 && packetSize == 192) {
                                null
                            } else if (streamType == 0x02 && h262Fix) {
                                // MPEG-2 の映像は、フィールドの組をまとめる読み手に差し替える（仕様書 7.2 節 d・i）
                                PesReader(BroadcastH262Reader(MimeTypes.VIDEO_MP2T))
                            } else if (streamType == 0x0F && adtsFix) {
                                // AAC（ADTS）は、直した読み手に差し替える（仕様書 7.2 節 e）
                                PesReader(BroadcastAdtsReader(false, esInfo.language, esInfo.roleFlags, MimeTypes.VIDEO_MP2T))
                            } else {
                                base.createPayloadReader(streamType, esInfo)
                            }
                        val desc = esInfo.descriptorBytes.take(12).joinToString("") { "%02x".format(it) }
                        main.post {
                            log("es streamType=0x%02x lang=%s desc=%s reader=%b".format(streamType, esInfo.language, desc, reader != null))
                        }
                        return reader
                    }
                }
                ExtractorsFactory {
                    arrayOf<Extractor>(TsExtractor(TsExtractor.MODE_SINGLE_PMT, TimestampAdjuster(0), readers, searchBytes))
                }
            } else {
                DefaultExtractorsFactory()
                    .setTsExtractorFlags(tsFlags)
                    .setTsExtractorTimestampSearchBytes(searchBytes)
            }
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(15_000, 50_000, 1_500, 3_000)
            .setTargetBufferBytes(args.getInt("bufmb", 48) shl 20)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()
        val tunnel = args.getBoolean("tunnel", false)
        val tracks = DefaultTrackSelector(this)
        tracks.setParameters(tracks.buildUponParameters().setTunnelingEnabled(tunnel))

        log(
            "play url=${url.substringAfterLast('/')} tunnel=$tunnel async=${args.getString("async", "default")} " +
                "search=x$searchMul hwonly=$hwOnly bufmb=${args.getInt("bufmb", 48)} " +
                "overlay=${overlay.visibility == View.VISIBLE} adtsfix=${args.getBoolean("adtsfix", true)} h262fix=${args.getBoolean("h262fix", true)} displaymode=${currentMode()}"
        )
        log("ffmpeg available=${FfmpegLibrary.isAvailable()} version=${FfmpegLibrary.getVersion()} dts=${FfmpegLibrary.supportsFormat(MimeTypes.AUDIO_DTS_HD)}")
        startMs = SystemClock.elapsedRealtime()
        if (firstStartMs == 0L) firstStartMs = startMs
        lastTickMs = 0
        lastRendered = 0
        val p = ExoPlayer.Builder(this, renderers)
            .setMediaSourceFactory(DefaultMediaSourceFactory(source, extractors))
            .setLoadControl(loadControl)
            .setTrackSelector(tracks)
            .build()
        p.videoChangeFrameRateStrategy = C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF
        p.setVideoSurfaceView(surface)
        p.addAnalyticsListener(listener)
        // 絵ごとの時刻の間隔を数える（再生のスレッドで呼ばれるので、数えるだけにする）
        p.setVideoFrameMetadataListener { ptsUs, _, _, mediaFormat ->
            val last = lastPtsUs
            if (last != Long.MIN_VALUE) {
                val d = ptsUs - last
                ptsDeltaMs.merge(if (d <= 0) -1 else ((d + 500) / 1000).toInt(), 1, Int::plus)
            }
            lastPtsUs = ptsUs
            val out = mediaFormat?.toString() ?: ""
            if (out != lastOutFormat) {
                lastOutFormat = out
                main.post { log("outformat $out") }
            }
        }
        if (args.getBoolean("loop", false)) p.repeatMode = Player.REPEAT_MODE_ONE
        // 速さを変えて再生する（24p の素材を 4% 速めて 50Hz で出す試験用）。
        // pitch=true は音の高さを保つ（時間だけ縮める）。false は高さも一緒に上げる（単純な再標本化）
        val speed = args.getFloat("speed", 1f)
        if (speed != 1f) {
            val keepPitch = args.getBoolean("pitch", true)
            p.playbackParameters = androidx.media3.common.PlaybackParameters(speed, if (keepPitch) 1f else speed)
            log("speed=$speed keepPitch=$keepPitch")
        }
        p.setMediaItem(MediaItem.fromUri(url))
        val startPos = args.getLong("start", 0)
        if (startPos > 0) p.seekTo(startPos)
        p.playWhenReady = true
        p.prepare()
        player = p
        main.postDelayed(tick, 1000)
        // 準備が終わらないファイルを、デコーダの問題と取り違えないための見張り
        val w = Runnable {
            val pl = player
            if (pl != null && !everReady) {
                log("ERROR prepare timeout state=${pl.playbackState} bufMs=${pl.totalBufferedDuration}")
            }
        }
        watchdog = w
        main.postDelayed(w, 20_000)
    }

    @Suppress("DEPRECATION")
    private fun currentMode(): String {
        val m = windowManager.defaultDisplay.mode
        return "${m.modeId}:${m.physicalWidth}x${m.physicalHeight}@${m.refreshRate}"
    }

    private fun release() {
        main.removeCallbacks(tick)
        pendingStart?.let(main::removeCallbacks)
        watchdog?.let(main::removeCallbacks)
        player?.let {
            log("release")
            it.release()
        }
        player = null
    }

    private val tick = object : Runnable {
        override fun run() {
            val p = player ?: return
            val c = p.videoDecoderCounters
            c?.ensureUpdated()
            val now = SystemClock.elapsedRealtime()
            val rendered = c?.renderedOutputBufferCount ?: 0
            val fps = if (lastTickMs > 0) (rendered - lastRendered) * 1000.0 / (now - lastTickMs) else 0.0
            val netBytes = SmbDataSource.bytesRead.get()
            val netMbps = if (lastTickMs > 0) (netBytes - lastNetBytes) * 8.0 / 1000.0 / (now - lastTickMs) else 0.0
            lastNetBytes = netBytes
            lastTickMs = now
            lastRendered = rendered
            log(
                String.format(
                    Locale.ROOT,
                    "stat state=%d playing=%b tunneling=%b pos=%d dur=%d bufMs=%d rendered=%d fps=%.1f dropped=%d " +
                        "skipped=%d maxConsecDropped=%d queued=%d dropIn=%d dropKey=%d offUs=%d smbMbps=%.1f fieldPairs=%d fmtChanges=%d",
                    p.playbackState, p.isPlaying, p.isTunnelingEnabled, p.currentPosition, p.duration,
                    p.totalBufferedDuration, rendered, fps, c?.droppedBufferCount ?: 0,
                    c?.skippedOutputBufferCount ?: 0, c?.maxConsecutiveDroppedBufferCount ?: 0,
                    c?.queuedInputBufferCount ?: 0, c?.droppedInputBufferCount ?: 0, c?.droppedToKeyframeCount ?: 0,
                    if (c != null && c.videoFrameProcessingOffsetCount > 0) {
                        c.totalVideoFrameProcessingOffsetUs / c.videoFrameProcessingOffsetCount
                    } else {
                        0L
                    },
                    netMbps, BroadcastH262Reader.mergedFieldPairs, BroadcastH262Reader.formatChanges,
                )
            )
            // 絵ごとの時刻の間隔の内訳。33ms だけ = 毎秒 29.97 枚、17ms だけ = 59.94 枚、-1 = 同じか前の時刻
            if (ptsDeltaMs.isNotEmpty()) {
                val snapshot = ptsDeltaMs.toSortedMap()
                ptsDeltaMs.clear()
                log("ptsdelta " + snapshot.entries.joinToString(" ") { "${it.key}ms=${it.value}" })
            }
            main.postDelayed(this, 1000)
        }
    }

    private val listener = object : AnalyticsListener {
        override fun onPlaybackStateChanged(eventTime: AnalyticsListener.EventTime, state: Int) {
            val p = player ?: return
            log("state=$state t=${SystemClock.elapsedRealtime() - startMs}ms dur=${p.duration} seekable=${p.isCurrentMediaItemSeekable}")
            if (state == Player.STATE_READY) everReady = true
            if (state == Player.STATE_READY && p.duration == C.TIME_UNSET && searchMul < 64 &&
                args.getBoolean("retry", true)
            ) {
                searchMul *= 4
                log("duration unknown -> retry with search=x$searchMul")
                scheduleStart(0)
            }
            if (state == Player.STATE_ENDED) log("ended")
        }

        override fun onTracksChanged(eventTime: AnalyticsListener.EventTime, tracks: Tracks) {
            log("tunneling enabled=${player?.isTunnelingEnabled}")
            for (group in tracks.groups) {
                for (i in 0 until group.length) {
                    log(
                        "track type=${group.type} selected=${group.isTrackSelected(i)} " +
                            "supported=${group.isTrackSupported(i)} ${describe(group.getTrackFormat(i))}"
                    )
                }
            }
        }

        override fun onVideoDecoderInitialized(
            eventTime: AnalyticsListener.EventTime, decoderName: String,
            initializedTimestampMs: Long, initializationDurationMs: Long,
        ) = log("videodecoder name=$decoderName initMs=$initializationDurationMs")

        override fun onAudioDecoderInitialized(
            eventTime: AnalyticsListener.EventTime, decoderName: String,
            initializedTimestampMs: Long, initializationDurationMs: Long,
        ) = log("audiodecoder name=$decoderName")

        override fun onVideoInputFormatChanged(
            eventTime: AnalyticsListener.EventTime, format: Format, reuse: DecoderReuseEvaluation?,
        ) = log("videoformat ${describe(format)} ${scanInfo(format)}")

        override fun onAudioInputFormatChanged(
            eventTime: AnalyticsListener.EventTime, format: Format, reuse: DecoderReuseEvaluation?,
        ) = log("audioformat ${describe(format)}")

        override fun onVideoSizeChanged(eventTime: AnalyticsListener.EventTime, videoSize: VideoSize) {
            log("videosize ${videoSize.width}x${videoSize.height} par=${videoSize.pixelWidthHeightRatio}")
            fit(videoSize)
        }

        override fun onRenderedFirstFrame(eventTime: AnalyticsListener.EventTime, output: Any, renderTimeMs: Long) {
            val now = SystemClock.elapsedRealtime()
            if (seekStartMs > 0) {
                log("firstframe afterSeekMs=${now - seekStartMs} search=x$searchMul")
                seekStartMs = 0
            } else {
                log("firstframe afterStartMs=${now - startMs} totalMs=${now - firstStartMs}")
            }
        }

        override fun onDroppedVideoFrames(eventTime: AnalyticsListener.EventTime, droppedFrames: Int, elapsedMs: Long) =
            log("dropped frames=$droppedFrames inMs=$elapsedMs")

        override fun onPlayerError(eventTime: AnalyticsListener.EventTime, error: PlaybackException) =
            log("ERROR player code=${error.errorCodeName} msg=${error.message} cause=${error.cause}")

        override fun onVideoCodecError(eventTime: AnalyticsListener.EventTime, videoCodecError: Exception) =
            log("ERROR videocodec $videoCodecError")

        override fun onAudioSinkError(eventTime: AnalyticsListener.EventTime, audioSinkError: Exception) =
            log("ERROR audiosink $audioSinkError")

        override fun onAudioUnderrun(
            eventTime: AnalyticsListener.EventTime, bufferSize: Int, bufferSizeMs: Long, elapsedSinceLastFeedMs: Long,
        ) = log("audiounderrun bufMs=$bufferSizeMs sinceFeedMs=$elapsedSinceLastFeedMs")

        override fun onLoadError(
            eventTime: AnalyticsListener.EventTime, loadEventInfo: LoadEventInfo, mediaLoadData: MediaLoadData,
            error: IOException, wasCanceled: Boolean,
        ) = log("ERROR load $error canceled=$wasCanceled")
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}

        @Suppress("DEPRECATION")
        override fun onDisplayChanged(displayId: Int) {
            val m = windowManager.defaultDisplay.mode
            log("display changed mode=${m.modeId} ${m.physicalWidth}x${m.physicalHeight} hz=${m.refreshRate}")
        }
    }

    /** 画素のアスペクト比を守って、画面に収める。 */
    private fun fit(size: VideoSize) {
        if (size.width == 0 || size.height == 0) return
        val root = surface.parent as FrameLayout
        val aspect = size.width * size.pixelWidthHeightRatio / size.height
        var w = root.width
        var h = (w / aspect).toInt()
        if (h > root.height) {
            h = root.height
            w = (h * aspect).toInt()
        }
        surface.layoutParams = FrameLayout.LayoutParams(w, h, Gravity.CENTER)
    }

    private fun describe(f: Format): String =
        "mime=${f.sampleMimeType} id=${f.id} ${f.width}x${f.height} par=${f.pixelWidthHeightRatio} " +
            "fps=${f.frameRate} codecs=${f.codecs} ch=${f.channelCount} hz=${f.sampleRate} lang=${f.language}"

    /** 形式の初期化データから、インターレースかどうかを読む（仕様書 7.2 節 f）。 */
    private fun scanInfo(f: Format): String {
        val csd = f.initializationData.firstOrNull() ?: return "scan=unknown(no csd)"
        return runCatching {
            when (f.sampleMimeType) {
                MimeTypes.VIDEO_MPEG2 -> {
                    var rateCode = -1
                    var progressive = -1
                    var i = 0
                    while (i + 7 < csd.size) {
                        if (csd[i].toInt() == 0 && csd[i + 1].toInt() == 0 && csd[i + 2].toInt() == 1) {
                            val code = csd[i + 3].toInt() and 0xFF
                            if (code == 0xB3) rateCode = csd[i + 7].toInt() and 0x0F
                            if (code == 0xB5 && (csd[i + 4].toInt() and 0xF0) == 0x10) {
                                progressive = (csd[i + 5].toInt() shr 3) and 1
                            }
                        }
                        i++
                    }
                    "scan=${if (progressive == 0) "interlaced" else if (progressive == 1) "progressive" else "unknown"} frameRateCode=$rateCode"
                }
                MimeTypes.VIDEO_H264 -> {
                    var off = 0
                    while (off + 3 < csd.size && !(csd[off].toInt() == 0 && csd[off + 1].toInt() == 0 && csd[off + 2].toInt() == 1)) off++
                    val sps = NalUnitUtil.parseSpsNalUnit(csd, off + 3, csd.size)
                    "scan=${if (sps.frameMbsOnlyFlag) "progressive" else "interlaced"} profile=${sps.profileIdc} level=${sps.levelIdc} refFrames=${sps.maxNumRefFrames}"
                }
                else -> "scan=n/a"
            }
        }.getOrElse { "scan=unknown($it)" }
    }

    private fun log(message: String) {
        Log.i(TAG, message)
        lines.addLast(message.take(150))
        while (lines.size > 16) lines.removeFirst()
        if (overlay.visibility == View.VISIBLE) overlay.text = lines.joinToString("\n")
    }

    companion object {
        private const val TAG = "PROBE"
        private val TS_EXTENSIONS = listOf(".ts", ".m2ts", ".mts", ".m2t")
        private val INTERESTING = setOf(
            "video/mpeg2", "video/avc", "video/hevc", "audio/mp4a-latm", "audio/ac3", "audio/eac3",
            "audio/mpeg-l2", "audio/vnd.dts", "audio/vnd.dts.hd", "audio/raw", "audio/true-hd",
        )
    }
}
