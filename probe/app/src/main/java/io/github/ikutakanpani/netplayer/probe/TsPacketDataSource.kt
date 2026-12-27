package io.github.ikutakanpani.netplayer.probe

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.util.concurrent.ConcurrentHashMap

/**
 * 192 バイト（M2TS）と 204 バイトの TS を、188 バイトの並びとして見せる入力（仕様書 7.2 節 a）。
 * 188 バイトのファイルと、TS でないファイルは、そのまま通す。
 * 位置と長さは「188 バイトの並び」での値に換算する。
 */
class TsPacketDataSource(
    private val upstream: DataSource,
    private val layouts: ConcurrentHashMap<String, Layout>,
    private val onDetect: (Layout) -> Unit,
) : DataSource {

    /** size: 1 パケットの長さ。lead: パケットの先頭から同期バイトまでの余分なバイト数。 */
    data class Layout(val size: Int, val lead: Int)

    class Factory(
        private val upstream: DataSource.Factory,
        private val onDetect: (Layout) -> Unit,
    ) : DataSource.Factory {
        private val layouts = ConcurrentHashMap<String, Layout>()
        override fun createDataSource(): DataSource =
            TsPacketDataSource(upstream.createDataSource(), layouts, onDetect)
    }

    private var layout = PASS
    private var raw = ByteArray(0)
    private var cooked = ByteArray(0)
    private var cookedPos = 0
    private var cookedLimit = 0
    private var skip = 0
    private var bytesRemaining = UNSET

    override fun addTransferListener(transferListener: TransferListener) =
        upstream.addTransferListener(transferListener)

    override fun open(dataSpec: DataSpec): Long {
        val key = dataSpec.uri.toString()
        layout = layouts[key] ?: detect(dataSpec).also { layouts[key] = it; onDetect(it) }
        if (layout.size == TS) return upstream.open(dataSpec)

        val packet = dataSpec.position / TS
        skip = (dataSpec.position % TS).toInt()
        val physical = upstream.open(
            dataSpec.buildUpon().setPosition(packet * layout.size).setLength(UNSET).build()
        )
        if (raw.size != PACKETS * layout.size) {
            raw = ByteArray(PACKETS * layout.size)
            cooked = ByteArray(PACKETS * TS)
        }
        cookedPos = 0
        cookedLimit = 0
        var logical = if (physical == UNSET) UNSET else maxOf(0L, physical / layout.size * TS - skip)
        if (dataSpec.length != UNSET) {
            logical = if (logical == UNSET) dataSpec.length else minOf(logical, dataSpec.length)
        }
        bytesRemaining = logical
        return logical
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (layout.size == TS) return upstream.read(buffer, offset, length)
        if (length == 0) return 0
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT
        while (cookedPos >= cookedLimit) {
            if (!refill()) return C.RESULT_END_OF_INPUT
        }
        var n = minOf(length, cookedLimit - cookedPos)
        if (bytesRemaining != UNSET) n = minOf(n.toLong(), bytesRemaining).toInt()
        System.arraycopy(cooked, cookedPos, buffer, offset, n)
        cookedPos += n
        if (bytesRemaining != UNSET) bytesRemaining -= n
        return n
    }

    /** 上流からパケットの境目にそろえて読み、余分なバイトを取り除く。読めたパケットがなければ false。 */
    private fun refill(): Boolean {
        var have = 0
        while (have < raw.size) {
            val n = upstream.read(raw, have, raw.size - have)
            if (n == C.RESULT_END_OF_INPUT) break
            have += n
        }
        val packets = have / layout.size
        for (i in 0 until packets) {
            System.arraycopy(raw, i * layout.size + layout.lead, cooked, i * TS, TS)
        }
        cookedLimit = packets * TS
        cookedPos = minOf(skip, cookedLimit)
        skip = 0
        return packets > 0
    }

    /** 先頭を読んで、パケットの長さを見分ける。見分けられなければ、そのまま通す。 */
    private fun detect(dataSpec: DataSpec): Layout {
        val head = ByteArray(204 * 10)
        var have = 0
        try {
            // 範囲つきの要求にする（範囲なしだと、サーバがファイル全体を送り始める）
            upstream.open(dataSpec.buildUpon().setPosition(0).setLength(head.size.toLong()).build())
            while (have < head.size) {
                val n = upstream.read(head, have, head.size - have)
                if (n == C.RESULT_END_OF_INPUT) break
                have += n
            }
        } finally {
            upstream.close()
        }
        for (candidate in listOf(PASS, Layout(192, 4), Layout(204, 0))) {
            var ok = have >= candidate.lead + 7 * candidate.size + 1
            var k = 0
            while (ok && k < 8) {
                ok = head[candidate.lead + k * candidate.size] == SYNC
                k++
            }
            if (ok) return candidate
        }
        return PASS
    }

    override fun getUri(): Uri? = upstream.uri
    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders
    override fun close() = upstream.close()

    companion object {
        private const val TS = 188
        private const val PACKETS = 256
        private const val SYNC: Byte = 0x47
        private const val UNSET = C.LENGTH_UNSET.toLong()
        val PASS = Layout(TS, 0)
    }
}
