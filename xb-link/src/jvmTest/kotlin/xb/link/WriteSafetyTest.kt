package xb.link

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import rx.protocol.CanId
import rx.protocol.EcuPlatform
import rx.protocol.Frame
import rx.protocol.FrameParser
import rx.protocol.Rpc
import rx.protocol.SdoPort
import xb.tune.Cell
import xb.tune.Definitions
import xb.tune.ScaleData
import xb.tune.Tune
import xb.tune.TuneFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 連線（EcuLink）與整包寫入（Amc）的寫入安全：合成的單格表與記憶體管線，不連裝置。只在 XB 的建置跑（ReX 不編 EcuLink／Amc）。 */
class WriteSafetyTest {
    private class Wire : Transport {
        val input = Channel<ByteArray>(Channel.UNLIMITED)
        val sent = ArrayList<Frame>()
        var node = 1
        init { input.trySend(Frame(CanId.ecuHeartbeat(node), byteArrayOf(5)).encode()) }
        val parser = FrameParser { f ->
            sent += f
            if (f.canId == CanId.SYS && f.dlc == 5 && f.u8(0) == 0x88) input.trySend(Frame(CanId.LOGIN_REPLY, byteArrayOf(0x89.toByte(), 0)).encode())
            // 合成的 QB 組：0x50 → 0x51 00
            if (f.canId == CanId.SYS && f.dlc == 1 && f.u8(0) == 0x50) input.trySend(Frame(CanId.LOGIN_REPLY, byteArrayOf(0x51, 0)).encode())
            if (f.canId == CanId.rpc(node) && f.dlc == 8 && f.u8(0) in setOf(0x23, 0x27, 0x2B, 0x2F)) {
                input.trySend(Frame(CanId.rpcReply(node), byteArrayOf(0x60, f.data[1], f.data[2], f.data[3])).encode())
            }
        }
        /***/
        @Volatile var gate: CompletableDeferred<Unit>? = null
        val gated = CompletableDeferred<Unit>()
        override suspend fun send(bytes: ByteArray) {
            awaitDispatch()
            parser.feed(bytes)
            gate?.let { g -> gate = null; gated.complete(Unit); g.await() }
        }
        /** 設了就讓下一次送出停在「切到 I/O 執行緒之前」（一個位元組都沒送），直到它完成或被取消。 */
        @Volatile var dispatch: CompletableDeferred<Unit>? = null
        val dispatching = CompletableDeferred<Unit>()
        private suspend fun awaitDispatch() { dispatch?.let { d -> dispatch = null; dispatching.complete(Unit); d.await() } }
        /** 同真的傳輸：切執行緒（這裡是 [awaitDispatch]）之後確認沒被取消，才叫交付回呼、送出。 */
        override suspend fun send(bytes: ByteArray, onDelivering: () -> Unit) {
            awaitDispatch()
            currentCoroutineContext().ensureActive()
            if (brokenBeforeDelivery) throw rx.protocol.IOException("synthetic: socket closed")
            onDelivering()
            if (brokenAfterDelivery) throw rx.protocol.IOException("synthetic: broken pipe")
            send(bytes)
        }
        /** 連線已經壞了：交付之前就失敗（一個位元組都沒送），或交付之後才失敗。 */
        @Volatile var brokenBeforeDelivery = false
        @Volatile var brokenAfterDelivery = false
        override suspend fun receive(): ByteArray? = input.receiveCatching().getOrNull()
        override fun close() { input.close() }
        fun writes() = sent.count { it.canId == CanId.rpc(node) }
    }

    private val timing = EcuLink.Timing(stepMs = 0, sessionOpenMs = 0, heartbeatMs = 60_000, platformWaitMs = 300, loginTimeoutMs = 200, replyTimeoutMs = 200)

    @Test fun unauthorizedObjectsNeverReachTransport() = runBlocking {
        val wire = Wire(); val link = EcuLink(wire, this, timing)
        try {
            assertEquals("ok", link.connect(888888))
            assertFailsWith<IllegalStateException> { link.write(0x3001, 0, byteArrayOf(1)) }
            assertTrue(link.enableCalibration(setOf(0x3001)))
            assertFailsWith<IllegalArgumentException> { link.write(0x1010, 1, byteArrayOf(1)) }
            assertFailsWith<IllegalArgumentException> { link.write(0x3002, 0, byteArrayOf(1)) }
            assertEquals(0, wire.writes())
            link.write(0x3001, 0, byteArrayOf(1))
            assertEquals(1, wire.writes())
        } finally { link.close() }
    }

    @Test fun authorizationIsClearedOnClose() = runBlocking {
        val wire = Wire(); val link = EcuLink(wire, this, timing)
        link.connect(888888); assertTrue(link.enableCalibration(setOf(0x3001)))
        link.close()
        assertFalse(link.calibrationEnabled)
        assertFalse(link.enableCalibration(setOf(0x3001)))
        assertFailsWith<IllegalStateException> { link.write(0x3001, 0, byteArrayOf(1)) }
        assertEquals(0, wire.writes())
    }

    @Test fun authorizationIsClearedOnDisconnect() = runBlocking {
        val wire = Wire(); val link = EcuLink(wire, this, timing)
        try {
            link.connect(888888); assertTrue(link.enableCalibration(setOf(0x3001)))
            wire.input.close()
            withTimeout(1000) { while (link.open.value) delay(1) }
            assertFalse(link.calibrationEnabled)
            assertFailsWith<IllegalStateException> { link.write(0x3001, 0, byteArrayOf(1)) }
            assertEquals(0, wire.writes())
        } finally { link.close() }
    }

    @Test fun nodeChangeInvalidatesBackupAuthorization(): Unit = runBlocking {
        val wire = Wire(); val link = EcuLink(wire, this, timing)
        try {
            link.connect(888888); val gen = link.generation
            assertTrue(link.enableCalibration(setOf(0x3001), expectGeneration = gen))
            wire.input.send(Frame(CanId.ecuHeartbeat(2), byteArrayOf(5)).encode())
            withTimeout(1000) { while (link.node.value != 2) delay(1) }
            assertFalse(link.calibrationEnabled)
            assertFalse(link.enableCalibration(setOf(0x3001), expectGeneration = gen))
            assertFailsWith<IllegalStateException> { link.write(0x3001, 0, byteArrayOf(1)) }
        } finally { link.close() }
    }

