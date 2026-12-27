package io.github.ikutakanpani.netplayer.source

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.util.concurrent.ConcurrentHashMap

/**
 * 1 パケットが 192 バイト（M2TS。BD やビデオカメラのもの）や 204 バイトの TS を、188 バイトの並びとして見せる入力。
 * Media3 の TS の読み取りは 188 バイトしか読めないので、その手前で余分なバイトを取り除く。
 *
 * - 188 バイトのファイルと、見分けられなかったファイルは、何もせずにそのまま通す（上流をそのまま呼ぶだけ）
 * - 詰め替えるときは、位置と長さを「188 バイトの並び」での値に換算する。Media3 から見ると、
 *   はじめから 188 バイトで書かれた、少し短いファイルに見える（シークも長さの探索も、その位置で行われる）
 *
 * 見分けは、ファイルを最初に開くときに 1 回だけ行う（先頭の約 2KB を読む。そのために上流を 1 回余分に開く）。
 * 結果は Factory が URI ごとに覚え、開き直し（シークのたびに起きる）では読み直さない。
 */
class TsPacketDataSource(
    private val upstream: DataSource,
    private val layouts: ConcurrentHashMap<String, Layout>,
    private val onLayout: (Layout) -> Unit,
) : DataSource {

    /** size: 1 パケットの長さ。lead: パケットの先頭から同期バイト（0x47）までの余分なバイト数。 */
    data class Layout(val size: Int, val lead: Int)

    /**
     * @param onLayout 開くたびに、そのファイルのパケットの並びを知らせる。Media3 の読み込みのスレッドで、
     *   上流を読み始める前に呼ばれる。TS の読み取りは同じスレッドでこのあとに動くので、
     *   読み手を割り当てる時点（PMT を読んだ時点）では、必ず知らせが済んでいる
     */
    class Factory(
        private val upstream: DataSource.Factory,
        private val onLayout: (Layout) -> Unit,
    ) : DataSource.Factory {
        private val layouts = ConcurrentHashMap<String, Layout>()
        override fun createDataSource(): DataSource =
            TsPacketDataSource(upstream.createDataSource(), layouts, onLayout)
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
        // 見分けの途中で失敗したら（サーバに届かないなど）、何も覚えずに失敗をそのまま伝える。次に開くときに見分け直す
        val found = layouts[key] ?: detect(dataSpec).also { layouts[key] = it }
        layout = found
        onLayout(found)
        if (found.size == TS) return upstream.open(dataSpec)

        // 188 バイトの並びでの位置 → 何個目のパケットの、何バイト目か。上流は、そのパケットの先頭から読む
        val packet = dataSpec.position / TS
        skip = (dataSpec.position % TS).toInt()
        cookedPos = 0
        cookedLimit = 0
        if (raw.size != PACKETS * found.size) {
            raw = ByteArray(PACKETS * found.size)
            cooked = ByteArray(PACKETS * TS)
        }
        val physical = upstream.open(
            dataSpec.buildUpon().setPosition(packet * found.size).setLength(UNSET).build()
        )
        // 残りの長さも 188 バイトの並びでの値にする。末尾の 1 パケットに満たない端数は数えない
        // （どの位置から開いても「位置 + 残り」が同じ値になる。Media3 はこの値をファイルの長さとして使う）
        var logical = if (physical == UNSET) UNSET else maxOf(0L, physical / found.size * TS - skip)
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

    /**
     * 上流から、パケットの境目にそろえてまとめて読み、余分なバイトを取り除く。読めたパケットがなければ false。
     * 上流はパケットの先頭から開いているので、読んだ分の先頭はいつもパケットの先頭。
     */
    private fun refill(): Boolean {
        var have = 0
        while (have < raw.size) {
            val n = upstream.read(raw, have, raw.size - have)
            if (n == C.RESULT_END_OF_INPUT) break
            have += n
        }
        // 末尾の、1 パケットに満たない端数は捨てる
        val packets = have / layout.size
        for (i in 0 until packets) {
            System.arraycopy(raw, i * layout.size + layout.lead, cooked, i * TS, TS)
        }
        cookedLimit = packets * TS
        // 開いた直後の 1 回だけ、パケットの途中の位置まで読み飛ばす
        cookedPos = minOf(skip, cookedLimit)
        skip = 0
        return packets > 0
    }

    /**
     * 先頭を読んで、パケットの長さを見分ける。同期バイトが決まった間隔で 8 個続く並びを、188・192・204 の順に探す。
     * どれでもなければ（TS でない、先頭がパケットの境目でない、短すぎる）、188 として、そのまま通す。
     */
    private fun detect(dataSpec: DataSpec): Layout {
        val head = ByteArray(HEAD_BYTES)
        var have = 0
        try {
            // 範囲つきの要求にする（範囲なしだと、HTTP のサーバはファイル全体を送り始める）
            upstream.open(dataSpec.buildUpon().setPosition(0).setLength(head.size.toLong()).build())
            while (have < head.size) {
                val n = upstream.read(head, have, head.size - have)
                if (n == C.RESULT_END_OF_INPUT) break
                have += n
            }
        } finally {
            upstream.close()
        }
        for (candidate in CANDIDATES) {
            var ok = have >= candidate.lead + (SYNC_RUN - 1) * candidate.size + 1
            var k = 0
            while (ok && k < SYNC_RUN) {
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
        // 1 回にまとめて読むパケットの数（192 バイトなら約 48KB）
        private const val PACKETS = 256
        private const val SYNC: Byte = 0x47
        private const val SYNC_RUN = 8
        private const val HEAD_BYTES = 204 * 10
        private const val UNSET = C.LENGTH_UNSET.toLong()

        /** 188 バイト。そのまま通す。 */
        val PASS = Layout(TS, 0)

        /** M2TS。各パケットの前に 4 バイト（到着の時刻など）が付く。 */
        val M2TS = Layout(192, 4)

        // 188 を先に見る（188 バイトのファイルを、ほかの長さと取り違えないように）。204 は、各パケットの後ろに 16 バイトが付く
        private val CANDIDATES = listOf(PASS, M2TS, Layout(204, 0))
    }
}
