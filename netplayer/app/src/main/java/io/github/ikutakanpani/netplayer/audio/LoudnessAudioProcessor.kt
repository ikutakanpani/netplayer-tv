package io.github.ikutakanpani.netplayer.audio

import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.BaseAudioProcessor
import java.nio.ByteBuffer

/**
 * 音声の出力の手前で、多チャンネルを 2ch に混ぜ、増幅し、上限を超えないように抑える（中身は [LoudnessDsp]。仕様書 7.5 節）。
 *
 * Media3 の音声の出力（DefaultAudioSink）に差し込む。通るのは、PCM にしてから出す音声だけ
 * （端末のデコーダや同梱の FFmpeg が復号した音、BD の形式の LPCM）。
 *
 * @param stereoOnly いまの出力先が 2ch までしか受けないか。true のときだけ、5.1ch・7.1ch を 2ch に混ぜる
 *   （多チャンネルを受ける機器には、混ぜずにそのまま出す）
 */
internal class LoudnessAudioProcessor(private val stereoOnly: () -> Boolean) : BaseAudioProcessor() {

    /** 増幅（dB。0 = なし）。再生中に画面のスレッドから変えてよい。 */
    @Volatile
    var boostDb: Int = 0
        set(value) {
            field = value
            dsp?.setBoostDb(value.toFloat())
        }

    @Volatile
    private var dsp: LoudnessDsp? = null
    private var mix = false
    private var input = ShortArray(0)
    private var output = ShortArray(0)

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        // 16 ビットの PCM だけを扱う（DefaultAudioSink は、この処理の前に 16 ビットへそろえる）。ほかは素通し
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) return AudioFormat.NOT_SET
        val channels = inputAudioFormat.channelCount
        mix = (channels == 6 || channels == 8) && stereoOnly()
        return AudioFormat(inputAudioFormat.sampleRate, if (mix) 2 else channels, C.ENCODING_PCM_16BIT)
    }

    override fun onFlush() {
        // 形式の変更は、ここで効かせる（AudioProcessor の決まり）。シークのときも呼ばれるので、リミッターの状態も戻る
        val format = inputAudioFormat
        if (format.encoding != C.ENCODING_PCM_16BIT) {
            dsp = null
            return
        }
        val next = LoudnessDsp(format.channelCount, mix, format.sampleRate)
        next.setBoostDb(boostDb.toFloat())
        dsp = next
        Log.i(TAG, "loudness: ${format.channelCount}ch ${format.sampleRate}Hz, mix to 2ch=$mix, boost=${boostDb}dB")
    }

    override fun onReset() {
        dsp = null
        input = ShortArray(0)
        output = ShortArray(0)
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val d = dsp
        val remaining = inputBuffer.remaining()
        if (remaining == 0) return
        if (d == null || d.isIdentity) {
            // 何も変えないときは、そのまま写す（1 ビットも変えない）
            replaceOutputBuffer(remaining).put(inputBuffer).flip()
            return
        }
        val inChannels = inputAudioFormat.channelCount
        val outChannels = d.outputChannels()
        val frames = remaining / (2 * inChannels)
        if (input.size < frames * inChannels) input = ShortArray(frames * inChannels)
        if (output.size < frames * outChannels) output = ShortArray(frames * outChannels)
        inputBuffer.asShortBuffer().get(input, 0, frames * inChannels)
        inputBuffer.position(inputBuffer.position() + frames * inChannels * 2)
        d.process(input, frames, output)
        val out = replaceOutputBuffer(frames * outChannels * 2)
        out.asShortBuffer().put(output, 0, frames * outChannels)
        out.limit(frames * outChannels * 2)
    }

    /** リミッターがいちばん深く下げた幅（dB。0 = 下げていない）。診断表示に出す。 */
    fun deepestReductionDb(): Float = dsp?.deepestReductionDb() ?: 0f

    /** 多チャンネルを 2ch に混ぜているか。診断表示に出す。 */
    fun isMixing(): Boolean = dsp != null && mix

    private companion object {
        const val TAG = "NetPlayer"
    }
}
