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