    @Test fun monitorAndSystemChannelsCannotBypassAllowlist() = runBlocking {
        val wire = Wire(); val link = EcuLink(wire, this, timing)
        try {
            link.connect(888888); link.enableCalibration(setOf(0x3001), true)
            assertFailsWith<IllegalArgumentException> { link.ackedWrite(link.rpcFrames.smallWrite(0x3001, 0, 1, 1)) }
            assertFailsWith<IllegalArgumentException> { link.ackedWrite(link.rpcFrames.smallWrite(0x1800, 5, 65, 2)) }
            assertFailsWith<IllegalArgumentException> { link.ackedWrite(link.rpcFrames.smallWrite(0x1A00, 1, 0, 4)) }
            link.amcExclusive {
                for (data in listOf(byteArrayOf(0x88.toByte(), 1, 0, 0, 0), byteArrayOf(0x50), byteArrayOf(0x32, 1, 0, 16, 0, 0, 0, 0))) {
                    assertFailsWith<IllegalArgumentException> { link.sysExchange(listOf(Frame(CanId.SYS, data)), 0, 1) { true } }
                }
            }
            assertEquals(0, wire.writes())
            assertTrue(link.ackedWrite(link.rpcFrames.monitorStop()))
            assertTrue(link.ackedWrite(link.rpcFrames.monitorStart()))
        } finally { link.close() }
    }

    @Test fun incompleteSnapshotCannotAuthorizeSystemWrites() = runBlocking {
        val wire = Wire(); val link = EcuLink(wire, this, timing)
        try {
            link.connect(888888); link.enableCalibration(setOf(0x3001))
            assertFalse(link.wholeImageEnabled)
            link.amcExclusive {
                assertFailsWith<IllegalStateException> { link.sysExchange(listOf(Frame(CanId.SYS, byteArrayOf(0x30, 0, 7, 0, 1, 0, 0))), 0, 1) { true } }
            }
            assertTrue(wire.sent.none { it.canId == CanId.SYS && it.u8(0) == 0x30 })
        } finally { link.close() }
    }

    @Test fun exclusiveOperationCoversVerificationAndRejectsQueuedWrites() = runBlocking {
        val wire = Wire(); val link = EcuLink(wire, this, timing)
        try {
            link.connect(888888); link.enableCalibration(setOf(0x3001), true)
            val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            val transaction = launch { link.amcExclusive { entered.complete(Unit); release.await() } }
            entered.await()
            val pending = async { runCatching { link.write(0x3001, 0, byteArrayOf(1)) } }
            delay(30)
            assertFalse(pending.isCompleted)
            assertEquals(0, wire.writes())
            release.complete(Unit); transaction.join()
            assertTrue(pending.await().isFailure)
            assertEquals(0, wire.writes())
        } finally { link.close() }
    }

    private fun tune(): Tune {
        val defs = Definitions.parse("""<ECUControlFile><Parameters>
            <Tab name="Synthetic" absid="1"><Tinf>1,0,0,1,0,0,0,0,255,0,1,1,0,_,_,Others,0,_,_,_,_,_,_,_,_,_,_,_,_,_,_,_,_</Tinf><Ver c_version="7" status="En"/></Tab>
            </Parameters></ECUControlFile>""")
        val f = TuneFile.parse("""<AMC_File><MAP_Type>AMX</MAP_Type><V_Code>1</V_Code><C_Code>7</C_Code><A_Code>1</A_Code><Table_ID>00_00_10_01</Table_ID><LastSaveTime/><CarNote/><IO_Config/><TableValue><Table name="Synthetic" absid="1">10</Table></TableValue></AMC_File>""")
        return Tune(defs, ScaleData("test", emptyMap()), f)
    }

    /** 整包寫入的時間參數不合理：一個 byte 都不送就擋下（不能寫完整份才在讀回時發現）。 */
    @Test fun amcWriteRejectsNonsenseTimingBeforeSending() = runBlocking {
        val wire = Wire(); val link = EcuLink(wire, this, timing)
        try {
            assertEquals("ok", link.connect(888888))
            val p = Amc.Packed(ByteArray(16), 7, 1, emptyList(), tune())
            for (bad in listOf<suspend () -> Unit>(
                { Amc.write(link, p, readAttempts = 0) },
                { Amc.write(link, p, retryDelayMs = -1) },
                { Amc.write(link, p, settleMs = -1) },
                { Amc.write(link, p, paceMs = -1) },
            )) assertFailsWith<IllegalArgumentException> { bad() }
            assertEquals(0, wire.writes())
        } finally { link.close() }
    }

    /** 排在操作鎖後面等的寫入：等到真的要送的那一刻才判斷准入（等的期間背景時間用完就一幀都不送）。 */
    @Test fun queuedWriteIsAdmittedWhenItActuallySends(): Unit = runBlocking {
        val wire = Wire(); val link = EcuLink(wire, this, timing)
        try {
            link.connect(888888); assertTrue(link.enableCalibration(setOf(0x3001)))
            var refuse: String? = null
            link.writeAdmission = { refuse }
            val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            val holder = launch { link.exclusive { entered.complete(Unit); release.await() } }
            entered.await()
            val queued = async { runCatching { link.write(0x3001, 0, byteArrayOf(1)) } }
            delay(30)
            assertFalse(queued.isCompleted)
            refuse = "background time ran out"   // 排隊的時候准入才變
            release.complete(Unit); holder.join()
            val r = queued.await()
            assertTrue(r.exceptionOrNull() is WriteNotAdmittedException, "${r.exceptionOrNull()}")
            assertEquals(0, wire.writes(), "沒有送出開始幀，也沒有 abort")
            refuse = null
            link.write(0x3001, 0, byteArrayOf(1))
            assertEquals(1, wire.writes())
        } finally { link.close() }
    }

