package xb.link

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.fail

class TcpTransportTest {
    /** 寫入比期限久、但最後正常返回的 socket（不丟例外）：記得有沒有被關掉。 */
    private class SlowSocket(private val writeMs: Long) : java.net.Socket() {
        @Volatile var wasClosed = false
        override fun getInputStream(): java.io.InputStream = java.io.ByteArrayInputStream(ByteArray(0))
        override fun getOutputStream(): java.io.OutputStream = object : java.io.OutputStream() {
            override fun write(b: Int) {}
            override fun write(b: ByteArray, off: Int, len: Int) { Thread.sleep(writeMs) }
        }
        override fun isClosed() = wasClosed
        override fun close() { wasClosed = true }
    }

    /** 期限先到、把 socket 關了，寫入卻剛好正常返回：照樣要回失敗，呼叫端不能拿著一條已經關掉的連線以為送成了。期限內寫完的不受影響。 */
    @Test fun aWriteThatReturnsAfterTheDeadlineClosedTheSocketStillFails(): Unit = runBlocking {
        val slow = SlowSocket(writeMs = 400)
        val e = kotlin.runCatching { transport(slow, writeTimeoutMs = 50).send(byteArrayOf(1)) {} }.exceptionOrNull()
        assertIs<IOException>(e); kotlin.test.assertTrue(slow.wasClosed)
        val quick = SlowSocket(writeMs = 0)
        transport(quick, writeTimeoutMs = 5_000).send(byteArrayOf(1)) {}
        kotlin.test.assertFalse(quick.wasClosed)
    }

    private fun transport(socket: java.net.Socket, writeTimeoutMs: Long) = TcpTransport(socket, writeTimeoutMs)

    /**
     * 寫入期限（loopback 上的真 socket）：對端連上之後完全不收，送出緩衝滿了寫入就卡住。超過期限 socket 被關掉、卡住的寫入丟例外——
     * 不會永遠占著送幀的鎖（QB 送完一組才開始等回覆；卡在寫入的話，中斷連線與關視窗都在等它，誰都解不開）。
     */
    @Test fun aWriteThatCannotCompleteIsGivenUpAfterTheDeadline(): Unit = runBlocking {
        ServerSocket().use { server ->
            server.receiveBufferSize = 4096
            server.bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0))
            val transport = TcpTransport.connect("127.0.0.1", server.localPort, writeTimeoutMs = 500)
            val peer = server.accept()   // 連上了，但一個位元組都不讀
            try {
                val chunk = ByteArray(64 * 1024)
                // 卡住的寫入不能被協程的取消叫醒，所以放到另一個工作裡等：等不到就關線讓它出來，再判失敗（測試本身不會卡死）
                var failure: Throwable? = null
                val writing = launch(Dispatchers.IO) { failure = runCatching { repeat(4096) { transport.send(chunk) {} } }.exceptionOrNull() }
                val gaveUp = withTimeoutOrNull(15_000) { writing.join(); true } ?: false
                if (!gaveUp) { transport.close(); writing.join(); fail("the write was still stuck after 15 s") }
                assertIs<IOException>(failure)
            } finally { peer.close(); transport.close() }
        }
    }
}
