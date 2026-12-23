package rx.session

import kotlinx.coroutines.CompletableDeferred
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

    private class Link(scope: CoroutineScope, table: ChannelTable, private val node: Int = 1, private val beats: Boolean = true) : Transport {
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
        /** 每一幀交付之前先跑（可以停在這裡，像卡住的寫入）。 */
        var beforeSend: suspend (Frame) -> Unit = {}
        private var round = 0
        private var last: Frame? = null
        private val peek = FrameParser { last = it }

        init {
            ticker = scope.launch {
                while (true) {
                    if (beats) emit(Frame(CanId.ecuHeartbeat(node), byteArrayOf(5)))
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
            if (f != null) beforeSend(f)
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
        val done = s.quickBurn(listOf(group(1), group(2), group(3)), cCode = 7, calLength = 8, expectGeneration = gen, beforeFirstFrame = { first++ })
        val io = done.io; val cal = done.cal
        assertEquals(s.generation, done.generation, "之後的核對要綁這條連線")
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

    /** 改密碼沒等到回覆、那條連線被關掉之後，到重連好之前都不算登入：這段時間發起的操作直接被擋下。 */
    @Test fun anUnansweredPasswordChangeEndsTheLoginAtOnce() = runTest {
        val t = table()
        val old = Link(backgroundScope, t); val new = Link(backgroundScope, t)
        val s = newSession(ArrayDeque(listOf(old, new)), t)
        arm(s)
        old.passwordStatus = null
        assertIs<Session.PasswordChange.Unknown>(s.changePassword(888888, 246810))
        assertTrue(!s.loggedIn.value, "還沒重連就不能顯示已登入；state=${s.state.value}")
        assertTrue(!s.enableCalibration(setOf(0x3001), null, s.generation), "這段時間不能開調校模式")
        advanceTimeBy(10_000); runCurrent()
        assertTrue(s.loggedIn.value, "重連後重新登入：${s.state.value}")
    }

    /** 要在同一條連線上做完的讀取（QB 之後整份讀回）：途中斷線重連就不算數，就算每一筆自己都讀成功。 */
    @Test fun aReadBackThatCrossesAReconnectIsRejected() = runTest {
        val t = table()
        val old = Link(backgroundScope, t); val new = Link(backgroundScope, t)
        val s = newSession(ArrayDeque(listOf(old, new)), t)
        arm(s)
        assertEquals(7, s.onOneConnection("changed") { 7 })
        val e = assertFailsWith<IOException> { s.onOneConnection("changed") { reconnect(s, old); 7 } }
        assertEquals("changed", e.message)
        assertEquals(7, s.onOneConnection("changed") { 7 }, "新連線上重新來過可以")
    }

    /** 區塊讀取逾時、正在送結束幀時呼叫端被取消：取消要照樣往外丟，不能變成一筆一般的逾時結果。 */
    @Test fun aBlockReadCancelledDuringItsTimeoutCleanupStaysCancelled() = runTest {
        val t = table()
        val link = Link(backgroundScope, t)
        val s = newSession(ArrayDeque(listOf(link)), t)
        arm(s)
        fun rpc(f: Frame, cmd: Int) = f.canId == CanId.rpc(1) && f.dlc == 8 && f.u8(0) == cmd
        val gate = CompletableDeferred<Unit>()
        link.beforeSend = { f -> if (rpc(f, 0x80)) gate.await() }
        var returned = false
        val reading = launch { s.readObject(0x3001, 0, block = true, timeoutMs = 100); returned = true }
        advanceTimeBy(150); runCurrent()
        assertTrue(link.received.any { rpc(it, 0xA0) || rpc(it, 0xA4) }, "區塊讀取有送出")
        assertTrue(reading.isActive, "還卡在送結束幀")
        reading.cancel(); runCurrent()
        assertTrue(reading.isCancelled)
        assertTrue(!returned, "已取消的讀取不能回一般的結果給呼叫端")
    }

    /**
     * QB 送出的幀（進 bootloader 的金鑰、種子、韌體內容）不通知任何 listener：第一組就失敗也一樣——
     * 診斷頁的近期幀、錄製、同步都看不到。被閘門擋下時的訊息也不帶內容。
     */
    @Test fun quickBurnFramesNeverReachListenersEvenWhenItFailsEarly() = runTest {
        val t = table()
        val link = Link(backgroundScope, t)
        val s = newSession(ArrayDeque(listOf(link)), t)
        arm(s)
        val seen = ArrayList<Frame>(); val events = ArrayList<String>()
        s.addListener(object : SessionListener {
            override fun onFrame(tNanos: Long, dir: Int, frame: Frame) { seen += frame }
            override fun onEvent(tNanos: Long, text: String) { events += text }
        })
        val key = byteArrayOf(0x40, 0x11, 0x22, 0x33, 0x44)
        val plan = listOf(Session.SysGroup("key", listOf(key), 500, isReply = { it.canId == CanId.LOGIN_REPLY && it.dlc == 2 && it.u8(0) == 0x41 }, accepted = { true }), group(2))
        val e = assertFailsWith<IOException> { s.quickBurn(plan, 7, 8, expectGeneration = s.generation) }
        assertTrue(e !is Session.QbNotStarted)
        assertTrue(link.received.any { it.canId == CanId.SYS && it.data.contentEquals(key) }, "ECU 有收到")
        assertTrue(seen.none { it.canId == CanId.SYS && it.u8(0) == 0x40 }, "listener 看到了：$seen")
        val refused = assertFailsWith<WriteGate.Refused> { s.gate.check(Frame(CanId.SYS, key)) }
        for (text in events + e.message!! + refused.message!!) assertTrue("11 22 33 44" !in text && "11223344" !in text, text)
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

    /** 登入走系統通道，不管 node 都會回；這幾個測試只看寫入，不看串流。 */
    private fun Link.swapTo(node: Int) = emit(Frame(CanId.ecuHeartbeat(node), byteArrayOf(5)))
    private fun Link.calWrites(node: Int = 1) = received.count { it.canId == CanId.rpc(node) && it.dlc == 8 && it.u8(0) and 3 == 3 && (it.u8(1) or (it.u8(2) shl 8)) in 0x3000..0x3FFF }

    /**
     * TCP 沒斷、後面換了一顆 ECU（心跳的 node 變了）：舊的確認全部作廢——改密碼、QB、調校寫入一幀都不送，
     * 關掉這條 TCP 重連，重新認平台、重新登入。
     */
    @Test fun anotherEcuOnTheSameConnectionInvalidatesEverythingAtOnce() = runTest {
        val t = table()
        val old = Link(backgroundScope, t); val new = Link(backgroundScope, t, node = 2)
        val s = newSession(ArrayDeque(listOf(old, new)), t)
        arm(s)
        val confirmed = s.generation
        assertTrue(s.enableCalibration(setOf(0x3001), null, confirmed))
        s.write(0x3001, 0, byteArrayOf(1))
        assertEquals(1, old.calWrites())
        val sent = old.received.size
        old.swapTo(2); runCurrent()
        assertTrue(old.closed, "這條 TCP 要關掉")
        assertNotEquals(confirmed, s.generation)
        assertTrue(!s.loggedIn.value && !s.calibrationEnabled)
        // 帶舊代號的、沒帶代號的都不送
        assertIs<Session.PasswordChange.NotChanged>(s.changePassword(888888, 246810, expectGeneration = confirmed))
        assertIs<Session.PasswordChange.NotChanged>(s.changePassword(888888, 246810))
        assertFailsWith<Session.QbNotStarted> { s.quickBurn(listOf(group(1)), 7, 8, expectGeneration = confirmed) }
        assertFailsWith<Session.QbNotStarted> { s.quickBurn(listOf(group(1)), 7, 8) }
        assertFailsWith<IOException> { s.write(0x3001, 0, byteArrayOf(2)) }
        assertTrue(!s.enableCalibration(setOf(0x3001), null, s.generation), "重連之前不能再開調校模式")
        assertEquals(sent, old.received.size, "換了之後這條連線上沒有再送任何幀")
        advanceTimeBy(6_000); runCurrent()
        assertEquals(2, s.node, "重新認平台"); assertTrue(s.loggedIn.value, "重新登入：${s.state.value}")
        // 重連好了，舊的確認還是不能用
        assertIs<Session.PasswordChange.NotChanged>(s.changePassword(888888, 246810, expectGeneration = confirmed))
        assertFailsWith<Session.QbNotStarted> { s.quickBurn(listOf(group(1)), 7, 8, expectGeneration = confirmed) }
        assertEquals(0, old.passwordChanges + new.passwordChanges)
        assertTrue(old.qb.isEmpty() && new.qb.isEmpty())
        assertEquals(0, new.calWrites() + new.calWrites(2))
    }

    /** QB 等回覆的時候換了一顆 ECU：馬上停（不等到逾時），剩下的幀不送到舊連線、也不送到重連的那一條。 */
    @Test fun quickBurnStopsWhenAnotherEcuAnswersOnTheSameConnection() = runTest {
        val t = table()
        val old = Link(backgroundScope, t); val new = Link(backgroundScope, t, node = 2)
        old.ackQb = setOf(1)
        val s = newSession(ArrayDeque(listOf(old, new)), t)
        arm(s)
        val r = async { runCatching { s.quickBurn(listOf(group(1), group(2, timeoutMs = 60_000), group(3)), 7, 8, expectGeneration = s.generation) } }
        advanceTimeBy(500); runCurrent()
        assertEquals(listOf(1, 2), old.qb)
        old.swapTo(2); runCurrent()
        assertTrue(r.isCompleted, "不用等到這一組逾時")
        val e = assertIs<IOException>(r.await().exceptionOrNull())
        assertTrue(e !is Session.QbNotStarted && "connection changed" in e.message!!, e.message)
        advanceTimeBy(10_000); runCurrent()
        assertEquals(listOf(1, 2), old.qb); assertTrue(new.qb.isEmpty(), "${new.qb}")
        assertEquals(0, s.gate.systemSequenceLeft)
        assertEquals(2, s.node); assertTrue(s.loggedIn.value, "${s.state.value}")
    }

    /** 送改密碼的幀已經過了檢查、還沒交付時換了 ECU：交付的前一刻擋下，確定沒送。 */
    @Test fun aSwapWhileAPasswordFrameWaitsForTheTransportStopsIt() = runTest {
        val t = table()
        val old = Link(backgroundScope, t)
        val s = newSession(ArrayDeque(listOf(old, Link(backgroundScope, t, node = 2))), t)
        arm(s)
        val hold = CompletableDeferred<Unit>()
        old.beforeSend = { f -> if (f.canId == CanId.SYS && f.dlc == 8 && f.u8(0) == 0x88) hold.await() }
        val r = async { s.changePassword(888888, 246810, expectGeneration = s.generation) }
        runCurrent()
        old.swapTo(2); runCurrent()
        hold.complete(Unit); runCurrent()
        assertTrue(assertIs<Session.PasswordChange.NotChanged>(r.await()).reason.startsWith("not sent"))
        assertEquals(0, old.passwordChanges)
    }

    /** 通知 listener（錄製寫檔可能卡住）之前就要作廢：listener 看得到換 ECU 這件事的時候，舊的登入與代號都已經不能用了。 */
    @Test fun theOldConnectionIsDroppedBeforeListenersAreTold() = runTest {
        val t = table()
        val old = Link(backgroundScope, t)
        val s = newSession(ArrayDeque(listOf(old, Link(backgroundScope, t, node = 2))), t)
        arm(s)
        val confirmed = s.generation
        val seen = ArrayList<Boolean>()
        s.addListener(object : SessionListener {
            override fun onFrame(tNanos: Long, dir: Int, frame: Frame) { if (frame.canId == CanId.ecuHeartbeat(2)) seen += s.loggedIn.value && s.generation == confirmed }
            override fun onEvent(tNanos: Long, text: String) { if ("different ECU" in text) seen += s.loggedIn.value || s.generation == confirmed }
        })
        old.swapTo(2); runCurrent()
        assertTrue(seen.isNotEmpty() && seen.none { it }, "$seen")
    }

    /** 一直沒聽到心跳就照預設的 node 登入了，之後第一次聽到的心跳是別的 node：那次登入不是對這一顆的，照樣作廢重連；同一個 node 的就只是確認。 */
    @Test fun aFirstHeartbeatFromAnotherNodeAfterLoginDropsTheConnection() = runTest {
        val t = table()
        val old = Link(backgroundScope, t, beats = false); val new = Link(backgroundScope, t, node = 2)
        val s = newSession(ArrayDeque(listOf(old, new)), t)
        arm(s)
        val confirmed = s.generation
        old.swapTo(1); runCurrent()
        assertTrue(s.loggedIn.value && !old.closed); assertEquals(confirmed, s.generation)
        s.stop()
        val silent = Link(backgroundScope, t, beats = false)
        val s2 = newSession(ArrayDeque(listOf(silent, new)), t)
        arm(s2)
        val gen = s2.generation
        silent.swapTo(2); runCurrent()
        assertTrue(silent.closed && !s2.loggedIn.value && s2.generation != gen)
        assertIs<Session.PasswordChange.NotChanged>(s2.changePassword(888888, 246810, expectGeneration = gen))
        assertEquals(0, silent.passwordChanges)
        advanceTimeBy(6_000); runCurrent()
        assertEquals(2, s2.node); assertTrue(s2.loggedIn.value, "${s2.state.value}")
    }

    /** 同一個 node 的心跳、App 自己的心跳、不認得的 node：都不是換了 ECU。 */
    @Test fun otherHeartbeatsDoNotDropTheConnection() = runTest {
        val t = table()
        val link = Link(backgroundScope, t)
        val s = newSession(ArrayDeque(listOf(link)), t)
        arm(s)
        val gen = s.generation
        assertTrue(s.enableCalibration(setOf(0x3001), null, gen))
        for (n in listOf(1, 0x0A, 0x7F, 0x03, 0x23)) link.swapTo(n)
        advanceTimeBy(5_000); runCurrent()
        assertEquals(gen, s.generation); assertTrue(s.loggedIn.value && s.calibrationEnabled && !link.closed)
        assertEquals(1, s.node); assertEquals(SessionState.Streaming, s.state.value)
    }

    /** 診斷頁的登入狀態：改密碼沒等到回覆之後，不能還寫著上一次登入成功。 */
    @Test fun theLoginStatusDoesNotKeepAnOldSuccess() = runTest {
        val t = table()
        val link = Link(backgroundScope, t)
        val s = newSession(ArrayDeque(listOf(link, Link(backgroundScope, t))), t)
        assertEquals("-", s.loginStatus)
        arm(s)
        assertEquals("ok", s.loginStatus)
        link.passwordStatus = null
        assertIs<Session.PasswordChange.Unknown>(s.changePassword(888888, 246810))
        assertTrue(s.loginStatus.startsWith("not logged in"), s.loginStatus)
        advanceTimeBy(10_000); runCurrent()
        assertEquals("ok", s.loginStatus)
    }
}