    /** 同一筆交易：第一幀准入之後整筆做完（中途准入變了也不留半筆）；第一幀就不准時，即使內層接住了例外，交易結束仍丟「沒送」。 */
    @Test fun aTransactionIsAdmittedOnceAtItsFirstFrame(): Unit = runBlocking {
        val wire = Wire(); val link = EcuLink(wire, this, timing)
        try {
            link.connect(888888); assertTrue(link.enableCalibration(setOf(0x3001)))
            var refuse: String? = null
            link.writeAdmission = { refuse }
            link.writeTransaction {
                link.write(0x3001, 0, byteArrayOf(1))
                refuse = "stopped"
                link.write(0x3001, 1, byteArrayOf(2))
            }
            assertEquals(2, wire.writes())
            assertFailsWith<WriteNotAdmittedException> { link.write(0x3001, 0, byteArrayOf(3)) }
            assertFailsWith<WriteNotAdmittedException> {
                link.writeTransaction { runCatching { link.write(0x3001, 0, byteArrayOf(3)) } }
            }
            assertEquals(2, wire.writes())
            // 整包寫入走同一個邊界：0x30 請求送出的那一刻才判斷
            assertTrue(link.enableCalibration(setOf(0x3001), completeSnapshot = true))
            link.amcExclusive {
                assertFailsWith<WriteNotAdmittedException> {
                    link.writeTransaction { link.sysExchange(listOf(Frame(CanId.SYS, byteArrayOf(0x30, 0, 7, 0, 1, 0, 0))), 0, 100) { true } }
                }
            }
            assertTrue(wire.sent.none { it.canId == CanId.SYS && it.u8(0) == 0x30 })
        } finally { link.close() }
    }

    /** 監控設定：開始串流跟寫入一樣要准入（不准就不送、回 false）；停止串流一律可以送。 */
    @Test fun monitorStartNeedsAdmissionButStopDoesNot(): Unit = runBlocking {
        val wire = Wire(); val link = EcuLink(wire, this, timing)
        try {
            link.connect(888888)
            link.writeAdmission = { "stopped" }
            val before = wire.writes()
            assertFalse(link.ackedWrite(link.rpcFrames.monitorStart()))
            assertEquals(before, wire.writes())
            assertTrue(link.ackedWrite(link.rpcFrames.monitorStop()))
            assertEquals(before + 1, wire.writes())
        } finally { link.close() }
    }

    /** 改密碼：送出那一刻不准就回原因（不是「沒回覆」，App 才不會把它當成 ECU 可能已經改了）。 */
    @Test fun passwordChangeRefusedAtTheBoundaryIsNotNoReply(): Unit = runBlocking {
        val wire = Wire(); val link = EcuLink(wire, this, timing)
        try {
            link.connect(888888)
            val before = wire.sent.size
            var calls = 0
            link.writeAdmission = { if (++calls >= 2) "stopped" else null }   // 第一次（鎖外的早期檢查）過、送出那一刻不准
            val r = link.changePassword(888888, 123456)
            assertEquals("stopped", r)
            assertEquals(before, wire.sent.size)
        } finally { link.close() }
    }

    /**
     * 改密碼的那一幀交付之前連線就壞了：確定沒送，回「not sent」，之後照樣可以再改。交付之後才壞的往外丟（結果不明），
     * 而且這條連線不再改。
     */
    @Test fun aPasswordChangeThatFailsBeforeDeliveryWasNotSent(): Unit = runBlocking {
        val wire = Wire(); val link = EcuLink(wire, this, timing)
        try {
            link.connect(888888)
            wire.brokenBeforeDelivery = true
            val r = link.changePassword(888888, 123456)
            assertTrue(r != null && r.startsWith("not sent"), "$r")
            wire.brokenBeforeDelivery = false; wire.brokenAfterDelivery = true
            assertFailsWith<java.io.IOException> { link.changePassword(888888, 123456) }
            wire.brokenAfterDelivery = false
            assertTrue(link.changePassword(888888, 123456)!!.contains("reconnect"))
        } finally { link.close() }
    }

    /**
     * 改密碼送出去沒等到回覆之後，這條連線上不再改：那個回覆可能晚到、分不出是哪一次的，再送一次會把晚到的「成功」當成新的那一次，
     * 存下 ECU 沒採用的密碼。確定沒送出去的（送出那一刻不准）不算。
     */
    @Test fun afterAnUnansweredPasswordChangeTheConnectionTakesNoMore(): Unit = runBlocking {
        val wire = Wire(); val link = EcuLink(wire, this, timing)
        try {
            link.connect(888888)
            fun changes() = wire.sent.count { it.canId == CanId.SYS && it.dlc == 8 && it.u8(0) == 0x88 && it.u8(1) == 1 }
            // 送出那一刻不准：確定沒送，不算不確定
            var calls = 0
            link.writeAdmission = { if (++calls >= 2) "stopped" else null }
            assertEquals("stopped", link.changePassword(888888, 123456))
            link.writeAdmission = { null }
            assertEquals("no reply", link.changePassword(888888, 123456))
            assertEquals(1, changes())
            // 第一次的成功回覆這時才到
            wire.input.trySend(Frame(CanId.LOGIN_REPLY, byteArrayOf(0x89.toByte(), 0)).encode())
            val again = link.changePassword(888888, 654321)
            assertTrue(again != null && again.contains("reconnect"), again)
            assertEquals(1, changes(), "第二次沒有送")
        } finally { link.close() }
    }

    /**
     * 改密碼送出去之後、回覆到之前，連線上出現另一顆 ECU 的心跳（世代換了）：之後到的「成功」回覆沒有帶 node，不算——
     * 結果是不明（App 不會把新密碼存成下次連線用的），不是成功。
     */
    @Test fun aPasswordReplyAfterTheConnectionChangedIsNotSuccess(): Unit = runBlocking {
        val wire = Wire(); val link = EcuLink(wire, this, timing)
        try {
            assertEquals("ok", link.connect(888888))
            val held = CompletableDeferred<Unit>(); wire.gate = held
            val r = async { link.changePassword(888888, 123456) }
            withTimeout(5_000) { wire.gated.await() }   // 幀已經交出去了
            wire.input.trySend(Frame(CanId.ecuHeartbeat(2), byteArrayOf(5)).encode())
            withTimeout(5_000) { while (link.node.value != 2) delay(5) }
            wire.input.trySend(Frame(CanId.LOGIN_REPLY, byteArrayOf(0x89.toByte(), 0)).encode())
            held.complete(Unit)
            val result = withTimeout(5_000) { r.await() }
            assertTrue(result != null && result.startsWith("no reply"), "$result")
        } finally { link.close() }
    }

