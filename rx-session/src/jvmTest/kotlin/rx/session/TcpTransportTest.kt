package rx.session

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.net.SocketAddress
import javax.net.SocketFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** No real network: check socket ownership across setup failure, success and cancellation. */
class TcpTransportTest {
    private class FakeSocket(val failAt: String? = null, val onConnect: () -> Unit = {}) : Socket() {
        var closes = 0
        override fun setTcpNoDelay(on: Boolean) { if (failAt == "option") throw IOException("option") }
        override fun setReceiveBufferSize(size: Int) {}
        override fun setSendBufferSize(size: Int) {}
        override fun setSoTimeout(timeout: Int) {}
        override fun connect(endpoint: SocketAddress, timeout: Int) {
            onConnect()
            if (failAt == "connect") throw IOException("connect")
        }
        override fun getInputStream() = if (failAt == "stream") throw IOException("stream") else ByteArrayInputStream(byteArrayOf())
        override fun getOutputStream() = ByteArrayOutputStream()
        override fun close() { closes++ }
    }
    private class Factory(val socket: Socket) : SocketFactory() {
        override fun createSocket() = socket
        override fun createSocket(h: String, p: Int): Socket = error("unused")
        override fun createSocket(h: String, p: Int, l: InetAddress, lp: Int): Socket = error("unused")
        override fun createSocket(h: InetAddress, p: Int): Socket = error("unused")
        override fun createSocket(h: InetAddress, p: Int, l: InetAddress, lp: Int): Socket = error("unused")
    }
    @Test fun closesSocketAtEverySetupFailure() = runBlocking {
        for (stage in listOf("option", "connect", "stream")) {
            val socket = FakeSocket(stage)
            assertFailsWith<IOException> { TcpTransport.connect("127.0.0.1", factory = Factory(socket)) }
            assertEquals(1, socket.closes, stage)
        }
    }
    /**
     * 寫入期限（loopback 上的真 socket）：對端連上之後完全不收，送出緩衝滿了寫入就卡住。超過期限 socket 被關掉、卡住的寫入丟例外——
     * 不會永遠占著送幀的鎖（上層等回覆的計時要等寫入返回才開始，卡住的話誰都解不開）。
     */
    @Test fun aWriteThatCannotCompleteIsGivenUpAfterTheDeadline() = runBlocking {
        java.net.ServerSocket().use { server ->
            server.receiveBufferSize = 4096
            server.bind(java.net.InetSocketAddress(InetAddress.getLoopbackAddress(), 0))
            val transport = TcpTransport.connect("127.0.0.1", server.localPort, writeTimeoutMs = 500)
            val peer = server.accept()   // 連上了，但一個位元組都不讀
            try {
                val chunk = ByteArray(64 * 1024)
                // 卡住的寫入不能被協程的取消叫醒，所以放到另一個工作裡等：等不到就關線讓它出來，再判失敗（測試本身不會卡死）
                var failure: Throwable? = null
                val writing = launch(kotlinx.coroutines.Dispatchers.IO) { failure = runCatching { repeat(4096) { transport.send(chunk) {} } }.exceptionOrNull() }
                val gaveUp = kotlinx.coroutines.withTimeoutOrNull(15_000) { writing.join(); true } ?: false
                if (!gaveUp) { transport.close(); writing.join(); kotlin.test.fail("the write was still stuck after 15 s") }
                assertEquals(true, failure is IOException, "ended with $failure")
            } finally { peer.close(); transport.close() }
        }
    }

    @Test fun successfulConnectionTransfersOwnership() = runBlocking {
        val socket = FakeSocket()
        val transport = TcpTransport.connect("127.0.0.1", factory = Factory(socket))
        assertEquals(0, socket.closes)
        transport.close()
        assertEquals(1, socket.closes)
    }
    @Test fun cancellationBeforeTransportDeliveryClosesSocket() = runBlocking {
        lateinit var socket: FakeSocket
        val owner = Job()
        socket = FakeSocket(onConnect = { owner.cancel() })
        val child = launch(owner) {
            assertFailsWith<CancellationException> { TcpTransport.connect("127.0.0.1", factory = Factory(socket)) }
        }
        child.join()
        assertEquals(1, socket.closes)
    }
}
