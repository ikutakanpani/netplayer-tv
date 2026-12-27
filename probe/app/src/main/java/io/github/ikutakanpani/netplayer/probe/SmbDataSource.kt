package io.github.ikutakanpani.netplayer.probe

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import java.io.IOException
import java.io.InterruptedIOException
import java.util.Properties
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import org.codelibs.jcifs.smb.CIFSContext
import org.codelibs.jcifs.smb.config.PropertyConfiguration
import org.codelibs.jcifs.smb.context.BaseContext
import org.codelibs.jcifs.smb.impl.NtlmPasswordAuthenticator
import org.codelibs.jcifs.smb.impl.SmbFile
import org.codelibs.jcifs.smb.impl.SmbRandomAccessFile

/**
 * SMB のファイルを読む入力（仕様書 8.2 節の条件の試作）。
 * - ライブラリの呼び出しは、すべて専用のスレッドで行う。Media3 の読み込みのスレッドは待つだけ
 *   （Media3 はシークや停止のたびに読み込みのスレッドへ割り込みをかける。直接呼ぶと接続が壊れる）
 * - 開いた直後の読み取りは小さく、続けて読まれたら 1MiB にして先読みする
 */
class SmbDataSource(private val context: Lazy<CIFSContext>) : BaseDataSource(/* isNetwork= */ true) {

    class Factory(user: String?, password: String?, domain: String?) : DataSource.Factory {
        // ライブラリは作る時点でネットワークに触る（自分のホスト名を引く）ので、画面のスレッドでは作らない。
        // 最初に使う専用のスレッドで作る
        private val context: Lazy<CIFSContext> = lazy {
            val props = Properties().apply {
                // ライブラリの既定は SMB1 が有効なので、SMB 2.0.2〜3.1.1 に絞る
                setProperty("jcifs.client.minVersion", "SMB202")
                setProperty("jcifs.client.maxVersion", "SMB311")
                setProperty("jcifs.client.useSMB2Negotiation", "true")
                setProperty("jcifs.client.connTimeout", "10000")
                setProperty("jcifs.client.responseTimeout", "20000")
                setProperty("jcifs.client.soTimeout", "35000")
            }
            val base = BaseContext(PropertyConfiguration(props))
            if (user.isNullOrEmpty()) base
            else base.withCredentials(NtlmPasswordAuthenticator(domain ?: "", user, password ?: ""))
        }

        override fun createDataSource(): DataSource = SmbDataSource(context)
    }

    private var uri: Uri? = null
    private var opened = false
    private var cancel = AtomicBoolean(true)
    private var queue = ArrayBlockingQueue<Any>(1)
    private var current: ByteArray? = null
    private var currentPos = 0
    private var bytesRemaining = 0L

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        transferInitializing(dataSpec)
        val flag = AtomicBoolean(false)
        val q = ArrayBlockingQueue<Any>(QUEUE_CHUNKS)
        val ready = CompletableFuture<Long>()
        cancel = flag
        queue = q
        current = null
        currentPos = 0
        Thread({ produce(dataSpec.uri.toString(), dataSpec.position, flag, q, ready) }, "smb-reader").start()
        val length = try {
            ready.get(40, TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            flag.set(true)
            Thread.currentThread().interrupt()
            throw InterruptedIOException()
        } catch (e: ExecutionException) {
            flag.set(true)
            throw IOException(e.cause?.toString(), e.cause)
        } catch (e: TimeoutException) {
            flag.set(true)
            throw IOException("SMB open timed out")
        }
        if (dataSpec.position > length) {
            flag.set(true)
            throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        }
        bytesRemaining = length - dataSpec.position
        if (dataSpec.length != C.LENGTH_UNSET.toLong()) bytesRemaining = minOf(bytesRemaining, dataSpec.length)
        opened = true
        transferStarted(dataSpec)
        return bytesRemaining
    }

    /** 専用のスレッドで動く。ファイルを開き、位置から順に読んで、列に入れていく。 */
    private fun produce(url: String, position: Long, flag: AtomicBoolean, q: ArrayBlockingQueue<Any>, ready: CompletableFuture<Long>) {
        var file: SmbRandomAccessFile? = null
        try {
            val smbFile = SmbFile(url, context.value)
            val length = smbFile.length()
            file = SmbRandomAccessFile(smbFile, "r")
            file.seek(position)
            ready.complete(length)
            var pos = position
            var chunk = FIRST_CHUNK
            while (!flag.get() && pos < length) {
                val buf = ByteArray(minOf(chunk.toLong(), length - pos).toInt())
                var n = 0
                while (n < buf.size) {
                    val r = file.read(buf, n, buf.size - n)
                    if (r < 0) break
                    n += r
                }
                if (n <= 0) break
                pos += n
                bytesRead.addAndGet(n.toLong())
                offer(q, flag, if (n == buf.size) buf else buf.copyOf(n))
                chunk = MAX_CHUNK
            }
            offer(q, flag, END)
        } catch (e: Throwable) {
            if (!ready.isDone) ready.completeExceptionally(e) else offer(q, flag, e)
        } finally {
            runCatching { file?.close() }
        }
    }

    private fun offer(q: ArrayBlockingQueue<Any>, flag: AtomicBoolean, item: Any) {
        while (!flag.get() && !q.offer(item, 200, TimeUnit.MILLISECONDS)) {
            // 読む側が追いつくのを待つ（閉じられたら抜ける）
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT
        var cur = current
        while (cur == null || currentPos >= cur.size) {
            val item = try {
                queue.take()
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException()
            }
            if (item is Throwable) throw IOException(item.toString(), item)
            cur = item as ByteArray
            if (cur.isEmpty()) return C.RESULT_END_OF_INPUT
            current = cur
            currentPos = 0
        }
        val n = minOf(length.toLong(), (cur.size - currentPos).toLong(), bytesRemaining).toInt()
        System.arraycopy(cur, currentPos, buffer, offset, n)
        currentPos += n
        bytesRemaining -= n
        bytesTransferred(n)
        return n
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        cancel.set(true)
        queue.clear()
        current = null
        uri = null
        if (opened) {
            opened = false
            transferEnded()
        }
    }

    companion object {
        private const val FIRST_CHUNK = 256 * 1024
        private const val MAX_CHUNK = 1024 * 1024
        private const val QUEUE_CHUNKS = 8
        private val END = ByteArray(0)

        /** サーバから読んだバイト数の合計（読み取りの速さの表示用）。 */
        val bytesRead = AtomicLong()
    }
}