    /** QB：第一幀前的條件（[EcuLink.quickBurn] 的 boundary）或准入不成立就一幀都不送、onStart 不會被叫；成立才開始。 */
    @Test fun quickBurnStartsOnlyAtAnAdmittedFirstFrame(): Unit = runBlocking {
        val wire = Wire(); val link = EcuLink(wire, this, timing)
        try {
            link.connect(888888)
            val plan = listOf(QuickBurn.Group(QuickBurn.Stage.FIRMWARE, QuickBurn.Kind.KEY, listOf(byteArrayOf(0x50)), byteArrayOf(0x51, 0)))
            fun sys() = wire.sent.count { it.canId == CanId.SYS && it.dlc == 1 && it.u8(0) == 0x50 }
            var started = 0
            assertFailsWith<WriteNotAdmittedException> { link.quickBurn(plan, 0, boundary = { "keep-alive lost" }, onStart = { started++ }) }
            assertEquals(0, sys()); assertEquals(0, started)
            link.writeAdmission = { "stopped" }
            assertFailsWith<WriteNotAdmittedException> { link.quickBurn(plan, 0, onStart = { started++ }) }
            assertEquals(0, sys()); assertEquals(0, started)
            link.writeAdmission = { null }
            link.quickBurn(plan, 0, onStart = { started++ })
            assertEquals(1, sys()); assertEquals(1, started)
        } finally { link.close() }
    }

    /** 交易的第一幀被拒之後，同一筆交易裡後面的寫入一律不送——即使准入之後恢復了；交易結束仍丟「沒送」。 */
    @Test fun aRefusedFirstFrameEndsTheWholeTransaction(): Unit = runBlocking {
        val wire = Wire(); val link = EcuLink(wire, this, timing)
        try {
            link.connect(888888); assertTrue(link.enableCalibration(setOf(0x3001, 0x3002)))
            var refuse: String? = "stopped"
            link.writeAdmission = { refuse }
            assertFailsWith<WriteNotAdmittedException> {
                link.writeTransaction {
                    assertFailsWith<WriteNotAdmittedException> { link.write(0x3001, 0, byteArrayOf(1)) }
                    refuse = null   // 例如回到前景：准入恢復
                    assertFailsWith<WriteNotAdmittedException> { link.write(0x3002, 0, byteArrayOf(2)) }
                }
            }
            assertEquals(0, wire.writes(), "第一幀被拒的交易一幀都不送")
            link.write(0x3002, 0, byteArrayOf(2))   // 新的交易照常
            assertEquals(1, wire.writes())
        } finally { link.close() }
    }

    /** QB 的第一幀排在送幀鎖後面（心跳佔著）時保活掉了：拿到送幀鎖之後才判斷，一幀都不送、onStart 不會被叫。 */
    @Test fun quickBurnChecksItsBoundaryAfterWaitingForTheSendLock(): Unit = runBlocking {
        val wire = Wire(); val link = EcuLink(wire, this, timing.copy(heartbeatMs = 30))
        try {
            link.connect(888888)
            val plan = listOf(QuickBurn.Group(QuickBurn.Stage.FIRMWARE, QuickBurn.Kind.KEY, listOf(byteArrayOf(0x50)), byteArrayOf(0x51, 0)))
            fun sys() = wire.sent.count { it.canId == CanId.SYS && it.dlc == 1 && it.u8(0) == 0x50 }
            val hold = CompletableDeferred<Unit>()
            wire.gate = hold
            withTimeout(5_000) { wire.gated.await() }   // 心跳拿著送幀鎖、停在傳輸裡
            var keepAlive: String? = null
            var started = 0
            val qb = async { runCatching { link.quickBurn(plan, 0, boundary = { keepAlive }, onStart = { started++ }) } }
            delay(80)
            assertFalse(qb.isCompleted, "QB 排在送幀鎖後面")
            keepAlive = "keep-alive lost"
            hold.complete(Unit)
            val r = qb.await()
            assertTrue(r.exceptionOrNull() is WriteNotAdmittedException, "${r.exceptionOrNull()}")
            assertEquals(0, sys()); assertEquals(0, started)
        } finally { link.close() }
    }

    /** SDO 區塊寫入的開始幀已交給傳輸、之後才被取消：照樣送 abort（同一個 index／sub）結束這次下載，ECU 才不會留著半個區塊傳輸。 */
    @Test fun cancelledAfterTheStartFrameWasHandedOverStillAborts(): Unit = runBlocking {
        val wire = Wire(); val link = EcuLink(wire, this, timing)
        try {
            link.connect(888888); assertTrue(link.enableCalibration(setOf(0x3001)))
            val before = wire.sent.size
            val hold = CompletableDeferred<Unit>()
            wire.gate = hold
            val w = launch { link.write(0x3001, 2, byteArrayOf(1, 2, 3, 4, 5)) }   // 5 bytes：走區塊下載
            withTimeout(5_000) { wire.gated.await() }   // 開始幀已經交給傳輸，傳輸還沒返回
            w.cancel(); w.join()
            val mine = wire.sent.drop(before).filter { it.canId == CanId.rpc(1) }
            fun hex(f: Frame) = f.data.joinToString("") { b -> "%02x".format(b) }
            assertEquals(0xC6, mine.first().u8(0), "區塊下載的開始幀：${mine.map(::hex)}")
            val abort = mine.firstOrNull { it.u8(0) == 0x80 }
            assertNotNull(abort, "取消後送了 SDO abort：${mine.map(::hex)}")
            assertEquals(0x3001, abort.u8(1) or (abort.u8(2) shl 8)); assertEquals(2, abort.u8(3))
        } finally { link.close() }
    }

