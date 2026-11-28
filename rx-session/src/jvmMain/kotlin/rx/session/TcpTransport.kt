package rx.session

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import javax.net.SocketFactory

/**
 * TCP 6666。Android 端傳入綁定 WiFi Network 的 [SocketFactory]
 * （XTune 也這樣做，避免沒網路的 ECU AP 被行動網路搶走路由）。
 * Socket 參數跟 XTune 一樣：TcpNoDelay、Recv 8192、Send 5120。
 */
class TcpTransport private constructor(private val socket: Socket, private val writeTimeoutMs: Long) : Transport {
    private val input: InputStream = socket.getInputStream()
    private val output: OutputStream = socket.getOutputStream()
    private val buf = ByteArray(8192)

    override suspend fun send(bytes: ByteArray) = withContext(Dispatchers.IO) { write(bytes) }

    /**
     * 寫入期限：阻塞式 socket 的寫入沒有逾時（SO_TIMEOUT 只管讀）。對端不收、送出緩衝滿了，寫入會一直卡著——上層等回覆的計時還沒開始，
     * 卡著的那一幀又占著送幀的鎖，心跳、斷線收尾都排在它後面。超過 [writeTimeoutMs] 還沒寫完就把 socket 關掉：卡住的寫入丟例外，
     * 上層照斷線處理（iOS 的傳輸用 SO_SNDTIMEO 做同一件事）。「寫完」和「逾時關線」只有一個會成立（[settled]）。
     */
    private fun write(bytes: ByteArray) {
        val settled = java.util.concurrent.atomic.AtomicBoolean(false)
        val deadline = DEADLINES.schedule({ if (settled.compareAndSet(false, true)) runCatching { socket.close() } }, writeTimeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        try { output.write(bytes); output.flush() } finally { deadline.cancel(false) }
        // 期限先成立（socket 已經被關了）：就算這次寫入剛好在關之前寫完，也回失敗——呼叫端不會拿著一條已經關掉的連線以為送成了
        if (!settled.compareAndSet(false, true)) throw java.io.IOException("Socket closed: a write did not finish within $writeTimeoutMs ms")
    }

    /** 切到 I/O 執行緒之後、寫入之前才回報交付：排在切換前被取消、或本機已經關掉的 socket，一個位元組都沒送、也不回報。 */
    override suspend fun send(bytes: ByteArray, onDelivering: () -> Unit) = withContext(Dispatchers.IO) {
        ensureActive()
        if (socket.isClosed || socket.isOutputShutdown) throw java.io.IOException("Socket closed")
        onDelivering(); write(bytes)
    }

    override suspend fun receive(): ByteArray? = withContext(Dispatchers.IO) {
        var result: ByteArray? = null
        while (true) {
            try {
                val n = input.read(buf)
                if (n >= 0) result = buf.copyOf(n)
                break
            } catch (_: SocketTimeoutException) {
                // 讀逾時只是讓協程有機會被取消；斷線由看門狗判斷
                if (socket.isClosed) break
                ensureActive()
            }
        }
        result
    }

    override fun close() { runCatching { socket.close() } }

    companion object {
        const val PORT = 6666
        /** 寫入最多卡多久（見 [write]）。 */
        const val WRITE_TIMEOUT_MS = 10_000L
        /** 寫入期限的計時（一條背景執行緒；取消的工作馬上從佇列拿掉）。 */
        private val DEADLINES = java.util.concurrent.ScheduledThreadPoolExecutor(1) { r -> Thread(r, "tcp-write-deadline").apply { isDaemon = true } }
            .apply { removeOnCancelPolicy = true }

        suspend fun connect(host: String, port: Int = PORT, factory: SocketFactory = SocketFactory.getDefault(), timeoutMs: Int = 4000,
                            writeTimeoutMs: Long = WRITE_TIMEOUT_MS): TcpTransport {
            var socket: Socket? = null
            try {
                return withContext(Dispatchers.IO) {
                    val s = factory.createSocket()
                    socket = s
                    s.tcpNoDelay = true
                    s.receiveBufferSize = 8192
                    s.sendBufferSize = 5120
                    s.soTimeout = 500
                    s.connect(InetSocketAddress(host, port), timeoutMs)
                    ensureActive()
                    TcpTransport(s, writeTimeoutMs)
                }
            } catch (e: Throwable) {
                // 失敗重連也必須釋放；包含 withContext 回傳時的取消（呼叫者拿不到 transport）。
                runCatching { socket?.close() }
                throw e
            }
        }
    }
}
