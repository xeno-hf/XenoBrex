package rx.session

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import rx.protocol.CanId
import rx.protocol.ChannelTable
import rx.protocol.Frame
import rx.protocol.FrameParser
import rx.protocol.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * QB 整顆燒錄與改調校密碼跟著「開始時那條連線」走：
 * - 準備（或開確認框）之後斷過線、重連了，就不開始、一幀都不送；
 * - 燒錄中途連線換了，剩下的幀不會送到新連線、也不會再送到已經放掉的舊連線；
 * - 改密碼送出去卻沒等到回覆，是「不確定」，不是「沒改」。
 * 用腳本化連線：登入回 `89 00`、寫頻道表回 ACK、QB 用的假系統幀 `F0 n` 回 `F1 n`。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OperationFencingTest {
    private fun table() = ChannelTable(listOf(ChannelTable.Entry(26, 2)))

    private class Link(scope: CoroutineScope, table: ChannelTable) : Transport {
        /** 每一輪廣播的長度（換了頻道表之後由測試改）。 */
        var payloadLength = table.payloadLength
        /** 登入（0x680 `88 …` 5 bytes）要不要回。 */
        var answerLogin = true
        private val inbox = Channel<ByteArray>(Channel.UNLIMITED)
        private val parser = FrameParser(::onFrame)
        private val ticker: Job
        /** 交到這條連線上的幀（Session 放掉它之後交來的也記：放掉之後不該再有）。 */
        val received = ArrayList<Frame>()
        var closed = false; private set
        /** 改密碼幀（0x680 `88 01 …`）回的狀態；null＝不回。 */
        var passwordStatus: Int? = 0
        /** 要回覆的 QB 幀（`F0 n` 的 n）；不在裡面的不回。 */
        var ackQb: Set<Int> = (0..255).toSet()
        /** 之後 App 的心跳送不出去（連線壞了）：Session 會放掉這條連線、重連。 */
        var failHeartbeats = false
        /** 符合的幀交付前就失敗（一個位元組都沒送）。 */
        var failBeforeDelivery: (Frame) -> Boolean = { false }
        var onReceived: (Frame) -> Unit = {}
        private var round = 0
        private var last: Frame? = null
        private val peek = FrameParser { last = it }

        init {
            ticker = scope.launch {
                while (true) {
                    emit(Frame(CanId.ecuHeartbeat(1), byteArrayOf(5)))
                    repeat(16) {
                        val payload = ByteArray(payloadLength) { i -> ((round * 37 + i * 11) and 0xFF).toByte() }
                        emit(Frame(CanId.broadcast(1), byteArrayOf(0x81.toByte()) + payload))
                        round++
                        delay(60)
                    }
                }
            }
        }

        fun emit(f: Frame) { if (!closed) inbox.trySend(f.encode()) }
        /** 對端關閉（不呼叫 close）：Session 自己走斷線、重連。 */
        fun endStream() { inbox.close() }

        override suspend fun send(bytes: ByteArray) = send(bytes) {}

        override suspend fun send(bytes: ByteArray, onDelivering: () -> Unit) {
            last = null; peek.feed(bytes)
            val f = last
            if (f != null && f.canId == CanId.HEARTBEAT_APP && failHeartbeats) throw IOException("synthetic: broken pipe")
            if (f != null && failBeforeDelivery(f)) throw IOException("synthetic: not delivered")
            onDelivering()
            parser.feed(bytes)
        }

        override suspend fun receive(): ByteArray? = inbox.receiveCatching().getOrNull()

        override fun close() { closed = true; ticker.cancel(); inbox.close() }

        private fun sys(vararg b: Int) = emit(Frame(CanId.LOGIN_REPLY, ByteArray(b.size) { b[it].toByte() }))

        private fun onFrame(f: Frame) {
            received += f
            when {
                f.canId == CanId.SYS && f.dlc == 5 && f.u8(0) == 0x88 -> if (answerLogin) sys(0x89, 0)
                f.canId == CanId.SYS && f.dlc == 8 && f.u8(0) == 0x88 && f.u8(1) == 1 -> passwordStatus?.let { sys(0x89, it) }
                f.canId == CanId.SYS && f.dlc == 2 && f.u8(0) == 0xF0 -> if (f.u8(1) in ackQb) sys(0xF1, f.u8(1))
                f.canId == CanId.SYS && f.dlc == 1 && f.u8(0) == 0x3C -> sys(0x3D, 0, 0, 0, 0, 4, 0, 10)
                f.canId == CanId.SYS && f.dlc == 5 && f.u8(0) == 0x38 -> sys(0x39, 0, 0, 0, 0, 8, 0, 20)
                f.canId == CanId.rpc(1) && f.dlc == 8 && f.u8(0) and 3 == 3 ->
                    emit(Frame(CanId.rpcReply(1), byteArrayOf(0x60, f.data[1], f.data[2], f.data[3], 0, 0, 0, 0)))
                f.canId == CanId.rpc(1) && f.dlc == 8 && f.u8(0) == 0x40 ->
                    emit(Frame(CanId.rpcReply(1), byteArrayOf(0x80.toByte(), f.data[1], f.data[2], f.data[3], 0, 0, 0, 0x08)))
            }
            onReceived(f)
        }

        /** 這條連線收到的 QB 幀（`F0 n`）的 n。 */
        val qb: List<Int> get() = received.filter { it.canId == CanId.SYS && it.dlc == 2 && it.u8(0) == 0xF0 }.map { it.u8(1) }
        /** 這條連線收到幾個改密碼幀。 */
        val passwordChanges: Int get() = received.count { it.canId == CanId.SYS && it.dlc == 8 && it.u8(0) == 0x88 && it.u8(1) == 1 }
    }

    private fun TestScope.newSession(links: ArrayDeque<Link>, t: ChannelTable, timing: Session.Timing = Session.Timing()): Session =
        Session({ links.removeFirstOrNull() ?: Link(backgroundScope, t) }, t, 888888, backgroundScope,
            nanoTime = { testScheduler.currentTime * 1_000_000 }, timing = timing)

    private fun TestScope.arm(s: Session) {
        s.start()
        advanceTimeBy(3_000); runCurrent()
        assertTrue(s.loggedIn.value, "login did not complete; state=${s.state.value}; lastLogin=${s.stats.lastLogin}")
        assertEquals(SessionState.Streaming, s.state.value)
    }

    /** 對端把 [old] 關了：等 Session 重連到下一條、重新登入。 */
    private fun TestScope.reconnect(s: Session, old: Link) {
        val gen = s.generation
        old.endStream()
        advanceTimeBy(10_000); runCurrent()
        assertTrue(s.loggedIn.value, "did not log in again; state=${s.state.value}")
        assertNotEquals(gen, s.generation)
    }

    private fun group(n: Int, timeoutMs: Long = 2_000, settleMs: Long = 0) = Session.SysGroup("g$n", listOf(byteArrayOf(0xF0.toByte(), n.toByte())), timeoutMs,
        isReply = { it.canId == CanId.LOGIN_REPLY && it.dlc == 2 && it.u8(0) == 0xF1 && it.u8(1) == n }, accepted = { true }, settleMs = settleMs)

    /** 正常情形：整份計畫照順序送到開始時那條連線，讀回兩個檔頭；做完換了連線代號（ECU 重開了，調校要重新讀回）。 */
    @Test fun quickBurnRunsOnTheConnectionItWasPreparedOn() = runTest {
        val t = table()
        val link = Link(backgroundScope, t)
        val s = newSession(ArrayDeque(listOf(link)), t)
        arm(s)
        val gen = s.generation
        var first = 0
        val (io, cal) = s.quickBurn(listOf(group(1), group(2), group(3)), cCode = 7, calLength = 8, expectGeneration = gen, beforeFirstFrame = { first++ })
        assertEquals(listOf(1, 2, 3), link.qb)
        assertEquals(1, first, "只在第一幀前問一次")
        assertEquals(4 to 10, io.size to io.checksum); assertEquals(8 to 20, cal.size to cal.checksum)
        assertNotEquals(gen, s.generation)
        assertEquals(0, s.gate.systemSequenceLeft)
    }

    /** 準備好之後斷過線、重連了（可能換了一顆同位址的 ECU）：不開始，一幀都不送，連線狀態不動。 */
    @Test fun aPreparedQuickBurnDoesNotStartAfterAReconnect() = runTest {
        val t = table()
        val old = Link(backgroundScope, t); val new = Link(backgroundScope, t)
        val s = newSession(ArrayDeque(listOf(old, new)), t)
        arm(s)
        val prepared = s.generation
        reconnect(s, old)
        val now = s.generation
        assertFailsWith<Session.QbNotStarted> { s.quickBurn(listOf(group(1), group(2)), 7, 8, expectGeneration = prepared) }
        assertTrue(old.qb.isEmpty() && new.qb.isEmpty(), "old=${old.qb} new=${new.qb}")
        assertEquals(0, s.gate.systemSequenceLeft)
        assertEquals(now, s.generation, "沒開始：連線代號不動")
        assertTrue(s.loggedIn.value, "沒開始：照樣登入著")
    }

    /** 第一幀交付前被否決（手機保活沒生效）：不開始，一幀都不送。 */
    @Test fun aQuickBurnVetoedBeforeTheFirstFrameSendsNothing() = runTest {
        val t = table()
        val link = Link(backgroundScope, t)
        val s = newSession(ArrayDeque(listOf(link)), t)
        arm(s)
        val gen = s.generation
        val e = assertFailsWith<Session.QbNotStarted> {
            s.quickBurn(listOf(group(1), group(2)), 7, 8, expectGeneration = gen, beforeFirstFrame = { error("keep-alive is not active") })
        }
        assertTrue(e.message!!.contains("keep-alive is not active"), e.message)
        assertTrue(link.qb.isEmpty())
        assertEquals(gen, s.generation); assertTrue(s.loggedIn.value)
    }

    /**
     * 燒錄中途連線換了（第一組確認之後 App 的心跳送不出去，Session 放掉舊連線、連上新的）：下一組不送——
     * 不送到新連線（那是另一條連線，後面可能是另一顆 ECU），也不再送到已經放掉的舊連線。
     */
    @Test fun quickBurnFramesStopWhenTheConnectionIsReplaced() = runTest {
        val t = table()
        val old = Link(backgroundScope, t); val new = Link(backgroundScope, t)
        val s = newSession(ArrayDeque(listOf(old, new)), t, Session.Timing(reconnectMs = 10))
        arm(s)
        val r = async {
            runCatching {
                // 第一組確認之後停 5 秒（settle）：這段期間連線被換掉
                s.quickBurn(listOf(group(1, settleMs = 5_000), group(2), group(3)), 7, 8, expectGeneration = s.generation) { done, _ -> if (done == 1) old.failHeartbeats = true }
            }
        }
        advanceTimeBy(20_000); runCurrent()
        val e = assertIs<IOException>(r.await().exceptionOrNull())
        assertTrue(e !is Session.QbNotStarted, "已經送過東西")
        assertTrue(e.message!!.contains("connection changed"), e.message)
        assertEquals(listOf(1), old.qb, "放掉的舊連線沒有再收到")
        assertTrue(new.qb.isEmpty(), "新連線一幀都沒收到：${new.qb}")
        assertEquals(0, s.gate.systemSequenceLeft)
    }

    /** 等某一組的回覆時連線換了：講明是連線換了（不是單純沒回覆），之後不再送。 */
    @Test fun aQuickBurnWaitingForAReplyStopsWhenTheConnectionIsReplaced() = runTest {
        val t = table()
        val old = Link(backgroundScope, t); val new = Link(backgroundScope, t)
        old.ackQb = setOf(1)
        old.onReceived = { f -> if (f.canId == CanId.SYS && f.dlc == 2 && f.u8(0) == 0xF0 && f.u8(1) == 2) old.failHeartbeats = true }
        val s = newSession(ArrayDeque(listOf(old, new)), t, Session.Timing(reconnectMs = 10))
        arm(s)
        val r = async { runCatching { s.quickBurn(listOf(group(1), group(2, timeoutMs = 8_000), group(3)), 7, 8, expectGeneration = s.generation) } }
        advanceTimeBy(30_000); runCurrent()
        val e = assertIs<IOException>(r.await().exceptionOrNull())
        assertTrue(e.message!!.contains("connection changed"), e.message)
        assertEquals(listOf(1, 2), old.qb)
        assertTrue(new.qb.isEmpty(), "${new.qb}")
    }

    /** 切 MAP 綁定按下時的連線：排隊期間斷過線、重連了就不寫；同一條連線上照常。 */
    @Test fun aMapPressDoesNotCrossAReconnect() = runTest {
        val t = table()
        val old = Link(backgroundScope, t); val new = Link(backgroundScope, t)
        val s = newSession(ArrayDeque(listOf(old, new)), t)
        arm(s)
        val pressed = s.generation
        reconnect(s, old)
        fun Link.mapWrites() = received.count { it.canId == CanId.rpc(1) && it.dlc == 8 && it.u8(0) and 3 == 3 && (it.u8(1) or (it.u8(2) shl 8)) == rx.protocol.Rpc.MAP_SWITCH }
        val before = new.mapWrites()
        assertIs<Session.WriteResult.Error>(s.setMap(2, expectGeneration = pressed))
        assertEquals(before, new.mapWrites(), "舊的按鍵沒有寫到新連線")
        assertEquals(Session.WriteResult.Ack, s.setMap(2, expectGeneration = s.generation))
        assertEquals(before + 1, new.mapWrites())
    }

    /**
     * 改密碼送出去沒等到回覆：那條 TCP 連線不再用——Session 把它關掉、重連。那個回覆可能晚到，回覆裡只有狀態，
     * 留著那條連線的話，重新武裝的登入或下一次改密碼會把晚到的「成功」當成自己的。重連好（新的 TCP、重新登入）之後才能再改。
     */
    @Test fun anUnansweredPasswordChangeRetiresThatConnection() = runTest {
        val t = table()
        val old = Link(backgroundScope, t); val new = Link(backgroundScope, t)
        val s = newSession(ArrayDeque(listOf(old, new)), t)
        arm(s)
        val gen = s.generation
        old.passwordStatus = null
        assertIs<Session.PasswordChange.Unknown>(s.changePassword(888888, 246810))
        assertTrue(old.closed, "沒等到回覆的那條連線被關掉了")
        // 重連好之前馬上再改一次：不送（舊連線上的回覆還可能晚到）
        old.passwordStatus = 0
        val again = assertIs<Session.PasswordChange.NotChanged>(s.changePassword(888888, 135790))
        assertTrue(again.reason.contains("no reply"), again.reason)
        assertEquals(1, old.passwordChanges, "第二次沒有送到舊連線")
        advanceTimeBy(10_000); runCurrent()
        assertTrue(s.loggedIn.value, "重連後用舊密碼登入：${s.state.value}")
        assertNotEquals(gen, s.generation)
        assertEquals(Session.PasswordChange.Changed, s.changePassword(888888, 135790))
        assertEquals(1, new.passwordChanges)
    }

    /**
     * 這條 TCP 上有一筆登入沒等到回覆（它的回覆可能晚到，而登入與改密碼的回覆長得一樣）：之後就算重新登入成功了，
     * 這條 TCP 上也不改密碼——晚到的登入成功會被當成改密碼成功，手機就存下 ECU 沒採用的密碼。
     */
    @Test fun noPasswordChangeOnAConnectionWhereALoginWentUnanswered() = runTest {
        val t = table()
        val link = Link(backgroundScope, t)
        link.answerLogin = false
        val s = newSession(ArrayDeque(listOf(link)), t)
        s.start()
        advanceTimeBy(3_000); runCurrent()
        assertTrue(!s.loggedIn.value, "第一次登入沒有回覆")
        // 同一條 TCP 上重新武裝（換頻道表）：這次登入有回覆
        link.answerLogin = true
        val wider = ChannelTable(listOf(ChannelTable.Entry(26, 2), ChannelTable.Entry(27, 2)))
        link.payloadLength = wider.payloadLength
        s.requestTable(wider)
        advanceTimeBy(5_000); runCurrent()
        assertTrue(s.loggedIn.value, "重新武裝後登入成功：${s.state.value} ${s.stats.lastLogin}")
        assertTrue(!link.closed, "還是同一條 TCP")
        val r = assertIs<Session.PasswordChange.NotChanged>(s.changePassword(888888, 246810))
        assertTrue(r.reason.contains("no reply"), r.reason)
        assertEquals(0, link.passwordChanges, "改密碼的幀沒有送")
    }

    /** 讀物件時送不出去（連線剛好關了）：照宣告的回失敗，不丟例外（呼叫的協程不會因此當掉）。 */
    @Test fun aReadThatCannotBeSentFailsInsteadOfThrowing() = runTest {
        val t = table()
        val link = Link(backgroundScope, t)
        val s = newSession(ArrayDeque(listOf(link)), t)
        arm(s)
        link.failBeforeDelivery = { it.canId == CanId.rpc(1) && it.dlc == 8 && it.u8(0) == 0x40 }
        val r = s.readObject(0x1008, 0, block = false)
        assertTrue(r.isFailure)
        assertIs<IOException>(r.exceptionOrNull())
    }

    /** 開確認框之後斷過線、重連了：改密碼不送（可能是另一顆密碼一樣的 ECU）。 */
    @Test fun aPasswordChangeDoesNotCrossAReconnect() = runTest {
        val t = table()
        val old = Link(backgroundScope, t); val new = Link(backgroundScope, t)
        val s = newSession(ArrayDeque(listOf(old, new)), t)
        arm(s)
        val confirmed = s.generation
        reconnect(s, old)
        val r = assertIs<Session.PasswordChange.NotChanged>(s.changePassword(888888, 246810, expectGeneration = confirmed))
        assertTrue(r.reason.contains("connection changed"), r.reason)
        assertEquals(0, old.passwordChanges + new.passwordChanges)
        // 同一條連線上照常可以改
        assertEquals(Session.PasswordChange.Changed, s.changePassword(888888, 246810, expectGeneration = s.generation))
        assertEquals(1, new.passwordChanges)
    }

    /** ECU 回了拒絕＝確定沒改；送出去卻沒回覆＝不確定（ECU 可能已經改了），不重送；交付前就失敗＝確定沒送。 */
    @Test fun aPasswordChangeTellsNotChangedFromUnknown() = runTest {
        val t = table()
        val link = Link(backgroundScope, t)
        val s = newSession(ArrayDeque(listOf(link)), t)
        arm(s)
        link.passwordStatus = 2
        assertTrue(assertIs<Session.PasswordChange.NotChanged>(s.changePassword(888888, 246810)).reason.startsWith("rejected"))
        link.failBeforeDelivery = { it.canId == CanId.SYS && it.dlc == 8 && it.u8(0) == 0x88 }
        assertTrue(assertIs<Session.PasswordChange.NotChanged>(s.changePassword(888888, 246810)).reason.startsWith("not sent"))
        assertEquals(1, link.passwordChanges)
        link.failBeforeDelivery = { false }
        link.passwordStatus = null
        assertIs<Session.PasswordChange.Unknown>(s.changePassword(888888, 246810))
        assertEquals(2, link.passwordChanges, "沒有重送")
        // 沒在確認流程裡的改密碼幀照樣擋
        assertFailsWith<WriteGate.Refused> { s.gate.check(rx.protocol.Rpc().changePassword(888888, 135790)) }
    }
}