    /**
     * 寫入的 beforeFirstFrame 在開始幀**交給傳輸的那一刻**才叫（操作鎖、RPC 鎖、送幀鎖都等過、切到 I/O 執行緒之後）：排隊的期間不叫。
     * 它丟例外＝不送：一個幀都沒送（區塊寫入也不送 abort）、例外原樣往外丟，這筆交易的准入退回沒判斷過（下一個寫入幀重新判斷）。
     */
    @Test fun theFirstFrameCheckRunsAtTheHandOverAndCanVeto(): Unit = runBlocking {
        val wire = Wire(); val link = EcuLink(wire, this, timing)
        try {
            link.connect(888888); assertTrue(link.enableCalibration(setOf(0x3001)))
            val before = wire.writes()
            // 排在操作鎖後面：還沒叫；排隊的時候條件才變，輪到它時看到的是變了之後的
            val calls = java.util.concurrent.atomic.AtomicInteger()
            val veto = java.util.concurrent.atomic.AtomicBoolean(false)
            val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            val holder = launch { link.exclusive { entered.complete(Unit); release.await() } }
            entered.await()
            val queued = async { runCatching { link.write(0x3001, 0, byteArrayOf(1)) { calls.incrementAndGet(); if (veto.get()) throw IllegalStateException("held") } } }
            delay(30)
            assertEquals(0, calls.get(), "還在排隊：沒叫")
            veto.set(true)
            release.complete(Unit); holder.join()
            val e = queued.await().exceptionOrNull()
            assertTrue(e is IllegalStateException && e.message == "held", "$e")
            assertEquals(1, calls.get()); assertEquals(before, wire.writes(), "一個幀都沒送")
            // 停在切到 I/O 執行緒之前：還沒叫；放行才叫、才送
            veto.set(false); calls.set(0)
            val d = CompletableDeferred<Unit>(); wire.dispatch = d
            val w = async { link.write(0x3001, 0, byteArrayOf(1)) { calls.incrementAndGet() } }
            withTimeout(5_000) { wire.dispatching.await() }
            assertEquals(0, calls.get(), "還沒切到 I/O 執行緒：沒叫")
            assertEquals(before, wire.writes())
            d.complete(Unit); w.await()
            assertEquals(1, calls.get()); assertEquals(before + 1, wire.writes())
            // 區塊寫入被否決：不送開始幀，也不送結束傳輸的 abort
            val n = wire.sent.size
            val e2 = assertFailsWith<IllegalStateException> { link.write(0x3001, 2, byteArrayOf(1, 2, 3, 4, 5)) { throw IllegalStateException("held") } }
            assertEquals("held", e2.message); assertEquals(n, wire.sent.size, "區塊寫入被否決：什麼都沒送")
            // 交易的第一幀被否決：這筆交易還是一幀都沒送，准入退回沒判斷過——下一個寫入幀重新判斷（這時不准就不送）
            var refuse: String? = null
            link.writeAdmission = { refuse }
            assertFailsWith<WriteNotAdmittedException> {
                link.writeTransaction {
                    runCatching { link.write(0x3001, 0, byteArrayOf(1)) { throw IllegalStateException("held") } }
                    refuse = "stopped"
                    link.write(0x3001, 1, byteArrayOf(2))
                }
            }
            assertEquals(before + 1, wire.writes())
        } finally { link.close() }
    }

    /**
     * 寫入幀等傳輸（切到 I/O 執行緒）的期間，准入可能變了（iPad 背景時間用完、開始關程式）、校正連線可能被收回：
     * 交付的那一刻再確認一次——交易的第一幀不准就不送（[WriteNotAdmittedException]，一個幀都沒送）。
     * 已經准入的交易中途不再問准入（不留寫一半的表）。
     */
    @Test fun admissionAndTheCalibrationConnectionAreCheckedAgainAtTheHandOver(): Unit = runBlocking {
        // 准入在等傳輸的時候變了
        run {
            val wire = Wire(); val link = EcuLink(wire, this, timing)
            try {
                link.connect(888888); assertTrue(link.enableCalibration(setOf(0x3001)))
                val refuse = java.util.concurrent.atomic.AtomicReference<String?>(null)
                link.writeAdmission = { refuse.get() }
                val before = wire.writes()
                val d = CompletableDeferred<Unit>(); wire.dispatch = d
                val w = async { runCatching { link.write(0x3001, 0, byteArrayOf(1)) } }
                withTimeout(5_000) { wire.dispatching.await() }
                refuse.set("background time ran out")
                d.complete(Unit)
                val e = w.await().exceptionOrNull()
                assertTrue(e is WriteNotAdmittedException && e.message == "background time ran out", "$e")
                assertEquals(before, wire.writes(), "一個幀都沒送")
                refuse.set(null)
                link.write(0x3001, 0, byteArrayOf(1))
                assertEquals(before + 1, wire.writes())
            } finally { link.close() }
        }
        // 校正權限在等傳輸的時候被收回
        run {
            val wire = Wire(); val link = EcuLink(wire, this, timing)
            try {
                link.connect(888888); assertTrue(link.enableCalibration(setOf(0x3001)))
                val before = wire.writes()
                val d = CompletableDeferred<Unit>(); wire.dispatch = d
                val w = async { runCatching { link.write(0x3001, 0, byteArrayOf(1)) } }
                withTimeout(5_000) { wire.dispatching.await() }
                link.disableCalibration()
                d.complete(Unit)
                assertTrue(w.await().exceptionOrNull() is WriteNotAdmittedException, "${w.await().exceptionOrNull()}")
                assertEquals(before, wire.writes(), "一個幀都沒送")
            } finally { link.close() }
        }
        // 已經准入的交易：第二筆寫入等傳輸時准入變了，照樣送完（不留寫一半的表）
        run {
            val wire = Wire(); val link = EcuLink(wire, this, timing)
            try {
                link.connect(888888); assertTrue(link.enableCalibration(setOf(0x3001)))
                val refuse = java.util.concurrent.atomic.AtomicReference<String?>(null)
                link.writeAdmission = { refuse.get() }
                val before = wire.writes()
                link.writeTransaction {
                    link.write(0x3001, 0, byteArrayOf(1))
                    val d = CompletableDeferred<Unit>(); wire.dispatch = d
                    // 同一筆交易裡（子協程接著這筆交易的上下文）
                    kotlinx.coroutines.coroutineScope {
                        val second = async { link.write(0x3001, 1, byteArrayOf(2)) }
                        withTimeout(5_000) { wire.dispatching.await() }
                        refuse.set("stopped")
                        d.complete(Unit)
                        second.await()
                    }
                }
                assertEquals(before + 2, wire.writes())
                assertFailsWith<WriteNotAdmittedException> { link.write(0x3001, 0, byteArrayOf(3)) }
            } finally { link.close() }
        }
    }

    /**
     * 改密碼、監控設定不走校正授權，綁定的是開始時的連線世代：幀等傳輸的期間收到另一顆 ECU 的心跳（node 變了、登入作廢、世代換了），
     * 交付的那一刻就不送——改密碼的幀走不帶 node 的系統通道，不能靠 ECU 拒收。
     */
    @Test fun passwordChangeAndMonitorSetupAreNotSentToAnotherEcu(): Unit = runBlocking {
        run {
            val wire = Wire(); val link = EcuLink(wire, this, timing)
            try {
                assertEquals("ok", link.connect(888888))
                val n = wire.sent.size
                val d = CompletableDeferred<Unit>(); wire.dispatch = d
                val r = async { link.changePassword(888888, 123456) }
                withTimeout(5_000) { wire.dispatching.await() }
                wire.input.trySend(Frame(CanId.ecuHeartbeat(2), byteArrayOf(5)).encode())
                withTimeout(5_000) { while (link.node.value != 2) delay(5) }
                d.complete(Unit)
                assertEquals("ECU connection changed", r.await())
                assertEquals(n, wire.sent.size, "改密碼的幀沒送出去")
            } finally { link.close() }
        }
        run {
            val wire = Wire(); val link = EcuLink(wire, this, timing)
            try {
                assertEquals("ok", link.connect(888888))
                val n = wire.sent.size
                val start = link.rpcFrames.monitorStart()
                val d = CompletableDeferred<Unit>(); wire.dispatch = d
                val r = async { link.ackedWrite(start, retries = 0) }
                withTimeout(5_000) { wire.dispatching.await() }
                wire.input.trySend(Frame(CanId.ecuHeartbeat(2), byteArrayOf(5)).encode())
                withTimeout(5_000) { while (link.node.value != 2) delay(5) }
                d.complete(Unit)
                assertFalse(r.await())
                assertEquals(n, wire.sent.size, "監控設定的幀沒送出去")
            } finally { link.close() }
        }
    }

    /** 功能頁命令在送出前的任何拒絕（例如排隊時校正權限被撤銷）都是「確定沒送」，不是 ECU 的回答。 */
    @Test fun calCommandRefusedBeforeSendingIsNotSent(): Unit = runBlocking {
        val wire = Wire(); val link = EcuLink(wire, this, timing)
        try {
            link.connect(888888)
            val frame = xb.tune.CalCommands.sdoFrame(0x200E, 0, 1L, 1)
            assertFailsWith<WriteNotAdmittedException> { link.calCommand(frame) }   // 校正權限沒開
            assertTrue(link.enableCalibration(setOf(0x3001)))
            val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            val holder = launch { link.exclusive { entered.complete(Unit); release.await() } }
            entered.await()
            val queued = async { runCatching { link.calCommand(frame) } }
            delay(30)
            link.disableCalibration()   // 排隊的時候權限被撤銷
            release.complete(Unit); holder.join()
            assertTrue(queued.await().exceptionOrNull() is WriteNotAdmittedException, "${queued.await()}")
            assertEquals(0, wire.writes())
        } finally { link.close() }
    }

    /**
     * 傳輸要切執行緒才送（iPad 與桌面的 TCP 都是 withContext(Dispatchers.IO)）：排在切換之前被取消的命令一個位元組都沒送，
     * 交付回呼也不能被叫（呼叫端據此把改動放回待送，不讓整包寫入改用 ECU 現值蓋掉）。不攔時回呼叫一次、命令送出。
     */
    @Test fun commandCancelledBeforeTheTransportDispatchIsNotDelivered(): Unit = runBlocking {
        val wire = Wire(); val link = EcuLink(wire, this, timing)
        try {
            assertEquals("ok", link.connect(888888))
            assertTrue(link.enableCalibration(setOf(0x3000 + 79)))
            val clear = xb.tune.CalCommands.sdoFrame(0x2009, 0, 1L, 1)
            val before = wire.writes()
            var delivered = 0
            wire.dispatch = CompletableDeferred()
            val cmd = async { link.calCommand(clear, onDelivered = { delivered++ }) }
            withTimeout(5_000) { wire.dispatching.await() }
            cmd.cancel()
            assertTrue(runCatching { cmd.await() }.exceptionOrNull() is kotlinx.coroutines.CancellationException)
            assertEquals(0, delivered, "還沒切到 I/O 執行緒就被取消：沒交付")
            assertEquals(before, wire.writes(), "一個位元組都沒送")
            assertNull(link.calCommand(clear, onDelivered = { delivered++ }))
            assertEquals(1, delivered)
            assertEquals(before + 1, wire.writes())
        } finally { link.close() }
    }

    /**
     * 等登入回覆的期間換了一顆 ECU（心跳的 node 變了）：晚到的成功回覆不算現在這一顆的登入——登入走不帶 node 的系統通道，
     * 回覆認不出是哪一顆回的，所以登入綁定送出時的連線世代（之前成功回覆會把換代時清掉的登入又設回來）。
     */
    @Test fun aLoginReplyThatArrivesAfterAnEcuSwapDoesNotLogInTheNewEcu() = runBlocking {
        val input = Channel<ByteArray>(Channel.UNLIMITED)
        val transport = object : Transport {
            val parser = FrameParser { f ->
                // 收到登入：另一顆 ECU 的心跳先到，上一顆的成功回覆才到
                if (f.canId == CanId.SYS && f.dlc == 5 && f.u8(0) == 0x88) {
                    input.trySend(Frame(CanId.ecuHeartbeat(2), byteArrayOf(5)).encode())
                    input.trySend(Frame(CanId.LOGIN_REPLY, byteArrayOf(0x89.toByte(), 0)).encode())
                }
            }
            override suspend fun send(bytes: ByteArray) { parser.feed(bytes) }
            override suspend fun receive(): ByteArray? = input.receiveCatching().getOrNull()
            override fun close() { input.close() }
        }
        input.trySend(Frame(CanId.ecuHeartbeat(1), byteArrayOf(5)).encode())
        val link = EcuLink(transport, this, EcuLink.Timing(0, 0, 60_000, 300, 300, 300))
        try {
            val result = link.connect(888888)
            assertEquals(2, link.node.value, "換成另一顆了")
            assertTrue(result != "ok", result)
            assertFalse(link.isLoggedIn); assertFalse(link.loggedIn.value)
            assertFalse(link.enableCalibration(setOf(EcuSync.TABLE_BASE + 1)))
            assertFalse(link.calibrationEnabled)
            assertEquals("not logged in", link.changePassword(888888, 123456))
        } finally { link.close() }
    }

    /** 只有登入流程的記憶體管線：[onFrame] 決定 App 送出每一幀之後 ECU 那邊回什麼。開線時沒有心跳。 */
    private fun loginWire(onFrame: (Frame, Channel<ByteArray>) -> Unit): Pair<Transport, Channel<ByteArray>> {
        val input = Channel<ByteArray>(Channel.UNLIMITED)
        val transport = object : Transport {
            val parser = FrameParser { f -> onFrame(f, input) }
            override suspend fun send(bytes: ByteArray) { parser.feed(bytes) }
            override suspend fun receive(): ByteArray? = input.receiveCatching().getOrNull()
            override fun close() { input.close() }
        }
        return transport to input
    }
    private fun isLogin(f: Frame) = f.canId == CanId.SYS && f.dlc == 5 && f.u8(0) == 0x88
    private fun heartbeat(node: Int) = Frame(CanId.ecuHeartbeat(node), byteArrayOf(5)).encode()
    private val loginOk = Frame(CanId.LOGIN_REPLY, byteArrayOf(0x89.toByte(), 0)).encode()

    /**
     * 晚到的第一個心跳：開線時沒聽到心跳，握手與登入照預設的 node 1 做；node 1 的心跳在登入送出後、成功回覆前才到。
     * 這是確認預設的 node，不是換了一顆 ECU——登入照樣成功、可以授權（登入綁世代之後，這個順序被當成換 ECU、合法的登入變成失敗）。
     */
    @Test fun aLateFirstHeartbeatOfTheAssumedNodeDoesNotInvalidateTheLogin() = runBlocking {
        val (transport, _) = loginWire { f, input -> if (isLogin(f)) { input.trySend(heartbeat(1)); input.trySend(loginOk) } }
        val link = EcuLink(transport, this, EcuLink.Timing(0, 0, 60_000, 100, 300, 300))
        try {
            assertEquals("ok", link.connect(888888))
            assertEquals(1, link.node.value)
            assertTrue(link.isLoggedIn); assertTrue(link.loggedIn.value)
            assertEquals(link.generation, link.loginGeneration)
            assertTrue(link.enableCalibration(setOf(EcuSync.TABLE_BASE + 1), expectGeneration = link.loginGeneration))
            assertTrue(link.calibrationEnabled)
        } finally { link.close() }
    }

    /** 晚到的第一個心跳不是預設的 node（握手、登入是照 node 1 做的）：不是原本假設的那一顆，換代、登入不算。 */
    @Test fun aLateFirstHeartbeatOfAnotherNodeInvalidatesTheLogin() = runBlocking {
        val (transport, _) = loginWire { f, input -> if (isLogin(f)) { input.trySend(heartbeat(2)); input.trySend(loginOk) } }
        val link = EcuLink(transport, this, EcuLink.Timing(0, 0, 60_000, 100, 300, 300))
        try {
            val result = link.connect(888888)
            assertTrue(result != "ok", result)
            assertEquals(2, link.node.value); assertFalse(link.isLoggedIn)
            assertFalse(link.enableCalibration(setOf(EcuSync.TABLE_BASE + 1)))
        } finally { link.close() }
    }

    /**
     * 成功回覆之後、connect 結束之前換了 ECU（這裡是 NMT Start 送出時來了另一個 node 的心跳）：回的不是 ok，
     * 登入成功時的世代（loginGeneration）也不等於現在的世代——宿主拿它當基準，不會把換過的世代當成這次連線的。
     */
    @Test fun anEcuSwapRightAfterTheLoginReplyIsNotReportedAsLoggedIn() = runBlocking {
        val (transport, input) = loginWire { f, input ->
            if (isLogin(f)) input.trySend(loginOk)
            if (f.canId == CanId.NMT) input.trySend(heartbeat(2))
        }
        input.trySend(heartbeat(1))
        val link = EcuLink(transport, this, EcuLink.Timing(30, 0, 60_000, 300, 300, 300))
        try {
            val result = link.connect(888888)
            assertEquals(2, link.node.value)
            assertTrue(result != "ok", result)
            assertFalse(link.isLoggedIn); assertTrue(link.loginGeneration != link.generation)
            assertFalse(link.enableCalibration(setOf(EcuSync.TABLE_BASE + 1), expectGeneration = link.loginGeneration))
        } finally { link.close() }
    }

    // ---- QB 每一幀綁定開始時的連線世代（每一幀都核對，換了就停）----

    private fun isQb(f: Frame) = f.canId == CanId.SYS && f.dlc == 1 && f.u8(0) == 0x50
    private val qbAck = Frame(CanId.LOGIN_REPLY, byteArrayOf(0x51, 0)).encode()
    private fun qbGroup(frames: Int) = QuickBurn.Group(QuickBurn.Stage.FIRMWARE, QuickBurn.Kind.KEY, List(frames) { byteArrayOf(0x50) }, byteArrayOf(0x51, 0))

    /**
     * QB 進行中這條連線上換了一顆 ECU（別的 node 的心跳）：剩下的幀不送。燒錄的幀走不帶 node 的系統通道，再送就是送給認不出來的對象。
     * 這裡一組三幀，第一幀送出後來了 node 2 的心跳：只有第一幀上線，丟 QbException。
     */
    @Test fun quickBurnStopsSendingOnceTheEcuOnTheConnectionChanges(): Unit = runBlocking {
        val sent = java.util.concurrent.atomic.AtomicInteger()
        val (transport, input) = loginWire { f, input ->
            if (isLogin(f)) input.trySend(loginOk)
            if (isQb(f) && sent.incrementAndGet() == 1) input.trySend(heartbeat(2))
        }
        input.trySend(heartbeat(1))
        val link = EcuLink(transport, this, EcuLink.Timing(0, 0, 60_000, 300, 300, 300))
        try {
            assertEquals("ok", link.connect(888888))
            var started = 0
            val e = assertFailsWith<QuickBurn.QbException> { link.quickBurn(listOf(qbGroup(3), qbGroup(1)), paceMs = 40, onStart = { started++ }) }
            assertTrue("changed" in (e.message ?: ""), e.message)
            assertEquals(1, started); assertEquals(2, link.node.value)
            assertEquals(1, sent.get(), "換了之後一幀都不再送")
        } finally { link.close() }
    }

    /**
     * 等回覆的期間換了 ECU、之後才到的成功回覆：認不出是誰回的，不當成這一組被收下（回覆只比指令碼與段號）。
     * 一組一幀：送出後先來 node 2 的心跳、才來符合的回覆——丟 QbException，進度不往前。燒完的檔頭核對綁同一個世代：換了之後不讀。
     */
    @Test fun quickBurnDoesNotAcceptAReplyThatArrivesAfterTheEcuChanged(): Unit = runBlocking {
        val headers = java.util.concurrent.atomic.AtomicInteger()
        val (transport, input) = loginWire { f, input ->
            if (isLogin(f)) input.trySend(loginOk)
            if (isQb(f)) { input.trySend(heartbeat(2)); input.trySend(qbAck) }
            if (f.canId == CanId.SYS && f.dlc == 1 && f.u8(0) == 0x3C) headers.incrementAndGet()
        }
        input.trySend(heartbeat(1))
        val link = EcuLink(transport, this, EcuLink.Timing(0, 0, 60_000, 300, 300, 300))
        try {
            assertEquals("ok", link.connect(888888))
            val gen = link.generation
            var done = 0
            assertFailsWith<QuickBurn.QbException> { link.quickBurn(listOf(qbGroup(1)), paceMs = 0, progress = { _, _ -> done++ }) }
            assertEquals(0, done, "沒有當成收下")
            assertFailsWith<IllegalStateException> { link.ioHeader(gen) }
            assertEquals(0, headers.get(), "換了 ECU：核對用的檔頭也不讀")
        } finally { link.close() }
    }

    /** 沒換 ECU 的燒錄照常：兩組都送完、都收下（同一個 node 的心跳——重開之後的第一個心跳——不算換）。 */
    @Test fun quickBurnRunsThroughWhenTheSameEcuKeepsAnswering(): Unit = runBlocking {
        val sent = java.util.concurrent.atomic.AtomicInteger()
        val (transport, input) = loginWire { f, input ->
            if (isLogin(f)) input.trySend(loginOk)
            if (isQb(f)) { if (sent.incrementAndGet() == 2) { input.trySend(heartbeat(1)); input.trySend(qbAck) } else if (sent.get() == 3) input.trySend(qbAck) }
        }
        input.trySend(heartbeat(1))
        val link = EcuLink(transport, this, EcuLink.Timing(0, 0, 60_000, 300, 300, 300))
        try {
            assertEquals("ok", link.connect(888888))
            var done = 0
            link.quickBurn(listOf(qbGroup(2), qbGroup(1)), paceMs = 10, progress = { d, _ -> done = d })
            assertEquals(2, done); assertEquals(3, sent.get()); assertEquals(1, link.node.value)
        } finally { link.close() }
    }

    /** 登入只認登入的回覆（0x6A0 `{89,狀態}`）：同一個通道上先到的別的回覆（第二個 byte 是 0）不能當成登入成功。 */
    @Test fun onlyALoginReplyCountsAsLoggedIn(): Unit = runBlocking {
        val (transport, input) = loginWire { f, input -> if (isLogin(f)) input.trySend(Frame(CanId.LOGIN_REPLY, byteArrayOf(0x3D, 0, 0, 0, 0, 0, 0, 0)).encode()) }
        input.trySend(heartbeat(1))
        val link = EcuLink(transport, this, EcuLink.Timing(0, 0, 60_000, 300, 200, 200))
        try {
            assertEquals("no reply", link.connect(888888))
            assertFalse(link.isLoggedIn)
        } finally { link.close() }
        val (t2, in2) = loginWire { f, input -> if (isLogin(f)) input.trySend(Frame(CanId.LOGIN_REPLY, byteArrayOf(0x89.toByte(), 1)).encode()) }
        in2.trySend(heartbeat(1))
        val refused = EcuLink(t2, this, EcuLink.Timing(0, 0, 60_000, 300, 200, 200))
        try { assertEquals("rejected (status 1)", refused.connect(888888)); assertFalse(refused.isLoggedIn) } finally { refused.close() }
    }

    /**
     * 監控串流的設定是寫給某一顆 ECU 的。這條連線上換了一顆之後停掉監控：不對新的那一顆送停止串流
     * （那一幀是照現在的 node 組的；新的那一顆的串流不是這裡開的，不該由上一顆的收尾停掉）。沒換的時候照常送停止。
     */
    @Test fun stoppingTheMonitorAfterAnEcuSwapSendsNothingToTheNewEcu(): Unit = runBlocking {
        val reg = rx.defs.ChannelRegistry.parse("""<ECUControlFile><Variables>
            <Var name="RPM" absid="26"><Vinf>26,2,1,0,20000,0,Word,rpm,Stage_1,0,_,_,_,_</Vinf><Ver c_version="7" status="Enable"/></Var>
            </Variables></ECUControlFile>""")
        for (swap in listOf(false, true)) {
            val wire = Wire(); val link = EcuLink(wire, this, timing)
            try {
                link.connect(888888)
                val mon = LiveMonitor(link, reg, this)
                assertEquals(0, mon.watch(listOf(26)), "頻道表寫進去了")
                val toOld = wire.sent.count { it.canId == CanId.rpc(1) }
                if (swap) { wire.input.trySend(Frame(CanId.ecuHeartbeat(2), byteArrayOf(5)).encode()); withTimeout(2000) { while (link.node.value != 2) delay(5) } }
                mon.stop()
                assertEquals(0, wire.sent.count { it.canId == CanId.rpc(2) }, "不對新的 ECU 送任何監控幀")
                assertEquals(if (swap) toOld else toOld + 1, wire.sent.count { it.canId == CanId.rpc(1) }, if (swap) "換了：不送停止" else "沒換：照常送停止串流")
            } finally { link.close() }
        }
    }
}
