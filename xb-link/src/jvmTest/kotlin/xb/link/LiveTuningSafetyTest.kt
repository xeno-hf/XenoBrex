package xb.link

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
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
import kotlin.test.assertIs
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 即時調校（LiveTuning、EcuSync，只走 SdoPort）的寫入安全：合成的表與記憶體端點，不連裝置。XB 與 ReX 的建置都跑。 */
class LiveTuningSafetyTest {
    private fun tune(): Tune {
        val defs = Definitions.parse("""<ECUControlFile><Parameters>
            <Tab name="Synthetic" absid="1"><Tinf>1,0,0,1,0,0,0,0,255,0,1,1,0,_,_,Others,0,_,_,_,_,_,_,_,_,_,_,_,_,_,_,_,_</Tinf><Ver c_version="7" status="En"/></Tab>
            </Parameters></ECUControlFile>""")
        val f = TuneFile.parse("""<AMC_File><MAP_Type>AMX</MAP_Type><V_Code>1</V_Code><C_Code>7</C_Code><A_Code>1</A_Code><Table_ID>00_00_10_01</Table_ID><LastSaveTime/><CarNote/><IO_Config/><TableValue><Table name="Synthetic" absid="1">10</Table></TableValue></AMC_File>""")
        return Tune(defs, ScaleData("test", emptyMap()), f)
    }

    @Test fun compatibilityFailsClosedOnIdentityPlatformAndModel() {
        val t = tune(); val id = EcuIdentity(1, 1, 7, 1, "synthetic", "00_00_10_01")
        assertNull(EcuSync.compatibility(id, EcuPlatform.MINI_X, t))
        assertNotNull(EcuSync.compatibility(id, null, t))
        assertNotNull(EcuSync.compatibility(id, EcuPlatform.SUPER_X, t))
        assertNotNull(EcuSync.compatibility(id.copy(v = null), EcuPlatform.MINI_X, t))
        assertNotNull(EcuSync.compatibility(id.copy(c = 8), EcuPlatform.MINI_X, t))
        assertNotNull(EcuSync.compatibility(id.copy(tableId = null), EcuPlatform.MINI_X, t))
        assertNotNull(EcuSync.compatibility(id.copy(tableId = "00_00_11_01"), EcuPlatform.MINI_X, t))
    }

    @Test fun restoreReportsFailedReadBackInsteadOfSuccess() = runBlocking {
        val t = tune(); val def = t.definition(1)!!
        val snapshot = Snapshot(EcuIdentity(1, 1, 7, 1, "synthetic"), listOf(TableRead.Ok(def, listOf(longArrayOf(10)))))
        var readsFail = false
        var writes = 0
        val port = object : SdoPort {
            override suspend fun read(index: Int, sub: Int, block: Boolean): ByteArray {
                check(!readsFail) { "synthetic read-back failure" }
                return byteArrayOf(11)
            }
            override suspend fun write(index: Int, sub: Int, data: ByteArray) { writes++ }
        }
        val live = LiveTuning(port, t, snapshot, this)
        try {
            t.setRaw(1, Cell(0, 0), 11)
            live.writeTable(1)
            readsFail = true
            val result = live.restore(mapOf(1 to listOf(longArrayOf(10))))
            assertFalse(result.ok)
            assertTrue(1 in result.failed)
            assertTrue(result.restored.isEmpty())
            assertTrue(writes >= 2)
        } finally { live.close() }
    }

    /** 單格表的測試端點：記住寫進去的值；[readsFail] 時讀回失敗；[holdWrite]／[holdRead] 讓寫或讀停在半路。 */
    private class OneCell(var value: Long) : SdoPort {
        var readsFail = false
        var writes = 0
        var holdWrite: CompletableDeferred<Unit>? = null
        var holdRead: CompletableDeferred<Unit>? = null
        val writeStarted = CompletableDeferred<Unit>()
        val readStarted = CompletableDeferred<Unit>()
        /** 接下來幾次讀取自己逾時、丟 [kotlinx.coroutines.CancellationException]（像讀取端的 withTimeout），工作本身沒被取消。 */
        var cancelReads = 0
        override suspend fun read(index: Int, sub: Int, block: Boolean): ByteArray {
            readStarted.complete(Unit)
            holdRead?.await()
            check(!readsFail) { "synthetic read-back failure" }
            if (cancelReads > 0) { cancelReads--; throw kotlinx.coroutines.CancellationException("synthetic read timeout") }
            return byteArrayOf(value.toByte())
        }
        var refuseWrites = false
        /** 回 ACK 但不收（ECU 沒照收：讀回還是原值）。 */
        var ignoreWrites = false
        override suspend fun write(index: Int, sub: Int, data: ByteArray) {
            writeStarted.complete(Unit)
            holdWrite?.await()
            if (refuseWrites) throw SdoAbortException(rx.protocol.Sdo.Abort(index, sub, 0x06010002L))
            if (ignoreWrites) { writes++; return }
            writes++; value = data[0].toLong() and 0xFF
            // ECU 收下了、回覆掉了（ACK 遺失）
            if (loseAck) { loseAck = false; throw rx.protocol.IOException("synthetic lost ACK") }
        }
        var loseAck = false
    }

    /** 前 [timeouts] 次讀取逾時（像 AMC 剛寫完 ECU 還在忙），之後正常回值。 */
    private class BusyAfterWrite(val value: Long, var timeouts: Int) : SdoPort {
        var reads = 0
        override suspend fun read(index: Int, sub: Int, block: Boolean): ByteArray {
            reads++
            if (timeouts > 0) { timeouts--; throw rx.protocol.IOException("read 0x${index.toString(16)}/$sub: no reply in 1500 ms") }
            return byteArrayOf(value.toByte())
        }
        override suspend fun write(index: Int, sub: Int, data: ByteArray) = error("read only")
    }

    /** AMC 寫完的讀回：逾時要等一下重讀，不能第一次沒回就判失敗。 */
    @Test fun readBackRetriesTimeouts() = runBlocking {
        val def = tune().definition(1)!!
        val ecu = BusyAfterWrite(10, timeouts = 2)
        val logs = mutableListOf<String>()
        val r = EcuSync.readTableRetrying(ecu, def, attempts = 4, retryDelayMs = 1, log = { logs += it })
        assertTrue(r is TableRead.Ok)
        assertEquals(10L, r.rows[0][0])
        assertEquals(3, ecu.reads)
        assertEquals(2, logs.size)
        assertTrue(logs.all { def.name in it })
    }

    /** 重試用完還逾時：丟例外，訊息帶表名，不會一直讀下去。 */
    @Test fun readBackGivesUpWithTableName() = runBlocking {
        val def = tune().definition(1)!!
        val ecu = BusyAfterWrite(10, timeouts = 10)
        val e = assertFailsWith<java.io.IOException> { EcuSync.readTableRetrying(ecu, def, attempts = 3, retryDelayMs = 1) }
        assertTrue(def.name in (e.message ?: ""))
        assertEquals(3, ecu.reads)
    }

    /** 讀回不同之後當場背景同步：編輯器換成 ECU 上的值、標已同步（保護照舊：整包寫入改用 ECU 現值，等之後的即時寫入確認）。 */
    private fun assertResynced(s: LiveTuning.TableState?) = assertEquals(LiveTuning.TableState.Synced, s, "讀回不同之後背景同步")

    /** 記下背景同步的提示；換進編輯器時記下當時的表狀態（[watch] 之後）。 */
    private class Recording(val t: Tune) : LiveEditor {
        val reverted = java.util.Collections.synchronizedList(ArrayList<Pair<Int, Int>>())
        val loads = java.util.concurrent.atomic.AtomicInteger()
        val states = java.util.Collections.synchronizedList(ArrayList<LiveTuning.TableState?>())
        var onLoad: (() -> Unit)? = null
        override suspend fun onUi(block: () -> Unit) = block()
        override fun load(absId: Int, rows: List<LongArray>): Boolean { onLoad?.invoke(); loads.incrementAndGet(); return t.loadRows(absId, rows, undoable = true) }
        override fun reverted(absId: Int, cells: Int) { reverted += absId to cells }
    }

    private fun snap(def: xb.tune.TableDef, v: Long) = Snapshot(EcuIdentity(1, 1, 7, 1, "synthetic"), listOf(TableRead.Ok(def, listOf(longArrayOf(v)))))

    /** 寫 11 送到一半時使用者改回 10（跟快取一樣）：不能弄丟這次修改，寫完 11 要接著寫 10。 */
    @Test fun editingBackDuringAnInFlightWriteIsNotLost() = runBlocking {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10).apply { holdWrite = CompletableDeferred() }
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 30, verifyMs = 10_000)
        try {
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1)
            withTimeout(5_000) { ecu.writeStarted.await() }
            t.setRaw(1, Cell(0, 0), 10); live.onEdited(1)
            delay(100)
            ecu.holdWrite!!.complete(Unit)
            withTimeout(5_000) { while (ecu.value != 10L || live.states.value[1] != LiveTuning.TableState.Synced) delay(20) }
            assertEquals(10L, ecu.value)
            assertEquals(2, ecu.writes)
        } finally { live.close() }
    }

    /** 讀回時呼叫的人被取消（例如離開頁面）、讀回又失敗：表維持不確定，改回快取的值也要真的重寫。 */
    @Test fun cancelledReadBackKeepsTheTableUncertain() = runBlocking {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10).apply { holdRead = CompletableDeferred() }
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 30, verifyMs = 10_000)
        try {
            t.setRaw(1, Cell(0, 0), 11)
            val job = launch { live.writeTable(1) }
            withTimeout(5_000) { ecu.readStarted.await() }
            job.cancel(); job.join()
            assertEquals(11L, ecu.value)
            // 讀回失敗：表不確定
            ecu.readsFail = true
            ecu.holdRead!!.complete(Unit)
            withTimeout(5_000) { while (live.states.value[1] !is LiveTuning.TableState.Failed) delay(5) }
            ecu.readsFail = false; ecu.holdRead = null
            t.setRaw(1, Cell(0, 0), 10); live.onEdited(1)
            withTimeout(5_000) { while (live.states.value[1] != LiveTuning.TableState.Synced) delay(20) }
            assertEquals(10L, ecu.value)
        } finally { live.close() }
    }

    /** 還原時，就算重讀 ECU 本身出錯，也要回報告、記成失敗，不是整個中斷。 */
    @Test fun restoreReportsReadErrorsPerTable() = runBlocking {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(3).apply { readsFail = true }
        val live = LiveTuning(ecu, t, snap(def, 0), this)
        try {
            val report = live.restore(mapOf(1 to listOf(longArrayOf(0))), recheck = setOf(1))
            assertFalse(report.ok)
            assertTrue(1 in report.failed)
        } finally { live.close() }
    }

    /** 寫了 11、讀回失敗；使用者改回 10：快取是 10 也不能當成同步，要真的寫 10 並讀回。 */
    @Test fun uncertainWriteIsResolvedOnlyByVerifiedRewrite() = runBlocking {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10)
        val live = LiveTuning(ecu, t, Snapshot(EcuIdentity(1, 1, 7, 1, "synthetic"), listOf(TableRead.Ok(def, listOf(longArrayOf(10))))), this, debounceMs = 50, verifyMs = 10_000)
        try {
            t.setRaw(1, Cell(0, 0), 11)
            ecu.readsFail = true
            live.writeTable(1)
            assertEquals(11L, ecu.value)
            assertTrue(live.states.value[1] is LiveTuning.TableState.Failed)
            ecu.readsFail = false
            t.setRaw(1, Cell(0, 0), 10)
            live.onEdited(1)
            withTimeout(5_000) { while (live.states.value[1] != LiveTuning.TableState.Synced) delay(20) }
            assertEquals(10L, ecu.value)
        } finally { live.close() }
    }

    /** 別的路改了 ECU、沒經過即時寫入（儀表鈕開 AT、ECU 自己學習改油表）：還原每張都重讀，不同就重寫。 */
    @Test fun restoreRechecksTablesChangedOutsideLiveTuning() = runBlocking {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(0)
        val live = LiveTuning(ecu, t, snap(def, 0), this)
        try {
            ecu.value = 1 // 沒經過這裡寫的改動
            val report = live.restore(mapOf(1 to listOf(longArrayOf(0))))
            assertEquals(listOf(1), report.restored)
            assertEquals(0L, ecu.value)
            // 另一張沒動過、ECU 也一樣的表：重讀確認一樣才算沒變
            val other = LiveTuning(OneCell(0), t, snap(def, 0), this)
            try { assertEquals(listOf(1), other.restore(mapOf(1 to listOf(longArrayOf(0))), recheck = setOf(1)).unchanged) } finally { other.close() }
        } finally { live.close() }
    }

    /** 清除學習值的合成命令：ECU 收下就把表填成中性 0x80（像韌體處理 0x2009）。 */
    private fun clearCommand(ecu: OneCell, reply: String? = null): suspend () -> String? = { ecu.value = 0x80; reply }

    private fun applyTo(t: Tune): suspend (Int, List<LongArray>) -> Unit = { id, rows -> check(t.loadRows(id, rows)) }

    /** 正在寫的表先寫完才送命令；還沒送的改動丟掉；做完編輯器是清過的值、可以再寫。 */
    @Test fun clearWaitsForInFlightWriteAndDropsPendingEdits() = runBlocking {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10).apply { holdWrite = CompletableDeferred() }
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 30, verifyMs = 10_000)
        try {
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1)
            withTimeout(5_000) { ecu.writeStarted.await() }
            val clear = async { live.commandThenRead(listOf(1), settleMs = 1, retryDelayMs = 1, command = clearCommand(ecu)) }
            delay(50)
            assertFalse(clear.isCompleted) // 等寫入鎖
            // 等鎖的期間就不能寫：這時的改動不能在清除之後送出去
            assertFalse(live.writable(1))
            t.setRaw(1, Cell(0, 0), 13); live.onEdited(1)
            ecu.holdWrite!!.complete(Unit)
            val r = withTimeout(5_000) { clear.await() }
            delay(150)
            assertTrue(r.ok)
            assertEquals(listOf(1), r.read)
            assertEquals(0x80L, ecu.value)
            assertEquals(0x80L, t.rows(1)!![0][0])
            assertTrue(live.writable(1))
            assertNull(live.states.value[1])
            assertEquals(1, ecu.writes)
            // 清完之後的改動照常送
            t.setRaw(1, Cell(0, 0), 12); live.onEdited(1)
            withTimeout(5_000) { while (live.states.value[1] != LiveTuning.TableState.Synced) delay(20) }
            assertEquals(12L, ecu.value)
        } finally { live.close() }
    }

    /** 等鎖時排在前面的全讀解開了表：清除拿到鎖後要重新鎖住，那段期間的改動也不能在清除後送出。 */
    @Test fun readBackQueuedBeforeTheClearCannotUnlockIt() = runBlocking {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10).apply { holdRead = CompletableDeferred() }
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 30, verifyMs = 10_000)
        try {
            val read = async { live.readTable(1) }
            withTimeout(5_000) { ecu.readStarted.await() }
            // 命令送到一半停住：這時全讀已經做完（解過鎖），清除要已經重新鎖住
            val inCommand = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            val clear = async {
                live.commandThenRead(listOf(1), settleMs = 1, retryDelayMs = 1, command = {
                    inCommand.complete(Unit); release.await(); ecu.value = 0x80; null
                })
            }
            withTimeout(5_000) { live.held.first { 1 in it } }
            assertFalse(live.writable(1))
            ecu.holdRead!!.complete(Unit)
            assertTrue(withTimeout(5_000) { read.await() }.isSuccess)
            withTimeout(5_000) { inCommand.await() }
            assertFalse(live.writable(1))
            t.setRaw(1, Cell(0, 0), 13); live.onEdited(1)
            delay(100) // 超過停手時間：鎖著的話不會排程
            release.complete(Unit)
            assertTrue(withTimeout(5_000) { clear.await() }.ok)
            delay(150)
            assertEquals(0, ecu.writes)
            assertEquals(0x80L, ecu.value)
            assertEquals(0x80L, t.rows(1)!![0][0])
        } finally { live.close() }
    }

    /**
     * 按了「全寫」、還排著沒做的時候按了清除：清除從呼叫那一刻就鎖表，全寫輪到時表鎖著就不送，不能把清掉的學習值寫回去。
     * 用另一張表的清除在換進編輯器時卡住處理迴圈，讓全寫、清除都排在它後面。
     */
    @Test fun writeAllCopiedBeforeTheClearIsDropped() = runBlocking {
        val t = twoTables(2); val ecu = Learner(2, fuel = 10, learn = 0)
        val entered = java.util.concurrent.CountDownLatch(1); val gate = java.util.concurrent.CountDownLatch(1)
        var gated = true
        val ed = object : LiveEditor {
            override suspend fun onUi(block: () -> Unit) { if (gated) { gated = false; entered.countDown(); gate.await() }; block() }
            override fun load(absId: Int, rows: List<LongArray>): Boolean = t.loadRows(absId, rows, undoable = true)
        }
        val live = LiveTuning(ecu, t, snap2(t, 2, 10, 0), this, debounceMs = 30, verifyMs = 10_000, editor = ed)
        try {
            val block = async(Dispatchers.IO) { live.commandThenRead(listOf(2), settleMs = 0, retryDelayMs = 1, command = { null }) }
            withContext(Dispatchers.IO) { assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS)) }
            assertTrue(live.writable(1))
            // 不分派地開始：回到這裡時全寫已經排上（表凍結），還沒做
            val write = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { live.writeTable(1) }
            assertFalse(live.writable(1), "全寫排著的期間不收新的修改")
            val clear = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                live.commandThenRead(listOf(1), settleMs = 1, retryDelayMs = 1, command = { ecu.fuel = 0x80; null })
            }
            assertTrue(1 in live.held.value, "清除從呼叫那一刻就鎖表")
            gate.countDown()
            assertTrue(withTimeout(5_000) { block.await() }.ok)
            assertNull(withTimeout(5_000) { write.await() }, "輪到全寫時表鎖著：不送")
            assertTrue(withTimeout(5_000) { clear.await() }.ok)
            delay(150)
            assertEquals(0x80L, ecu.fuel)
            assertTrue(ecu.log.none { it.startsWith("fuel=") }, ecu.log.toString())
            assertEquals(0x80L, t.rows(1)!![0][0])
            assertTrue(live.writable(1))
        } finally { gate.countDown(); live.close() }
    }

    /**
     * 畫面的執行緒檢查完可寫、還沒複製時，清除剛好鎖表並送命令：這時複製到的是清除前的值，
     * 等清除做完（解鎖）才上排程也要丟掉——世代要在檢查可寫之前就記下。全寫與停手兩條路都測。
     */
    @Test fun copyBetweenTheWritableCheckAndTheClearIsDropped() = runBlocking {
        for (path in listOf("writeTable", "onEdited")) {
            val t = tune(); val def = t.definition(1)!!
            val ecu = OneCell(10)
            val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 30, verifyMs = 10_000)
            val inCommand = java.util.concurrent.CountDownLatch(1); val go = java.util.concurrent.CountDownLatch(1)
            try {
                var clear: kotlinx.coroutines.Deferred<LiveTuning.CommandRead>? = null
                live.testSeam = { at ->
                    when (at) {
                        // 檢查完可寫：清除鎖表、命令送到一半卡住排程執行緒
                        "checked" -> {
                            clear = async(Dispatchers.IO) {
                                live.commandThenRead(listOf(1), settleMs = 0, retryDelayMs = 1, command = {
                                    inCommand.countDown(); go.await(); ecu.value = 0x80; null
                                })
                            }
                            assertTrue(inCommand.await(5, java.util.concurrent.TimeUnit.SECONDS))
                            assertFalse(live.writable(1))
                        }
                        // 複製完（舊值 10）：放清除做完，複本排在它後面
                        "copied" -> { live.testSeam = null; go.countDown() }
                    }
                }
                if (path == "writeTable") withContext(Dispatchers.IO) { live.writeTable(1) }
                else withContext(Dispatchers.IO) { live.onEdited(1) }
                assertTrue(withTimeout(5_000) { clear!!.await() }.ok, path)
                delay(150)
                assertEquals(0x80L, ecu.value, path)
                // 編輯：舊複本作廢、不送。全寫：鎖由命令那件事做完時解開，排在後面的全寫輪到時照當下的編輯器（已換成重讀的 0x80）送，
                // 舊值 10 絕不會寫回去
                if (path == "onEdited") assertEquals(0, ecu.writes, path) else assertTrue(ecu.writes <= 1, path)
                assertEquals(0x80L, t.rows(1)!![0][0], path)
            } finally { go.countDown(); live.close() }
        }
    }

    /** 停手計時中的改動：清除時丟掉，計時到了也不會把舊值寫回去。清除期間的改動不送。 */
    @Test fun clearCancelsDebouncedWritesAndIgnoresEditsWhileRunning() = runBlocking {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10).apply { holdRead = CompletableDeferred() }
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 200, verifyMs = 10_000)
        try {
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1)
            delay(20)
            val clear = async { live.commandThenRead(listOf(1), settleMs = 1, retryDelayMs = 1, command = clearCommand(ecu)) }
            withTimeout(5_000) { ecu.readStarted.await() }
            assertFalse(live.writable(1))
            t.setRaw(1, Cell(0, 0), 12); live.onEdited(1)
            delay(300)
            ecu.holdRead!!.complete(Unit)
            assertTrue(withTimeout(5_000) { clear.await() }.ok)
            delay(300)
            assertEquals(0, ecu.writes)
            assertEquals(0x80L, ecu.value)
            assertEquals(0x80L, t.rows(1)!![0][0])
        } finally { live.close() }
    }

    /** 命令沒回（ECU 可能已經做了）：照樣重讀，編輯器換成 ECU 現值。 */
    @Test fun lostCommandAckStillRereads() = runBlocking {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10)
        val live = LiveTuning(ecu, t, snap(def, 10), this, verifyMs = 10_000)
        try {
            val r = live.commandThenRead(listOf(1), settleMs = 1, retryDelayMs = 1, command = clearCommand(ecu, reply = "no reply"))
            assertTrue(r.sent); assertFalse(r.ok)
            assertEquals("no reply", r.command)
            assertEquals(listOf(1), r.read)
            assertEquals(0x80L, t.rows(1)!![0][0])
            assertTrue(live.writable(1))
        } finally { live.close() }
    }

    /** 重讀失敗：表鎖住、標沒確定、整包寫入改用 ECU 現值；全讀成功並換進編輯器才解開。 */
    @Test fun failedRereadKeepsTablesLockedUntilReadBack() = runBlocking {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10)
        var refuse = false
        val ed = object : LiveEditor {
            override suspend fun onUi(block: () -> Unit) = block()
            override fun load(absId: Int, rows: List<LongArray>): Boolean = !refuse && t.loadRows(absId, rows, undoable = true)
        }
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 30, verifyMs = 10_000, editor = ed)
        try {
            val r = live.commandThenRead(listOf(1), settleMs = 1, retryDelayMs = 1, command = { ecu.value = 0x80; ecu.readsFail = true; null })
            assertTrue(r.sent); assertFalse(r.ok)
            assertTrue(1 in r.failed)
            assertTrue(live.states.value[1] is LiveTuning.TableState.Failed)
            assertFalse(live.writable(1))
            assertTrue(1 in live.ecuOverrides())
            assertEquals(10L, t.rows(1)!![0][0]) // 編輯器還是舊值，但不會送
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1)
            live.flushAll(); delay(100)
            assertEquals(0, ecu.writes)
            ecu.readsFail = false
            // 讀到了但換不進編輯器（編輯器正在做別的事）：不解開、什麼都不改
            refuse = true
            assertTrue(live.readTable(1).isFailure)
            assertFalse(live.writable(1))
            refuse = false
            assertTrue(live.readTable(1).isSuccess)
            assertTrue(live.writable(1))
            assertEquals(0x80L, t.rows(1)!![0][0])
        } finally { live.close() }
    }

    /** 呼叫的頁面離開（協程被取消）：清除照樣做完、編輯器照樣換。 */
    @Test fun leavingThePageDoesNotAbortTheClear() = runBlocking {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10).apply { holdRead = CompletableDeferred() }
        val live = LiveTuning(ecu, t, snap(def, 10), this, verifyMs = 10_000)
        try {
            val page = launch { live.commandThenRead(listOf(1), settleMs = 1, retryDelayMs = 1, command = clearCommand(ecu)) }
            withTimeout(5_000) { ecu.readStarted.await() }
            page.cancel(); page.join()
            ecu.holdRead!!.complete(Unit)
            withTimeout(5_000) { while (!live.writable(1)) delay(20) }
            assertEquals(0x80L, t.rows(1)!![0][0])
            assertNull(live.states.value[1])
        } finally { live.close() }
    }

    /** 清除途中關掉即時調校（例如整包寫入前）：沒重讀的表標沒確定，整包寫入改用 ECU 現值。 */
    @Test fun closingDuringTheClearMarksTablesUnconfirmed() = runBlocking {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10).apply { holdRead = CompletableDeferred() }
        val live = LiveTuning(ecu, t, snap(def, 10), this, verifyMs = 10_000)
        val clear = async { live.commandThenRead(listOf(1), settleMs = 1, retryDelayMs = 1, command = clearCommand(ecu)) }
        withTimeout(5_000) { ecu.readStarted.await() }
        live.close()
        val r = withTimeout(5_000) { clear.await() }
        assertTrue(r.sent); assertFalse(r.ok)
        assertTrue(1 in r.failed)
        assertTrue(live.states.value[1] is LiveTuning.TableState.Failed)
        assertTrue(1 in live.ecuOverrides())
        assertEquals(10L, t.rows(1)!![0][0])
    }

    /** 表沒讀到就不送命令。 */
    @Test fun clearNeedsEveryTableReadable() = runBlocking {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10)
        val live = LiveTuning(ecu, t, snap(def, 10), this)
        try {
            var sent = false
            val r = live.commandThenRead(listOf(1, 2), settleMs = 1, command = { sent = true; null })
            assertFalse(r.sent); assertFalse(sent)
            assertTrue(live.writable(1))
        } finally { live.close() }
    }

    /** readAll 跟 readTableRetrying 一樣：次數、延遲不合理就不讀。 */
    @Test fun readAllRejectsNonsenseRetryArguments() = runBlocking {
        val t = tune()
        assertFailsWith<IllegalArgumentException> { EcuSync.readAll(OneCell(10), t, attempts = 0) }
        assertFailsWith<IllegalArgumentException> { EcuSync.readAll(OneCell(10), t, attempts = 2, retryDelayMs = -1) }
        Unit
    }

    /** 燃油表 1、學習開關 [learnId] 的合成 ECU：學習開著時，每次存取燃油表後 ECU 都把它加 1（像自動調校就地改油表）。 */
    private class Learner(val learnId: Int, var fuel: Long, var learn: Long) : SdoPort {
        val log = ArrayList<String>()
        var refuseLearnWrite = false
        private fun learning() { if (learn != 0L) fuel++ }
        override suspend fun read(index: Int, sub: Int, block: Boolean): ByteArray = when (index - EcuSync.TABLE_BASE) {
            1 -> byteArrayOf(fuel.toByte()).also { learning() }
            learnId -> byteArrayOf(learn.toByte())
            else -> error("no table $index")
        }
        override suspend fun write(index: Int, sub: Int, data: ByteArray) {
            val v = data[0].toLong() and 0xFF
            when (index - EcuSync.TABLE_BASE) {
                1 -> { fuel = v; log += "fuel=$v"; learning() }
                learnId -> { if (refuseLearnWrite) throw SdoAbortException(rx.protocol.Sdo.Abort(index, sub, 0x06010002L)); learn = v; log += "learn=$v" }
                else -> error("no table $index")
            }
        }
    }

    private fun twoTables(learnId: Int): Tune {
        val defs = Definitions.parse("""<ECUControlFile><Parameters>
            <Tab name="Fuel" absid="1"><Tinf>1,0,0,1,0,0,0,0,255,0,1,1,0,_,_,Others,0,_,_,_,_,_,_,_,_,_,_,_,_,_,_,_,_</Tinf><Ver c_version="7" status="En"/></Tab>
            <Tab name="Learn" absid="$learnId"><Tinf>$learnId,0,0,1,0,0,0,0,255,0,1,1,0,_,_,Others,0,_,_,_,_,_,_,_,_,_,_,_,_,_,_,_,_</Tinf><Ver c_version="7" status="En"/></Tab>
            </Parameters></ECUControlFile>""")
        val f = TuneFile.parse("""<AMC_File><MAP_Type>AMX</MAP_Type><V_Code>1</V_Code><C_Code>7</C_Code><A_Code>1</A_Code><Table_ID>00_00_10_01</Table_ID><LastSaveTime/><CarNote/><IO_Config/><TableValue><Table name="Fuel" absid="1">10</Table><Table name="Learn" absid="$learnId">1</Table></TableValue></AMC_File>""")
        return Tune(defs, ScaleData("test", emptyMap()), f)
    }

    private fun snap2(t: Tune, learnId: Int, fuel: Long, learn: Long) = Snapshot(EcuIdentity(1, 1, 7, 1, "synthetic"), listOf(
        TableRead.Ok(t.definition(1)!!, listOf(longArrayOf(fuel))), TableRead.Ok(t.definition(learnId)!!, listOf(longArrayOf(learn)))))

    /**
     * 備份裡學習開著（AT 14；SxS 的 Pro-AT 1580）：還原要先關學習、燃油表在學習關著時寫回並確認，最後才把學習開回來。
     * 學習開著時寫燃油表，ECU 馬上又改掉，報告卻會說成功。
     */
    @Test fun restoreStopsLearningBeforeFuelTablesAndResumesItLast() = runBlocking {
        for ((platform, learnId) in listOf(EcuPlatform.MINI_X to 14, EcuPlatform.SXS to 1580)) {
            val t = twoTables(learnId)
            val learning = Learning.tables(platform)
            assertTrue(learnId in learning)
            val ecu = Learner(learnId, fuel = 10, learn = 1)
            val live = LiveTuning(ecu, t, snap2(t, learnId, 10, 1), this)
            try {
                ecu.fuel = 25 // 騎了一段，自動調校改了油表
                val report = live.restore(mapOf(1 to listOf(longArrayOf(10)), learnId to listOf(longArrayOf(1))), learning = learning)
                assertTrue(report.ok, "$platform: ${report.failed}")
                assertEquals(listOf("learn=0", "fuel=10", "learn=1"), ecu.log, "$platform")
                assertEquals(1L, ecu.learn)
                assertEquals(setOf(1, learnId), (report.restored + report.unchanged).toSet())
            } finally { live.close() }
        }
    }

    /** 學習開關關不掉（ECU 拒絕）：燃油表就算讀回一致也不能算還原成功。 */
    @Test fun restoreFailsWhenLearningCannotBeStopped() = runBlocking {
        val t = twoTables(14)
        val ecu = Learner(14, fuel = 25, learn = 1).apply { refuseLearnWrite = true }
        val live = LiveTuning(ecu, t, snap2(t, 14, 10, 1), this)
        try {
            val report = live.restore(mapOf(1 to listOf(longArrayOf(10)), 14 to listOf(longArrayOf(1))), learning = Learning.tables(EcuPlatform.MINI_X))
            assertFalse(report.ok)
            assertTrue(1 in report.failed)
            assertTrue(14 in report.failed)
            assertTrue(report.restored.isEmpty())
            assertTrue(ecu.log.isEmpty(), "學習關不掉：油表一張都不寫，學習開關也不再寫 ${ecu.log}")
            assertEquals(25L, ecu.fuel)
        } finally { live.close() }
    }

    /** 三張一格的表（1～3），ECU 上都是 [start]；[refuse] 那張寫入被拒。[log] 記真的寫進去的。 */
    private class ThreeCells(start: Long, val refuse: Int) : SdoPort {
        val cells = mutableMapOf(1 to start, 2 to start, 3 to start)
        val log = ArrayList<String>()
        var attempts = 0
        override suspend fun read(index: Int, sub: Int, block: Boolean): ByteArray = byteArrayOf(cells.getValue(index - EcuSync.TABLE_BASE).toByte())
        override suspend fun write(index: Int, sub: Int, data: ByteArray) {
            val id = index - EcuSync.TABLE_BASE
            attempts++
            if (id == refuse) throw SdoAbortException(rx.protocol.Sdo.Abort(index, sub, 0x06010002L))
            cells[id] = data[0].toLong() and 0xFF; log += "$id=${cells[id]}"
        }
    }

    private fun threeTables(): Tune {
        val tabs = (1..3).joinToString("") { """<Tab name="T$it" absid="$it"><Tinf>$it,0,0,1,0,0,0,0,255,0,1,1,0,_,_,Others,0,_,_,_,_,_,_,_,_,_,_,_,_,_,_,_,_</Tinf><Ver c_version="7" status="En"/></Tab>""" }
        val rows = (1..3).joinToString("") { "<Table name=\"T$it\" absid=\"$it\">10</Table>" }
        return Tune(Definitions.parse("<ECUControlFile><Parameters>$tabs</Parameters></ECUControlFile>"), ScaleData("test", emptyMap()),
            TuneFile.parse("<AMC_File><MAP_Type>AMX</MAP_Type><V_Code>1</V_Code><C_Code>7</C_Code><A_Code>1</A_Code><Table_ID>00_00_10_01</Table_ID><LastSaveTime/><CarNote/><IO_Config/><TableValue>$rows</TableValue></AMC_File>"))
    }

    /**
     * 還原途中有一張表被 ECU 拒絕：就停在那裡，後面的表不再寫（記在失敗裡），前面寫好的照算。
     * 之前是記下失敗、繼續寫下一張——ECU 已經不收寫入了還往下送，只會讓更多表停在確認不了的狀態。
     */
    @Test fun aRestoreStopsWritingAfterTheFirstRefusedTable() = runBlocking {
        val t = threeTables()
        val ecu = ThreeCells(start = 25, refuse = 2)
        val snapshot = Snapshot(EcuIdentity(1, 1, 7, 1, "synthetic"), (1..3).map { TableRead.Ok(t.definition(it)!!, listOf(longArrayOf(10))) })
        val live = LiveTuning(ecu, t, snapshot, this)
        try {
            val report = live.restore((1..3).associateWith { listOf(longArrayOf(10)) })
            assertFalse(report.ok)
            assertEquals(listOf("1=10"), ecu.log, "被拒之後沒有再寫")
            assertEquals(2, ecu.attempts, "表 3 連送都沒送")
            assertEquals(25L, ecu.cells[3])
            assertEquals(listOf(1), report.restored)
            assertEquals(setOf(2, 3), report.failed.keys)
            assertTrue(report.failed.getValue(3).startsWith("not written"), report.failed[3])
        } finally { live.close() }
    }

    /** 幾張一格的表，ECU 上的值照 [cells]；[refuseRead]／[refuseWrite] 的表讀／寫被 ECU 拒絕。[log] 記真的寫進去的，[attempts] 記送了幾次寫入。 */
    private class Cells(val cells: MutableMap<Int, Long>, val refuseRead: Set<Int> = emptySet(), val refuseWrite: Set<Int> = emptySet()) : SdoPort {
        val log = ArrayList<String>()
        var attempts = 0
        override suspend fun read(index: Int, sub: Int, block: Boolean): ByteArray {
            val id = index - EcuSync.TABLE_BASE
            if (id in refuseRead) throw SdoAbortException(rx.protocol.Sdo.Abort(index, sub, 0x06010001L))
            return byteArrayOf(cells.getValue(id).toByte())
        }
        override suspend fun write(index: Int, sub: Int, data: ByteArray) {
            val id = index - EcuSync.TABLE_BASE
            attempts++
            if (id in refuseWrite) throw SdoAbortException(rx.protocol.Sdo.Abort(index, sub, 0x06010002L))
            cells[id] = data[0].toLong() and 0xFF; log += "$id=${cells[id]}"
        }
    }

    private fun tablesOf(vararg ids: Int): Tune {
        val tabs = ids.joinToString("") { """<Tab name="T$it" absid="$it"><Tinf>$it,0,0,1,0,0,0,0,255,0,1,1,0,_,_,Others,0,_,_,_,_,_,_,_,_,_,_,_,_,_,_,_,_</Tinf><Ver c_version="7" status="En"/></Tab>""" }
        val rows = ids.joinToString("") { "<Table name=\"T$it\" absid=\"$it\">10</Table>" }
        return Tune(Definitions.parse("<ECUControlFile><Parameters>$tabs</Parameters></ECUControlFile>"), ScaleData("test", emptyMap()),
            TuneFile.parse("<AMC_File><MAP_Type>AMX</MAP_Type><V_Code>1</V_Code><C_Code>7</C_Code><A_Code>1</A_Code><Table_ID>00_00_10_01</Table_ID><LastSaveTime/><CarNote/><IO_Config/><TableValue>$rows</TableValue></AMC_File>"))
    }

    /**
     * 還原前讀不到的表（ECU 拒絕讀）：不知道 ECU 上是什麼，不拿備份硬寫——算沒做成，停在那裡，後面的表也不寫。
     * 之前是「讀不到就當不同、照樣重寫」。
     */
    @Test fun aTableThatCannotBeReadIsNotWrittenFromTheBackup() = runBlocking {
        val t = tablesOf(1, 2, 3)
        val ecu = Cells(mutableMapOf(1 to 25L, 2 to 25L, 3 to 25L), refuseRead = setOf(2))
        val snapshot = Snapshot(EcuIdentity(1, 1, 7, 1, "synthetic"), (1..3).map { TableRead.Ok(t.definition(it)!!, listOf(longArrayOf(10))) })
        val live = LiveTuning(ecu, t, snapshot, this)
        try {
            val report = live.restore((1..3).associateWith { listOf(longArrayOf(10)) })
            assertFalse(report.ok)
            assertEquals(listOf("1=10"), ecu.log)
            assertEquals(1, ecu.attempts, "讀不到的表 2 沒有送寫入，表 3 也沒有")
            assertEquals(listOf(1), report.restored)
            assertEquals(setOf(2, 3), report.failed.keys)
            assertTrue(report.failed.getValue(2).startsWith("could not be read"), report.failed[2])
        } finally { live.close() }
    }

    /**
     * 有一個學習開關在這次要寫回的內容裡沒有值（XB 把先前被拒的表排掉、或備份時讀不到）：這算沒做成，別的學習開關也不開回來——
     * 不管沒有值的那個排在前面還是後面（Mini X 的順序是 1059、14）。之前只記失敗，接著照樣把下一個開關寫回「開」。
     */
    @Test fun aLearningSwitchMissingFromTheBackupKeepsTheOthersOff() = runBlocking {
        for ((missing, other) in listOf(1059 to 14, 14 to 1059)) {
            val t = tablesOf(1, 14, 1059)
            val ecu = Cells(mutableMapOf(1 to 25L, missing to 0L, other to 1L))
            val snapshot = Snapshot(EcuIdentity(1, 1, 7, 1, "synthetic"), listOf(1 to 10L, missing to 0L, other to 1L).map { (id, v) -> TableRead.Ok(t.definition(id)!!, listOf(longArrayOf(v))) })
            val live = LiveTuning(ecu, t, snapshot, this)
            try {
                val report = live.restore(mapOf(1 to listOf(longArrayOf(10)), other to listOf(longArrayOf(1))), learning = Learning.tables(EcuPlatform.MINI_X))
                assertFalse(report.ok)
                assertEquals(listOf("$other=0", "1=10"), ecu.log, "缺 $missing：$other 關掉之後沒有再開回來")
                assertEquals(0L, ecu.cells[other])
                assertTrue(missing in report.failed && other in report.failed, "${report.failed}")
                assertEquals(listOf(1), report.restored)
            } finally { live.close() }
        }
    }

    /**
     * 還原停下來之後（這裡是油表被拒）：學習開關不寫回備份的「開」——不在沒確認的內容上把學習開回來，留在關著。
     */
    @Test fun aStoppedRestoreDoesNotSwitchLearningBackOn() = runBlocking {
        val t = twoTables(14)
        val ecu = object : SdoPort {
            var fuel = 25L; var learn = 1L
            val log = ArrayList<String>()
            override suspend fun read(index: Int, sub: Int, block: Boolean): ByteArray = when (index - EcuSync.TABLE_BASE) {
                1 -> byteArrayOf(fuel.toByte()); 14 -> byteArrayOf(learn.toByte()); else -> error("no table $index")
            }
            override suspend fun write(index: Int, sub: Int, data: ByteArray) {
                when (index - EcuSync.TABLE_BASE) {
                    1 -> throw SdoAbortException(rx.protocol.Sdo.Abort(index, sub, 0x06010002L))
                    14 -> { learn = data[0].toLong() and 0xFF; log += "learn=$learn" }
                    else -> error("no table $index")
                }
            }
        }
        val live = LiveTuning(ecu, t, snap2(t, 14, 10, 1), this)
        try {
            val report = live.restore(mapOf(1 to listOf(longArrayOf(10)), 14 to listOf(longArrayOf(1))), learning = Learning.tables(EcuPlatform.MINI_X))
            assertFalse(report.ok)
            assertEquals(listOf("learn=0"), ecu.log, "學習關掉之後沒有再開回來")
            assertEquals(0L, ecu.learn)
            assertEquals(setOf(1, 14), report.failed.keys)
            assertTrue(report.restored.isEmpty() && report.unchanged.isEmpty())
        } finally { live.close() }
    }

    /**
     * 學習開關在備份時讀不到、不在備份裡（例：SxS 1580 讀失敗、油表讀得到）：還原照樣要先確認它關了；
     * 讀不到就確認不了，油表不能算還原成功。
     */
    @Test fun restoreChecksLearningSwitchesMissingFromTheBackup() = runBlocking {
        val t = twoTables(1580)
        val ecu = Learner(1580, fuel = 25, learn = 1)
        val snapshot = Snapshot(EcuIdentity(1, 1, 7, 1, "synthetic"), listOf(TableRead.Ok(t.definition(1)!!, listOf(longArrayOf(10)))))
        val live = LiveTuning(ecu, t, snapshot, this)
        try {
            // 現在讀得到：關掉、確認、油表還原；沒有備份值可寫回，記成失敗
            val report = live.restore(mapOf(1 to listOf(longArrayOf(10))), learning = Learning.tables(EcuPlatform.SXS))
            assertEquals(listOf("learn=0", "fuel=10"), ecu.log)
            assertEquals(listOf(1), report.restored)
            assertTrue(1580 in report.failed)
            assertEquals(0L, ecu.learn)
        } finally { live.close() }
        val broken = object : SdoPort {
            val inner = Learner(1580, fuel = 25, learn = 1)
            override suspend fun read(index: Int, sub: Int, block: Boolean): ByteArray {
                check(index - EcuSync.TABLE_BASE != 1580) { "synthetic read failure" }
                return inner.read(index, sub, block)
            }
            override suspend fun write(index: Int, sub: Int, data: ByteArray) = inner.write(index, sub, data)
        }
        val live2 = LiveTuning(broken, t, snapshot, this)
        try {
            val report = live2.restore(mapOf(1 to listOf(longArrayOf(10))), learning = Learning.tables(EcuPlatform.SXS))
            assertFalse(report.ok)
            assertTrue(1 in report.failed, "${report.failed}")
            assertTrue(report.restored.isEmpty())
        } finally { live2.close() }
    }

    /** 學習關著時，後面還原的表動到前面已確認的表（韌體連動）：最後整份重讀要抓到，不能報成功。 */
    @Test fun restoreRereadsEveryTableBeforeResumingLearning() = runBlocking {
        val t = twoTables(14)
        val ecu = object : SdoPort {
            var fuel = 25L; var learn = 0L; var readsAfterWrite = -1
            override suspend fun read(index: Int, sub: Int, block: Boolean): ByteArray = when (index - EcuSync.TABLE_BASE) {
                // 寫完第一次讀回是 10，之後被別的表連動改成 11
                1 -> { if (readsAfterWrite >= 0 && ++readsAfterWrite > 1) fuel = 11; byteArrayOf(fuel.toByte()) }
                14 -> byteArrayOf(learn.toByte())
                else -> error("no table")
            }
            override suspend fun write(index: Int, sub: Int, data: ByteArray) {
                val v = data[0].toLong() and 0xFF
                when (index - EcuSync.TABLE_BASE) { 1 -> { fuel = v; readsAfterWrite = 0 }; 14 -> learn = v }
            }
        }
        val live = LiveTuning(ecu, t, snap2(t, 14, 10, 0), this)
        try {
            val report = live.restore(mapOf(1 to listOf(longArrayOf(10)), 14 to listOf(longArrayOf(0))), learning = Learning.tables(EcuPlatform.MINI_X))
            assertFalse(report.ok)
            assertTrue(1 in report.failed, "${report.failed}")
            assertTrue(1 !in report.restored)
        } finally { live.close() }
    }

    /** 清除學習值的命令在送出那一刻不准（連線層丟「沒送」）：不重讀、待送的修改留著（Pending），之後准了照常送出。 */
    @Test fun clearRefusedAtTheBoundaryKeepsPendingEdits() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10)
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10_000, verifyMs = 10_000)
        try {
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1)
            withTimeout(5_000) { while (live.states.value[1] != LiveTuning.TableState.Pending) delay(5) }
            val r = live.commandThenRead(listOf(1), settleMs = 1, retryDelayMs = 1,
                command = { throw WriteNotAdmittedException("stopped") })
            assertFalse(r.sent); assertEquals("stopped", r.command)
            assertTrue(live.writable(1), "沒送就不鎖表")
            assertEquals(LiveTuning.TableState.Pending, live.states.value[1])
            assertTrue(live.hasUnsent())
            assertEquals(11L, t.rows(1)!![0][0], "沒有重讀蓋掉編輯器")
            // 准了之後：放回去的修改送得出去
            val results = live.flushAll()
            assertEquals(LiveTuning.TableState.Synced, results[1])
            assertEquals(11L, ecu.value)
        } finally { live.close() }
    }

    /** 寫入准入在拿到寫入鎖之後才判斷：不准就整張不送、留 Pending（hasUnsent），准了再送。 */
    @Test fun tableNotAdmittedStaysPendingAndIsSentLater() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10)
        var refuse: String? = "stopped"
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10_000, verifyMs = 10_000, admit = { refuse })
        try {
            t.setRaw(1, Cell(0, 0), 12); live.onEdited(1)
            withTimeout(5_000) { while (live.states.value[1] != LiveTuning.TableState.Pending) delay(5) }
            val first = live.flushAll()
            assertEquals(LiveTuning.TableState.Pending, first[1])
            assertEquals(0, ecu.writes)
            assertTrue(live.hasUnsent())
            refuse = null
            assertEquals(LiveTuning.TableState.Synced, live.flushAll()[1])
            assertEquals(12L, ecu.value)
        } finally { live.close() }
    }

    /** 舊的內容 A 卡在連線那一層時編輯器改成 B：A 在第一幀被拒，放回待送時不能蓋掉 B（之後送出的要是 B）。 */
    @Test fun refusedOlderWriteKeepsTheNewerEdit() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        var value = 10L; var writes = 0; var refuse = true
        val started = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val ecu = object : SdoPort {
            override suspend fun read(index: Int, sub: Int, block: Boolean) = byteArrayOf(value.toByte())
            override suspend fun write(index: Int, sub: Int, data: ByteArray) {
                if (refuse) { started.complete(Unit); release.await(); refuse = false; throw WriteNotAdmittedException("stopped") }
                writes++; value = data[0].toLong() and 0xFF
            }
        }
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10_000, verifyMs = 10_000)
        try {
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1)
            withTimeout(5_000) { while (live.states.value[1] != LiveTuning.TableState.Pending) delay(5) }
            val first = async { live.flushAll() }
            withTimeout(5_000) { started.await() }   // A＝11 在等連線
            t.setRaw(1, Cell(0, 0), 12); live.onEdited(1)   // 編輯器改成 B＝12（排在 A 後面）
            release.complete(Unit)
            first.await()
            assertEquals(LiveTuning.TableState.Synced, live.flushAll()[1])
            assertEquals(12L, value, "送出的是較新的 B")
            assertEquals(1, writes)
        } finally { live.close() }
    }

    /** 還原的第一個寫入就不准：整筆還原立刻停下、往外丟「沒送」，後面的表一張都不寫（不會學習沒關、燃油表卻寫了）。 */
    @Test fun restoreStopsWhenItsFirstWriteIsRefused() = runBlocking<Unit> {
        val t = twoTables(14)
        var fuel = 99L; var learn = 1L; var attempts = 0; var refuse = true
        val ecu = object : SdoPort {
            override suspend fun read(index: Int, sub: Int, block: Boolean): ByteArray = when (index - EcuSync.TABLE_BASE) {
                1 -> byteArrayOf(fuel.toByte()); 14 -> byteArrayOf(learn.toByte()); else -> error("no table $index")
            }
            override suspend fun write(index: Int, sub: Int, data: ByteArray) {
                attempts++
                if (refuse) { refuse = false; throw WriteNotAdmittedException("stopped") }
                val v = data[0].toLong() and 0xFF
                if (index - EcuSync.TABLE_BASE == 1) fuel = v else learn = v
            }
        }
        val live = LiveTuning(ecu, t, snap2(t, 14, 99, 1), this)
        try {
            assertFailsWith<WriteNotAdmittedException> {
                live.restore(mapOf(1 to listOf(longArrayOf(10)), 14 to listOf(longArrayOf(1))), learning = Learning.tables(EcuPlatform.MINI_X))
            }
            assertEquals(1, attempts, "被拒之後不再寫任何表")
            assertEquals(99L, fuel); assertEquals(1L, learn)
        } finally { live.close() }
    }

    /**
     * 清除學習值的命令排在連線鎖後面、還沒交給傳輸時，整包寫入前停掉即時調校（[LiveTuning.close]）：算確定沒送。
     * 待送的修改放回去（Pending，不是 Failed），整包寫入不會改用 ECU 現值蓋掉本機的編輯。
     */
    @Test fun clearCancelledBeforeDeliveryKeepsPendingEdits() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10)
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10_000, verifyMs = 10_000)
        t.setRaw(1, Cell(0, 0), 11); live.onEdited(1)
        withTimeout(5_000) { while (live.states.value[1] != LiveTuning.TableState.Pending) delay(5) }
        val waiting = CompletableDeferred<Unit>()
        val r = async {
            live.commandThenRead(listOf(1), settleMs = 1, retryDelayMs = 1,
                deliver = { _ -> waiting.complete(Unit); kotlinx.coroutines.awaitCancellation() })
        }
        withTimeout(5_000) { waiting.await() }
        live.close()
        val res = r.await()
        assertFalse(res.sent, "沒交給傳輸就是沒送")
        assertEquals(LiveTuning.TableState.Pending, live.states.value[1])
        assertTrue(1 !in live.ecuOverrides(), "整包寫入照編輯器的值，不改用 ECU 現值")
        assertTrue(live.hasUnsent())
        assertEquals(11L, t.rows(1)!![0][0])
        assertEquals(0, ecu.writes)
    }

    /** 重讀之後畫面那邊最後一刻拒絕套用（例如發現連線換了）：ECU 快取不更新、表維持鎖住並標成沒重讀。 */
    @Test fun rereadNotAppliedLeavesTheCacheAndTheLock() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10)
        // 派到畫面的執行緒的期間換了 ECU（連線代號變了）：換進編輯器那一刻要發現
        var gen = 0L
        var swapOnUi = false
        val ed = object : LiveEditor {
            override suspend fun onUi(block: () -> Unit) { if (swapOnUi) gen++; block() }
            override fun load(absId: Int, rows: List<LongArray>): Boolean = t.loadRows(absId, rows, undoable = true)
        }
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10_000, verifyMs = 10_000, editor = ed, connection = { gen })
        try {
            val r = live.commandThenRead(listOf(1), settleMs = 1, attempts = 1, retryDelayMs = 1,
                deliver = { delivered -> delivered(); ecu.value = 0x80; swapOnUi = true; null })
            assertTrue(r.sent)
            assertTrue(1 in r.failed, "${r.failed}")
            assertEquals(10L, live.ecu.value[1]!![0][0], "沒套進編輯器就不更新快取")
            assertTrue(1 in live.held.value, "維持鎖住，要重讀成功才解開")
            assertTrue(live.states.value[1] is LiveTuning.TableState.Failed)
            assertEquals(10L, t.rows(1)!![0][0], "編輯器沒換")
        } finally { live.close() }
    }

    /**
     * 清除排在前一筆即時寫入後面（等寫入鎖時記下的是那筆的 Writing），前一筆讀回不同；清除拿到寫入鎖、交給傳輸之前被取消
     * （整包寫入前停掉即時調校）。前一筆的 Mismatch 要留著：整包寫入改用 ECU 現值，不把讀回不同的本機值寫進去。
     */
    @Test fun clearCancelledAfterAMismatchedWriteKeepsTheMismatch() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        var value = 10L
        val writeStarted = CompletableDeferred<Unit>(); val releaseWrite = CompletableDeferred<Unit>()
        val ecu = object : SdoPort {
            override suspend fun read(index: Int, sub: Int, block: Boolean) = byteArrayOf(value.toByte())
            override suspend fun write(index: Int, sub: Int, data: ByteArray) {
                writeStarted.complete(Unit); releaseWrite.await()
                value = 99 // 韌體沒收下：讀回跟寫的不同
            }
        }
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(30_000) {
        t.setRaw(1, Cell(0, 0), 11); live.onEdited(1)
        withTimeout(5_000) { while (live.states.value[1] != LiveTuning.TableState.Pending) delay(5) }
        val write = async { live.flushAll() }
        withTimeout(5_000) { writeStarted.await() }
        assertEquals(LiveTuning.TableState.Writing, live.states.value[1])
        val delivering = CompletableDeferred<Unit>()
        val clear = async {
            live.commandThenRead(listOf(1), settleMs = 1, retryDelayMs = 1,
                deliver = { _ -> delivering.complete(Unit); kotlinx.coroutines.awaitCancellation() })
        }
        // 清除已經鎖表、排在寫入鎖後面（不靠固定延遲）
        withTimeout(5_000) { while (1 !in live.held.value) delay(5) }
        releaseWrite.complete(Unit)
        withTimeout(5_000) { delivering.await() }
        // 前一筆已經寫完（讀回不同），清除拿著寫入鎖掛在交給傳輸之前；flushAll 最後會等寫入鎖，所以先關掉再收結果
        assertTrue(live.states.value[1] is LiveTuning.TableState.Mismatch || live.states.value[1] == LiveTuning.TableState.Writing)
        live.close()
        val res = clear.await()
        assertTrue(write.await()[1] is LiveTuning.TableState.Mismatch, "前一筆讀回不同")
        assertFalse(res.sent, "沒交給傳輸就是沒送")
        assertTrue(live.states.value[1] is LiveTuning.TableState.Mismatch, "${live.states.value[1]}")
        assertTrue(1 in live.ecuOverrides(), "整包寫入改用 ECU 現值")
        } } finally { live.close(); coroutineContext.cancelChildren() } // 失敗時不讓掛著的子協程把 runBlocking 卡住
    }

    /** deliver 正常返回卻沒叫交付回呼（呼叫端送出前自己回了拒絕原因）：算沒送，改動留著、不重讀蓋掉編輯器。 */
    @Test fun clearReturningWithoutDeliveryKeepsPendingEdits() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10)
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10_000, verifyMs = 10_000)
        try {
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1)
            withTimeout(5_000) { while (live.states.value[1] != LiveTuning.TableState.Pending) delay(5) }
            ecu.value = 0x80 // 誤重讀的話會把編輯器蓋成 0x80
            val r = live.commandThenRead(listOf(1), settleMs = 1, retryDelayMs = 1,
                deliver = { _ -> "refused before sending" })
            assertFalse(r.sent); assertEquals("refused before sending", r.command)
            assertEquals(LiveTuning.TableState.Pending, live.states.value[1])
            assertTrue(live.writable(1)); assertTrue(live.hasUnsent())
            assertEquals(11L, t.rows(1)!![0][0])
            assertEquals(0, ecu.writes)
        } finally { live.close() }
    }

    /** 第一次寫入讀回不同、第二次照收：給 B2 系列測試用。 */
    private class FirstWriteChanged(var value: Long) : SdoPort {
        var writes = 0
        val writeStarted = CompletableDeferred<Unit>(); val releaseWrite = CompletableDeferred<Unit>()
        var blockFirst = true
        override suspend fun read(index: Int, sub: Int, block: Boolean) = byteArrayOf(value.toByte())
        override suspend fun write(index: Int, sub: Int, data: ByteArray) {
            writes++
            if (writes == 1) { writeStarted.complete(Unit); if (blockFirst) releaseWrite.await(); value = 99 } // 韌體沒收下
            else value = data[0].toLong() and 0xff
        }
    }

    /**
     * 第一筆即時寫入還在等 ECU 時，同一張表又改了一次（第二筆排進待送）；清除命令把第二筆收起來、排在寫入鎖後面。
     * 第一筆讀回不同之後，清除在交給傳輸之前被停掉：第二筆放回待送（Pending），但第一筆的保護不能跟著消失——
     * 整包寫入仍要改用 ECU 現值（編輯器裡還帶著 ECU 沒收的值）。
     */
    @Test fun clearCancelledWithAParkedEditKeepsTheMismatchProtection() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = FirstWriteChanged(10)
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(30_000) {
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1)
            withTimeout(5_000) { while (live.states.value[1] != LiveTuning.TableState.Pending) delay(5) }
            val write = async { live.flushAll() }
            withTimeout(5_000) { ecu.writeStarted.await() }
            // 第一筆還在等 ECU：再改一次
            t.setRaw(1, Cell(0, 0), 12); live.onEdited(1)
            val delivering = CompletableDeferred<Unit>()
            val clear = async {
                live.commandThenRead(listOf(1), settleMs = 1, retryDelayMs = 1,
                    deliver = { _ -> delivering.complete(Unit); kotlinx.coroutines.awaitCancellation() })
            }
            withTimeout(5_000) { while (1 !in live.held.value) delay(5) }
            ecu.releaseWrite.complete(Unit)
            withTimeout(5_000) { delivering.await() }
            live.close()
            val res = clear.await()
            write.await()
            assertFalse(res.sent, "沒交給傳輸就是沒送")
            assertEquals(LiveTuning.TableState.Pending, live.states.value[1], "第二筆放回待送")
            assertTrue(live.hasUnsent())
            assertEquals(12L, t.rows(1)!![0][0], "編輯器保留第二筆")
            val o = live.ecuOverrides()
            assertTrue(1 in o, "第一筆讀回不同的保護保留：整包寫入改用 ECU 現值")
            assertEquals(99L, o.getValue(1)[0][0])
            assertEquals(1, ecu.writes)
        } } finally { live.close(); coroutineContext.cancelChildren() }
    }

    /** 讀回不同之後又改了同一張表：還沒送之前保護照舊（整包寫入改用 ECU 現值）；之後即時寫入整張讀回一致，保護才解除。 */
    @Test fun mismatchProtectionLastsUntilALaterWriteIsConfirmed() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = FirstWriteChanged(10).apply { blockFirst = false }
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10_000, verifyMs = 10_000)
        try {
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1)
            withTimeout(5_000) { while (live.states.value[1] != LiveTuning.TableState.Pending) delay(5) }
            assertResynced(live.flushAll()[1])
            assertTrue(1 in live.ecuOverrides())
            t.setRaw(1, Cell(0, 0), 12); live.onEdited(1)
            withTimeout(5_000) { while (live.states.value[1] != LiveTuning.TableState.Pending) delay(5) }
            assertTrue(1 in live.ecuOverrides(), "新的待送修改不解除前一筆的保護")
            assertEquals(LiveTuning.TableState.Synced, live.flushAll()[1])
            assertEquals(12L, ecu.value)
            assertTrue(1 !in live.ecuOverrides(), "整張讀回一致之後解除")
        } finally { live.close() }
    }

    /**
     * 清除在等寫入鎖時，前一筆寫入讀回一致、拿掉了「不確定」標記；清除拿到鎖後正常返回卻沒交付：
     * 不能把等鎖前的舊標記留下來（否則改回 ECU 現值也會被當成要整張重寫）。
     */
    @Test fun clearNotDeliveredAfterAConfirmedWriteLeavesNoStaleUncertainty() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        var value = 10L
        val writeStarted = CompletableDeferred<Unit>(); val releaseWrite = CompletableDeferred<Unit>()
        val ecu = object : SdoPort {
            override suspend fun read(index: Int, sub: Int, block: Boolean) = byteArrayOf(value.toByte())
            override suspend fun write(index: Int, sub: Int, data: ByteArray) {
                writeStarted.complete(Unit); releaseWrite.await(); value = data[0].toLong() and 0xff
            }
        }
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(30_000) {
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1)
            withTimeout(5_000) { while (live.states.value[1] != LiveTuning.TableState.Pending) delay(5) }
            val write = async { live.flushAll() }
            withTimeout(5_000) { writeStarted.await() }
            val clear = async {
                live.commandThenRead(listOf(1), settleMs = 1, retryDelayMs = 1,
                    deliver = { _ -> "refused before sending" })
            }
            withTimeout(5_000) { while (1 !in live.held.value) delay(5) }
            releaseWrite.complete(Unit)
            val res = clear.await()
            assertFalse(res.sent)
            assertEquals(LiveTuning.TableState.Synced, write.await()[1])
            assertEquals(11L, value)
            // 編輯器跟 ECU 一樣（11）：沒有殘留的不確定標記，就不用送
            live.onEdited(1)
            withTimeout(5_000) { while (live.states.value[1] == LiveTuning.TableState.Synced) delay(5) }
            assertNull(live.states.value[1], "${live.states.value[1]}")
        } } finally { live.close(); coroutineContext.cancelChildren() }
    }

    /**
     * 寫 11 讀回 99（保護），改成 12 送出、還在等讀回時，編輯器又復原回 11。12 讀回一致只證明那份快照被收下：
     * 較新的 11（ECU 先前沒收的值）還沒送，整包寫入仍要改用 ECU 現值。
     */
    @Test fun aConfirmedOlderSnapshotKeepsProtectionForANewerPendingEdit() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        var value = 10L; var writes = 0
        val secondStarted = CompletableDeferred<Unit>(); val releaseSecond = CompletableDeferred<Unit>()
        val ecu = object : SdoPort {
            override suspend fun read(index: Int, sub: Int, block: Boolean) = byteArrayOf(value.toByte())
            override suspend fun write(index: Int, sub: Int, data: ByteArray) {
                writes++
                when (writes) {
                    1 -> value = 99 // 韌體沒收下
                    2 -> { secondStarted.complete(Unit); releaseSecond.await(); value = data[0].toLong() and 0xff }
                    else -> value = data[0].toLong() and 0xff
                }
            }
        }
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(30_000) {
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1)
            withTimeout(5_000) { while (live.states.value[1] != LiveTuning.TableState.Pending) delay(5) }
            assertResynced(live.flushAll()[1])
            t.setRaw(1, Cell(0, 0), 12); live.onEdited(1)
            withTimeout(5_000) { while (live.states.value[1] != LiveTuning.TableState.Pending) delay(5) }
            val second = async { live.flushAll() }
            withTimeout(5_000) { secondStarted.await() }
            // 第二筆還在等讀回：復原回 11
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1)
            releaseSecond.complete(Unit)
            second.await()
            live.pending()
            assertEquals(12L, value, "第二筆讀回一致")
            assertEquals(LiveTuning.TableState.Pending, live.states.value[1], "較新的 11 還沒送")
            assertEquals(11L, t.rows(1)!![0][0])
            val o = live.ecuOverrides()
            assertTrue(1 in o, "保護留到較新的內容也確認")
            assertEquals(12L, o.getValue(1)[0][0])
            assertEquals(2, writes)
        } } finally { live.close(); coroutineContext.cancelChildren() }
    }

    /**
     * 延遲複查發現 ECU 事後改了值：當場背景同步——編輯器換成 ECU 現值（提示換了幾格）、標已同步、不必重寫；
     * 保護照舊（整包寫入用 ECU 現值，跟編輯器一樣），之後的即時寫入讀回一致才解除。
     * 假 ECU 在複查那次讀取時自己改值，不靠測試協程搶在複查之前改。
     */
    @Test fun aVerifyMismatchMakesTheNextWriteRewriteTheWholeTable() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        var value = 10L; var writes = 0; var readsAfterWrite = 0
        val ecu = object : SdoPort {
            override suspend fun read(index: Int, sub: Int, block: Boolean): ByteArray {
                // 第一筆寫入之後：第 1 次是讀回（一致），第 2 次是延遲複查（ECU 已經自己改掉）
                if (writes == 1 && readsAfterWrite++ == 1) value = 77
                return byteArrayOf(value.toByte())
            }
            override suspend fun write(index: Int, sub: Int, data: ByteArray) { writes++; value = data[0].toLong() and 0xff }
        }
        val ed = Recording(t)
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10_000, verifyMs = 50, editor = ed)
        ed.onLoad = { ed.states += live.states.value[1] }
        try { withTimeout(30_000) {
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1)
            withTimeout(5_000) { while (live.states.value[1] != LiveTuning.TableState.Pending) delay(5) }
            assertEquals(LiveTuning.TableState.Synced, live.flushAll()[1])
            withTimeout(5_000) { while (t.rows(1)!![0][0] != 77L) delay(5) }
            assertEquals(77L, live.ecuRows(1)!![0][0])
            assertEquals(listOf(1 to 1), ed.reverted, "提示換了 1 格")
            assertEquals(LiveTuning.TableState.Synced, live.states.value[1], "不顯示讀回不同、也沒經過送出中")
            assertEquals(listOf<LiveTuning.TableState?>(LiveTuning.TableState.Synced), ed.states.toList(), "換進編輯器時狀態還是已同步（沒有讀取中）")
            assertEquals(77L, live.ecuOverrides().getValue(1)[0][0], "保護照舊，值跟編輯器一樣")
            assertEquals(1, writes, "不必重寫")
            t.setRaw(1, Cell(0, 0), 78); live.onEdited(1); live.pending()
            assertEquals(LiveTuning.TableState.Synced, live.flushAll()[1])
            assertEquals(78L, value)
            assertTrue(1 !in live.ecuOverrides(), "之後的即時寫入讀回一致：解除保護")
        } } finally { live.close(); coroutineContext.cancelChildren() }
    }

    /** 一欄兩列的表（第 0、1 列），範圍 0～[max]。 */
    private fun twoRows(r0: Long, r1: Long, max: Int = 255): Tune {
        val defs = Definitions.parse("""<ECUControlFile><Parameters>
            <Tab name="Rows" absid="1"><Tinf>1,1,2,1,0,0,0,0,$max,0,1,1,0,_,_,Others,0,_,_,_,_,_,_,_,_,_,_,_,_,_,_,_,_</Tinf><Ver c_version="7" status="En"/></Tab>
            </Parameters></ECUControlFile>""")
        val f = TuneFile.parse("<AMC_File><MAP_Type>AMX</MAP_Type><V_Code>1</V_Code><C_Code>7</C_Code><A_Code>1</A_Code><Table_ID>00_00_10_01</Table_ID><LastSaveTime/><CarNote/><IO_Config/><TableValue><Table name=\"Rows\" absid=\"1\">\n$r0,\n$r1,\n</Table></TableValue></AMC_File>")
        return Tune(defs, ScaleData("test", emptyMap()), f)
    }

    private fun snapRows(t: Tune, vararg v: Long) = Snapshot(EcuIdentity(1, 1, 7, 1, "synthetic"), listOf(TableRead.Ok(t.definition(1)!!, v.map { longArrayOf(it) })))

    /***/
    private class Rows(vararg v: Long) : SdoPort {
        val value = v.copyOf()
        val written = ArrayList<Int>()
        var onWrite: (Int, Int) -> Unit = { _, _ -> }
        override suspend fun read(index: Int, sub: Int, block: Boolean) = byteArrayOf(value[sub].toByte())
        override suspend fun write(index: Int, sub: Int, data: ByteArray) {
            written += sub; value[sub] = data[0].toLong() and 0xff
            onWrite(written.size, sub)
        }
    }

    /**
     * 讀回不同、背景同步之後的多列表：送之前 ECU 又自己改了使用者沒動的第 1 列。即時寫入只能寫使用者改的第 0 列，
     * 不能拿編輯器的舊快照把第 1 列蓋回去；使用者把第 1 列改掉才送第 1 列。
     */
    @Test fun aGuardedRewriteDoesNotOverwriteRowsTheEcuChangedItself() = runBlocking<Unit> {
        val t = twoRows(10, 20)
        val ecu = Rows(10, 20).apply { onWrite = { n, _ -> if (n == 1) value[0] = 99 } } // 第一筆韌體沒收下
        val live = LiveTuning(ecu, t, snapRows(t, 10, 20), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(30_000) {
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1)
            withTimeout(5_000) { while (live.states.value[1] != LiveTuning.TableState.Pending) delay(5) }
            assertResynced(live.flushAll()[1])
            assertEquals(99L, t.rows(1)!![0][0], "編輯器換成 ECU 上的 99")
            ecu.value[1] = 33 // ECU 自己學到的新值，快取還不知道
            t.setRaw(1, Cell(0, 0), 12); live.onEdited(1)
            withTimeout(5_000) { while (live.states.value[1] != LiveTuning.TableState.Pending) delay(5) }
            assertEquals(LiveTuning.TableState.Synced, live.flushAll()[1])
            assertEquals(listOf(0, 0), ecu.written, "只寫使用者改的第 0 列")
            assertEquals(12L, ecu.value[0]); assertEquals(33L, ecu.value[1], "第 1 列留著 ECU 自己的值")
            // 使用者把第 1 列改掉才送第 1 列
            t.setRaw(1, Cell(1, 0), 40); live.onEdited(1)
            withTimeout(5_000) { while (live.states.value[1] != LiveTuning.TableState.Pending) delay(5) }
            assertEquals(LiveTuning.TableState.Synced, live.flushAll()[1])
            assertEquals(listOf(0, 0, 1), ecu.written)
            assertEquals(40L, ecu.value[1])
            assertTrue(1 !in live.ecuOverrides())
        } } finally { live.close(); coroutineContext.cancelChildren() }
    }

    /**
     * 保護中的多列表整張重寫：第 0 列讀回一致之後，寫第 1 列時韌體又改掉第 0 列。逐列讀回都一致，
     * 但最後一列寫完再讀整張才看得出第 0 列不同：不能解除保護。
     */
    @Test fun protectionIsReleasedOnlyAfterTheWholeTableIsReadBackAtTheEnd() = runBlocking<Unit> {
        val t = twoRows(10, 20)
        val ecu = Rows(10, 20).apply { onWrite = { n, sub -> if (n == 1) value[0] = 99; if (n == 3 && sub == 1) value[0] = 98 } }
        val live = LiveTuning(ecu, t, snapRows(t, 10, 20), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(30_000) {
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1)
            withTimeout(5_000) { while (live.states.value[1] != LiveTuning.TableState.Pending) delay(5) }
            assertResynced(live.flushAll()[1])
            t.setRaw(1, Cell(0, 0), 12); t.setRaw(1, Cell(1, 0), 21); live.onEdited(1)
            withTimeout(5_000) { while (live.states.value[1] != LiveTuning.TableState.Pending) delay(5) }
            val r = live.flushAll()[1]
            assertEquals(listOf(0, 0, 1), ecu.written, "第 0 列先寫、第 1 列後寫")
            assertEquals(98L, ecu.value[0])
            assertEquals(LiveTuning.TableState.Synced, r, "最後整張讀回看出第 0 列不同：當場背景同步")
            assertEquals(listOf(98L, 21L), t.rows(1)!!.map { it[0] }, "編輯器換成 ECU 上的值")
            val o = live.ecuOverrides().getValue(1)
            assertEquals(listOf(98L, 21L), o.map { it[0] }, "保護維持，整包寫入改用 ECU 現值")
        } } finally { live.close(); coroutineContext.cancelChildren() }
    }

    /** 保護中的表另有一格原本就超出範圍、沒改：只改其他合法格照樣送，不算超出範圍。 */
    @Test fun aGuardedRewriteIgnoresUntouchedCellsAlreadyOutOfRange() = runBlocking<Unit> {
        val t = twoRows(10, 200, max = 50)
        val ecu = Rows(10, 200).apply { onWrite = { n, _ -> if (n == 1) value[0] = 49 } } // 第一筆韌體沒收下
        val live = LiveTuning(ecu, t, snapRows(t, 10, 200), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(30_000) {
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1)
            withTimeout(5_000) { while (live.states.value[1] != LiveTuning.TableState.Pending) delay(5) }
            assertResynced(live.flushAll()[1])
            t.setRaw(1, Cell(0, 0), 12); live.onEdited(1)
            withTimeout(5_000) { while (live.states.value[1] != LiveTuning.TableState.Pending) delay(5) }
            assertEquals(LiveTuning.TableState.Synced, live.flushAll()[1])
            assertEquals(12L, ecu.value[0]); assertEquals(200L, ecu.value[1])
            assertTrue(1 !in live.ecuOverrides())
        } } finally { live.close(); coroutineContext.cancelChildren() }
    }

    /**
     * 寫 11 讀回 99（保護），改成 12 送出、還在等讀回時編輯器復原回 11，清除命令接著把這份 11 收起來、排在寫入鎖後面。
     * 12 讀回一致時，收起來的 11 還沒確認：保護不能解除。清除在交付之前被停掉、11 放回待送之後，整包寫入仍改用 ECU 現值。
     */
    @Test fun aParkedNewerEditKeepsProtectionWhenTheOlderSnapshotIsConfirmed() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        var value = 10L; var writes = 0
        val secondStarted = CompletableDeferred<Unit>(); val releaseSecond = CompletableDeferred<Unit>()
        val ecu = object : SdoPort {
            override suspend fun read(index: Int, sub: Int, block: Boolean) = byteArrayOf(value.toByte())
            override suspend fun write(index: Int, sub: Int, data: ByteArray) {
                writes++
                when (writes) {
                    1 -> value = 99 // 韌體沒收下
                    2 -> { secondStarted.complete(Unit); releaseSecond.await(); value = data[0].toLong() and 0xff }
                    else -> value = data[0].toLong() and 0xff
                }
            }
        }
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(30_000) {
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1)
            withTimeout(5_000) { while (live.states.value[1] != LiveTuning.TableState.Pending) delay(5) }
            assertResynced(live.flushAll()[1])
            t.setRaw(1, Cell(0, 0), 12); live.onEdited(1)
            withTimeout(5_000) { while (live.states.value[1] != LiveTuning.TableState.Pending) delay(5) }
            val second = async { live.flushAll() }
            withTimeout(5_000) { secondStarted.await() }
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1)
            val delivering = CompletableDeferred<Unit>()
            val clear = async {
                live.commandThenRead(listOf(1), settleMs = 1, retryDelayMs = 1,
                    deliver = { _ -> delivering.complete(Unit); kotlinx.coroutines.awaitCancellation() })
            }
            withTimeout(5_000) { while (1 !in live.held.value) delay(5) }
            releaseSecond.complete(Unit)
            withTimeout(5_000) { delivering.await() }
            assertEquals(12L, value, "第二筆讀回一致")
            assertTrue(1 in live.ecuOverrides(), "收起來的 11 還沒確認：保護不解除")
            live.close()
            val res = clear.await()
            second.await()
            assertFalse(res.sent, "沒交給傳輸就是沒送")
            assertEquals(LiveTuning.TableState.Pending, live.states.value[1], "11 放回待送")
            assertEquals(11L, t.rows(1)!![0][0])
            val o = live.ecuOverrides()
            assertTrue(1 in o, "整包寫入改用 ECU 現值")
            assertEquals(12L, o.getValue(1)[0][0])
            assertEquals(2, writes)
        } } finally { live.close(); coroutineContext.cancelChildren() }
    }

    /** [rows] 列、每列 [cols] 格的表（一格一個位元組），範圍 0～[max]；[v] 每列的值。 */
    private fun grid(cols: Int, v: List<List<Long>>, max: Int = 255): Tune {
        val sizeY = if (v.size == 1) 0 else v.size
        val defs = Definitions.parse("""<ECUControlFile><Parameters>
            <Tab name="Grid" absid="1"><Tinf>1,$cols,$sizeY,1,0,0,0,0,$max,0,1,1,0,_,_,Others,0,_,_,_,_,_,_,_,_,_,_,_,_,_,_,_,_</Tinf><Ver c_version="7" status="En"/></Tab>
            </Parameters></ECUControlFile>""")
        val body = v.joinToString("") { row -> "\n" + row.joinToString(",") + "," } + "\n"
        val f = TuneFile.parse("<AMC_File><MAP_Type>AMX</MAP_Type><V_Code>1</V_Code><C_Code>7</C_Code><A_Code>1</A_Code><Table_ID>00_00_10_01</Table_ID><LastSaveTime/><CarNote/><IO_Config/><TableValue><Table name=\"Grid\" absid=\"1\">$body</Table></TableValue></AMC_File>")
        return Tune(defs, ScaleData("test", emptyMap()), f)
    }

    private fun snapGrid(t: Tune, v: List<List<Long>>) = Snapshot(EcuIdentity(1, 1, 7, 1, "synthetic"), listOf(TableRead.Ok(t.definition(1)!!, v.map { it.toLongArray() })))

    /***/
    private class Grid(v: List<List<Long>>) : SdoPort {
        val value = v.map { it.toLongArray() }
        val written = ArrayList<Int>()
        var reads = 0
        var onWrite: Grid.(Int, Int) -> Unit = { _, _ -> }
        var onRead: Grid.(Int, Int) -> Unit = { _, _ -> }
        override suspend fun read(index: Int, sub: Int, block: Boolean): ByteArray {
            reads++; onRead(reads, sub)
            return ByteArray(value[sub].size) { value[sub][it].toByte() }
        }
        override suspend fun write(index: Int, sub: Int, data: ByteArray) {
            written += sub
            for (i in data.indices) value[sub][i] = data[i].toLong() and 0xff
            onWrite(written.size, sub)
        }
    }

    private suspend fun LiveTuning.pending() { withTimeout(5_000) { while (states.value[1] != LiveTuning.TableState.Pending) delay(5) } }

    /**
     * 延遲複查讀到 ECU 自己把第 1 列學成 33：當場背景同步，編輯器換成 33（使用者先前送的 21 已經讀回一致過，不算還沒確認的修改）。
     * 使用者之後只改第 0 列：第 1 列使用者沒動，不能用 21 蓋掉 ECU 學到的 33。
     */
    @Test fun aLearnedValueSeenByTheVerifyIsNotOverwrittenByTheNextEdit() = runBlocking<Unit> {
        val t = grid(1, listOf(listOf(10), listOf(20)))
        val ecu = Grid(listOf(listOf(10), listOf(20)))
        var learnAt = -1
        ecu.onRead = { n, sub -> if (n == learnAt && sub == 1) value[1][0] = 33 }
        val live = LiveTuning(ecu, t, snapGrid(t, listOf(listOf(10), listOf(20))), this, debounceMs = 10_000, verifyMs = 50)
        try { withTimeout(30_000) {
            t.setRaw(1, Cell(0, 0), 11); t.setRaw(1, Cell(1, 0), 21); live.onEdited(1); live.pending()
            // 兩列各先讀、寫、讀回，最後兩列再讀一次：延遲複查的第二次讀取是第 1 列
            learnAt = ecu.reads + 8
            assertEquals(LiveTuning.TableState.Synced, live.flushAll()[1])
            withTimeout(5_000) { while (t.rows(1)!![1][0] != 33L) delay(5) }
            assertEquals(33L, live.ecuRows(1)!![1][0])
            assertEquals(LiveTuning.TableState.Synced, live.states.value[1])
            t.setRaw(1, Cell(0, 0), 13); live.onEdited(1); live.pending()
            val r = live.flushAll()[1]
            assertEquals(listOf(0, 1, 0), ecu.written, "只寫使用者改的第 0 列")
            assertEquals(13L, ecu.value[0][0]); assertEquals(33L, ecu.value[1][0], "ECU 學到的值留著")
            assertEquals(LiveTuning.TableState.Synced, r)
            assertTrue(1 !in live.ecuOverrides(), "之後的即時寫入讀回一致：解除保護")
        } } finally { live.close(); coroutineContext.cancelChildren() }
    }

    /**
     * 複查發現 ECU 改成 77：背景同步把編輯器換成 77。ECU 接著又悄悄變成 88，使用者把 77 改成 50、停手前又改回 77
     * （跟快取一樣）：這是使用者的修改，照樣要送（送之前讀那一列，看到 88 就寫 77）。
     */
    @Test fun anEditEqualToTheCachedValueIsStillSent() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        var value = 10L; var writes = 0; var readsAfterWrite = 0
        val ecu = object : SdoPort {
            override suspend fun read(index: Int, sub: Int, block: Boolean): ByteArray {
                if (writes == 1 && readsAfterWrite++ == 1) value = 77
                return byteArrayOf(value.toByte())
            }
            override suspend fun write(index: Int, sub: Int, data: ByteArray) { writes++; value = data[0].toLong() and 0xff }
        }
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10_000, verifyMs = 50)
        try { withTimeout(30_000) {
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1); live.pending()
            assertEquals(LiveTuning.TableState.Synced, live.flushAll()[1])
            withTimeout(5_000) { while (t.rows(1)!![0][0] != 77L) delay(5) }
            value = 88 // 送之前 ECU 又改了
            t.setRaw(1, Cell(0, 0), 50); live.onEdited(1)
            t.setRaw(1, Cell(0, 0), 77); live.onEdited(1); live.pending()
            assertEquals(LiveTuning.TableState.Synced, live.flushAll()[1])
            assertEquals(2, writes, "使用者的修改有送")
            assertEquals(77L, value)
            assertTrue(1 !in live.ecuOverrides())
        } } finally { live.close(); coroutineContext.cancelChildren() }
    }

    /**
     * 同一列兩格：合併後送出 [12, 33]（33 是 ECU 學到的），讀回逾時。使用者接著只改第一格成 13：
     * 第二格使用者沒動，重試要用 ECU 現值 33，不能送編輯器的 20。
     */
    @Test fun aFailedReadBackDoesNotHandTheEcuCellsBackToTheEditor() = runBlocking<Unit> {
        val t = grid(2, listOf(listOf(10, 20)))
        val ecu = Grid(listOf(listOf(10, 20)))
        var failAt = -1
        ecu.onWrite = { n, _ -> if (n == 1) value[0][0] = 99 }
        ecu.onRead = { n, _ -> if (n == failAt) error("synthetic read-back timeout") }
        val live = LiveTuning(ecu, t, snapGrid(t, listOf(listOf(10, 20))), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(30_000) {
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1); live.pending()
            assertResynced(live.flushAll()[1])
            ecu.value[0][1] = 33 // ECU 自己學到的
            t.setRaw(1, Cell(0, 0), 12); live.onEdited(1); live.pending()
            failAt = ecu.reads + 2 // 先讀那一列、寫、讀回逾時
            assertTrue(live.flushAll()[1] is LiveTuning.TableState.Failed)
            assertEquals(listOf(12L, 33L), ecu.value[0].toList())
            t.setRaw(1, Cell(0, 0), 13); live.onEdited(1); live.pending()
            val r = live.flushAll()[1]
            assertEquals(listOf(13L, 33L), ecu.value[0].toList(), "第二格維持 ECU 的 33")
            assertEquals(LiveTuning.TableState.Synced, r, "送之前先背景同步，再照一般寫入送")
            assertEquals(listOf(13L, 33L), t.rows(1)!![0].toList(), "編輯器換成 ECU 的 33，使用者的 13 留著")
            assertTrue(1 !in live.ecuOverrides())
        } } finally { live.close(); coroutineContext.cancelChildren() }
    }

    /**
     * 保護中兩列都有使用者的修改：寫第 0 列讓韌體改了第 1 列使用者沒動的那一格（44）。
     * 第 1 列要在寫之前才讀，不能用一開始讀到的舊值把 44 蓋回 40。
     */
    @Test fun aRowIsReadRightBeforeItIsWrittenInAGuardedRewrite() = runBlocking<Unit> {
        val start = listOf(listOf(10L, 20L), listOf(30L, 40L))
        val t = grid(2, start)
        val ecu = Grid(start)
        ecu.onWrite = { n, sub -> if (n == 1) value[0][0] = 99; if (n == 2 && sub == 0) value[1][1] = 44 }
        val live = LiveTuning(ecu, t, snapGrid(t, start), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(30_000) {
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1); live.pending()
            assertResynced(live.flushAll()[1])
            t.setRaw(1, Cell(0, 0), 12); t.setRaw(1, Cell(1, 0), 31); live.onEdited(1); live.pending()
            val r = live.flushAll()[1]
            assertEquals(listOf(0, 0, 1), ecu.written)
            assertEquals(listOf(31L, 44L), ecu.value[1].toList(), "韌體改的 44 留著")
            assertEquals(LiveTuning.TableState.Synced, r, "讀回不同：當場背景同步")
            assertEquals(listOf(31L, 44L), t.rows(1)!![1].toList(), "編輯器換成韌體改的 44")
            assertEquals(listOf(31L, 44L), live.ecuOverrides().getValue(1)[1].toList(), "保護照舊")
        } } finally { live.close(); coroutineContext.cancelChildren() }
    }

    /** 保護中的表送之前先讀那一列就出錯（逾時、ECU 回 abort）：還沒寫，修改留著下次照送，也不能標成 ECU 拒絕寫入。 */
    @Test fun aFailedReadBeforeWritingKeepsTheEdit() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = Grid(listOf(listOf(10)))
        var failAt = -1; var abortAt = -1
        ecu.onWrite = { n, _ -> if (n == 1) value[0][0] = 99 }
        ecu.onRead = { n, sub ->
            if (n == failAt) error("synthetic timeout")
            if (n == abortAt) throw SdoAbortException(rx.protocol.Sdo.Abort(EcuSync.index(def), sub, 0x06010002L))
        }
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(30_000) {
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1); live.pending()
            assertResynced(live.flushAll()[1])
            t.setRaw(1, Cell(0, 0), 12); live.onEdited(1); live.pending()
            failAt = ecu.reads + 1
            assertTrue(live.flushAll()[1] is LiveTuning.TableState.Failed)
            abortAt = ecu.reads + 1
            val a = live.flushAll()[1]
            assertTrue(a is LiveTuning.TableState.Failed, "讀取被拒不算拒絕寫入：$a")
            assertTrue(live.writable(1))
            assertEquals(listOf(0), ecu.written)
            assertEquals(LiveTuning.TableState.Synced, live.flushAll()[1], "修改還在，照樣送")
            assertEquals(12L, ecu.value[0][0])
        } } finally { live.close(); coroutineContext.cancelChildren() }
    }

    /** 全寫被准入擋下：回報沒送（畫面提示），修改照一般寫入留著；全寫不留到之後（不會拿之後的內容當全寫送）。 */
    @Test fun aWriteAllRefusedAtTheBoundaryReportsNotSent() = runBlocking<Unit> {
        val start = listOf(listOf(10L), listOf(20L))
        val t = grid(1, start)
        val ecu = Grid(start)
        var refuse: String? = "background time is up"
        val live = LiveTuning(ecu, t, snapGrid(t, start), this, debounceMs = 10_000, verifyMs = 10_000, admit = { refuse })
        try { withTimeout(30_000) {
            t.setRaw(1, Cell(0, 0), 11)
            assertEquals(LiveTuning.TableState.Pending, live.writeTable(1), "全寫回報沒送")
            assertEquals(LiveTuning.TableState.Pending, live.states.value[1])
            assertTrue(ecu.written.isEmpty())
            assertTrue(live.writable(1), "全寫結束：表不再凍結")
            refuse = null
            assertEquals(LiveTuning.TableState.Synced, live.flushAll()[1])
            assertEquals(listOf(0), ecu.written, "修改照一般寫入送（全寫要再按一次）")
        } } finally { live.close(); coroutineContext.cancelChildren() }
    }

    /** 單格表：寫入第 1 次韌體不收（變 99）；[holdRead] 讓下一次讀停住，[failRead] 讓它出錯；[holdWrite] 讓第 [holdWriteAt] 次寫入停住。 */
    private class Scripted(var value: Long) : SdoPort {
        var writes = 0; var reads = 0
        var holdRead: CompletableDeferred<Unit>? = null; var readStarted = CompletableDeferred<Unit>(); var failRead = false
        var holdWriteAt = -1; val holdWrite = CompletableDeferred<Unit>(); val writeHeld = CompletableDeferred<Unit>()
        var learn: Long? = null
        override suspend fun read(index: Int, sub: Int, block: Boolean): ByteArray {
            reads++
            holdRead?.let { h -> holdRead = null; readStarted.complete(Unit); h.await(); if (failRead) { failRead = false; error("synthetic read timeout") } }
            return byteArrayOf(value.toByte())
        }
        override suspend fun write(index: Int, sub: Int, data: ByteArray) {
            writes++
            if (writes == holdWriteAt) { writeHeld.complete(Unit); holdWrite.await() }
            value = if (writes == 1) 99 else data[0].toLong() and 0xff
            learn?.let { value = it; learn = null }
        }
    }

    /**
     * 保護中的 12 送出前先讀那一格時停住；使用者改成 13，清除命令把 13 收起來。先讀逾時：不能把舊的 12 放回待送
     * （否則清除沒送、放回時 13 會被跳過）。清除沒送之後放回的是 13，接著送出的也是 13。
     */
    @Test fun aFailedPreReadDoesNotPutTheOldSnapshotOverAParkedNewerEdit() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = Scripted(10)
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(30_000) {
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1); live.pending()
            assertResynced(live.flushAll()[1])
            t.setRaw(1, Cell(0, 0), 12); live.onEdited(1); live.pending()
            val release = CompletableDeferred<Unit>()
            ecu.holdRead = release; ecu.failRead = true
            val first = async { live.flushAll() }
            withTimeout(5_000) { ecu.readStarted.await() }
            t.setRaw(1, Cell(0, 0), 13); live.onEdited(1)
            val clear = async {
                live.commandThenRead(listOf(1), settleMs = 1, retryDelayMs = 1, deliver = { _ -> "refused before sending" })
            }
            withTimeout(5_000) { while (1 !in live.held.value) delay(5) }
            release.complete(Unit)
            first.await()
            assertFalse(clear.await().sent)
            assertEquals(1, ecu.writes, "12 沒寫")
            assertEquals(LiveTuning.TableState.Synced, live.flushAll()[1])
            assertEquals(13L, ecu.value, "送的是較新的 13")
        } } finally { live.close(); coroutineContext.cancelChildren() }
    }

    /** 保護中兩列都有修改：第 0 列寫好之後，第 1 列寫之前的讀取被 ECU 回 abort：不能把整張表停用，修改留著下一次照送。 */
    @Test fun aReadAbortBeforeALaterRowIsNotAWriteRefusal() = runBlocking<Unit> {
        val start = listOf(listOf(10L), listOf(20L))
        val t = grid(1, start)
        val ecu = Grid(start)
        var abortAt = -1
        ecu.onWrite = { n, _ -> if (n == 1) value[0][0] = 99 }
        ecu.onRead = { n, sub -> if (n == abortAt) throw SdoAbortException(rx.protocol.Sdo.Abort(EcuSync.index(t.definition(1)!!), sub, 0x06010002L)) }
        val live = LiveTuning(ecu, t, snapGrid(t, start), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(30_000) {
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1); live.pending()
            assertResynced(live.flushAll()[1])
            t.setRaw(1, Cell(0, 0), 12); t.setRaw(1, Cell(1, 0), 21); live.onEdited(1); live.pending()
            abortAt = ecu.reads + 3 // 讀第 0 列、（寫）、讀回，再讀第 1 列
            val r = live.flushAll()[1]
            assertTrue(r is LiveTuning.TableState.Failed, "讀取被拒不算拒絕寫入：$r")
            assertTrue(live.writable(1))
            assertEquals(listOf(0, 0), ecu.written)
            assertEquals(LiveTuning.TableState.Synced, live.flushAll()[1], "修改還在，照樣送")
            assertEquals(listOf(12L, 21L), ecu.value.map { it[0] })
        } } finally { live.close(); coroutineContext.cancelChildren() }
    }

    /** 全寫因為別格原本就超出範圍被擋：這次全寫就結束了，之後只改合法的格子照一般寫入送。 */
    @Test fun aWriteAllStoppedByTheRangeCheckDoesNotStickToLaterEdits() = runBlocking<Unit> {
        val start = listOf(listOf(10L), listOf(200L))
        val t = grid(1, start, max = 50)
        val ecu = Grid(start)
        val live = LiveTuning(ecu, t, snapGrid(t, start), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(30_000) {
            live.writeTable(1)
            assertTrue(live.states.value[1] is LiveTuning.TableState.OutOfRange)
            t.setRaw(1, Cell(0, 0), 12); live.onEdited(1); live.pending()
            assertEquals(LiveTuning.TableState.Synced, live.flushAll()[1])
            assertEquals(listOf(12L, 200L), ecu.value.map { it[0] })
            assertEquals(listOf(0), ecu.written)
        } } finally { live.close(); coroutineContext.cancelChildren() }
    }

    /** 全寫排在一筆普通寫入後面：普通寫入結束不能清掉全寫；全寫送的是輪到它時的編輯器內容，排著的期間表凍結。 */
    @Test fun anEarlierWriteDoesNotEndAQueuedWriteAll() = runBlocking<Unit> {
        val start = listOf(listOf(10L), listOf(20L))
        val t = grid(1, start)
        val held = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val ecu = object : SdoPort {
            val value = longArrayOf(10, 20); val written = ArrayList<Int>()
            override suspend fun read(index: Int, sub: Int, block: Boolean) = byteArrayOf(value[sub].toByte())
            override suspend fun write(index: Int, sub: Int, data: ByteArray) {
                written += sub
                if (written.size == 1) { held.complete(Unit); release.await() }
                value[sub] = data[0].toLong() and 0xff
            }
        }
        var refuse: String? = null
        val live = LiveTuning(ecu, t, snapGrid(t, start), this, debounceMs = 10_000, verifyMs = 10_000, admit = { refuse })
        try { withTimeout(30_000) {
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1); live.pending()
            val first = async { live.flushAll() }
            withTimeout(5_000) { held.await() }
            t.setRaw(1, Cell(0, 0), 12)
            val all = async { live.writeTable(1) }
            delay(100)
            assertFalse(live.writable(1), "全寫排著：不收新的修改")
            release.complete(Unit)
            first.await()
            assertEquals(LiveTuning.TableState.Synced, all.await(), "普通寫入結束沒吃掉排著的全寫")
            assertEquals(listOf(0, 0, 1), ecu.written, "全寫：兩列都送")
            assertEquals(listOf(12L, 20L), ecu.value.toList())
            // 全寫輪到時不准寫：回報沒送
            t.setRaw(1, Cell(1, 0), 21)
            refuse = "background time is up"
            assertEquals(LiveTuning.TableState.Pending, live.writeTable(1))
            assertEquals(listOf(0, 0, 1), ecu.written)
        } } finally { live.close(); coroutineContext.cancelChildren() }
    }

    /**
     * 開始時編輯器跟 ECU 不同（還原後 ECU 又學了：編輯器 [10, 20]、ECU [10, 33]）。使用者整張複製成 [11, 33]：
     * 第 1 列從 20 改成 33 也是使用者的修改，ECU 之後學成 44 也要送 33。
     */
    @Test fun editsAreMeasuredAgainstTheEditorNotTheEcuSnapshot() = runBlocking<Unit> {
        val t = grid(1, listOf(listOf(10L), listOf(20L)))
        val ecu = Grid(listOf(listOf(10L), listOf(33L)))
        val live = LiveTuning(ecu, t, snapGrid(t, listOf(listOf(10L), listOf(33L))), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(30_000) {
            t.setRaw(1, Cell(0, 0), 11); t.setRaw(1, Cell(1, 0), 33); live.onEdited(1); live.pending()
            ecu.value[1][0] = 44
            assertEquals(LiveTuning.TableState.Synced, live.flushAll()[1])
            assertEquals(listOf(11L, 33L), ecu.value.map { it[0] })
        } } finally { live.close(); coroutineContext.cancelChildren() }
    }

    /** 全讀等 ECU 時又改了一格：全讀把編輯器換成讀到的值之後，讀的期間排進來的舊複本不能再寫進 ECU。 */
    @Test fun editsQueuedDuringAReadAllAreDroppedWhenItApplies() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = Scripted(10)
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 30, verifyMs = 10_000)
        try { withTimeout(30_000) {
            val release = CompletableDeferred<Unit>()
            ecu.holdRead = release
            val read = async { live.readTable(1) }
            withTimeout(5_000) { ecu.readStarted.await() }
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1)
            delay(50)
            ecu.value = 33
            release.complete(Unit)
            assertTrue(read.await().isSuccess)
            assertEquals(33L, t.rows(1)!![0][0])
            delay(200)
            live.flushAll()
            assertEquals(0, ecu.writes, "舊的 11 沒寫")
            assertEquals(33L, ecu.value)
            assertNull(live.states.value[1], "讀的期間排的舊複本丟掉了：不留待送、不誤標成讀回不同（${live.states.value[1]}）")
        } } finally { live.close(); coroutineContext.cancelChildren() }
    }

    /** 一般寫入（快取可信）：ECU 自己學了同一列另一格（33）。只改第一格時，送之前先讀那一列，不能用編輯器的 20 蓋掉 33。 */
    @Test fun anOrdinaryWriteKeepsALearnedCellInTheSameRow() = runBlocking<Unit> {
        val t = grid(2, listOf(listOf(10L, 20L)))
        val ecu = Grid(listOf(listOf(10L, 20L)))
        val live = LiveTuning(ecu, t, snapGrid(t, listOf(listOf(10L, 20L))), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(30_000) {
            ecu.value[0][1] = 33
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1); live.pending()
            val r = live.flushAll()[1]
            assertEquals(listOf(11L, 33L), ecu.value[0].toList())
            assertEquals(LiveTuning.TableState.Synced, r, "編輯器跟 ECU 不同：當場背景同步")
            assertEquals(listOf(11L, 33L), t.rows(1)!![0].toList(), "編輯器換成 ECU 學到的 33")
            assertEquals(listOf(11L, 33L), live.ecuOverrides().getValue(1)[0].toList())
        } } finally { live.close(); coroutineContext.cancelChildren() }
    }

    /**
     * 保護中的 12 讀回一致、但較新的 13 還在待送（保護補回）。使用者把 13 改回 12（跟快取一樣）：保護中不能直接當成已同步，
     * 要照樣送；這時 ECU 已經學成 88，送出去的是使用者的 12。
     */
    @Test fun anEditBackToTheCacheIsStillSentWhileGuarded() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = Scripted(10).apply { holdWriteAt = 2 }
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(30_000) {
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1); live.pending()
            assertResynced(live.flushAll()[1])
            t.setRaw(1, Cell(0, 0), 12); live.onEdited(1); live.pending()
            val second = async { live.flushAll() }
            withTimeout(5_000) { ecu.writeHeld.await() }
            t.setRaw(1, Cell(0, 0), 13); live.onEdited(1)
            ecu.holdWrite.complete(Unit)
            second.await()
            assertEquals(12L, ecu.value)
            assertTrue(1 in live.ecuOverrides(), "較新的 13 還沒送：保護補回")
            ecu.value = 88 // ECU 自己學了
            t.setRaw(1, Cell(0, 0), 12); live.onEdited(1)
            withTimeout(5_000) { while (live.states.value[1] != LiveTuning.TableState.Pending) delay(5) }
            assertEquals(LiveTuning.TableState.Synced, live.flushAll()[1])
            assertEquals(12L, ecu.value, "使用者的 12 有送")
        } } finally { live.close(); coroutineContext.cancelChildren() }
    }

    /** 畫面的執行緒一直改表（onEdited 開協程），同時內部排程也在開計時、複查：記協程的清單不能被同時改壞。 */
    @Test fun editsFromManyThreadsDoNotCorruptTheJobList() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10)
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 0, verifyMs = 0)
        try { withTimeout(60_000) {
            t.setRaw(1, Cell(0, 0), 11)
            val callers = (1..4).map { launch(Dispatchers.Default) { repeat(3_000) { live.onEdited(1) } } }
            callers.forEach { it.join() }
            live.flushAll()
        } } finally { live.close(); coroutineContext.cancelChildren() }
    }

    /** 差異確認選「把檔案寫進 ECU」：編輯器（檔案）跟 ECU 不同的格子都算使用者的修改，要真的送出。 */
    @Test fun writingTheFileOverTheEcuSendsTheDifferences() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        t.setRaw(1, Cell(0, 0), 11) // 檔案是 11
        val ecu = Grid(listOf(listOf(10L)))
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(30_000) {
            live.onEdited(1, overEcu = true); live.pending()
            assertEquals(LiveTuning.TableState.Synced, live.flushAll()[1])
            assertEquals(11L, ecu.value[0][0])
        } } finally { live.close(); coroutineContext.cancelChildren() }
    }

    /**
     * 一般寫入正在送 [11, 20] 時按全寫（同樣的內容）：一般寫入讀回一致不能把排著的全寫吃掉。
     * 全寫照樣兩列都送，送完就結束；之後 ECU 學了第 1 列、使用者只改第 0 列，不能變成整張覆寫。
     */
    @Test fun anEarlierWriteDoesNotSwallowAQueuedWriteAllOfTheSameContent() = runBlocking<Unit> {
        val start = listOf(listOf(10L), listOf(20L))
        val t = grid(1, start)
        val held = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val ecu = Grid(start)
        val hold = object : SdoPort {
            override suspend fun read(index: Int, sub: Int, block: Boolean) = ecu.read(index, sub, block)
            override suspend fun write(index: Int, sub: Int, data: ByteArray) {
                if (ecu.written.isEmpty()) { held.complete(Unit); release.await() }
                ecu.write(index, sub, data)
            }
        }
        val live = LiveTuning(hold, t, snapGrid(t, start), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(30_000) {
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1); live.pending()
            val first = async { live.flushAll() }
            withTimeout(5_000) { held.await() }
            val all = launch { live.writeTable(1) }
            delay(100)
            release.complete(Unit)
            first.await(); all.join()
            assertEquals(listOf(0, 0, 1), ecu.written, "全寫照樣兩列都送")
            ecu.value[1][0] = 33
            t.setRaw(1, Cell(0, 0), 12); live.onEdited(1); live.pending()
            live.flushAll()
            assertEquals(listOf(0, 0, 1, 0), ecu.written, "之後的一般編輯只送第 0 列")
            assertEquals(listOf(12L, 33L), ecu.value.map { it[0] })
        } } finally { live.close(); coroutineContext.cancelChildren() }
    }

    /**
     * 一般寫入兩列都有修改：第 0 列 ECU 上已經是那個值（跳過），寫第 1 列讓韌體改了第 0 列：最後要再讀一次，不能標成已同步；
     * 第 0 列的修改沒送出去、ECU 上又不是那個值，不算處理完，留著再送。
     */
    @Test fun anOrdinaryWriteRereadsSkippedRowsAtTheEnd() = runBlocking<Unit> {
        val start = listOf(listOf(10L), listOf(20L))
        val t = grid(1, start)
        val ecu = Grid(start).apply { onWrite = { _, sub -> if (sub == 1) value[0][0] = 98 } }
        val live = LiveTuning(ecu, t, snapGrid(t, start), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(30_000) {
            ecu.value[0][0] = 11
            t.setRaw(1, Cell(0, 0), 11); t.setRaw(1, Cell(1, 0), 21); live.onEdited(1); live.pending()
            val r = live.flushAll()[1]
            assertEquals(listOf(1), ecu.written, "第 0 列已經是 11，不寫")
            // 第 0 列的 11 沒送出去、最後讀回是 98：不算處理完。背景同步時使用者的 11 留在編輯器、照一般寫入再送
            assertEquals(LiveTuning.TableState.Pending, r, "第 0 列的 11 還沒送")
            assertEquals(listOf(11L, 21L), t.rows(1)!!.map { it[0] }, "編輯器保留使用者的 11")
            assertEquals(listOf(98L, 21L), live.ecuOverrides().getValue(1).map { it[0] }, "整包寫入改用 ECU 現值（還沒確認）")
            assertEquals(LiveTuning.TableState.Synced, live.flushAll()[1])
            assertEquals(listOf(1, 0), ecu.written, "接著送第 0 列")
            assertEquals(listOf(11L, 21L), ecu.value.map { it[0] })
        } } finally { live.close(); coroutineContext.cancelChildren() }
    }

    /** 編輯器跟 ECU 快取在沒改的列就不同（還原後 ECU 學了）：只改另一列也要整張比，不能標成已同步、讓整包寫入用編輯器的舊值。 */
    @Test fun anOrdinaryWriteComparesTheWholeTableWithTheCache() = runBlocking<Unit> {
        val t = grid(1, listOf(listOf(10L), listOf(20L)))
        val ecu = Grid(listOf(listOf(10L), listOf(33L)))
        val live = LiveTuning(ecu, t, snapGrid(t, listOf(listOf(10L), listOf(33L))), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(30_000) {
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1); live.pending()
            val r = live.flushAll()[1]
            assertEquals(listOf(0), ecu.written)
            assertEquals(LiveTuning.TableState.Synced, r, "跟編輯器不同：當場背景同步")
            assertEquals(listOf(11L, 33L), t.rows(1)!!.map { it[0] }, "編輯器換成 ECU 上的 33")
            assertEquals(listOf(11L, 33L), live.ecuOverrides().getValue(1).map { it[0] })
        } } finally { live.close(); coroutineContext.cancelChildren() }
    }

    /**
     * 編輯器 [10, 21]、快取 [10, 20]、ECU 第 1 列已學成 33。第 0 列的 11 正在送時，使用者把第 1 列改成 20（跟快取一樣）：
     * 這是使用者的修改，送完第 0 列之後要接著送，不能因為跟快取一樣就丟掉。
     */
    @Test fun aNewEditEqualToTheCacheIsNotDroppedWhenAnEarlierWriteFinishes() = runBlocking<Unit> {
        val t = grid(1, listOf(listOf(10L), listOf(21L)))
        val held = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val ecu = Grid(listOf(listOf(10L), listOf(33L)))
        val hold = object : SdoPort {
            override suspend fun read(index: Int, sub: Int, block: Boolean) = ecu.read(index, sub, block)
            override suspend fun write(index: Int, sub: Int, data: ByteArray) {
                if (ecu.written.isEmpty()) { held.complete(Unit); release.await() }
                ecu.write(index, sub, data)
            }
        }
        val live = LiveTuning(hold, t, snapGrid(t, listOf(listOf(10L), listOf(20L))), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(30_000) {
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1); live.pending()
            val first = async { live.flushAll() }
            withTimeout(5_000) { held.await() }
            t.setRaw(1, Cell(1, 0), 20); live.onEdited(1)
            delay(100)
            release.complete(Unit)
            first.await()
            live.flushAll()
            assertEquals(listOf(11L, 20L), ecu.value.map { it[0] }, "第 1 列的 20 有送")
        } } finally { live.close(); coroutineContext.cancelChildren() }
    }

    /** 全讀套進編輯器之後馬上又改了：這筆是套用之後的真實修改，要送。 */
    @Test fun anEditRightAfterTheReadAllAppliesIsKept() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = Grid(listOf(listOf(33L)))
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(30_000) {
            val r = live.readTable(1)
            assertTrue(r.isSuccess)
            assertEquals(33L, t.rows(1)!![0][0])
            assertTrue(r.getOrThrow().changed)
            t.setRaw(1, Cell(0, 0), 34); live.onEdited(1)
            live.pending()
            assertEquals(LiveTuning.TableState.Synced, live.flushAll()[1])
            assertEquals(34L, ecu.value[0][0])
        } } finally { live.close(); coroutineContext.cancelChildren() }
    }

    /** 全讀失敗（逾時）：之前待送的修改不能被清掉，之後照樣送。 */
    @Test fun aFailedReadAllKeepsThePendingEdit() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10)
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(30_000) {
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1); live.pending()
            ecu.readsFail = true
            // 讀取逾時：往外丟或回 failure 都算失敗
            assertTrue(runCatching { live.readTable(1).getOrThrow() }.isFailure)
            ecu.readsFail = false
            assertEquals(LiveTuning.TableState.Synced, live.flushAll()[1])
            assertEquals(11L, ecu.value)
        } } finally { live.close(); coroutineContext.cancelChildren() }
    }

    /** 全讀等 ECU 時改了、清除命令把它收起來；全讀先換掉編輯器，清除沒送：收起來的舊複本不能放回。 */
    @Test fun aParkedCopyInvalidatedByAReadAllIsNotPutBack() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = Scripted(10)
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(30_000) {
            val release = CompletableDeferred<Unit>()
            ecu.holdRead = release
            val read = async { live.readTable(1) }
            withTimeout(5_000) { ecu.readStarted.await() }
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1) // 排在全讀後面：全讀換進編輯器時作廢
            val clear = async { live.commandThenRead(listOf(1), settleMs = 1, retryDelayMs = 1, deliver = { _ -> "refused before sending" }) }
            withTimeout(5_000) { while (1 !in live.held.value) delay(5) }
            ecu.value = 33
            release.complete(Unit)
            assertTrue(read.await().isSuccess)
            assertFalse(clear.await().sent)
            assertEquals(33L, t.rows(1)!![0][0])
            assertFalse(live.hasUnsent(), "${live.states.value}")
            assertEquals(0, ecu.writes)
        } } finally { live.close(); coroutineContext.cancelChildren() }
    }

    /** 送的途中呼叫的人被取消（例如離開頁面）：寫入照樣整張做完（不留只寫一半的表），不用重送。 */
    @Test fun aCancelledCallerDoesNotAbortTheWrite() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10).apply { holdWrite = CompletableDeferred() }
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(30_000) {
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1); live.pending()
            val job = launch { live.flushAll() }
            withTimeout(5_000) { ecu.writeStarted.await() }
            job.cancel(); job.join()
            assertEquals(LiveTuning.TableState.Writing, live.states.value[1], "呼叫的人被取消，寫入照樣做")
            ecu.holdWrite!!.complete(Unit)
            live.flushAll() // 排在那筆寫入後面：回來時它已經做完
            assertEquals(LiveTuning.TableState.Synced, live.states.value[1])
            assertEquals(11L, ecu.value)
            assertEquals(1, ecu.writes)
        } } finally { live.close(); coroutineContext.cancelChildren() }
    }

    /**
     * 快取 [10, 20]（第 1 列其實已被 ECU 學成 33，快取不知道）。第 0 列的 11 正在送時，使用者把第 1 列改成 21 又改回 20：
     * 第 0 列讀回一致（整張跟快取一樣）也不能把這筆待送丟掉，使用者明確要的 20 要送。
     */
    @Test fun aPendingEditIsNotDroppedBecauseTheTableMatchesTheCache() = runBlocking<Unit> {
        val start = listOf(listOf(10L), listOf(20L))
        val t = grid(1, start)
        val held = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val ecu = Grid(listOf(listOf(10L), listOf(33L)))
        val hold = object : SdoPort {
            override suspend fun read(index: Int, sub: Int, block: Boolean) = ecu.read(index, sub, block)
            override suspend fun write(index: Int, sub: Int, data: ByteArray) {
                if (ecu.written.isEmpty()) { held.complete(Unit); release.await() }
                ecu.write(index, sub, data)
            }
        }
        val live = LiveTuning(hold, t, snapGrid(t, start), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(30_000) {
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1); live.pending()
            val first = async { live.flushAll() }
            withTimeout(5_000) { held.await() }
            t.setRaw(1, Cell(1, 0), 21); live.onEdited(1)
            t.setRaw(1, Cell(1, 0), 20); live.onEdited(1)
            delay(100)
            release.complete(Unit)
            first.await()
            live.flushAll()
            assertEquals(listOf(11L, 20L), ecu.value.map { it[0] }, "第 1 列的 20 有送")
        } } finally { live.close(); coroutineContext.cancelChildren() }
    }

    /** 兩格一列、讀取可以停在半路的端點：[holdNextRead] 之後的下一次讀取停住，等 [releaseRead]。 */
    private class Held2(a: Long, b: Long) : SdoPort {
        val value = longArrayOf(a, b)
        var writes = 0; var reads = 0
        var failReadAt = -1
        var holdAt = -1
        val readHeld = CompletableDeferred<Unit>(); val releaseRead = CompletableDeferred<Unit>()
        override suspend fun read(index: Int, sub: Int, block: Boolean): ByteArray {
            reads++
            if (reads == holdAt) { readHeld.complete(Unit); releaseRead.await() }
            if (reads == failReadAt) error("synthetic read-back timeout")
            return byteArrayOf(value[0].toByte(), value[1].toByte())
        }
        override suspend fun write(index: Int, sub: Int, data: ByteArray) { writes++; value[0] = data[0].toLong() and 0xff; value[1] = data[1].toLong() and 0xff }
    }

    /**
     * 打開不確定的表（讀回逾時）：背景整張重讀時使用者又改了第一格。換進編輯器時使用者這次的 12 留著，
     * 使用者沒動的第二格換成 ECU 學到的 33；之後送出的是 [12, 33]。讀的期間沒有顯示讀取中，表照樣能改。
     */
    @Test fun anEditDuringABackgroundReadIsKeptAndSent() = runBlocking<Unit> {
        val t = grid(2, listOf(listOf(10, 20)))
        val ecu = Held2(10, 20)
        val ed = Recording(t)
        val live = LiveTuning(ecu, t, snapGrid(t, listOf(listOf(10, 20))), this, debounceMs = 10_000, verifyMs = 10_000, editor = ed)
        try { withTimeout(30_000) {
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1); live.pending()
            ecu.failReadAt = ecu.reads + 2 // 先讀那一列、寫、讀回逾時
            assertTrue(live.flushAll()[1] is LiveTuning.TableState.Failed)
            ecu.value[1] = 33 // ECU 自己學到的
            ecu.holdAt = ecu.reads + 1
            live.prepare(1)
            withTimeout(5_000) { ecu.readHeld.await() }
            assertTrue(live.writable(1), "讀的期間照樣能改")
            assertTrue(live.states.value[1] is LiveTuning.TableState.Failed, "背景重讀不改狀態（沒有讀取中）")
            t.setRaw(1, Cell(0, 0), 12); live.onEdited(1) // 排著：背景重讀換進編輯器時要算進來
            ecu.releaseRead.complete(Unit)
            // 換進編輯器、改狀態是同一步（畫面的執行緒）；這裡在別的執行緒看，等狀態到了再看編輯器
            withTimeout(5_000) { while (live.states.value[1] != LiveTuning.TableState.Pending) delay(5) }
            assertEquals(listOf(12L, 33L), t.rows(1)!![0].toList(), "使用者的 12 留著、第二格換成 ECU 的 33")
            assertEquals(LiveTuning.TableState.Pending, live.states.value[1])
            assertEquals(listOf(1 to 1), ed.reverted)
            assertEquals(LiveTuning.TableState.Synced, live.flushAll()[1])
            assertEquals(listOf(12L, 33L), ecu.value.toList())
            assertEquals(2, ecu.writes)
            assertTrue(1 !in live.ecuOverrides())
        } } finally { live.close(); coroutineContext.cancelChildren() }
    }

    /**
     * 背景同步換進編輯器的前一刻，使用者在畫面上把第二格改成 25（那份複本還沒輪到排程，這裡還不知道）：
     * 換進去的內容要留著這一格（不被 ECU 學到的 33 蓋掉），舊複本到了排程上作廢，接著照一般寫入送出。
     */
    @Test fun anEditJustBeforeTheBackgroundApplyIsKept() = runBlocking<Unit> {
        val t = grid(2, listOf(listOf(10, 20)))
        val ecu = Held2(10, 20)
        var editFirst = false
        lateinit var live: LiveTuning
        val ed = object : LiveEditor {
            override suspend fun onUi(block: () -> Unit) {
                if (editFirst) { editFirst = false; t.setRaw(1, Cell(0, 1), 25); live.onEdited(1) }
                block()
            }
            override fun load(absId: Int, rows: List<LongArray>) = t.loadRows(absId, rows, undoable = true)
        }
        live = LiveTuning(ecu, t, snapGrid(t, listOf(listOf(10, 20))), this, debounceMs = 10_000, verifyMs = 10_000, editor = ed)
        try { withTimeout(30_000) {
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1); live.pending()
            ecu.failReadAt = ecu.reads + 2
            assertTrue(live.flushAll()[1] is LiveTuning.TableState.Failed)
            ecu.value[1] = 33
            editFirst = true
            live.prepare(1)
            withTimeout(5_000) { while (live.states.value[1] != LiveTuning.TableState.Pending) delay(5) }
            assertEquals(listOf(11L, 25L), t.rows(1)!![0].toList(), "使用者剛改的 25 留著")
            assertEquals(LiveTuning.TableState.Synced, live.flushAll()[1])
            assertEquals(listOf(11L, 25L), ecu.value.toList(), "送出的是使用者的 11 跟 25")
        } } finally { live.close(); coroutineContext.cancelChildren() }
    }

    /** ECU 沒收使用者的值（讀回 99）：當場背景同步，編輯器換成 99、提示 1 格；換進去時狀態還在送出中，沒有另外顯示讀取中。 */
    @Test fun aRejectedValueIsReplacedInTheEditorWithANotice() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = Grid(listOf(listOf(10))).apply { onWrite = { _, _ -> value[0][0] = 99 } }
        val ed = Recording(t)
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10_000, verifyMs = 10_000, editor = ed)
        ed.onLoad = { ed.states += live.states.value[1] }
        try { withTimeout(30_000) {
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1); live.pending()
            assertResynced(live.flushAll()[1])
            assertEquals(99L, t.rows(1)!![0][0])
            assertEquals(listOf(1 to 1), ed.reverted)
            assertEquals(listOf<LiveTuning.TableState?>(LiveTuning.TableState.Writing), ed.states.toList())
            assertEquals(99L, live.ecuOverrides().getValue(1)[0][0], "保護照舊")
            assertFalse(live.hasUnsent())
            assertEquals(listOf(0), ecu.written, "沒收的值不重送")
        } } finally { live.close(); coroutineContext.cancelChildren() }
    }

    /** 清除命令之後重讀失敗、表鎖著：之後打開這張表時背景重讀成功，編輯器整張換成 ECU 上的值、解鎖（鎖著時的改動不算）。 */
    @Test fun openingAHeldTableAfterAFailedRereadUnlocksIt() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10)
        val ed = Recording(t)
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 30, verifyMs = 10_000, editor = ed)
        try { withTimeout(30_000) {
            val r = live.commandThenRead(listOf(1), settleMs = 1, retryDelayMs = 1, command = { ecu.value = 0x80; ecu.readsFail = true; null })
            assertTrue(r.sent); assertFalse(r.ok)
            assertFalse(live.writable(1))
            t.setRaw(1, Cell(0, 0), 11) // 鎖著時編輯器的值不算
            ecu.readsFail = false
            live.prepare(1)
            withTimeout(5_000) { while (1 in live.held.value) delay(5) }
            assertTrue(live.writable(1))
            assertEquals(0x80L, t.rows(1)!![0][0])
            assertTrue(ed.reverted.isEmpty(), "命令後的重讀不算換回")
            assertEquals(LiveTuning.TableState.Synced, live.states.value[1])
            assertTrue(1 !in live.ecuOverrides())
            delay(100)
            assertEquals(0, ecu.writes)
        } } finally { live.close(); coroutineContext.cancelChildren() }
    }

    /** 快取可信的表（沒有不確定）打開時不重讀。 */
    @Test fun openingATrustedTableDoesNotRead() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = Held2(10, 0)
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10_000, verifyMs = 10_000)
        try {
            live.prepare(1); delay(100)
            assertEquals(0, ecu.reads)
        } finally { live.close(); coroutineContext.cancelChildren() }
    }

    // ---- 第 15 輪：一條通道（Sol 第 14 輪 blocker 1–7、should-fix 1） ----

    /***/
    private class Hooked(val t: Tune) : LiveEditor {
        var before: (() -> Unit)? = null
        val reverted = java.util.Collections.synchronizedList(ArrayList<Pair<Int, Int>>())
        override suspend fun onUi(block: () -> Unit) { before?.also { before = null }?.invoke(); block() }
        override fun load(absId: Int, rows: List<LongArray>): Boolean = t.loadRows(absId, rows, undoable = true)
        override fun reverted(absId: Int, cells: Int) { reverted += absId to cells }
    }

    /** 讓單列兩格的表變成不確定：改第一格、寫進去之後讀回逾時（修改留著）。 */
    private suspend fun uncertain2(t: Tune, ecu: Held2, live: LiveTuning, v: Long = 11) {
        t.setRaw(1, Cell(0, 0), v); live.onEdited(1); live.pending()
        ecu.failReadAt = ecu.reads + 2
        assertTrue(live.flushAll()[1] is LiveTuning.TableState.Failed)
    }

    /**
     * B1：背景同步正在讀表時按了清除（命令排著還沒送）：同步讀完不能搶在命令前面整張換掉編輯器、解鎖；
     * 讀的期間使用者的修改照收，命令沒送就放回待送，之後照樣送出。
     */
    @Test fun aClearQueuedDuringABackgroundReadDoesNotLetTheSyncUnlockFirst() = runBlocking<Unit> {
        val t = grid(2, listOf(listOf(10, 20)))
        val ecu = Held2(10, 20)
        val live = LiveTuning(ecu, t, snapGrid(t, listOf(listOf(10, 20))), this, debounceMs = 10_000, verifyMs = 10_000, editor = Recording(t))
        try { withTimeout(30_000) {
            uncertain2(t, ecu, live)
            ecu.holdAt = ecu.reads + 1
            live.prepare(1)
            withTimeout(5_000) { ecu.readHeld.await() }
            t.setRaw(1, Cell(0, 1), 21); live.onEdited(1)
            val clear = async { live.commandThenRead(listOf(1), settleMs = 1, retryDelayMs = 1, deliver = { _ -> "refused before sending" }) }
            withTimeout(5_000) { while (1 !in live.held.value) delay(5) }
            ecu.releaseRead.complete(Unit)
            assertFalse(clear.await().sent)
            assertEquals(listOf(11L, 21L), t.rows(1)!![0].toList(), "同步沒搶在命令前面換掉編輯器")
            assertTrue(live.writable(1))
            assertEquals(LiveTuning.TableState.Pending, live.states.value[1], "收起來的修改放回待送")
            assertEquals(LiveTuning.TableState.Synced, live.flushAll()[1])
            assertEquals(listOf(11L, 21L), ecu.value.toList())
        } } finally { live.close(); coroutineContext.cancelChildren() }
    }

    /** B2：全寫排在一筆讀回不同的普通寫入後面：普通寫入之後的背景同步不能吃掉全寫；全寫照樣每一列都送。 */
    @Test fun aWriteAllQueuedBehindAMismatchedWriteStillSendsEveryRow() = runBlocking<Unit> {
        val start = listOf(listOf(10L), listOf(20L))
        val t = grid(1, start)
        val entered = java.util.concurrent.CountDownLatch(1); val gate = java.util.concurrent.CountDownLatch(1)
        val ecu = Grid(start).apply { onWrite = { n, _ -> if (n == 1) { entered.countDown(); gate.await(); value[0][0] = 99 } } }
        val live = LiveTuning(ecu, t, snapGrid(t, start), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(30_000) {
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1); live.pending()
            val first = async { live.flushAll() }
            withContext(Dispatchers.IO) { assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS)) }
            t.setRaw(1, Cell(1, 0), 22)
            val all = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { live.writeTable(1) }
            gate.countDown()
            first.await()
            assertEquals(LiveTuning.TableState.Synced, all.await())
            assertEquals(listOf(0, 0, 1), ecu.written, "全寫兩列都送")
            assertEquals(listOf(99L, 22L), ecu.value.map { it[0] })
            assertEquals(listOf(99L, 22L), t.rows(1)!!.map { it[0] })
            assertFalse(live.hasUnsent(), "${live.states.value}")
        } } finally { gate.countDown(); live.close(); coroutineContext.cancelChildren() }
    }

    /** B3：寫入被 ECU 拒絕（abort）的表打開時不整張換掉：沒送的修改留在編輯器，不讀也不提示；整包寫入改用 ECU 現值。 */
    @Test fun openingARefusedTableDoesNotReplaceTheEditor() = runBlocking<Unit> {
        val start = listOf(listOf(10L), listOf(20L))
        val t = grid(1, start)
        val ecu = object : SdoPort {
            var reads = 0
            override suspend fun read(index: Int, sub: Int, block: Boolean): ByteArray { reads++; return byteArrayOf(start[sub][0].toByte()) }
            override suspend fun write(index: Int, sub: Int, data: ByteArray) { throw SdoAbortException(rx.protocol.Sdo.Abort(index, sub, 0x06010002L)) }
        }
        val ed = Recording(t)
        val live = LiveTuning(ecu, t, snapGrid(t, start), this, debounceMs = 10_000, verifyMs = 10_000, editor = ed)
        try { withTimeout(30_000) {
            t.setRaw(1, Cell(0, 0), 11); t.setRaw(1, Cell(1, 0), 21); live.onEdited(1); live.pending()
            assertTrue(live.flushAll()[1] is LiveTuning.TableState.Refused)
            val reads = ecu.reads
            live.prepare(1); delay(100)
            assertEquals(reads, ecu.reads, "被拒的表不重讀")
            assertEquals(listOf(11L, 21L), t.rows(1)!!.map { it[0] })
            assertEquals(0, ed.loads.get())
            assertEquals(listOf(10L, 20L), live.ecuOverrides().getValue(1).map { it[0] })
        } } finally { live.close(); coroutineContext.cancelChildren() }
    }

    /** B4：背景同步派到畫面執行緒的期間，使用者把第二格 20 → 21 → 20：改回原值也是使用者的修改，留著 20、不換成 ECU 的 33，之後送出。 */
    @Test fun anEditAndUndoWhileTheSyncWaitsForTheScreenIsKept() = runBlocking<Unit> {
        val t = grid(2, listOf(listOf(10, 20)))
        val ecu = Held2(10, 20)
        val ed = Hooked(t)
        val live = LiveTuning(ecu, t, snapGrid(t, listOf(listOf(10, 20))), this, debounceMs = 10_000, verifyMs = 10_000, editor = ed)
        try { withTimeout(30_000) {
            uncertain2(t, ecu, live)
            ecu.value[1] = 33
            ed.before = { t.setRaw(1, Cell(0, 1), 21); live.onEdited(1); t.setRaw(1, Cell(0, 1), 20); live.onEdited(1) }
            live.prepare(1)
            live.pending()
            assertEquals(listOf(11L, 20L), t.rows(1)!![0].toList(), "使用者改回的 20 留著")
            assertTrue(ed.reverted.isEmpty())
            assertEquals(LiveTuning.TableState.Synced, live.flushAll()[1])
            assertEquals(listOf(11L, 20L), ecu.value.toList(), "送出的是使用者的 20")
        } } finally { live.close(); coroutineContext.cancelChildren() }
    }

    /** B4：使用者要的值剛好等於背景同步讀到的值，讀後面的列時 ECU 又改了那格：修改不能在同步時消失，送之前逐列再讀、照樣寫。 */
    @Test fun anIntentEqualToTheSyncReadIsStillCheckedBeforeWriting() = runBlocking<Unit> {
        val start = listOf(listOf(10L), listOf(20L))
        val t = grid(1, start)
        val ecu = Grid(start)
        val live = LiveTuning(ecu, t, snapGrid(t, start), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(30_000) {
            t.setRaw(1, Cell(0, 0), 33); live.onEdited(1); live.pending()
            // 先讀（第 1 次）、寫、讀回（第 2 次）逾時：33 已經寫進去，修改留著、表不確定
            ecu.onRead = { n, _ -> if (n == 2) error("synthetic read-back timeout") }
            assertTrue(live.flushAll()[1] is LiveTuning.TableState.Failed)
            // 同步讀第 0 列（第 3 次）讀到 33；讀第 1 列（第 4 次）時 ECU 把第 0 列改成 44
            ecu.onRead = { n, _ -> if (n == 4) value[0][0] = 44 }
            assertEquals(LiveTuning.TableState.Synced, live.flushAll()[1])
            assertEquals(listOf(0, 0), ecu.written, "送之前讀到 44，照樣寫使用者的 33")
            assertEquals(listOf(33L, 20L), ecu.value.map { it[0] })
        } } finally { live.close(); coroutineContext.cancelChildren() }
    }

    /**
     * B5：保護中的表只改第 0 列，韌體因為這次寫入把第 1 列改成 44：保護不能只憑第 0 列讀回一致就解除，
     * 整張讀回、編輯器換成 [12, 44]，整包寫入改用 ECU 現值。之後整張讀回跟編輯器一致才解除。
     */
    @Test fun protectionIsReleasedOnlyWhenTheWholeTableMatchesTheEditor() = runBlocking<Unit> {
        val start = listOf(listOf(10L), listOf(20L))
        val t = grid(1, start)
        val ecu = Grid(start).apply { onWrite = { n, _ -> if (n == 1) value[0][0] = 99; if (n == 2) value[1][0] = 44 } }
        val live = LiveTuning(ecu, t, snapGrid(t, start), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(30_000) {
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1); live.pending()
            assertResynced(live.flushAll()[1])
            assertTrue(1 in live.ecuOverrides(), "ECU 沒收 11：保護")
            t.setRaw(1, Cell(0, 0), 12); live.onEdited(1); live.pending()
            live.flushAll()
            assertEquals(listOf(12L, 44L), t.rows(1)!!.map { it[0] }, "整張讀回：編輯器換成韌體改的 44")
            assertEquals(listOf(12L, 44L), live.ecuOverrides().getValue(1).map { it[0] }, "保護照舊，整包寫入用 ECU 現值")
            t.setRaw(1, Cell(0, 0), 13); live.onEdited(1); live.pending()
            assertEquals(LiveTuning.TableState.Synced, live.flushAll()[1])
            assertTrue(1 !in live.ecuOverrides(), "整張讀回跟編輯器一致：解除")
        } } finally { live.close(); coroutineContext.cancelChildren() }
    }

    /** B6：全讀換進編輯器之後呼叫的人被取消（離開那張表）：換進去的就算數，舊的待送不能在之後寫回。 */
    @Test fun aReadAllWhoseCallerIsCancelledStillCommits() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = Scripted(10)
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 50, verifyMs = 10_000)
        try { withTimeout(30_000) {
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1); live.pending()
            val release = CompletableDeferred<Unit>()
            ecu.holdRead = release
            val job = launch { live.readTable(1) }
            withTimeout(5_000) { ecu.readStarted.await() }
            ecu.value = 33
            job.cancel(); job.join()
            release.complete(Unit)
            withTimeout(5_000) { while (t.rows(1)!![0][0] != 33L) delay(5) }
            delay(200) // 超過停手時間
            live.flushAll()
            assertEquals(0, ecu.writes, "舊的 11 沒寫回")
            assertEquals(33L, ecu.value)
            assertFalse(live.hasUnsent(), "${live.states.value}")
        } } finally { live.close(); coroutineContext.cancelChildren() }
    }

    /** B7：背景同步讀完、派到畫面執行緒的期間連線換了（另一顆 ECU）：讀到的值不換進編輯器；之後也不再寫。 */
    @Test fun aConnectionChangeBeforeTheSyncAppliesKeepsTheEditor() = runBlocking<Unit> {
        val t = grid(2, listOf(listOf(10, 20)))
        val ecu = Held2(10, 20)
        val ed = Hooked(t)
        var gen = 7L
        val live = LiveTuning(ecu, t, snapGrid(t, listOf(listOf(10, 20))), this, debounceMs = 10_000, verifyMs = 10_000, editor = ed, connection = { gen })
        try { withTimeout(30_000) {
            uncertain2(t, ecu, live)
            ecu.value[1] = 33
            ed.before = { gen++ }
            val reads = ecu.reads
            live.prepare(1)
            withTimeout(5_000) { while (ed.before != null || ecu.reads == reads) delay(5) }
            delay(100)
            assertEquals(listOf(11L, 20L), t.rows(1)!![0].toList(), "換了連線：不套")
            assertTrue(live.states.value[1] is LiveTuning.TableState.Failed)
            val writes = ecu.writes
            assertTrue(live.flushAll()[1] is LiveTuning.TableState.Failed)
            assertEquals(writes, ecu.writes, "換了連線之後不寫")
        } } finally { live.close(); coroutineContext.cancelChildren() }
    }

    /** Should-fix：全寫 ECU 回了確認、但有格子沒照收：回報讀回不同（不說每一列都寫進去了），編輯器換成 ECU 上的值並提示。 */
    @Test fun aWriteAllTheEcuDidNotFullyTakeReportsTheMismatch() = runBlocking<Unit> {
        val start = listOf(listOf(10L), listOf(20L))
        val t = grid(1, start)
        val ecu = Grid(start).apply { onWrite = { _, sub -> if (sub == 1) value[1][0] = 20 } }
        val ed = Recording(t)
        val live = LiveTuning(ecu, t, snapGrid(t, start), this, debounceMs = 10_000, verifyMs = 10_000, editor = ed)
        try { withTimeout(30_000) {
            t.setRaw(1, Cell(1, 0), 21)
            assertEquals(LiveTuning.TableState.Mismatch(1, editorUpdated = true), live.writeTable(1))
            assertEquals(listOf(1 to 1), ed.reverted)
            assertEquals(listOf(10L, 20L), t.rows(1)!!.map { it[0] })
            assertTrue(1 in live.ecuOverrides())
        } } finally { live.close(); coroutineContext.cancelChildren() }
    }

    /**
     * 清除命令排著（還沒輪到）的時候停手計時到了：待送的修改不能在命令前面送、也不能丟掉——留給命令收起來，
     * 命令沒送就放回待送、之後照樣送。用另一張表的清除在換進編輯器時卡住處理迴圈，讓計時排在清除前面。
     */
    @Test fun aDebounceDueWhileAClearIsQueuedLeavesTheEditForTheClear() = runBlocking<Unit> {
        val t = twoTables(2); val ecu = Learner(2, fuel = 10, learn = 0)
        // 掛起（不是卡住執行緒）：處理迴圈停在這裡時，計時照樣會到
        val entered = CompletableDeferred<Unit>(); val gate = CompletableDeferred<Unit>()
        var gated = false
        val ed = object : LiveEditor {
            override suspend fun onUi(block: () -> Unit) { if (gated) { gated = false; entered.complete(Unit); gate.await() }; block() }
            override fun load(absId: Int, rows: List<LongArray>): Boolean = t.loadRows(absId, rows, undoable = true)
        }
        val live = LiveTuning(ecu, t, snap2(t, 2, 10, 0), this, debounceMs = 30, verifyMs = 10_000, editor = ed)
        try { withTimeout(30_000) {
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1); live.pending()
            gated = true
            val block = async { live.commandThenRead(listOf(2), settleMs = 0, retryDelayMs = 1, command = { null }) }
            withTimeout(5_000) { entered.await() }
            delay(150) // 停手計時到了，排在卡住的那件後面
            val clear = async { live.commandThenRead(listOf(1), settleMs = 1, retryDelayMs = 1, deliver = { _ -> "refused before sending" }) }
            withTimeout(5_000) { while (1 !in live.held.value) delay(5) }
            gate.complete(Unit)
            assertTrue(block.await().ok)
            assertFalse(clear.await().sent)
            assertTrue(ecu.log.none { it.startsWith("fuel=") }, "沒在命令前面送：${ecu.log}")
            assertEquals(LiveTuning.TableState.Pending, live.states.value[1], "修改放回待送")
            assertEquals(LiveTuning.TableState.Synced, live.flushAll()[1])
            assertEquals(11L, ecu.fuel)
        } } finally { gate.complete(Unit); live.close(); coroutineContext.cancelChildren() }
    }

    // ---- 第 16 輪（Sol 第 15 輪）----

    /** 全寫送到一半時畫面還是交來修改（App 該擋，擋漏了）：排在全寫後面、照一般修改送，不會被全寫讀回一致吃掉。 */
    @Test fun anEditArrivingDuringAWriteAllIsSentAfterIt() = runBlocking {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10).apply { holdWrite = CompletableDeferred() }
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 30, verifyMs = 10_000)
        try { withTimeout(10_000) {
            t.setRaw(1, Cell(0, 0), 11)
            val w = async { live.writeTable(1) }
            ecu.writeStarted.await()
            assertTrue(live.editLocked(1)); assertTrue(live.editLocked(null)); assertFalse(live.writable(1))
            t.setRaw(1, Cell(0, 0), 12); live.onEdited(1)
            ecu.holdWrite!!.complete(Unit)
            assertEquals(LiveTuning.TableState.Synced, w.await())
            while (ecu.value != 12L) delay(10)
            assertFalse(live.editLocked(1))
            while (live.states.value[1] != LiveTuning.TableState.Synced) delay(10)
            assertFalse(live.hasUnsent())
        } } finally { live.close() }
    }

    /** 清除排在一筆慢的寫入後面，頁面隨即離開：表一直鎖到命令做完，期間交來的修改不收；做完整張換成重讀的值。 */
    @Test fun leavingThePageBeforeAQueuedClearRunsKeepsTheTableLocked() = runBlocking {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10).apply { holdWrite = CompletableDeferred() }
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10, verifyMs = 10_000)
        try { withTimeout(10_000) {
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1)
            ecu.writeStarted.await()
            val page = launch { live.commandThenRead(listOf(1), settleMs = 1, retryDelayMs = 1, command = clearCommand(ecu)) }
            while (!live.editLocked(1)) delay(5)
            page.cancel(); page.join()
            assertTrue(live.editLocked(1)); assertFalse(live.writable(1))
            t.setRaw(1, Cell(0, 0), 12); live.onEdited(1)
            ecu.holdWrite!!.complete(Unit)
            while (live.editLocked(1)) delay(10)
            delay(100)
            assertEquals(0x80L, ecu.value)
            assertEquals(0x80L, t.rows(1)!![0][0])
            assertEquals(1, ecu.writes)
        } } finally { live.close() }
    }

    /** 清除確定沒送（不准寫）：收起來的修改放回、重新排停手計時——呼叫的頁面沒重交也照樣送。 */
    @Test fun anUndeliveredClearRequeuesTheParkedEditWithoutThePage() = runBlocking {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10)
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 200, verifyMs = 10_000)
        try { withTimeout(10_000) {
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1)
            val r = live.commandThenRead(listOf(1), settleMs = 1, retryDelayMs = 1, command = { throw WriteNotAdmittedException("synthetic: not allowed") })
            assertFalse(r.sent)
            assertFalse(live.editLocked(1))
            while (ecu.value != 11L) delay(10)
            assertEquals(1, ecu.writes)
        } } finally { live.close() }
    }

    /** 清除幀交給傳輸、ECU 還沒回話時被關掉（整包寫入先停即時調校）：算送出了，表標沒確定，整包寫入改用 ECU 現值。 */
    @Test fun closingAfterTheClearWasDeliveredButBeforeItsReplyMarksTablesUnconfirmed() = runBlocking {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10)
        val live = LiveTuning(ecu, t, snap(def, 10), this, verifyMs = 10_000)
        val delivered = CompletableDeferred<Unit>()
        val clear = async {
            live.commandThenRead(listOf(1), settleMs = 1, retryDelayMs = 1, deliver = { onDelivered ->
                onDelivered(); ecu.value = 0x80; delivered.complete(Unit); kotlinx.coroutines.awaitCancellation()
            })
        }
        withTimeout(5_000) { delivered.await() }
        live.close()
        val r = withTimeout(5_000) { clear.await() }
        assertTrue(r.sent); assertFalse(r.ok)
        assertTrue(live.states.value[1] is LiveTuning.TableState.Failed)
        assertTrue(1 in live.ecuOverrides())
    }

    /** 還原（commit，ReX）：頁面離開也照樣把還原的值換進編輯器；還原途中交來的舊複本作廢，不把還原前的值寫回去。 */
    @Test fun aCommittedRestoreUpdatesTheEditorEvenIfThePageLeaves() = runBlocking {
        val t = tune(); val def = t.definition(1)!!
        t.setRaw(1, Cell(0, 0), 20)
        val ecu = OneCell(20).apply { holdWrite = CompletableDeferred() }
        val live = LiveTuning(ecu, t, snap(def, 20), this, debounceMs = 30, verifyMs = 10_000)
        try { withTimeout(10_000) {
            val page = launch { live.restore(mapOf(1 to listOf(longArrayOf(10))), commit = true) }
            ecu.writeStarted.await()
            page.cancel(); page.join()
            t.setRaw(1, Cell(0, 0), 21); live.onEdited(1)
            ecu.holdWrite!!.complete(Unit)
            while (t.rows(1)!![0][0] != 10L) delay(10)
            delay(150)
            assertEquals(10L, ecu.value)
            assertEquals(10L, t.rows(1)!![0][0])
        } } finally { live.close() }
    }

    // ---- 第 17 輪（Sol 第 16 輪）----

    /** 清除幀交出、韌體還沒處理（settleMs 內）就被關掉：close 等滿 settleMs 才回來，接著的預讀不會讀到清除前的值。 */
    @Test fun closingRightAfterTheClearWasDeliveredStillWaitsTheSettleTime() = runBlocking {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10)
        val live = LiveTuning(ecu, t, snap(def, 10), this, verifyMs = 10_000)
        val delivered = CompletableDeferred<Unit>()
        val clear = async {
            live.commandThenRead(listOf(1), settleMs = 300, retryDelayMs = 1, deliver = { onDelivered ->
                onDelivered(); delivered.complete(Unit); kotlinx.coroutines.awaitCancellation()
            })
        }
        withTimeout(5_000) { delivered.await() }
        // 「韌體」下一輪主迴圈（200 ms 後）才清
        val firmware = launch(Dispatchers.IO) { delay(200); ecu.value = 0x80 }
        live.close()
        assertEquals(0x80L, ecu.value, "close returned before the settle time")
        val r = withTimeout(5_000) { clear.await() }
        assertTrue(r.sent)
        assertTrue(1 in live.ecuOverrides())
        firmware.join()
    }

    /** 行內同步換進編輯器之後、通道回來之前，同表排進清除命令：待送留給命令；命令沒送就放回重排計時，照樣送出。 */
    @Test fun aClearQueuedDuringAnInlineResyncKeepsThePendingEdit() = runBlocking {
        val t = tune(); val def = t.definition(1)!!
        // 寫完之後的第一次讀回失敗：表變成不確定（寫了沒讀回），下一次送之前先行內同步
        val ecu = object : SdoPort {
            @Volatile var value = 10L
            @Volatile var failAfterWrite = true
            @Volatile var wrote = false
            override suspend fun read(index: Int, sub: Int, block: Boolean): ByteArray {
                if (wrote && failAfterWrite) { failAfterWrite = false; error("synthetic read-back failure") }
                return byteArrayOf(value.toByte())
            }
            override suspend fun write(index: Int, sub: Int, data: ByteArray) { value = data[0].toLong() and 0xFF; wrote = true }
        }
        val hook = java.util.concurrent.atomic.AtomicReference<(() -> Unit)?>(null)
        val ed = object : LiveEditor {
            override suspend fun onUi(block: () -> Unit) { block(); hook.getAndSet(null)?.invoke() }
            override fun load(absId: Int, rows: List<LongArray>): Boolean = t.loadRows(absId, rows, undoable = true)
        }
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 30, verifyMs = 10_000, editor = ed)
        try { withTimeout(10_000) {
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1)
            while (live.states.value[1] !is LiveTuning.TableState.Failed) delay(10)
            var clear: kotlinx.coroutines.Job? = null
            hook.set {
                clear = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                    live.commandThenRead(listOf(1), settleMs = 1, retryDelayMs = 1, command = { throw WriteNotAdmittedException("synthetic: not allowed") })
                }
            }
            t.setRaw(1, Cell(0, 0), 12); live.onEdited(1)
            while (clear == null) delay(5)
            clear!!.join()
            while (ecu.value != 12L) delay(10)
        } } finally { live.close() }
    }

    /** 命令自己逾時（deliver 裡的 withTimeout）：commandThenRead 照常回報，不會一直等到 Live 關閉。 */
    @Test fun aCommandsOwnTimeoutDoesNotHangTheCaller() = runBlocking {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10)
        val live = LiveTuning(ecu, t, snap(def, 10), this, verifyMs = 10_000)
        try {
            val notSent = withTimeout(3_000) {
                live.commandThenRead(listOf(1), settleMs = 1, retryDelayMs = 1, deliver = { _ -> withTimeout(50) { kotlinx.coroutines.awaitCancellation() } })
            }
            assertFalse(notSent.sent)
            assertFalse(live.editLocked(1))
            val sent = withTimeout(3_000) {
                live.commandThenRead(listOf(1), settleMs = 1, retryDelayMs = 1, deliver = { onDelivered ->
                    onDelivered(); ecu.value = 0x80; withTimeout(50) { kotlinx.coroutines.awaitCancellation() }
                })
            }
            assertTrue(sent.sent); assertNotNull(sent.command)
            assertEquals(listOf(1), sent.read)
            assertEquals(0x80L, t.rows(1)!![0][0])
            assertFalse(live.editLocked(1))
        } finally { live.close() }
    }

    /** 還原（commit）部分失敗、之後也重讀不到：編輯器不換成舊快取，表標沒確定、報告記失敗。 */
    @Test fun aCommittedRestoreThatCannotReReadLeavesTheTableUnconfirmed() = runBlocking {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(20)
        t.setRaw(1, Cell(0, 0), 20)
        val live = LiveTuning(ecu, t, snap(def, 20), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(10_000) {
            t.setRaw(1, Cell(0, 0), 25); live.onEdited(1)
            ecu.readsFail = true
            val report = live.restore(mapOf(1 to listOf(longArrayOf(10))), commit = true)
            assertFalse(report.ok)
            assertTrue(1 in report.failed)
            assertEquals(25L, t.rows(1)!![0][0], "editor must not be replaced by the stale cache")
            assertTrue(live.states.value[1] is LiveTuning.TableState.Failed)
            // 鎖到整張重讀為止：不能即時寫、不能全寫（不把還原前的值送回去）
            assertTrue(1 in live.held.value); assertFalse(live.writable(1)); assertTrue(live.editLocked(1))
            assertNull(live.writeTable(1))
            ecu.readsFail = false
            assertTrue(live.readTable(1).isSuccess)
            assertTrue(live.writable(1))
            assertEquals(ecu.value, t.rows(1)!![0][0])
        } } finally { live.close() }
    }

    /** 只還原一部分的表（原廠還原只寫跟原廠不同的）：範圍外排著的修改照舊送出。 */
    @Test fun aPartialRestoreKeepsPendingEditsOutsideItsScope() = runBlocking {
        val t = twoTables(2)
        val values = intArrayOf(0, 10, 1)
        val ecu = object : SdoPort {
            override suspend fun read(index: Int, sub: Int, block: Boolean): ByteArray = byteArrayOf(values[index - EcuSync.TABLE_BASE].toByte())
            override suspend fun write(index: Int, sub: Int, data: ByteArray) { values[index - EcuSync.TABLE_BASE] = data[0].toInt() and 0xFF }
        }
        val live = LiveTuning(ecu, t, snap2(t, 2, 10, 1), this, debounceMs = 300, verifyMs = 10_000)
        try { withTimeout(10_000) {
            t.setRaw(2, Cell(0, 0), 5); live.onEdited(2)
            values[1] = 30
            val report = live.restore(mapOf(1 to listOf(longArrayOf(10))), commit = true)
            assertTrue(report.ok, "${report.failed}")
            assertEquals(10, values[1])
            while (values[2] != 5) delay(10)
        } } finally { live.close() }
    }

    /** 排著、沒輪到就關掉的清除命令：關閉後不留鎖。 */
    @Test fun closingWithAQueuedClearLeavesNoHold() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10).apply { holdWrite = CompletableDeferred() }
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10, verifyMs = 10_000)
        t.setRaw(1, Cell(0, 0), 11); live.onEdited(1)
        withTimeout(5_000) { ecu.writeStarted.await() }
        val page = launch { live.commandThenRead(listOf(1), settleMs = 1, retryDelayMs = 1, command = clearCommand(ecu)) }
        withTimeout(5_000) { while (!live.editLocked(1)) delay(5) }
        page.cancel(); page.join()
        live.close()
        assertTrue(live.held.value.isEmpty())
        ecu.holdWrite!!.complete(Unit)
    }

    // ---- 第 18 輪（Sol 第 17 輪）----

    /** 存檔用的 settled：送完、在畫面的執行緒擷取；途中又交來修改就不擷取（回 null），之後再試就拿到含那筆修改的內容。 */
    @Test fun settledRefusesWhileAnEditIsStillQueued() = runBlocking {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10).apply { holdWrite = CompletableDeferred() }
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(10_000) {
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1)
            val first = async { live.settled { t.rows(1)!![0][0] } }
            ecu.writeStarted.await()
            t.setRaw(1, Cell(0, 0), 12); live.onEdited(1)
            ecu.holdWrite!!.complete(Unit)
            assertNull(first.await())
            assertEquals(12L, live.settled { t.rows(1)!![0][0] })
            assertEquals(12L, ecu.value)
        } } finally { live.close() }
    }

    /** 還原（commit）時 ECU 本來就是備份的值：還原前排著的修改被蓋掉，狀態結清成已同步，不會一直停在待送。 */
    @Test fun aCommittedRestoreSettlesTablesThatWereAlreadyTheBackup() = runBlocking {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10)
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(10_000) {
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1)
            while (live.states.value[1] != LiveTuning.TableState.Pending) delay(10)
            val report = live.restore(mapOf(1 to listOf(longArrayOf(10))), commit = true)
            assertTrue(report.ok, "${report.failed}")
            assertEquals(10L, t.rows(1)!![0][0])
            val st = live.states.value[1]
            assertTrue(st == null || st == LiveTuning.TableState.Synced, "$st")
            assertFalse(live.hasUnsent())
        } } finally { live.close() }
    }

    /** 父 scope 直接取消（沒叫 close）：交出去的命令照實報成已送。 */
    @Test fun cancellingTheParentScopeReportsADeliveredClearAsSent() = runBlocking {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10)
        val parent = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob())
        val live = LiveTuning(ecu, t, snap(def, 10), parent, verifyMs = 10_000)
        val delivered = CompletableDeferred<Unit>()
        val clear = async {
            live.commandThenRead(listOf(1), settleMs = 1, retryDelayMs = 1, deliver = { onDelivered ->
                // 被中斷後收尾慢一點（像傳輸層在清理）：呼叫端要等它，不能搶先回報「沒送」
                onDelivered(); delivered.complete(Unit)
                try { kotlinx.coroutines.awaitCancellation() } finally { withContext(kotlinx.coroutines.NonCancellable) { delay(200) } }
            })
        }
        withTimeout(5_000) { delivered.await() }
        parent.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
        val r = withTimeout(5_000) { clear.await() }
        assertTrue(r.sent)
        assertTrue(live.states.value[1] is LiveTuning.TableState.Failed)
    }

    // ---- 第 19 輪（Sol 第 18 輪）----

    /** 還原後鎖住的表：之後再還原一次、這次確認了整張，就解開（不必另外全讀）。 */
    @Test fun aLaterCommittedRestoreUnlocksATableLockedByAnEarlierOne() = runBlocking {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(20)
        t.setRaw(1, Cell(0, 0), 20)
        val live = LiveTuning(ecu, t, snap(def, 20), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(10_000) {
            ecu.readsFail = true
            assertFalse(live.restore(mapOf(1 to listOf(longArrayOf(10))), commit = true).ok)
            assertTrue(1 in live.held.value)
            ecu.readsFail = false
            val again = live.restore(mapOf(1 to listOf(longArrayOf(10))), commit = true)
            assertTrue(again.ok, "${again.failed}")
            assertFalse(1 in live.held.value)
            assertTrue(live.writable(1))
            assertEquals(10L, t.rows(1)!![0][0])
        } } finally { live.close() }
    }

    /** 開始時就讀不到的表（不在快照裡）還原失敗：不鎖（畫面也全讀不到它，鎖了解不開）。 */
    @Test fun aRestoreFailureOnATableNotInTheSnapshotDoesNotLockIt() = runBlocking {
        val t = twoTables(2)
        val ecu = object : SdoPort {
            override suspend fun read(index: Int, sub: Int, block: Boolean): ByteArray =
                if (index - EcuSync.TABLE_BASE == 2) error("synthetic: table 2 unreadable") else byteArrayOf(10)
            override suspend fun write(index: Int, sub: Int, data: ByteArray) {}
        }
        val snap = Snapshot(EcuIdentity(1, 1, 7, 1, "synthetic"), listOf(TableRead.Ok(t.definition(1)!!, listOf(longArrayOf(10)))))
        val live = LiveTuning(ecu, t, snap, this, verifyMs = 10_000)
        try { withTimeout(10_000) {
            val report = live.restore(mapOf(1 to listOf(longArrayOf(10)), 2 to listOf(longArrayOf(1))), commit = true)
            assertTrue(2 in report.failed)
            assertFalse(2 in live.held.value)
            assertTrue(live.held.value.isEmpty())
        } } finally { live.close() }
    }

    /** 正常的 settle 已經等完、重讀時才被關掉：不再多等一整段 settle。 */
    @Test fun closingDuringTheReReadDoesNotWaitTheSettleAgain() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10).apply { holdRead = CompletableDeferred() }
        val live = LiveTuning(ecu, t, snap(def, 10), this, verifyMs = 10_000)
        val clear = async { live.commandThenRead(listOf(1), settleMs = 300, retryDelayMs = 1, command = clearCommand(ecu)) }
        withTimeout(5_000) { ecu.readStarted.await() }
        val took = kotlin.time.measureTime { live.close() }
        assertTrue(took.inWholeMilliseconds < 250, "close took $took")
        val r = withTimeout(5_000) { clear.await() }
        assertTrue(r.sent)
        ecu.holdRead!!.complete(Unit)
    }

    // ---- 第 20 輪（Sol 第 19 輪）----

    /** confirmed：待送的修改先送（不被重讀蓋掉），再整張重讀、最後擷取；擷取的內容是送完、重讀之後的。 */
    @Test fun confirmedSendsPendingEditsBeforeTheReRead() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10)
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(10_000) {
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1)
            val r = live.confirmed(listOf(1)) { t.rows(1)!![0][0] }
            assertEquals(11L, assertIs<LiveTuning.Confirmed.Ok<Long>>(r).value)
            assertEquals(11L, ecu.value)
        } } finally { live.close() }
    }

    /** confirmed：重讀不到就不擷取，回哪幾張沒確認。 */
    @Test fun confirmedReportsTablesItCannotReRead() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10)
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(10_000) {
            ecu.readsFail = true
            var ran = false
            val r = live.confirmed(listOf(1)) { ran = true }
            assertEquals(listOf(1), assertIs<LiveTuning.Confirmed.Unconfirmed>(r).ids)
            assertFalse(ran)
        } } finally { live.close() }
    }

    /** 直接寫 ECU 的操作（儀表鈕）：排在通道上，做完整張重讀換進編輯器；重讀不到就鎖著（不讓改舊畫面），存檔前要重讀得到才算確認、解開。 */
    @Test fun anExternalWriteReReadsTheTableIntoTheEditor() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10)
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(10_000) {
            live.externalWrite(listOf(1)) { ecu.value = 1 }
            assertEquals(1L, t.rows(1)!![0][0])
            assertEquals(1L, live.ecuRows(1)!![0][0])
            ecu.readsFail = true
            live.externalWrite(listOf(1)) { ecu.value = 0 }
            assertTrue(1 in live.held.value)
            assertTrue(live.confirmed(listOf(1)) { Unit } is LiveTuning.Confirmed.Unconfirmed)
            ecu.readsFail = false
            assertTrue(live.confirmed(listOf(1)) { Unit } is LiveTuning.Confirmed.Ok)
            assertEquals(0L, t.rows(1)!![0][0])
            assertFalse(1 in live.held.value)
        } } finally { live.close() }
    }

    /** 開始時沒讀到的學習開關：還原途中讀到了也不會變成可寫，編輯器也不換。 */
    @Test fun aLearningSwitchReadOnlyDuringRestoreStaysUnwritable() = runBlocking<Unit> {
        val t = twoTables(14)
        val ecu = Learner(14, fuel = 10, learn = 1)
        val snap = Snapshot(EcuIdentity(1, 1, 7, 1, "synthetic"), listOf(TableRead.Ok(t.definition(1)!!, listOf(longArrayOf(10)))))
        val live = LiveTuning(ecu, t, snap, this, verifyMs = 10_000)
        try { withTimeout(10_000) {
            val before = t.rows(14)!![0][0]
            live.restore(mapOf(1 to listOf(longArrayOf(10))), learning = Learning.tables(EcuPlatform.MINI_X), commit = true)
            assertFalse(live.writable(14))
            assertEquals(before, t.rows(14)!![0][0])
            assertFalse(14 in live.held.value)
        } } finally { live.close() }
    }

    // ---- 第 21 輪（Sol 第 20 輪）----

    /** confirmed 重讀途中畫面又改了那張表：不蓋掉那筆修改，整件回 Busy；修改之後照常送出。 */
    @Test fun confirmedDoesNotOverwriteAnEditMadeDuringItsReRead() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10).apply { holdRead = CompletableDeferred() }
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 30, verifyMs = 10_000)
        try { withTimeout(10_000) {
            val r = async { live.confirmed(listOf(1)) { t.rows(1)!![0][0] } }
            ecu.readStarted.await()
            t.setRaw(1, Cell(0, 0), 12); live.onEdited(1)
            ecu.holdRead!!.complete(Unit)
            assertEquals(LiveTuning.Confirmed.Busy, r.await())
            assertEquals(12L, t.rows(1)!![0][0])
            while (ecu.value != 12L) delay(10)
        } } finally { live.close() }
    }

    /** 直寫之前那張表還有送不出去的修改：不做直寫（回失敗），修改留著。 */
    @Test fun anExternalWriteRefusesWhileTheTableHasUnsentChanges() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10)
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(10_000) {
            ecu.readsFail = true
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1)
            var ran = false
            assertFailsWith<IllegalStateException> { live.externalWrite(listOf(1)) { ran = true } }
            assertFalse(ran)
            assertEquals(11L, t.rows(1)!![0][0])
            assertTrue(live.hasUnsent())
            // 沒做直寫：不留鎖
            assertFalse(1 in live.held.value)
            assertTrue(live.writable(1))
        } } finally { live.close() }
    }

    /** 直寫從輪到它到重讀換進編輯器都鎖著：畫面不給改（交來的修改不收），做完解開、編輯器是 ECU 上的值。 */
    @Test fun anExternalWriteLocksTheTableUntilItsReRead() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10)
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 30, verifyMs = 10_000)
        try { withTimeout(10_000) {
            ecu.holdRead = CompletableDeferred()
            val w = async { live.externalWrite(listOf(1)) { ecu.value = 1 } }
            ecu.readStarted.await()
            assertTrue(live.editLocked(1))
            assertFalse(live.writable(1))
            ecu.holdRead!!.complete(Unit)
            w.await()
            assertEquals(1L, t.rows(1)!![0][0])
            assertFalse(live.editLocked(1))
            assertTrue(live.writable(1))
        } } finally { live.close() }
    }

    // ---- 第 21 輪（Sol 第 20 輪 B3～B5、SF）----

    /** 寫入 ECU 收下但 ACK 遺失、之後又讀不到：confirmed 不拿寫前快取跑 block，回報沒確認（原廠規劃不會算成「跟原廠一樣」）。 */
    @Test fun confirmedReportsATableWhoseWriteWasNotConfirmed() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10).apply { loseAck = true }
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(10_000) {
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1)
            live.flushAll()
            assertEquals(11L, ecu.value)
            assertEquals(10L, live.ecuRows(1)!![0][0])
            ecu.readsFail = true
            var ran = false
            val r = live.confirmed(emptyList()) { ran = true; live.ecuRows(1)!![0][0] }
            assertTrue(r is LiveTuning.Confirmed.Unconfirmed, r.toString())
            assertEquals(listOf(1), (r as LiveTuning.Confirmed.Unconfirmed).ids)
            assertFalse(ran)
        } } finally { live.close() }
    }

    /** 同上，但之後讀得到：confirmed 先把那張表同步、送完，block 看到的快取是 ECU 現值。 */
    @Test fun confirmedSyncsATableWhoseWriteWasNotConfirmed() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10).apply { loseAck = true }
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(10_000) {
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1)
            live.flushAll()
            val r = live.confirmed(emptyList()) { live.ecuRows(1)!![0][0] }
            assertTrue(r is LiveTuning.Confirmed.Ok, r.toString())
            assertEquals(11L, (r as LiveTuning.Confirmed.Ok).value)
            assertEquals(11L, t.rows(1)!![0][0])
        } } finally { live.close() }
    }

    /** confirmedRestore：計畫在通道上重算後不一樣（回 null）就什麼都不寫；一樣才寫、換進編輯器。 */
    @Test fun confirmedRestoreWritesNothingWhenThePlanChanged() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10)
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(10_000) {
            val none = live.confirmedRestore(emptyList()) { null }
            assertTrue(none is LiveTuning.Confirmed.Ok && none.value == null, none.toString())
            assertEquals(0, ecu.writes)
            val r = live.confirmedRestore(emptyList()) { mapOf(1 to listOf(longArrayOf(5))) }
            val rep = (r as LiveTuning.Confirmed.Ok).value!!
            assertTrue(rep.ok, rep.failed.toString())
            assertEquals(listOf(1), rep.restored)
            assertEquals(5L, ecu.value)
            assertEquals(5L, t.rows(1)!![0][0])
        } } finally { live.close() }
    }

    /** confirmedRestore 的計畫是在確認（重讀不確定的表）之後才算：看到的是 ECU 現值，不是寫前快取。 */
    @Test fun confirmedRestorePlansFromConfirmedValues() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10).apply { loseAck = true }
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(10_000) {
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1)
            live.flushAll()
            var seen = -1L
            val r = live.confirmedRestore(emptyList()) { seen = live.ecuRows(1)!![0][0]; null }
            assertTrue(r is LiveTuning.Confirmed.Ok, r.toString())
            assertEquals(11L, seen)
        } } finally { live.close() }
    }

    /** 儀表直寫排隊期間換了連線：不跑 block（不送到另一條連線），回失敗。 */
    @Test fun anExternalWriteRefusesAfterTheConnectionChanged() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10)
        var gen = 1L
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10_000, verifyMs = 10_000, connection = { gen })
        try { withTimeout(10_000) {
            gen = 2L
            var ran = false
            assertFailsWith<IllegalStateException> { live.externalWrite(listOf(1)) { ran = true } }
            assertFalse(ran)
            assertEquals(0, ecu.writes)
        } } finally { live.close() }
    }

    /** 存檔的 asFile：那幾張表照原檔（範本）寫，編輯器後來換進去的值不寫出去。 */
    @Test fun toXmlKeepsFileValuesForAsFileTables() {
        val t = tune()
        fun cell(x: String) = x.substringAfter("absid=\"1\">").substringBefore("</Table>").trim().trimEnd(',')
        t.setRaw(1, Cell(0, 0), 12)
        assertEquals("12", cell(t.toXml()))
        assertEquals("10", cell(t.toXml(asFile = setOf(1))))
    }

    // ---- 第 22 輪（Sol 第 21 輪）----

    /** 直寫之後的重讀失敗：表維持鎖著（舊畫面不給改），背景自動重讀，讀到換進編輯器才解開。 */
    @Test fun anExternalWriteKeepsTheTableLockedUntilABackgroundReReadSucceeds() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10)
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 50, verifyMs = 10_000, rereadRetryMs = 20, rereadRetryMaxMs = 40)
        try { withTimeout(10_000) {
            ecu.readsFail = true
            live.externalWrite(listOf(1)) { ecu.value = 1 }
            assertTrue(1 in live.held.value)
            assertFalse(live.writable(1))
            assertEquals(10L, t.rows(1)!![0][0])
            // 讀不到的期間一直鎖著（背景重試好幾次）
            delay(200)
            assertTrue(1 in live.held.value)
            ecu.readsFail = false
            while (1 in live.held.value) delay(5)
            assertEquals(1L, t.rows(1)!![0][0])
            assertEquals(1L, live.ecuRows(1)!![0][0])
            assertTrue(live.writable(1))
            assertFalse(live.hasUnsent())
        } } finally { live.close() }
    }

    /** 定時更新（[LiveTuning.refresh]）：還沒送的修改不被 ECU 的值蓋掉，之後照常送出（全讀才整張換）。 */
    @Test fun aTimedRefreshKeepsAnUnsentEdit() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10)
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(10_000) {
            t.setRaw(1, Cell(0, 0), 12); live.onEdited(1)
            assertNull(live.refresh(1))
            assertEquals(12L, t.rows(1)!![0][0])
            assertTrue(live.hasUnsent())
            live.flushAll()
            assertEquals(12L, ecu.value)
        } } finally { live.close() }
    }

    /** 確認的最後一張換進編輯器之後、回到通道之前換了連線：整件不算確認（block 不跑）。 */
    @Test fun confirmedIsUnconfirmedWhenTheConnectionChangesAfterTheLastReRead() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10)
        var gen = 1L
        var armed = false
        val editor = object : LiveEditor {
            override suspend fun onUi(block: () -> Unit) { block(); if (armed) { armed = false; gen = 2L } }
            override fun load(absId: Int, rows: List<LongArray>): Boolean = t.loadRows(absId, rows, undoable = true)
        }
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10_000, verifyMs = 10_000, editor = editor, connection = { gen })
        try { withTimeout(10_000) {
            ecu.value = 11
            armed = true
            var ran = false
            val r = live.confirmed(listOf(1)) { ran = true }
            assertTrue(r is LiveTuning.Confirmed.Unconfirmed, r.toString())
            assertFalse(ran)
        } } finally { live.close() }
    }

    /** confirmedRestore：確認之後、開始還原之前畫面又改了要還原的表——不開始（回 Busy），修改不被還原蓋掉、照常送出。 */
    @Test fun confirmedRestoreIsBusyWhenATargetIsEditedAfterTheConfirmation() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10)
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 30, verifyMs = 10_000)
        try { withTimeout(10_000) {
            val r = live.confirmedRestore(emptyList()) {
                t.setRaw(1, Cell(0, 0), 12); live.onEdited(1)
                mapOf(1 to listOf(longArrayOf(5)))
            }
            assertEquals(LiveTuning.Confirmed.Busy, r)
            assertEquals(12L, t.rows(1)!![0][0])
            while (ecu.value != 12L) delay(10)
        } } finally { live.close() }
    }

    /** 計畫裡一律交給還原確認的表（學習改的油表）：規劃時跟原廠一樣、之後 ECU 又改了，還原時重讀比對、照樣寫回原廠值。 */
    @Test fun confirmedRestoreRewritesAnAlwaysCheckedTableTheEcuChangedAfterThePlan() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10)
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(10_000) {
            val r = live.confirmedRestore(emptyList()) { mapOf(1 to listOf(longArrayOf(10))).also { ecu.value = 13 } }
            val rep = (r as LiveTuning.Confirmed.Ok).value!!
            assertTrue(rep.ok, rep.failed.toString())
            assertEquals(listOf(1), rep.restored)
            assertEquals(10L, ecu.value)
            assertEquals(10L, t.rows(1)!![0][0])
        } } finally { live.close() }
    }

    // ---- 第 23 輪（Sol 第 22 輪）----

    /** 直寫之後沒重讀成功：鎖著的表不能全寫（不把編輯器的舊值整張寫回）；背景重讀解開之後，全寫送的是 ECU 現值。 */
    @Test fun aFullWriteIsRefusedWhileADirectWriteReReadIsPending() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10)
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10_000, verifyMs = 10_000, rereadRetryMs = 20, rereadRetryMaxMs = 40)
        try { withTimeout(10_000) {
            ecu.readsFail = true
            live.externalWrite(listOf(1)) { ecu.value = 1 }
            assertEquals(10L, t.rows(1)!![0][0])
            val writes = ecu.writes
            assertNull(live.writeTable(1))
            assertEquals(writes, ecu.writes)
            assertEquals(1L, ecu.value)
            ecu.readsFail = false
            while (1 in live.held.value) delay(5)
            assertEquals(LiveTuning.TableState.Synced, live.writeTable(1))
            assertEquals(1L, ecu.value)
            assertEquals(1L, t.rows(1)!![0][0])
        } } finally { live.close() }
    }

    /** confirmed：確認做完、切到畫面的執行緒擷取之前換了連線——不擷取，整批沒確認。 */
    @Test fun confirmedIsUnconfirmedWhenTheConnectionChangesBeforeTheCapture() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10)
        var gen = 1L
        var armed = false
        val editor = object : LiveEditor {
            override suspend fun onUi(block: () -> Unit) { if (armed) { armed = false; gen = 2L }; block() }
            override fun load(absId: Int, rows: List<LongArray>): Boolean = t.loadRows(absId, rows, undoable = true)
        }
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10_000, verifyMs = 10_000, editor = editor, connection = { gen })
        try { withTimeout(10_000) {
            armed = true
            var ran = false
            val r = live.confirmed(emptyList()) { ran = true }
            assertTrue(r is LiveTuning.Confirmed.Unconfirmed, r.toString())
            assertFalse(ran)
        } } finally { live.close() }
    }

    /** 被拒的表：定時更新照樣讀、換成 ECU 上的值（唯讀），狀態維持被拒。 */
    @Test fun aTimedRefreshUpdatesARefusedTable() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10).apply { refuseWrites = true }
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(10_000) {
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1)
            live.flushAll()
            assertTrue(live.states.value[1] is LiveTuning.TableState.Refused)
            ecu.value = 14
            assertNull(live.refresh(1))
            assertEquals(14L, t.rows(1)!![0][0])
            assertTrue(live.states.value[1] is LiveTuning.TableState.Refused)
        } } finally { live.close() }
    }

    /** 原廠還原：範圍確定後鎖到還原做完（畫面不給改），做完解開。 */
    @Test fun confirmedRestoreLocksItsTablesUntilItEnds() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10)
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(10_000) {
            ecu.holdRead = CompletableDeferred()
            val r = async { live.confirmedRestore(emptyList()) { mapOf(1 to listOf(longArrayOf(5))) } }
            ecu.readStarted.await()
            assertTrue(live.editLocked(1))
            assertFalse(live.writable(1))
            ecu.holdRead!!.complete(Unit)
            val rep = (r.await() as LiveTuning.Confirmed.Ok).value!!
            assertTrue(rep.ok, rep.failed.toString())
            assertFalse(live.editLocked(1))
            assertTrue(live.writable(1))
        } } finally { live.close() }
    }

    /** 還原：寫過、被拒的表先讀，ECU 上已經是目標值就不送（不會多送一筆必被拒的寫入、讓還原報失敗）。 */
    @Test fun aRestoreReadsARefusedTableBeforeRewritingIt() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10).apply { refuseWrites = true }
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(10_000) {
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1)
            live.flushAll()
            assertTrue(live.states.value[1] is LiveTuning.TableState.Refused)
            val rep = live.restore(mapOf(1 to listOf(longArrayOf(10))))
            assertTrue(rep.ok, rep.failed.toString())
            assertEquals(listOf(1), rep.unchanged)
        } } finally { live.close() }
    }

    // ---- 第 26 輪（撤掉位元意圖，改成直寫期間與重讀失敗後鎖表）----

    /** #1230 案例：EB 直寫開了 bit 0、重讀失敗——鎖著不給在舊畫面改；背景重讀換成 0x01 之後，使用者開 bit 3 送出 0x09。 */
    @Test fun aBitEditAfterAFailedReReadSeesTheBitTheEcuSet() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(0)
        val live = LiveTuning(ecu, t, snap(def, 0), this, debounceMs = 10_000, verifyMs = 10_000, rereadRetryMs = 20, rereadRetryMaxMs = 40)
        try { withTimeout(10_000) {
            t.setRaw(1, Cell(0, 0), 0)
            ecu.readsFail = true
            live.externalWrite(listOf(1)) { ecu.value = ecu.value or 1 }
            // 畫面照規矩先查（[LiveTuning.editLocked]）：鎖著，不改
            assertTrue(live.editLocked(1))
            ecu.readsFail = false
            while (live.editLocked(1)) delay(5)
            assertEquals(0x01L, t.rows(1)!![0][0])
            t.setRaw(1, Cell(0, 0), t.rows(1)!![0][0] or 0x08); live.onEdited(1)
            live.flushAll()
            assertEquals(0x09L, ecu.value)
            assertEquals(0x09L, t.rows(1)!![0][0])
            assertEquals(LiveTuning.TableState.Synced, live.states.value[1] ?: LiveTuning.TableState.Synced)
        } } finally { live.close() }
    }

    /**
     * 鎖著等重讀的表重讀到了：世代、ECU 快取都換好之後才解鎖。先解鎖的話，別的執行緒看到「沒鎖」就改、交來的修改
     * 會被接著的換世代當成舊複本丟掉（[aBitEditAfterAFailedReReadSeesTheBitTheEcuSet] 在機器忙的時候偶爾送不出 0x09 就是這樣）。
     */
    @Test fun aLockedTableIsUnlockedOnlyAfterItsStateIsSwapped() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(0)
        var live: LiveTuning? = null
        // 解鎖前一刻（作廢復原紀錄與解鎖是同一個函式）看到的：ECU 快取、是否還鎖著
        val seen = java.util.concurrent.CopyOnWriteArrayList<Pair<Long?, Boolean>>()
        val direct = LiveEditor.direct(t)
        val editor = object : LiveEditor {
            override suspend fun onUi(block: () -> Unit) = direct.onUi(block)
            override fun load(absId: Int, rows: List<LongArray>) = direct.load(absId, rows)
            override fun externallyChanged(absId: Int) {
                seen += live!!.ecuRows(absId)?.get(0)?.get(0) to live!!.editLocked(absId)
                direct.externallyChanged(absId)
            }
        }
        live = LiveTuning(ecu, t, snap(def, 0), this, debounceMs = 10_000, verifyMs = 10_000, editor = editor, rereadRetryMs = 20, rereadRetryMaxMs = 40)
        try { withTimeout(10_000) {
            t.setRaw(1, Cell(0, 0), 0)
            ecu.readsFail = true
            live.externalWrite(listOf(1)) { ecu.value = ecu.value or 1 }
            assertTrue(live.editLocked(1))
            ecu.readsFail = false
            while (live.editLocked(1)) delay(5)
            assertEquals(listOf<Pair<Long?, Boolean>>(0x01L to true), seen.toList())
        } } finally { live.close() }
    }

    /** 直寫之前還在停手計時的修改：直寫之前先送，直寫照 ECU 當時的值改，兩個都在（0x08 → 0x09）。 */
    @Test fun anEditWaitingForTheDebounceIsSentBeforeADirectWrite() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(0)
        val live = LiveTuning(ecu, t, snap(def, 0), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(10_000) {
            t.setRaw(1, Cell(0, 0), 0)
            t.setRaw(1, Cell(0, 0), 0x08); live.onEdited(1)
            live.externalWrite(listOf(1)) { ecu.value = ecu.value or 1 }
            assertEquals(0x09L, ecu.value)
            assertEquals(0x09L, t.rows(1)!![0][0])
            assertFalse(live.hasUnsent())
        } } finally { live.close() }
    }

    /** 鎖之前畫面剛交來、還排在通道裡直寫後面的修改：上鎖時收進來、直寫之前先送，不被直寫後的重讀蓋掉。 */
    @Test fun anEditQueuedJustBeforeTheLockIsSentBeforeTheDirectWrite() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(0)
        var live: LiveTuning? = null
        var armed = false
        val editor = object : LiveEditor {
            override suspend fun onUi(block: () -> Unit) {
                // 畫面在上鎖前一刻改了值（這時直寫已經在通道上做，這筆排在它後面）
                if (armed) { armed = false; t.setRaw(1, Cell(0, 0), 0x08); live!!.onEdited(1) }
                block()
            }
            override fun load(absId: Int, rows: List<LongArray>): Boolean = t.loadRows(absId, rows, undoable = true)
        }
        live = LiveTuning(ecu, t, snap(def, 0), this, debounceMs = 10_000, verifyMs = 10_000, editor = editor)
        try { withTimeout(10_000) {
            t.setRaw(1, Cell(0, 0), 0)
            armed = true
            live.externalWrite(listOf(1)) { ecu.value = ecu.value or 1 }
            assertEquals(0x09L, ecu.value)
            assertEquals(0x09L, t.rows(1)!![0][0])
            // 通道裡那份換了世代作廢：不會再送一次、把值改回 0x08
            live.flushAll()
            assertEquals(0x09L, ecu.value)
            assertFalse(live.hasUnsent())
        } } finally { live.close() }
    }

    /** 清除命令之後重讀失敗：鎖著，背景自動重讀成功就解開（不必等使用者按全讀）。 */
    @Test fun aCommandWhoseReReadFailedIsUnlockedByABackgroundReRead() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10)
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10_000, verifyMs = 10_000, rereadRetryMs = 20, rereadRetryMaxMs = 40)
        try { withTimeout(10_000) {
            val r = live.commandThenRead(listOf(1), settleMs = 1, attempts = 1, retryDelayMs = 1, command = { ecu.value = 0x80; ecu.readsFail = true; null })
            assertTrue(r.failed.isNotEmpty())
            assertTrue(1 in live.held.value)
            ecu.readsFail = false
            while (1 in live.held.value) delay(5)
            assertEquals(0x80L, t.rows(1)!![0][0])
            assertTrue(live.writable(1))
        } } finally { live.close() }
    }

    /** 背景重讀在連線換了之後就停：不把另一條連線讀到的值換進編輯器，表維持鎖著。 */
    @Test fun aBackgroundReReadStopsWhenTheConnectionChanges() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10)
        var gen = 1L
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10_000, verifyMs = 10_000, connection = { gen }, rereadRetryMs = 20, rereadRetryMaxMs = 40)
        try { withTimeout(10_000) {
            ecu.readsFail = true
            live.externalWrite(listOf(1)) { ecu.value = 1 }
            assertTrue(1 in live.held.value)
            gen = 2L
            ecu.readsFail = false
            delay(300)
            assertTrue(1 in live.held.value)
            assertEquals(10L, t.rows(1)!![0][0])
        } } finally { live.close() }
    }

    // ---- 第 27 輪（Sol 第 26 輪）----

    /** B1：直寫後的重讀把 0x09 換進編輯器，這張表之前的復原紀錄作廢——復原不能把 0x08 整格送回去、關掉 EB。 */
    @Test fun anUndoAfterADirectWriteCannotSendTheOldCellBack() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(0)
        val live = LiveTuning(ecu, t, snap(def, 0), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(10_000) {
            t.setRaw(1, Cell(0, 0), 0)
            t.setRaw(1, Cell(0, 0), 0x08); live.onEdited(1)
            live.flushAll()
            assertEquals(0x08L, ecu.value)
            assertTrue(t.canUndo)
            live.externalWrite(listOf(1)) { ecu.value = ecu.value or 1 }
            assertEquals(0x09L, t.rows(1)!![0][0])
            // 這張表沒有可復原的了（別的路改之前的整張內容都作廢）
            assertFalse(t.canUndo, "undo stack still has ${t.undoTarget}")
            assertNull(t.undo())
            live.flushAll()
            assertEquals(0x09L, ecu.value)
        } } finally { live.close() }
    }

    /** [Tune.forgetUndo]：只作廢那張表的紀錄，內容不動。 */
    @Test fun forgettingUndoKeepsTheContent() {
        val t = tune()
        t.setRaw(1, Cell(0, 0), 3)
        t.setRaw(1, Cell(0, 0), 4)
        assertEquals(1, t.undoTarget)
        t.forgetUndo(2)
        assertEquals(1, t.undoTarget)
        t.forgetUndo(1)
        assertNull(t.undoTarget)
        assertEquals(4L, t.rows(1)!![0][0])
    }

    /** B1：清除命令後的重讀（ECU 自己改了表）一樣作廢之前的復原紀錄。 */
    @Test fun aCommandReReadForgetsTheTablesUndo() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10)
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(10_000) {
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1)
            live.flushAll()
            assertTrue(t.canUndo)
            val r = live.commandThenRead(listOf(1), settleMs = 1, attempts = 1, retryDelayMs = 1, command = { ecu.value = 0; null })
            assertTrue(r.ok, r.failed.toString())
            assertEquals(0L, t.rows(1)!![0][0])
            assertFalse(t.canUndo)
        } } finally { live.close() }
    }

    /** 使用者自己按的全讀照舊可以復原（XTune 也是）。 */
    @Test fun aUserReadStaysUndoable() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10)
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(10_000) {
            t.setRaw(1, Cell(0, 0), 12)
            assertTrue(live.readTable(1).isSuccess)
            assertEquals(10L, t.rows(1)!![0][0])
            assertEquals(1, t.undo())
            assertEquals(12L, t.rows(1)!![0][0])
        } } finally { live.close() }
    }

    /** B3：直寫前送出的修改被 ECU 拒絕：不做直寫、丟例外，狀態留著被拒。 */
    @Test fun aDirectWriteIsNotSentWhenThePendingEditIsRefused() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(0)
        val live = LiveTuning(ecu, t, snap(def, 0), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(10_000) {
            t.setRaw(1, Cell(0, 0), 0x08); live.onEdited(1)
            ecu.refuseWrites = true
            var ran = false
            val e = runCatching { live.externalWrite(listOf(1)) { ran = true; ecu.value = ecu.value or 1 } }.exceptionOrNull()
            assertNotNull(e)
            assertFalse(ran)
            assertEquals(0L, ecu.value)
            assertTrue(live.states.value[1] is LiveTuning.TableState.Refused)
            assertFalse(1 in live.held.value)
        } } finally { live.close() }
    }

    /** B3：直寫前送出的修改 ECU 回了 ACK 卻沒照收（讀回不同）：不做直寫、丟例外，不回報成功。 */
    @Test fun aDirectWriteIsNotSentWhenThePendingEditWasNotTaken() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(0)
        val live = LiveTuning(ecu, t, snap(def, 0), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(10_000) {
            t.setRaw(1, Cell(0, 0), 0x08); live.onEdited(1)
            ecu.ignoreWrites = true
            var ran = false
            val e = runCatching { live.externalWrite(listOf(1)) { ran = true; ecu.value = ecu.value or 1 } }.exceptionOrNull()
            assertNotNull(e)
            assertFalse(ran)
            assertEquals(0L, ecu.value)
            assertFalse(1 in live.held.value)
        } } finally { live.close() }
    }

    /** B5：寫回備份（換進編輯器）從輪到它鎖到做完：途中畫面不給改，做完才解開。 */
    @Test fun aCommittedRestoreLocksItsTablesUntilItEnds() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(12)
        val live = LiveTuning(ecu, t, snap(def, 12), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(10_000) {
            ecu.holdRead = CompletableDeferred()
            val r = async { live.restore(mapOf(1 to listOf(longArrayOf(10))), commit = true) }
            ecu.readStarted.await()
            assertTrue(live.editLocked(1))
            assertFalse(live.writable(1))
            ecu.holdRead!!.complete(Unit)
            val rep = r.await()
            assertTrue(rep.ok, rep.failed.toString())
            assertEquals(10L, ecu.value)
            assertEquals(10L, t.rows(1)!![0][0])
            assertFalse(live.editLocked(1))
        } } finally { live.close() }
    }

    /** SF：背景重讀碰到讀取自己逾時（丟 CancellationException，工作還活著）：照樣再排，讀到就解開，不會永遠鎖著。 */
    @Test fun aBackgroundReReadSurvivesAReadTimeoutCancellation() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10)
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10_000, verifyMs = 10_000, rereadRetryMs = 20, rereadRetryMaxMs = 40)
        try { withTimeout(10_000) {
            ecu.readsFail = true
            live.externalWrite(listOf(1)) { ecu.value = 1 }
            assertTrue(1 in live.held.value)
            ecu.cancelReads = 2
            ecu.readsFail = false
            while (1 in live.held.value) delay(5)
            assertEquals(0, ecu.cancelReads)
            assertEquals(1L, t.rows(1)!![0][0])
            assertTrue(live.writable(1))
        } } finally { live.close() }
    }

    // ---- 第 28 輪（Sol 第 27 輪；入口盤點後把規則收進共用的地方）----

    /** 單格開關表（值 0～255）的合成調校檔：互斥測試用。 */
    private fun switches(values: Map<Int, Long>, omit: Set<Int> = emptySet()): Tune {
        fun tab(id: Int) = """<Tab name="T$id" absid="$id"><Tinf>$id,0,0,1,0,0,0,0,255,0,1,1,0,_,_,Others,0,_,_,_,_,_,_,_,_,_,_,_,_,_,_,_,_</Tinf><Ver c_version="7" status="En"/></Tab>"""
        val defs = Definitions.parse("<ECUControlFile><Parameters>${values.keys.joinToString("") { tab(it) }}</Parameters></ECUControlFile>")
        // [omit]：定義檔有、調校檔沒帶內容的表
        val file = TuneFile.parse("""<AMC_File><MAP_Type>AMX</MAP_Type><V_Code>1</V_Code><C_Code>7</C_Code><A_Code>1</A_Code><Table_ID>00_00_10_01</Table_ID><LastSaveTime/><CarNote/><IO_Config/><TableValue>${values.entries.filter { it.key !in omit }.joinToString("") { (id, v) -> """<Table name="T$id" absid="$id">$v</Table>""" }}</TableValue></AMC_File>""")
        return Tune(defs, ScaleData("t", emptyMap()), file)
    }

    /** 幾張單格表的記憶體 ECU：記下每一次寫入（"表=值"）；[bothOn] 記下 AT（14）、寬域（1059）、窄域閉迴路（60）有沒有兩個同時開著過。 */
    private class Bank(values: Map<Int, Long>) : SdoPort {
        val v = java.util.concurrent.ConcurrentHashMap(values)
        val log = java.util.Collections.synchronizedList(ArrayList<String>())
        /** 寫入被 ECU 拒絕的表。 */
        var refuse = emptySet<Int>()
        /** 回 ACK 但不收的表。 */
        var stuck = emptySet<Int>()
        var failRead = emptySet<Int>()
        @Volatile var bothOn = false
        /** 自動調校（14 或 [proAt]）跟怠速音效（表 42 的 bit2／bit4、[idle] 那幾張獨立開關）同時開著過。 */
        @Volatile var atWithIdleSound = false
        var proAt: Int? = null
        var idle = emptyList<Int>()
        /** 讀這張表時 ECU 回 abort（例如「物件不存在」）。 */
        var aborts = emptyMap<Int, rx.protocol.Sdo.Abort>()
        /** 這張表被寫成 0 之後，第一次讀回還是 0，下一次讀之前 ECU 自己把它改回 1（韌體把關掉的功能開回來）。 */
        var revive: Int? = null
        private var reviveIn = -1
        /** 讀這張表時停住，直到 [gate] 完成；[gateReached] 在停住時完成。 */
        var gateId: Int? = null
        var gate: CompletableDeferred<Unit>? = null
        val gateReached = CompletableDeferred<Unit>()
        /** （跟著的表, 來源表）：跟著的那張讀起來就是來源表的值，直接寫它 ECU 回 ACK 但不生效（Super XX 的 14 跟著 1500）。 */
        var follow: Pair<Int, Int>? = null
        /** 這張表寫完之後的第一次讀取逾時（ECU 收了、回了 ACK，接著那一次讀回沒等到），再下一次讀正常。 */
        var readTimesOutAfterWrite: Int? = null
        private var timeoutArmed = false
        /** 這張表寫完之後就再也讀不到（之後每一次讀取都失敗）。 */
        var unreadableAfterWrite: Int? = null
        /** 這張表的寫入慢一拍才生效：寫完第一次讀回還是舊值，再下一次讀才是新值。 */
        var lazy: Int? = null
        private var lazyIn = -1
        private var lazyValue = 0L
        /** 寫這張表時，交給連線之後、寫入幀交付之前停住（像排在連線的鎖後面），直到 [writeGate] 完成；[writeGateReached] 在停住時完成。 */
        var writeGateId: Int? = null
        var writeGate: CompletableDeferred<Unit>? = null
        val writeGateReached = CompletableDeferred<Unit>()
        override suspend fun read(index: Int, sub: Int, block: Boolean): ByteArray {
            val id = index - EcuSync.TABLE_BASE
            if (id == gateId) { gateReached.complete(Unit); gate?.await() }
            check(id !in failRead) { "synthetic read failure $id" }
            aborts[id]?.let { throw SdoAbortException(it) }
            if (id == revive && reviveIn >= 0) { if (reviveIn == 0) { v[id] = 1; reviveIn = -1; note() } else reviveIn-- }
            if (id == lazy && lazyIn >= 0) { if (lazyIn == 0) { v[id] = lazyValue; lazyIn = -1; note() } else lazyIn-- }
            if (id == readTimesOutAfterWrite && timeoutArmed) { timeoutArmed = false; throw rx.protocol.IOException("synthetic read-back timeout") }
            follow?.takeIf { it.first == id }?.let { return byteArrayOf(v.getValue(it.second).toByte()) }
            return byteArrayOf(v.getValue(id).toByte())
        }
        override suspend fun write(index: Int, sub: Int, data: ByteArray) {
            val id = index - EcuSync.TABLE_BASE
            if (id in refuse) throw SdoAbortException(rx.protocol.Sdo.Abort(index, sub, 0x06010002L))
            val x = data[0].toLong() and 0xFF
            log += "$id=$x"
            if (id == follow?.first) return
            if (id == lazy) { lazyValue = x; lazyIn = 1; return }
            if (id == readTimesOutAfterWrite) timeoutArmed = true
            if (id == unreadableAfterWrite) failRead = failRead + id
            if (id !in stuck) v[id] = x
            if (id == revive && x == 0L) reviveIn = 1
            note()
        }
        override suspend fun write(index: Int, sub: Int, data: ByteArray, beforeFirstFrame: () -> Unit) {
            if (index - EcuSync.TABLE_BASE == writeGateId) { writeGateReached.complete(Unit); writeGate?.await() }
            beforeFirstFrame(); write(index, sub, data)
        }
        private fun note() {
            if (listOf(14, 1059, 60).count { v[it] == 1L } > 1) bothOn = true
            // 跟著別張表的 14 看來源表的值
            val at14 = follow?.takeIf { it.first == 14 }?.let { v[it.second] } ?: v[14]
            val at = at14 == 1L || proAt?.let { v[it] == 1L } == true
            val sound = ((v[42] ?: 0L) and Interlocks.IDLE_SOUND) != 0L || idle.any { (v[it] ?: 0L) != 0L }
            if (at && sound) atWithIdleSound = true
        }
    }

    /** 快照只有調校檔帶了內容的表（沒帶的不會被讀）。 */
    private fun snapBank(t: Tune, b: Bank, unreadable: Set<Int> = emptySet()) = Snapshot(EcuIdentity(1, 1, 7, 1, "synthetic"),
        b.v.keys.sorted().filter { t.rows(it) != null }.map { id -> if (id in unreadable) TableRead.Failed(t.definition(id)!!, "synthetic") else TableRead.Ok(t.definition(id)!!, listOf(longArrayOf(b.v.getValue(id)))) })

    private fun bankLive(t: Tune, b: Bank, scope: kotlinx.coroutines.CoroutineScope, unreadable: Set<Int> = emptySet(), editor: LiveEditor = LiveEditor.direct(t),
                         platform: EcuPlatform = EcuPlatform.MINI_X) =
        LiveTuning(b, t, snapBank(t, b, unreadable), scope, debounceMs = 10_000, verifyMs = 10_000, editor = editor, interlocks = Interlocks.of(platform))

    /**
     * B3（同類入口）：互斥在寫進 ECU 的那一刻做，不看修改從哪個畫面來。表格編輯器直接把 AT（14）改成 1：
     * 先把 ECU 上開著的寬域閉迴路（1059）關掉、表 42 清掉 bit2／bit4（bit0 留著），讀回確認，才寫 14；本來就關著的 60 不寫。
     */
    @Test fun turningAtOnFromAnyEditorTurnsTheConflictsOffFirst() = runBlocking<Unit> {
        val v = mapOf(14 to 0L, 1059 to 1L, 60 to 0L, 42 to 0x15L)
        val t = switches(v); val ecu = Bank(v)
        val live = bankLive(t, ecu, this)
        try { withTimeout(10_000) {
            t.setRaw(14, Cell(0, 0), 1); live.onEdited(14)
            assertEquals(LiveTuning.TableState.Synced, live.flushAll()[14])
            assertEquals(listOf("1059=0", "42=1", "14=1"), ecu.log.toList())
            assertFalse(ecu.bothOn)
            // 編輯器跟著 ECU
            assertEquals(0L, t.rows(1059)!![0][0])
            assertEquals(0x01L, t.rows(42)!![0][0])
            assertEquals(1L, t.rows(14)!![0][0])
            assertFalse(live.hasUnsent())
            assertTrue(live.held.value.isEmpty())
        } } finally { live.close() }
    }

    /** B2：衝突的功能看的是 ECU 現值，不是編輯器或畫面上的狀態。ECU 上的 1059 被別的路開了（編輯器還是 0）：開 AT 照樣先關它。 */
    @Test fun theInterlockReadsTheEcuNotTheEditor() = runBlocking<Unit> {
        val v = mapOf(14 to 0L, 1059 to 0L, 60 to 0L, 42 to 0L)
        val t = switches(v); val ecu = Bank(v)
        val live = bankLive(t, ecu, this)
        try { withTimeout(10_000) {
            ecu.v[1059] = 1
            t.setRaw(14, Cell(0, 0), 1)
            assertEquals(LiveTuning.TableState.Synced, live.writeTable(14))
            assertEquals(listOf("1059=0", "14=1"), ecu.log.toList())
            assertFalse(ecu.bothOn)
            assertEquals(0L, t.rows(1059)!![0][0])
        } } finally { live.close() }
    }

    /** 衝突的功能關不掉（ECU 拒絕、回 ACK 卻還開著）：這一個不寫，標成失敗、原因以 [LiveTuning.INTERLOCK] 開頭。 */
    @Test fun aConflictThatCannotBeTurnedOffKeepsTheSwitchOff() = runBlocking<Unit> {
        for (mode in listOf("refuse", "stuck")) {
            val v = mapOf(14 to 0L, 1059 to 1L, 60 to 0L, 42 to 0L)
            val t = switches(v); val ecu = Bank(v)
            if (mode == "refuse") ecu.refuse = setOf(1059) else ecu.stuck = setOf(1059)
            val live = bankLive(t, ecu, this)
            try { withTimeout(10_000) {
                t.setRaw(14, Cell(0, 0), 1)
                val st = live.writeTable(14)
                assertIs<LiveTuning.TableState.Failed>(st, mode)
                assertTrue(st.reason.startsWith(LiveTuning.INTERLOCK), st.reason)
                assertEquals(0L, ecu.v[14], mode)
                assertFalse(ecu.log.any { it.startsWith("14=") }, "$mode ${ecu.log}")
                assertFalse(ecu.bothOn)
                // 整包寫入不會換一條路把它開起來：這張表改用 ECU 現值
                assertEquals(0L, live.ecuOverrides().getValue(14)[0][0])
            } } finally { live.close() }
        }
    }

    /** 調校檔裡有、這次連線讀不到的衝突表：確認不了它關著，不開，也不寫任何表。 */
    @Test fun anUnreadableConflictBlocksTheSwitch() = runBlocking<Unit> {
        val v = mapOf(14 to 1L, 1059 to 0L, 60 to 0L, 42 to 0L)
        val t = switches(v); val ecu = Bank(v)
        val live = bankLive(t, ecu, this, unreadable = setOf(14))
        try { withTimeout(10_000) {
            t.setRaw(1059, Cell(0, 0), 1)
            val st = live.writeTable(1059)
            assertIs<LiveTuning.TableState.Failed>(st)
            assertTrue(st.reason.startsWith(LiveTuning.INTERLOCK) && "T14" in st.reason, st.reason)
            assertTrue(ecu.log.isEmpty(), ecu.log.toString())
        } } finally { live.close() }
    }

    /**
     * B2／B4：衝突表上使用者還沒送的修改（表 42 的 bit 0，等停手中）先照一般寫入送出，再清 bit2／bit4——
     * bit 0 不會丟，也不會之後整格重送把剛清掉的位元帶回來。
     */
    @Test fun unsentEditsOnAConflictTableAreSentBeforeItIsCleared() = runBlocking<Unit> {
        val v = mapOf(14 to 0L, 1059 to 0L, 60 to 0L, 42 to 0x14L)
        val t = switches(v); val ecu = Bank(v)
        val live = bankLive(t, ecu, this)
        try { withTimeout(10_000) {
            t.setRaw(42, Cell(0, 0), 0x15); live.onEdited(42)
            withTimeout(5_000) { while (live.states.value[42] != LiveTuning.TableState.Pending) delay(5) }
            t.setRaw(14, Cell(0, 0), 1)
            assertEquals(LiveTuning.TableState.Synced, live.writeTable(14))
            assertEquals(listOf("42=21", "42=1", "14=1"), ecu.log.toList())
            assertEquals(0x01L, ecu.v[42])
            assertEquals(0x01L, t.rows(42)!![0][0])
            live.flushAll()
            assertEquals(0x01L, ecu.v[42], "之後沒有整格重送")
            assertEquals(1L, ecu.v[14])
            assertFalse(live.hasUnsent())
        } } finally { live.close() }
    }

    /** 鎖衝突表的那一刻畫面剛交來、還排在通道裡的修改（表 42 的 bit 0）：一起收進來先送，不被之後的重讀吃掉。 */
    @Test fun anEditQueuedJustBeforeTheInterlockLockIsSentFirst() = runBlocking<Unit> {
        val v = mapOf(14 to 0L, 1059 to 0L, 60 to 0L, 42 to 0x14L)
        val t = switches(v); val ecu = Bank(v)
        var live: LiveTuning? = null
        var armed = false
        val editor = object : LiveEditor {
            override suspend fun onUi(block: () -> Unit) {
                // 關衝突上鎖的那一趟（前一趟是看調校檔裡有沒有這幾張表）
                if (armed && live!!.held.value.isEmpty()) { armed = false; t.setRaw(42, Cell(0, 0), 0x15); live!!.onEdited(42) }
                block()
            }
            override fun load(absId: Int, rows: List<LongArray>): Boolean = t.loadRows(absId, rows, undoable = true)
            override fun externallyChanged(absId: Int) = t.forgetUndo(absId)
        }
        live = bankLive(t, ecu, this, editor = editor)
        try { withTimeout(10_000) {
            t.setRaw(14, Cell(0, 0), 1)
            armed = true
            assertEquals(LiveTuning.TableState.Synced, live.writeTable(14))
            assertFalse(armed)
            assertEquals(0x01L, ecu.v[42], ecu.log.toString())
            assertEquals(0x01L, t.rows(42)!![0][0])
            assertEquals(1L, ecu.v[14])
            live.flushAll()
            assertEquals(0x01L, ecu.v[42])
        } } finally { live.close() }
    }

    /** 兩個互斥的開關都改成開、一起送：不管先送哪一個，ECU 上任何時刻都沒有同時開著，最後編輯器跟 ECU 一致。 */
    @Test fun twoConflictingSwitchesAreNeverBothOn() = runBlocking<Unit> {
        val v = mapOf(14 to 0L, 1059 to 0L, 60 to 0L, 42 to 0L)
        val t = switches(v); val ecu = Bank(v)
        val live = bankLive(t, ecu, this)
        try { withTimeout(10_000) {
            t.setRaw(1059, Cell(0, 0), 1); live.onEdited(1059)
            t.setRaw(14, Cell(0, 0), 1); live.onEdited(14)
            live.flushAll()
            assertFalse(ecu.bothOn, ecu.log.toString())
            assertEquals(1L, (ecu.v.getValue(14) + ecu.v.getValue(1059)), ecu.log.toString())
            assertEquals(ecu.v[14], t.rows(14)!![0][0])
            assertEquals(ecu.v[1059], t.rows(1059)!![0][0])
            live.flushAll()
            assertFalse(ecu.bothOn)
            assertFalse(live.hasUnsent())
        } } finally { live.close() }
    }

    /** 三個兩兩互斥的開關一起改成開：巢狀的關衝突用得到外層已經鎖著的表，照樣送得完，最後只剩一個開著、沒有卡在失敗。 */
    @Test fun threeConflictingSwitchesSettleToOne() = runBlocking<Unit> {
        val v = mapOf(14 to 0L, 1059 to 0L, 60 to 0L, 42 to 0L)
        val t = switches(v); val ecu = Bank(v)
        val live = bankLive(t, ecu, this)
        try { withTimeout(10_000) {
            for (id in listOf(60, 1059, 14)) { t.setRaw(id, Cell(0, 0), 1); live.onEdited(id) }
            val r = live.flushAll()
            assertTrue(r.values.none { it is LiveTuning.TableState.Failed }, "$r ${ecu.log}")
            assertFalse(ecu.bothOn, ecu.log.toString())
            assertEquals(1, listOf(14, 1059, 60).count { ecu.v[it] == 1L }, ecu.log.toString())
            for (id in listOf(14, 1059, 60)) assertEquals(ecu.v[id], t.rows(id)!![0][0], "T$id")
            assertFalse(live.hasUnsent())
            assertTrue(live.held.value.isEmpty())
        } } finally { live.close() }
    }

    /** 復原把關掉的功能開回來，走的是同一段：ECU 上衝突的那個先關掉。互斥關掉的表，之前的復原紀錄作廢（復原不能把它整格開回來）。 */
    @Test fun anUndoThatTurnsASwitchBackOnClearsItsConflicts() = runBlocking<Unit> {
        val v = mapOf(14 to 1L, 1059 to 0L, 60 to 0L, 42 to 0L)
        val t = switches(v); val ecu = Bank(v)
        val live = bankLive(t, ecu, this)
        try { withTimeout(10_000) {
            // 關 AT、開寬域閉迴路；然後 ECU 上的 AT 被別的路開回來（編輯器不知道）
            t.setRaw(14, Cell(0, 0), 0); live.onEdited(14); live.flushAll()
            t.setRaw(1059, Cell(0, 0), 1); live.onEdited(1059); live.flushAll()
            assertEquals(listOf("14=0", "1059=1"), ecu.log.toList())
            // 復原「開寬域閉迴路」、再復原「關 AT」：AT 回到 1，寫之前 1059 已經是 0
            assertEquals(1059, t.undo()); live.onEdited(1059); live.flushAll()
            assertEquals(14, t.undo()); live.onEdited(14); live.flushAll()
            assertEquals(1L, ecu.v[14]); assertEquals(0L, ecu.v[1059])
            assertFalse(ecu.bothOn)
            // 現在開 1059：AT 被互斥關掉，AT 那張表的復原紀錄作廢
            t.setRaw(14, Cell(0, 0), 0); t.setRaw(14, Cell(0, 0), 1)
            assertEquals(14, t.undoTarget)
            t.setRaw(1059, Cell(0, 0), 1)
            assertEquals(LiveTuning.TableState.Synced, live.writeTable(1059))
            assertEquals(0L, ecu.v[14]); assertEquals(0L, t.rows(14)!![0][0])
            assertEquals(1059, t.undoTarget, "AT 的復原紀錄還在")
            assertFalse(ecu.bothOn)
        } } finally { live.close() }
    }

    /** B3：直寫（ReX 儀表開 AT）帶 turnsOn：直寫之前先關 ECU 上衝突的功能；關不掉就不做直寫。 */
    @Test fun aDirectSwitchOnClearsTheConflictsFirst() = runBlocking<Unit> {
        val v = mapOf(14 to 0L, 1059 to 1L, 60 to 0L, 42 to 0L)
        val t = switches(v); val ecu = Bank(v)
        val live = bankLive(t, ecu, this)
        try { withTimeout(10_000) {
            live.externalWrite(listOf(14), turnsOn = mapOf(14 to 1L)) { ecu.log += "dash"; ecu.v[14] = 1 }
            assertEquals(listOf("1059=0", "dash"), ecu.log.toList())
            assertEquals(0L, t.rows(1059)!![0][0]); assertEquals(1L, t.rows(14)!![0][0])
            assertTrue(live.held.value.isEmpty())
            // 關不掉：不做直寫
            ecu.v[14] = 0; ecu.v[1059] = 1; ecu.refuse = setOf(1059); ecu.log.clear()
            live.readTable(14).getOrThrow(); live.readTable(1059).getOrThrow()
            var ran = false
            val e = runCatching { live.externalWrite(listOf(14), turnsOn = mapOf(14 to 1L)) { ran = true } }.exceptionOrNull()
            assertNotNull(e); assertTrue(LiveTuning.INTERLOCK in e.message!!, e.message)
            assertFalse(ran)
            assertEquals(0L, ecu.v[14])
            assertTrue(live.held.value.isEmpty())
            // 已經開著（不是這次打開的）就沒有規則：照做
            ecu.refuse = emptySet(); ecu.v[14] = 1; ecu.v[1059] = 0
            live.readTable(14).getOrThrow(); live.readTable(1059).getOrThrow(); ecu.log.clear()
            live.externalWrite(listOf(14), turnsOn = mapOf(14 to 1L)) { ecu.log += "dash" }
            assertEquals(listOf("dash"), ecu.log.toList())
        } } finally { live.close() }
    }

    /**
     * B4：寫回備份（換進編輯器）從呼叫那一刻就鎖住範圍；鎖之前交來、還沒寫進 ECU 的修改——等停手中的——一律作廢、不送，
     * ECU 與編輯器都回到備份。不分排在通道裡還是已經在待送（第 27 輪只擋了前一種）。還原可以復原找回。
     */
    @Test fun aCommittedRestoreDiscardsEditsHandedOverBeforeIt() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(12)
        val live = LiveTuning(ecu, t, snap(def, 12), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(10_000) {
            // 一筆已經在等停手（Pending）、一筆剛交來還排在通道裡
            t.setRaw(1, Cell(0, 0), 13); live.onEdited(1); live.pending()
            t.setRaw(1, Cell(0, 0), 14); live.onEdited(1)
            val rep = live.restore(mapOf(1 to listOf(longArrayOf(10))), commit = true)
            assertTrue(rep.ok, rep.failed.toString())
            assertEquals(1, ecu.writes, "只寫了備份的值")
            assertEquals(10L, ecu.value)
            assertEquals(10L, t.rows(1)!![0][0])
            assertFalse(live.editLocked(1))
            assertFalse(live.hasUnsent())
            live.flushAll()
            assertEquals(10L, ecu.value, "作廢的修改之後也不會送")
            // 還原可以復原（這張表沒被別的路改過）
            assertEquals(1, t.undo()); live.onEdited(1); live.flushAll()
            assertEquals(14L, ecu.value)
        } } finally { live.close() }
    }

    /** B4：寫回備份從呼叫那一刻就鎖（通道還在忙別的事）：之後畫面交不來修改，排在它前面的寫入也不會再送這張表。 */
    @Test fun aCommittedRestoreLocksFromTheCall() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(12)
        val live = LiveTuning(ecu, t, snap(def, 12), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(10_000) {
            // 通道先卡在一個讀取上
            ecu.holdRead = CompletableDeferred()
            val busy = async { live.refresh(1) }
            ecu.readStarted.await()
            val r = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { live.restore(mapOf(1 to listOf(longArrayOf(10))), commit = true) }
            assertTrue(live.editLocked(1))
            assertFalse(live.writable(1))
            // 畫面沒擋住、硬改了：不收
            t.setRaw(1, Cell(0, 0), 13); live.onEdited(1)
            ecu.holdRead!!.complete(Unit); ecu.holdRead = null
            busy.await()
            assertTrue(r.await().ok)
            assertEquals(10L, ecu.value)
            assertEquals(10L, t.rows(1)!![0][0])
            assertEquals(1, ecu.writes)
            assertFalse(live.editLocked(1))
        } } finally { live.close() }
    }

    /** 寫回備份的呼叫端離開（取消等待）：還原照做完，鎖在做完時解開。關閉時還排著的：鎖也拿掉。 */
    @Test fun aCommittedRestoreWhoseCallerLeavesStillRunsAndUnlocks() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(12)
        val live = LiveTuning(ecu, t, snap(def, 12), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(10_000) {
            ecu.holdRead = CompletableDeferred()
            val busy = async { live.refresh(1) }
            ecu.readStarted.await()
            val r = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { live.restore(mapOf(1 to listOf(longArrayOf(10))), commit = true) }
            r.cancel(); r.join()
            assertTrue(live.editLocked(1))
            ecu.holdRead!!.complete(Unit); ecu.holdRead = null
            busy.await()
            while (live.editLocked(1)) delay(5)
            assertEquals(10L, ecu.value)
            assertEquals(10L, t.rows(1)!![0][0])
        } } finally { live.close() }
        assertTrue(live.held.value.isEmpty())
    }

    /**
     * B1（ReX）：表鎖著等重讀（儀表開了 EB、重讀失敗，編輯器還是舊的 0x08）時寫回備份：換進備份的同時解鎖，
     * 這張表不留任何復原紀錄——復原不能把過期的 0x08 送回 ECU（還原前 ECU 上是 0x09）。
     */
    @Test fun aRestoreOverALockedTableLeavesNoUndoToTheStaleValue() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(0x01)
        check(t.loadRows(1, listOf(longArrayOf(0x01))))
        val live = LiveTuning(ecu, t, snap(def, 0x01), this, debounceMs = 10_000, verifyMs = 10_000, rereadRetryMs = 60_000, rereadRetryMaxMs = 60_000)
        try { withTimeout(10_000) {
            t.setRaw(1, Cell(0, 0), 0x00); live.onEdited(1); live.flushAll()
            t.setRaw(1, Cell(0, 0), 0x08); live.onEdited(1); live.flushAll()
            assertEquals(0x08L, ecu.value)
            ecu.readsFail = true
            live.externalWrite(listOf(1)) { ecu.value = 0x09 }
            ecu.readsFail = false
            assertTrue(1 in live.held.value)
            assertEquals(setOf(1), live.stale)
            assertTrue(1 in live.ecuOverrides(), "鎖著的表整包寫入要改用 ECU 現值")
            val rep = live.restore(mapOf(1 to listOf(longArrayOf(0x01))), commit = true)
            assertTrue(rep.ok, rep.failed.toString())
            assertEquals(0x01L, ecu.value); assertEquals(0x01L, t.rows(1)!![0][0])
            assertFalse(1 in live.held.value)
            assertFalse(t.canUndo, "undo stack still has ${t.undoTarget}")
            assertNull(t.undo())
            live.flushAll()
            assertEquals(0x01L, ecu.value)
        } } finally { live.close() }
    }

    /** SF：直寫後第一次重讀就碰到讀取自己逾時（丟 CancellationException，工作還活著）：表照樣鎖著、背景重讀，讀到才解開。 */
    @Test fun aDirectWriteWhoseFirstReReadTimesOutStaysLocked() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10)
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10_000, verifyMs = 10_000, rereadRetryMs = 300, rereadRetryMaxMs = 300)
        try { withTimeout(10_000) {
            live.externalWrite(listOf(1)) { ecu.value = 1; ecu.cancelReads = 1 }
            assertTrue(1 in live.held.value, "第一次重讀逾時之後沒鎖")
            assertFalse(live.writable(1))
            assertEquals(10L, t.rows(1)!![0][0])
            while (1 in live.held.value) delay(5)
            assertEquals(1L, t.rows(1)!![0][0])
            assertTrue(live.writable(1))
        } } finally { live.close() }
    }

    /** SF：清除命令後的重讀碰到讀取自己逾時：表鎖著，而且排了背景重讀（不是只留鎖），讀到就解開。 */
    @Test fun aCommandWhoseReReadTimesOutIsRetriedInTheBackground() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10)
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10_000, verifyMs = 10_000, rereadRetryMs = 50, rereadRetryMaxMs = 50)
        try { withTimeout(10_000) {
            val r = live.commandThenRead(listOf(1), settleMs = 0, attempts = 1, command = { ecu.value = 0x80; ecu.cancelReads = 1; null })
            assertTrue(r.sent)
            assertTrue(1 in r.failed, "${r.read} ${r.failed}")
            while (1 in live.held.value) delay(5)
            assertEquals(0x80L, t.rows(1)!![0][0])
            assertFalse(t.canUndo)
        } } finally { live.close() }
    }

    /** Nit：直寫確定一幀都沒送（ECU 上已經是要的狀態）而重讀又讀不到：不鎖表、復原紀錄留著，只記成不確定（下次寫之前先同步）。 */
    @Test fun aDirectWriteThatSentNothingDoesNotLockOnAFailedReRead() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(10)
        val live = LiveTuning(ecu, t, snap(def, 10), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(10_000) {
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1); live.flushAll()
            assertTrue(t.canUndo)
            ecu.readsFail = true
            live.externalWrite(listOf(1), changed = { false }) { }
            ecu.readsFail = false
            assertFalse(1 in live.held.value)
            assertTrue(live.writable(1))
            assertTrue(t.canUndo)
            // 下一次寫之前先同步：照常送得出去
            t.setRaw(1, Cell(0, 0), 12); live.onEdited(1)
            assertEquals(LiveTuning.TableState.Synced, live.flushAll()[1])
            assertEquals(12L, ecu.value)
        } } finally { live.close() }
    }

    /** [Tune.adoptRows]：整張換成 ECU 的值、這張表之前的復原紀錄作廢，別的表的照舊。 */
    @Test fun adoptingEcuRowsForgetsThatTablesUndo() {
        val t = switches(mapOf(14 to 0L, 60 to 0L))
        t.setRaw(14, Cell(0, 0), 1); t.setRaw(60, Cell(0, 0), 1); t.setRaw(14, Cell(0, 0), 2)
        assertTrue(t.adoptRows(14, listOf(longArrayOf(5))))
        assertEquals(5L, t.rows(14)!![0][0])
        assertEquals(60, t.undoTarget)
        assertEquals(60, t.undo())
        assertNull(t.undo())
        assertEquals(5L, t.rows(14)!![0][0])
        assertFalse(t.adoptRows(14, listOf(longArrayOf(1, 2))), "尺寸不合不換")
    }

    /** 互斥規則看的是「這一步把功能打開」：本來就開著、改表 42 的別的位元、Super X Pro 的 1500 都不算。 */
    @Test fun interlockRulesFireOnlyWhenAFunctionIsSwitchedOn() {
        val mini = Interlocks.of(EcuPlatform.MINI_X)
        assertEquals(listOf(1059, 60, 42), mini.rule(14, 0, 1)!!.clears.map { it.absId })
        assertEquals(Interlocks.IDLE_SOUND, mini.rule(14, 0, 1)!!.clears.last().mask)
        assertNull(mini.rule(14, 1, 1)); assertNull(mini.rule(14, 1, 0)); assertNull(mini.rule(14, 0, 0))
        assertEquals(listOf(14), mini.rule(42, 0x01, 0x05)!!.clears.map { it.absId })
        assertNull(mini.rule(42, 0x14, 0x15), "bit2／bit4 本來就開著，只改 bit 0")
        assertNull(mini.rule(42, 0x14, 0x00))
        assertEquals(listOf(60, 14), mini.rule(1059, 0, 1)!!.clears.map { it.absId })
        // 有超級自動調校的平台：先關它（控制來源），再看跟著它的 14
        assertEquals(listOf(60, 1500, 14), Interlocks.of(EcuPlatform.SUPER_XX).rule(1059, 0, 1)!!.clears.map { it.absId })
        assertEquals(listOf(60, 1580, 14), Interlocks.of(EcuPlatform.SXS).rule(1059, 0, 1)!!.clears.map { it.absId })
        for ((p, pro) in listOf(EcuPlatform.SUPER_XX to 1500, EcuPlatform.SXS to 1580)) {
            val r = Interlocks.of(p)
            for (rule in listOf(r.rule(1059, 0, 1)!!, r.rule(60, 0, 1)!!, r.rule(42, 0, 0x04)!!, r.rule(r.switches.last(), 0, 1)!!)) {
                val ids = rule.clears.map { it.absId }
                assertTrue(ids.indexOf(pro) in 0 until ids.indexOf(14), "$p ${rule.message}: $ids")
                assertEquals(pro, rule.clears.first { it.absId == 14 }.follows, "$p ${rule.message}")
            }
        }
        assertNull(mini.rule(1059, 0, 1)!!.clears.first { it.absId == 14 }.follows)
        assertNull(Interlocks.of(EcuPlatform.SUPER_X_PRO_RZR).rule(1500, 0, 1))
        assertFalse(Interlocks.of(EcuPlatform.SUPER_X_PRO_RZR).governs(1500))
        assertTrue(Interlocks.of(EcuPlatform.SUPER_XX).governs(1500))
    }

    /** 沒有寫表權限的入口（ReX 沒在調校時的儀表鈕）開 AT 之前要確認關著的開關：跟「打開」那一條規則的 clears 同一份。 */
    @Test fun theSwitchesThatMustBeOffBeforeAtIsTurnedOnAreTheRulesClears() {
        val mini = Interlocks.of(EcuPlatform.MINI_X)
        assertEquals(listOf(1059 to null, 60 to null, 42 to Interlocks.IDLE_SOUND), mini.beforeOn(14).map { it.absId to it.mask })
        val sxx = Interlocks.of(EcuPlatform.SUPER_XX)
        assertEquals(listOf(60 to null, 1059 to null, 42 to Interlocks.IDLE_SOUND, 1571 to null, 1572 to null), sxx.beforeOn(1500).map { it.absId to it.mask })
        assertEquals(sxx.rule(1500, 0, 1)!!.clears.map { it.absId to it.mask }, sxx.beforeOn(1500).map { it.absId to it.mask })
        // 不是互斥開關的（TC 1067、EB 1230、Super X Pro 的 1500）沒有要先關的
        assertTrue(mini.beforeOn(1067).isEmpty()); assertTrue(mini.beforeOn(1230).isEmpty())
        assertTrue(Interlocks.of(EcuPlatform.SUPER_X_PRO_RZR).beforeOn(1500).isEmpty())
    }

    /** 整包寫入前的檢查：這次寫入新開出互斥的組合才擋；ECU 上原本就同時開著的、把衝突一起關掉的，都不擋。 */
    @Test fun aWholeImageWriteMayNotSwitchOnAConflictingPair() {
        val mini = Interlocks.of(EcuPlatform.MINI_X)
        val now = mapOf(14 to 0L, 1059 to 1L, 60 to 0L, 42 to 0L)
        assertEquals(14 to 1059, mini.newConflict({ now[it] }, { (now + (14 to 1L))[it] }))
        assertNull(mini.newConflict({ now[it] }, { (now + (14 to 1L) + (1059 to 0L))[it] }))
        assertNull(mini.newConflict({ now[it] }, { now[it] }))
        val both = mapOf(14 to 1L, 1059 to 1L)
        assertNull(mini.newConflict({ both[it] }, { both[it] }), "原本就同時開著，不是這次打開的")
        assertEquals(42 to 14, mini.newConflict({ mapOf(14 to 1L, 42 to 0x01L)[it] }, { mapOf(14 to 1L, 42 to 0x05L)[it] }))
        assertNull(mini.newConflict({ mapOf(14 to 1L, 42 to 0x04L)[it] }, { mapOf(14 to 1L, 42 to 0x05L)[it] }))
        // Super XX：開 1500 時 1059 還開著
        val sxx = Interlocks.of(EcuPlatform.SUPER_XX)
        assertEquals(1500 to 1059, sxx.newConflict({ mapOf(1500 to 0L, 1059 to 1L)[it] }, { mapOf(1500 to 1L, 1059 to 1L)[it] }))
        assertNull(Interlocks.of(EcuPlatform.SUPER_X_PRO_RZR).newConflict({ mapOf(1500 to 0L, 1059 to 1L)[it] }, { mapOf(1500 to 1L, 1059 to 1L)[it] }))
    }

    // ---- 第 29 輪（Sol 第 28 輪）----

    /**
     * B1：怠速音效的開關照平台。Mini X／Super X 只有表 42 的 bit2／bit4；X2 世代另有獨立的 0／1 表
     * （Mini XX／Super XX 1571、1572；SxS 1605、1606——SxS 的 1571、1572 是爆震的表，不能當開關）。
     * 開自動調校／超級自動調校要關它們；打開它們要關自動調校。
     */
    @Test fun idleSoundSwitchesFollowThePlatform() {
        val mini = Interlocks.of(EcuPlatform.MINI_X)
        assertFalse(mini.governs(1571)); assertNull(mini.rule(1571, 0, 1)); assertEquals(listOf(14, 1059, 60, 42), mini.switches)
        assertNull(BackfireTables.options(EcuPlatform.MINI_X)); assertNull(BackfireTables.options(EcuPlatform.SUPER_X))
        for (p in listOf(EcuPlatform.MINI_XX, EcuPlatform.SUPER_XX)) {
            val x = Interlocks.of(p)
            assertEquals(listOf(1059 to null, 60 to null, 42 to Interlocks.IDLE_SOUND, 1571 to null, 1572 to null), x.rule(14, 0, 1)!!.clears.map { it.absId to it.mask }, "$p")
            for (id in listOf(1571, 1572)) {
                assertTrue(x.governs(id), "$p $id")
                assertEquals(listOfNotNull(Learning.proAt(p), 14), x.rule(id, 0, 1)!!.clears.map { it.absId }, "$p $id")
                assertNull(x.rule(id, 1, 1)); assertNull(x.rule(id, 1, 0))
                assertTrue(id in x.switches)
            }
            assertFalse(x.governs(1569)); assertFalse(x.governs(1573)); assertFalse(x.governs(1605))
            val o = BackfireTables.options(p)!!
            assertEquals(listOf(1569, 1570, 1571, 1573, 1572), (0..4).map { o.ofBit(it) }); assertEquals(1416, o.closeFuel)
        }
        val sxx = Interlocks.of(EcuPlatform.SUPER_XX)
        assertEquals(listOf(60, 1059, 42, 1571, 1572), sxx.rule(1500, 0, 1)!!.clears.map { it.absId })
        // SxS：1605／1606；1571／1572 在那裡是爆震退角與門檻
        val sxs = Interlocks.of(EcuPlatform.SXS)
        assertEquals(listOf(60, 1059, 42, 1605, 1606), sxs.rule(1580, 0, 1)!!.clears.map { it.absId })
        assertEquals(listOf(1580, 14), sxs.rule(1605, 0, 1)!!.clears.map { it.absId }); assertEquals(listOf(1580, 14), sxs.rule(1606, 0, 1)!!.clears.map { it.absId })
        // 互斥是雙向的：開超級自動調校會關的（60、怠速音效），反過來打開時也關超級自動調校
        for (x in listOf(sxx to 1500, sxs to 1580)) {
            val (r, pro) = x
            for (c in r.rule(pro, 0, 1)!!.clears) {
                val back = if (c.mask == null) r.rule(c.absId, 0, 1) else r.rule(c.absId, 0, c.mask and -c.mask)
                assertTrue(back!!.clears.any { it.absId == pro }, "opening ${c.absId} must turn $pro off")
            }
            for (c in r.rule(14, 0, 1)!!.clears) {
                val back = if (c.mask == null) r.rule(c.absId, 0, 1) else r.rule(c.absId, 0, c.mask and -c.mask)
                assertTrue(back!!.clears.any { it.absId == 14 }, "opening ${c.absId} must turn 14 off")
            }
        }
        assertEquals(listOf(1059, 14), mini.rule(60, 0, 1)!!.clears.map { it.absId }, "沒有超級自動調校的平台照 XTune")
        assertFalse(sxs.governs(1571)); assertFalse(sxs.governs(1572))
        val o = BackfireTables.options(EcuPlatform.SXS)!!
        assertEquals(listOf(1603, 1604, 1605, 1607, 1606), (0..4).map { o.ofBit(it) }); assertEquals(1608, o.closeFuel)
        // 整包寫入前的檢查用的是同一份
        assertEquals(1500 to 1571, sxx.newConflict({ mapOf(1500 to 0L, 1571 to 1L)[it] }, { mapOf(1500 to 1L, 1571 to 1L)[it] }))
        assertEquals(1572 to 14, sxx.newConflict({ mapOf(14 to 1L, 1572 to 0L)[it] }, { mapOf(14 to 1L, 1572 to 1L)[it] }))
        assertNull(mini.newConflict({ mapOf(14 to 0L, 1571 to 1L)[it] }, { mapOf(14 to 1L, 1571 to 1L)[it] }), "Mini X 的 1571 不是開關")
    }

    /** B1：Super XX 上開超級自動調校（1500）、開自動調校（14）：ECU 上開著的獨立怠速音效開關（1571、1572）先關掉、讀回確認，才開。 */
    @Test fun turningAtOnTurnsTheX2IdleSoundSwitchesOffFirst() = runBlocking<Unit> {
        for (at in listOf(1500, 14)) {
            val v = mapOf(14 to 0L, 1500 to 0L, 1059 to 0L, 60 to 0L, 42 to 0L, 1571 to 1L, 1572 to 1L)
            val t = switches(v); val ecu = Bank(v).apply { proAt = 1500; idle = listOf(1571, 1572) }
            val live = bankLive(t, ecu, this, platform = EcuPlatform.SUPER_XX)
            try { withTimeout(10_000) {
                t.setRaw(at, Cell(0, 0), 1); live.onEdited(at)
                assertEquals(LiveTuning.TableState.Synced, live.flushAll()[at])
                assertEquals(listOf("1571=0", "1572=0", "$at=1"), ecu.log.toList())
                assertFalse(ecu.atWithIdleSound, ecu.log.toString())
                assertEquals(0L, t.rows(1571)!![0][0]); assertEquals(0L, t.rows(1572)!![0][0])
                // 直寫（ReX 儀表）也一樣；關不掉就不做
                ecu.v[at] = 0; ecu.v[1572] = 1; ecu.log.clear(); ecu.refuse = setOf(1572)
                live.readTable(at).getOrThrow(); live.readTable(1572).getOrThrow()
                var ran = false
                val e = runCatching { live.externalWrite(listOf(at), turnsOn = mapOf(at to 1L)) { ran = true } }.exceptionOrNull()
                assertNotNull(e); assertTrue(LiveTuning.INTERLOCK in e.message!! && "T1572" in e.message!!, e.message)
                assertFalse(ran); assertFalse(ecu.atWithIdleSound)
            } } finally { live.close() }
        }
    }

    /** B1：Super XX 上打開獨立的怠速音效開關（回火頁、表格編輯器都一樣）：ECU 上開著的自動調校（14）先關掉。 */
    @Test fun turningAnX2IdleSoundSwitchOnTurnsAtOffFirst() = runBlocking<Unit> {
        for (id in listOf(1571, 1572)) {
            val v = mapOf(14 to 1L, 1500 to 0L, 1059 to 0L, 60 to 0L, 42 to 0L, 1571 to 0L, 1572 to 0L)
            val t = switches(v); val ecu = Bank(v).apply { proAt = 1500; idle = listOf(1571, 1572) }
            val live = bankLive(t, ecu, this, platform = EcuPlatform.SUPER_XX)
            try { withTimeout(10_000) {
                t.setRaw(id, Cell(0, 0), 1)
                assertEquals(LiveTuning.TableState.Synced, live.writeTable(id))
                assertEquals(listOf("14=0", "$id=1"), ecu.log.toList())
                assertFalse(ecu.atWithIdleSound)
                assertEquals(0L, t.rows(14)!![0][0])
                // 自動調校關不掉：開關不開
                ecu.v[id] = 0; ecu.v[14] = 1; ecu.refuse = setOf(14); ecu.log.clear()
                live.readTable(id).getOrThrow(); live.readTable(14).getOrThrow()
                t.setRaw(id, Cell(0, 0), 1)
                val st = live.writeTable(id)
                assertIs<LiveTuning.TableState.Failed>(st); assertTrue(st.reason.startsWith(LiveTuning.INTERLOCK), st.reason)
                assertEquals(0L, ecu.v[id]); assertFalse(ecu.atWithIdleSound)
            } } finally { live.close() }
        }
    }

    /**
     * B2：巢狀的關衝突不能把還開著的外層表當成已經關了。Mini X：ECU 上怠速音效（表 42 的 bit2）開著、AT（14）關著；
     * 表格編輯器把 14 改成 1（等停手），接著全寫表 42＝0x14（多開 bit4）。外層要先關 14——先送它排著的修改（14＝1）——
     * 這時表 42 的 bit2 在 ECU 上還開著：14 不能寫。之前是「表 42 正在處理」就直接略過，14＝1 寫進去，AT 跟怠速音效同時開著。
     */
    @Test fun aNestedInterlockDoesNotSwitchOnWhileTheOuterTableIsStillOn() = runBlocking<Unit> {
        val v = mapOf(14 to 0L, 1059 to 0L, 60 to 0L, 42 to 0x04L)
        val t = switches(v); val ecu = Bank(v)
        val live = bankLive(t, ecu, this)
        try { withTimeout(10_000) {
            t.setRaw(14, Cell(0, 0), 1); live.onEdited(14)
            withTimeout(5_000) { while (live.states.value[14] != LiveTuning.TableState.Pending) delay(5) }
            t.setRaw(42, Cell(0, 0), 0x14)
            val st = live.writeTable(42)
            assertIs<LiveTuning.TableState.Failed>(st)
            assertTrue(st.reason.startsWith(LiveTuning.INTERLOCK), st.reason)
            assertFalse(ecu.atWithIdleSound, ecu.log.toString())
            assertTrue(ecu.log.isEmpty(), "一幀都沒寫：${ecu.log}")
            assertEquals(0L, ecu.v[14]); assertEquals(0x04L, ecu.v[42])
            // 之後再送：不管先輪到哪一張，ECU 上任何時刻都沒有同時開著，最後編輯器跟 ECU 一致
            live.flushAll(); live.flushAll()
            assertFalse(ecu.atWithIdleSound, ecu.log.toString())
            assertEquals(ecu.v[14], t.rows(14)!![0][0]); assertEquals(ecu.v[42], t.rows(42)!![0][0])
            assertFalse(ecu.v[14] == 1L && (ecu.v.getValue(42) and Interlocks.IDLE_SOUND) != 0L)
        } } finally { live.close() }
    }

    /** B2：外層正要打開的表在 ECU 上是關著的（一般情形）：巢狀的那一筆照樣送得出去，不會卡在失敗。 */
    @Test fun aNestedInterlockStillWorksWhenTheOuterTableIsOff() = runBlocking<Unit> {
        val v = mapOf(14 to 0L, 1059 to 0L, 60 to 0L, 42 to 0x00L)
        val t = switches(v); val ecu = Bank(v)
        val live = bankLive(t, ecu, this)
        try { withTimeout(10_000) {
            t.setRaw(14, Cell(0, 0), 1); live.onEdited(14)
            withTimeout(5_000) { while (live.states.value[14] != LiveTuning.TableState.Pending) delay(5) }
            t.setRaw(42, Cell(0, 0), 0x10)
            assertEquals(LiveTuning.TableState.Synced, live.writeTable(42))
            assertFalse(ecu.atWithIdleSound, ecu.log.toString())
            assertEquals(0L, ecu.v[14]); assertEquals(0x10L, ecu.v[42])
            assertEquals(0L, t.rows(14)!![0][0])
            assertFalse(live.hasUnsent())
        } } finally { live.close() }
    }

    /**
     * B3：關衝突以**最後取得的值**為準。1059 寫 0、那一列讀回是 0，緊接著整張重讀前韌體把它改回 1：
     * 編輯器換成 1（跟著 ECU），而且 AT 不能開。之前是照寫後那一次讀回放行。
     */
    @Test fun aConflictThatComesBackOnBeforeTheFinalReReadBlocksTheSwitch() = runBlocking<Unit> {
        val v = mapOf(14 to 0L, 1059 to 1L, 60 to 0L, 42 to 0L)
        val t = switches(v); val ecu = Bank(v).apply { revive = 1059 }
        val live = bankLive(t, ecu, this)
        try { withTimeout(10_000) {
            t.setRaw(14, Cell(0, 0), 1)
            val st = live.writeTable(14)
            assertIs<LiveTuning.TableState.Failed>(st)
            assertTrue(st.reason.startsWith(LiveTuning.INTERLOCK) && "T1059" in st.reason && "on again" in st.reason, st.reason)
            assertEquals(listOf("1059=0"), ecu.log.toList())
            assertEquals(0L, ecu.v[14]); assertEquals(1L, ecu.v[1059])
            assertEquals(1L, t.rows(1059)!![0][0], "編輯器跟著 ECU")
            assertFalse(ecu.bothOn)
        } } finally { live.close() }
    }

    /** B3：寫了 0、那一列讀回是 0，但整張重讀讀不到：確認不了最後的值，不開（那張表鎖著等重讀）。 */
    @Test fun aConflictThatCannotBeReReadAfterItWasTurnedOffBlocksTheSwitch() = runBlocking<Unit> {
        val v = mapOf(14 to 0L, 1059 to 1L, 60 to 0L, 42 to 0L)
        val t = switches(v); val ecu = Bank(v)
        var fail = false
        val editor = object : LiveEditor {
            override suspend fun onUi(block: () -> Unit) = block()
            // 重讀到了卻換不進編輯器（編輯器不收）
            override fun load(absId: Int, rows: List<LongArray>): Boolean = if (fail && absId == 1059) false else t.loadRows(absId, rows, undoable = true)
            override fun externallyChanged(absId: Int) = t.forgetUndo(absId)
        }
        val live = LiveTuning(ecu, t, snapBank(t, ecu), this, debounceMs = 10_000, verifyMs = 10_000, editor = editor,
            interlocks = Interlocks.of(EcuPlatform.MINI_X), rereadRetryMs = 60_000, rereadRetryMaxMs = 60_000)
        try { withTimeout(10_000) {
            t.setRaw(14, Cell(0, 0), 1)
            fail = true
            val st = live.writeTable(14)
            assertIs<LiveTuning.TableState.Failed>(st)
            assertTrue(st.reason.startsWith(LiveTuning.INTERLOCK) && "could not be re-read" in st.reason, st.reason)
            assertEquals(listOf("1059=0"), ecu.log.toList())
            assertEquals(0L, ecu.v[14])
            assertTrue(1059 in live.held.value, "寫過、沒換進編輯器的表鎖著")
        } } finally { live.close() }
    }

    /**
     * B4：調校檔沒帶內容的衝突表（定義檔有 1059、調校檔省略了它）不代表 ECU 上沒開著。開 AT 之前照樣讀 ECU：
     * 開著 → 不開（這裡關不了它，一幀都不寫）；關著 → 可以開；ECU 回這個物件不存在（abort 指名的就是它）→ 可以開；
     * 讀不到、abort 指名別的物件或沒指名物件（別的讀取遲到的回覆）→ 確認不了，不開。直寫（ReX 調校中的儀表鈕）同一段。
     */
    @Test fun aConflictTableMissingFromTheTuneIsStillCheckedOnTheEcu() = runBlocking<Unit> {
        val all = mapOf(14 to 0L, 1059 to 1L, 60 to 0L, 42 to 0L)
        val t = switches(all, omit = setOf(1059)); val ecu = Bank(all)
        assertNotNull(t.definition(1059)); assertNull(t.rows(1059))
        val live = bankLive(t, ecu, this)
        val idx = EcuSync.TABLE_BASE + 1059
        suspend fun tryOn(): LiveTuning.TableState? { t.setRaw(14, Cell(0, 0), 1); return live.writeTable(14) }
        suspend fun reset() { ecu.v[14] = 0; ecu.log.clear(); live.readTable(14).getOrThrow(); assertEquals(0L, t.rows(14)!![0][0]) }
        try { withTimeout(10_000) {
            // 開著：不開，一幀都沒寫
            var st = tryOn()
            assertIs<LiveTuning.TableState.Failed>(st)
            assertTrue(st.reason.startsWith(LiveTuning.INTERLOCK) && "T1059 is on" in st.reason && "not in this tune" in st.reason, st.reason)
            assertTrue(ecu.log.isEmpty(), ecu.log.toString()); assertEquals(0L, ecu.v[14])
            // 直寫也擋
            reset()
            var ran = false
            val e = runCatching { live.externalWrite(listOf(14), turnsOn = mapOf(14 to 1L)) { ran = true } }.exceptionOrNull()
            assertNotNull(e); assertTrue("T1059 is on" in e.message!!, e.message); assertFalse(ran)
            // 讀不到：確認不了
            ecu.failRead = setOf(1059)
            st = tryOn(); assertIs<LiveTuning.TableState.Failed>(st); assertTrue("not confirmed off" in st.reason, st.reason)
            ecu.failRead = emptySet(); reset()
            ecu.v[1059] = 0
            // abort 指名別的物件、或沒指名物件：不能當成這張表不存在
            for (a in listOf(rx.protocol.Sdo.Abort(EcuSync.TABLE_BASE + 60, 0, 0x06020000L), rx.protocol.Sdo.Abort(0, 0, 0x06020000L), rx.protocol.Sdo.Abort(idx, 0, 0x08000000L))) {
                ecu.aborts = mapOf(1059 to a)
                st = tryOn(); assertIs<LiveTuning.TableState.Failed>(st, "$a"); assertTrue("not confirmed off" in st.reason, st.reason)
                assertTrue(ecu.log.isEmpty(), "$a ${ecu.log}")
                ecu.aborts = emptyMap(); reset()
            }
            // ECU 明確回這個物件不存在：可以開
            ecu.aborts = mapOf(1059 to rx.protocol.Sdo.Abort(idx, 0, 0x06020000L))
            assertEquals(LiveTuning.TableState.Synced, tryOn()); assertEquals(listOf("14=1"), ecu.log.toList())
            ecu.aborts = emptyMap(); reset()
            // 關著：可以開（沒寫 1059）
            assertEquals(LiveTuning.TableState.Synced, tryOn()); assertEquals(listOf("14=1"), ecu.log.toList())
            assertFalse(ecu.bothOn)
        } } finally { live.close() }
    }

    /** B4：開始時沒讀到（沒備份、不能寫）的衝突表，現在讀得到而且關著：可以開；開著才擋（見 anUnreadableConflictBlocksTheSwitch）。 */
    @Test fun aConflictNotReadAtStartButConfirmedOffNowDoesNotBlock() = runBlocking<Unit> {
        val v = mapOf(14 to 0L, 1059 to 0L, 60 to 0L, 42 to 0L)
        val t = switches(v); val ecu = Bank(v)
        val live = bankLive(t, ecu, this, unreadable = setOf(14))
        try { withTimeout(10_000) {
            t.setRaw(1059, Cell(0, 0), 1)
            assertEquals(LiveTuning.TableState.Synced, live.writeTable(1059))
            assertEquals(listOf("1059=1"), ecu.log.toList())
        } } finally { live.close() }
    }

    /**
     * B5：寫回備份（換進編輯器）從呼叫那一刻就鎖；這時已經進了送出流程、停在第一幀之前那一次讀取的修改，讀取回來之後**不能**再寫進 ECU。
     * 之前是進來時查過鎖就一路送到底：待送的 11 先寫進去，還原才把它改回 10。
     */
    @Test fun anEditAlreadyBeingSentIsNotWrittenOnceACommittedRestoreLocks() = runBlocking<Unit> {
        val t = tune(); val def = t.definition(1)!!
        val ecu = OneCell(12)
        val seen = java.util.Collections.synchronizedList(ArrayList<Long>())
        val port = object : SdoPort {
            override suspend fun read(index: Int, sub: Int, block: Boolean) = ecu.read(index, sub, block)
            override suspend fun write(index: Int, sub: Int, data: ByteArray) { seen += data[0].toLong() and 0xFF; ecu.write(index, sub, data) }
        }
        val live = LiveTuning(port, t, snap(def, 12), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(10_000) {
            t.setRaw(1, Cell(0, 0), 11); live.onEdited(1); live.pending()
            // 送出流程停在送前的那一次讀取
            ecu.holdRead = CompletableDeferred()
            val sending = async { live.flushAll() }
            ecu.readStarted.await()
            val r = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { live.restore(mapOf(1 to listOf(longArrayOf(10))), commit = true) }
            assertTrue(live.editLocked(1))
            ecu.holdRead!!.complete(Unit); ecu.holdRead = null
            assertEquals(LiveTuning.TableState.Pending, sending.await()[1], "沒送，不算確認")
            assertTrue(r.await().ok)
            assertEquals(listOf(10L), seen.toList(), "只寫了備份的值")
            assertEquals(10L, ecu.value); assertEquals(10L, t.rows(1)!![0][0])
            assertFalse(live.editLocked(1)); assertFalse(live.hasUnsent())
            live.flushAll()
            assertEquals(listOf(10L), seen.toList(), "作廢的修改之後也不會送")
        } } finally { live.close() }
    }

    /** B5：已經送出第一幀的表照舊整張做完（不留寫一半的表）：兩列的表，第一列寫出去之後才被鎖，第二列照送，還原排在後面。 */
    @Test fun aTableWhoseFirstFrameWentOutIsFinishedEvenIfARestoreLocksMeanwhile() = runBlocking<Unit> {
        val t = twoRows(10, 20)
        val ecu = Rows(10, 20)
        val gate = CompletableDeferred<Unit>(); val reached = CompletableDeferred<Unit>()
        val wrote = java.util.Collections.synchronizedList(ArrayList<String>())
        var reads = 0
        val port = object : SdoPort {
            override suspend fun read(index: Int, sub: Int, block: Boolean): ByteArray {
                // 第一列寫完、讀回確認之後，第二列送前的那一次讀取停住
                if (wrote.size == 1 && sub == 1 && ++reads == 1) { reached.complete(Unit); gate.await() }
                return ecu.read(index, sub, block)
            }
            override suspend fun write(index: Int, sub: Int, data: ByteArray) { wrote += "$sub=${data[0].toLong() and 0xFF}"; ecu.write(index, sub, data) }
        }
        val live = LiveTuning(port, t, snapRows(t, 10, 20), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(10_000) {
            t.setRaw(1, Cell(0, 0), 11); t.setRaw(1, Cell(1, 0), 21); live.onEdited(1); live.pending()
            val sending = async { live.flushAll() }
            reached.await()
            val r = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                live.restore(mapOf(1 to listOf(longArrayOf(10), longArrayOf(20))), commit = true)
            }
            gate.complete(Unit)
            sending.await()
            assertTrue(r.await().ok)
            assertEquals(listOf("0=11", "1=21", "0=10", "1=20"), wrote.toList())
            assertEquals(10L, t.rows(1)!![0][0]); assertEquals(20L, t.rows(1)!![1][0])
        } } finally { live.close() }
    }

    /**
     * B5（同類）：互斥關衝突的寫入也一樣——寫回備份已經鎖了那張衝突表，就不寫它（也不開要開的那一個）；還原照做。
     * 直寫（儀表鈕）：開始之前、真的送幀的前一刻各看一次，被鎖了就一幀都不送。
     */
    @Test fun interlockAndDirectWritesAreNotSentOnceACommittedRestoreLocksTheirTables() = runBlocking<Unit> {
        // 關衝突：停在讀 1059 現值
        run {
            val v = mapOf(14 to 0L, 1059 to 1L, 60 to 0L, 42 to 0L)
            val t = switches(v); val ecu = Bank(v).apply { gateId = 1059; gate = CompletableDeferred() }
            val live = bankLive(t, ecu, this)
            try { withTimeout(10_000) {
                t.setRaw(14, Cell(0, 0), 1)
                val w = async { live.writeTable(14) }
                ecu.gateReached.await()
                val backup = v.mapValues { listOf(longArrayOf(it.value)) }
                val r = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { live.restore(backup, commit = true) }
                ecu.gateId = null; ecu.gate!!.complete(Unit)
                val st = w.await()
                assertIs<LiveTuning.TableState.Failed>(st)
                assertTrue(st.reason.startsWith(LiveTuning.INTERLOCK) && "another ECU operation" in st.reason, st.reason)
                assertTrue(r.await().ok)
                assertTrue(ecu.log.isEmpty(), "還原前後都沒有多寫：${ecu.log}")
                assertEquals(1L, ecu.v[1059]); assertEquals(0L, ecu.v[14])
                assertEquals(0L, t.rows(14)!![0][0]); assertEquals(1L, t.rows(1059)!![0][0])
            } } finally { live.close() }
        }
        // 直寫：送幀的前一刻被鎖了
        run {
            val t = tune(); val def = t.definition(1)!!
            val ecu = OneCell(12)
            val live = LiveTuning(ecu, t, snap(def, 12), this, debounceMs = 10_000, verifyMs = 10_000)
            try { withTimeout(10_000) {
                val inBlock = CompletableDeferred<Unit>(); val go = CompletableDeferred<Unit>()
                val w = async { runCatching { live.externalWrite(listOf(1)) { beforeFrame -> inBlock.complete(Unit); go.await(); beforeFrame(); ecu.value = 1 } } }
                inBlock.await()
                val r = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { live.restore(mapOf(1 to listOf(longArrayOf(10))), commit = true) }
                go.complete(Unit)
                val e = w.await().exceptionOrNull()
                assertNotNull(e); assertEquals(LiveTuning.HELD_FIRST, e.message)
                assertTrue(r.await().ok)
                assertEquals(1, ecu.writes, "只有還原寫了"); assertEquals(10L, ecu.value); assertEquals(10L, t.rows(1)!![0][0])
                assertFalse(live.editLocked(1))
            } } finally { live.close() }
        }
        // 直寫：關衝突（這裡是讀到衝突本來就關著）的期間被鎖了——排著的修改、衝突都沒問題，但開始 block 之前再看一次鎖：不跑
        run {
            val v = mapOf(14 to 0L, 1059 to 0L, 60 to 0L, 42 to 0L)
            val t = switches(v); val ecu = Bank(v).apply { gateId = 1059; gate = CompletableDeferred() }
            val live = bankLive(t, ecu, this)
            try { withTimeout(10_000) {
                var ran = false
                val w = async { runCatching { live.externalWrite(listOf(14), turnsOn = mapOf(14 to 1L)) { ran = true; ecu.v[14] = 1 } } }
                ecu.gateReached.await()
                val backup = v.mapValues { listOf(longArrayOf(it.value)) }
                val r = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { live.restore(backup, commit = true) }
                ecu.gateId = null; ecu.gate!!.complete(Unit)
                val e = w.await().exceptionOrNull()
                assertNotNull(e); assertEquals(LiveTuning.HELD_FIRST, e.message)
                assertFalse(ran)
                assertTrue(r.await().ok)
                assertTrue(ecu.log.isEmpty(), ecu.log.toString()); assertEquals(0L, ecu.v[14])
            } } finally { live.close() }
        }
        // 直寫：還在送排著的修改時就被鎖了——block 根本不跑
        run {
            val t = tune(); val def = t.definition(1)!!
            val ecu = OneCell(12)
            val live = LiveTuning(ecu, t, snap(def, 12), this, debounceMs = 10_000, verifyMs = 10_000)
            try { withTimeout(10_000) {
                t.setRaw(1, Cell(0, 0), 11); live.onEdited(1); live.pending()
                ecu.holdRead = CompletableDeferred()
                var ran = false
                val w = async { runCatching { live.externalWrite(listOf(1)) { ran = true } } }
                ecu.readStarted.await()
                val r = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { live.restore(mapOf(1 to listOf(longArrayOf(10))), commit = true) }
                ecu.holdRead!!.complete(Unit); ecu.holdRead = null
                assertNotNull(w.await().exceptionOrNull())
                assertFalse(ran)
                assertTrue(r.await().ok)
                assertEquals(1, ecu.writes); assertEquals(10L, ecu.value)
            } } finally { live.close() }
        }
    }

    /**
     * B6：功能頁的互斥開關沒開成（衝突的功能關不掉）：在同一件全寫工作裡只把沒開成的位元換回 ECU 上的值，
     * 同一張表其他還沒送的修改留著、照常送。表 42：bit 0 還在等停手，再開 bit 2；ECU 拒絕關 AT——
     * bit 2 換回 0、bit 0 還在待送，之後送出去的是 0x01。之前是整張全讀，bit 0 一起被蓋掉。
     */
    @Test fun aBlockedSwitchIsRevertedWithoutLosingOtherUnsentEdits() = runBlocking<Unit> {
        val v = mapOf(14 to 1L, 1059 to 0L, 60 to 0L, 42 to 0x00L)
        val t = switches(v); val ecu = Bank(v).apply { refuse = setOf(14) }
        val live = bankLive(t, ecu, this)
        try { withTimeout(10_000) {
            t.setRaw(42, Cell(0, 0), 0x01); live.onEdited(42)
            withTimeout(5_000) { while (live.states.value[42] != LiveTuning.TableState.Pending) delay(5) }
            t.setRaw(42, Cell(0, 0), 0x05); live.onEdited(42)
            val st = live.writeTable(42, revertBlocked = true)
            assertIs<LiveTuning.TableState.Failed>(st)
            assertTrue(st.reason.startsWith(LiveTuning.INTERLOCK), st.reason)
            assertEquals(0x01L, t.rows(42)!![0][0], "bit 2 換回 ECU 上的值，bit 0 留著")
            assertEquals(LiveTuning.TableState.Pending, live.states.value[42], "bit 0 還在待送")
            assertTrue(ecu.log.isEmpty(), ecu.log.toString())
            assertTrue(live.writable(42), "全寫的凍結解除了")
            assertEquals(LiveTuning.TableState.Synced, live.flushAll()[42])
            assertEquals(listOf("42=1"), ecu.log.toList())
            assertEquals(0x01L, ecu.v[42]); assertEquals(1L, ecu.v[14])
            assertEquals(LiveTuning.TableState.Synced, live.states.value[42])
            assertFalse(ecu.atWithIdleSound)
        } } finally { live.close() }
    }

    /** B6：整格的開關沒開成：換回 ECU 上的值、沒有待送、狀態結清（不留著「開」等下次再送）。不帶 revertBlocked 的（表格編輯器）照舊留著、標成失敗。 */
    @Test fun aBlockedWholeCellSwitchIsRevertedOnlyWhenAsked() = runBlocking<Unit> {
        val v = mapOf(14 to 0L, 1059 to 1L, 60 to 0L, 42 to 0L)
        val t = switches(v); val ecu = Bank(v).apply { refuse = setOf(1059) }
        val live = bankLive(t, ecu, this)
        try { withTimeout(10_000) {
            t.setRaw(14, Cell(0, 0), 1); live.onEdited(14)
            var st = live.writeTable(14)
            assertIs<LiveTuning.TableState.Failed>(st)
            assertEquals(1L, t.rows(14)!![0][0]); assertIs<LiveTuning.TableState.Failed>(live.states.value[14]); assertTrue(live.hasUnsent())
            st = live.writeTable(14, revertBlocked = true)
            assertIs<LiveTuning.TableState.Failed>(st); assertTrue(st.reason.startsWith(LiveTuning.INTERLOCK), st.reason)
            assertEquals(0L, t.rows(14)!![0][0])
            assertEquals(LiveTuning.TableState.Synced, live.states.value[14], "不留著「開」等下次再送"); assertEquals(0L, ecu.v[14])
            live.flushAll()
            assertFalse(ecu.log.any { it.startsWith("14=") }, ecu.log.toString())
        } } finally { live.close() }
    }

    /**
     * B6：換回的那一刻畫面剛交來、還排在通道裡的修改（同一格的 bit 1）不會被丟掉：換回只動沒開成的 bit 2，
     * bit 0、bit 1 都留著待送。
     */
    @Test fun anEditQueuedWhileABlockedSwitchIsRevertedIsKept() = runBlocking<Unit> {
        val v = mapOf(14 to 1L, 1059 to 0L, 60 to 0L, 42 to 0x00L)
        val t = switches(v); val ecu = Bank(v).apply { refuse = setOf(14) }
        var live: LiveTuning? = null
        var armed = false
        val editor = object : LiveEditor {
            override suspend fun onUi(block: () -> Unit) {
                // 關 AT 失敗、它的鎖解開之後的那一趟（換回開關）：畫面在這之前硬交來一筆 bit 1
                if (armed && ecu.log.isEmpty() && live!!.held.value.isEmpty() && live!!.states.value[14] is LiveTuning.TableState.Refused) {
                    armed = false; t.setRaw(42, Cell(0, 0), t.rows(42)!![0][0] or 0x02); live!!.onEdited(42)
                }
                block()
            }
            override fun load(absId: Int, rows: List<LongArray>): Boolean = t.loadRows(absId, rows, undoable = true)
            override fun externallyChanged(absId: Int) = t.forgetUndo(absId)
        }
        live = bankLive(t, ecu, this, editor = editor)
        try { withTimeout(10_000) {
            t.setRaw(42, Cell(0, 0), 0x05); live.onEdited(42)
            armed = true
            val st = live.writeTable(42, revertBlocked = true)
            assertIs<LiveTuning.TableState.Failed>(st)
            assertFalse(armed, "沒有碰到換回的那一趟")
            assertEquals(0x03L, t.rows(42)!![0][0])
            live.flushAll()
            assertEquals(0x03L, ecu.v[42], ecu.log.toString())
            assertFalse(ecu.log.any { it == "42=5" || it == "42=7" }, ecu.log.toString())
            assertFalse(ecu.atWithIdleSound)
        } } finally { live.close() }
    }

    // ---- 第 30 輪（Sol 第 29 輪）----

    /** Super XX 的合成 ECU：14 跟著 1500（1500 開著時 14 讀起來是開、直接寫 14 不生效）；怠速音效的獨立開關 1571、1572。 */
    private fun superXx(at: Long): Pair<Map<Int, Long>, (Bank) -> Unit> =
        mapOf(14 to at, 1500 to at, 1059 to 0L, 60 to 0L, 42 to 0L, 1571 to 0L, 1572 to 0L) to { b -> b.follow = 14 to 1500; b.proAt = 1500; b.idle = listOf(1571, 1572) }

    /**
     * B1：Super XX 的自動調校 14 跟著超級自動調校 1500。超級自動調校開著時打開窄域／寬域閉迴路、怠速音效：先關 1500（控制來源），
     * 14 跟著變成關、不用寫，才開要開的那一個。之前規則先關 14：寫了不生效、讀回還開著就停，永遠輪不到關 1500，開不了。
     */
    @Test fun superXxTurnsProAtOffBeforeTheAutoTuneSwitchThatFollowsIt() = runBlocking<Unit> {
        for ((id, value) in listOf(60 to 1L, 1059 to 1L, 1571 to 1L, 1572 to 1L, 42 to 0x04L)) {
            val (v, setup) = superXx(1)
            val t = switches(v); val ecu = Bank(v).also(setup)
            val live = bankLive(t, ecu, this, platform = EcuPlatform.SUPER_XX)
            try { withTimeout(10_000) {
                t.setRaw(id, Cell(0, 0), value); live.onEdited(id)
                assertEquals(LiveTuning.TableState.Synced, live.flushAll()[id], "$id")
                assertEquals(listOf("1500=0", "$id=$value"), ecu.log.toList(), "$id：只關控制來源，不寫跟著它的 14")
                assertEquals(0L, t.rows(1500)!![0][0], "$id"); assertEquals(0L, t.rows(14)!![0][0], "$id：編輯器跟著 ECU")
                assertEquals(value, t.rows(id)!![0][0], "$id")
                assertFalse(ecu.atWithIdleSound, "$id"); assertFalse(live.hasUnsent()); assertTrue(live.held.value.isEmpty())
            } } finally { live.close() }
        }
    }

    /**
     * B1（同類）：跟著別張表變的開關自己關不了（調校檔沒帶、開始時沒讀到）時，只能讀 ECU 確認——也要等控制來源關了才讀。
     * 之前「只能讀」的表一律最先看：1500 還開著，14 讀起來是開，一幀都沒寫就擋掉了。
     */
    @Test fun aFollowingSwitchThatCanOnlyBeReadIsCheckedAfterItsSourceIsTurnedOff() = runBlocking<Unit> {
        for (mode in listOf("not in the tune", "not read at start")) {
            val (v, setup) = superXx(1)
            val t = switches(v, omit = if (mode == "not in the tune") setOf(14) else emptySet()); val ecu = Bank(v).also(setup)
            val live = bankLive(t, ecu, this, unreadable = if (mode == "not read at start") setOf(14) else emptySet(), platform = EcuPlatform.SUPER_XX)
            try { withTimeout(10_000) {
                t.setRaw(60, Cell(0, 0), 1); live.onEdited(60)
                assertEquals(LiveTuning.TableState.Synced, live.flushAll()[60], mode)
                assertEquals(listOf("1500=0", "60=1"), ecu.log.toList(), mode)
            } } finally { live.close() }
        }
        // 控制來源關了、跟著的那一個卻還開著（SxS：14 不一定跟著 1580）：照樣擋，要開的不開；已經關掉的 1580 維持關著
        run {
            val v = mapOf(14 to 1L, 1580 to 1L, 1059 to 0L, 60 to 0L, 42 to 0L, 1605 to 0L, 1606 to 0L)
            val t = switches(v, omit = setOf(14)); val ecu = Bank(v)
            val live = bankLive(t, ecu, this, platform = EcuPlatform.SXS)
            try { withTimeout(10_000) {
                t.setRaw(60, Cell(0, 0), 1)
                val st = live.writeTable(60)
                assertIs<LiveTuning.TableState.Failed>(st)
                assertTrue(st.reason.startsWith(LiveTuning.INTERLOCK) && "T14" in st.reason, st.reason)
                assertEquals(listOf("1580=0"), ecu.log.toList()); assertEquals(0L, ecu.v[60])
            } } finally { live.close() }
        }
    }

    /**
     * 包一個記憶體 ECU：寫入交給連線之後、寫入幀交付之前先停住（像排在連線的操作鎖、RPC 鎖、送幀鎖後面），
     * 放行後才叫 beforeFirstFrame（[io]＝在 I/O 執行緒上叫，像真的傳輸）、才寫。
     */
    private class SlowLink(val inner: SdoPort, val stopAt: Int = 1, val io: Boolean = false) : SdoPort {
        val gate = CompletableDeferred<Unit>()
        val reached = CompletableDeferred<Unit>()
        private var n = 0
        override suspend fun read(index: Int, sub: Int, block: Boolean) = inner.read(index, sub, block)
        override suspend fun write(index: Int, sub: Int, data: ByteArray) = write(index, sub, data) {}
        override suspend fun write(index: Int, sub: Int, data: ByteArray, beforeFirstFrame: () -> Unit) {
            if (++n == stopAt) { reached.complete(Unit); gate.await() }
            if (io) kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { beforeFirstFrame() } else beforeFirstFrame()
            inner.write(index, sub, data)
        }
    }

    /**
     * B2：寫回備份從呼叫那一刻就鎖。這時一筆修改已經過了送前的檢查、交給連線、還在等連線的鎖（還沒有任何幀交出去）——
     * 輪到它真的要送的那一刻再看一次鎖：不送。之前最後一次檢查在交給連線之前，等鎖的期間上鎖擋不住，11 先寫進去、還原才改回 10。
     */
    @Test fun anEditWaitingForTheLinkIsNotWrittenOnceACommittedRestoreLocks() = runBlocking<Unit> {
        for (io in listOf(false, true)) {
            val t = tune(); val def = t.definition(1)!!
            val ecu = OneCell(12)
            val seen = java.util.Collections.synchronizedList(ArrayList<Long>())
            val port = SlowLink(object : SdoPort {
                override suspend fun read(index: Int, sub: Int, block: Boolean) = ecu.read(index, sub, block)
                override suspend fun write(index: Int, sub: Int, data: ByteArray) { seen += data[0].toLong() and 0xFF; ecu.write(index, sub, data) }
            }, io = io)
            val live = LiveTuning(port, t, snap(def, 12), this, debounceMs = 10_000, verifyMs = 10_000)
            try { withTimeout(10_000) {
                t.setRaw(1, Cell(0, 0), 11); live.onEdited(1); live.pending()
                val sending = async { live.flushAll() }
                port.reached.await()
                val r = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { live.restore(mapOf(1 to listOf(longArrayOf(10))), commit = true) }
                assertTrue(live.editLocked(1))
                port.gate.complete(Unit)
                assertEquals(LiveTuning.TableState.Pending, sending.await()[1], "io=$io：沒送，不算確認")
                assertTrue(r.await().ok)
                assertEquals(listOf(10L), seen.toList(), "io=$io：只寫了備份的值")
                assertEquals(10L, ecu.value); assertEquals(10L, t.rows(1)!![0][0])
                assertFalse(live.editLocked(1)); assertFalse(live.hasUnsent())
                live.flushAll()
                assertEquals(listOf(10L), seen.toList(), "作廢的修改之後也不會送")
            } } finally { live.close() }
        }
    }

    /** B2：「這張表開始了」也在第一幀交付的那一刻才算。第一列已經交出去、第二列還在等連線的鎖時被鎖：照舊整張做完（不留寫一半的表），還原排在後面。 */
    @Test fun aTableWhoseFirstFrameWasHandedOverIsFinishedEvenIfLockedWhileTheNextRowWaitsForTheLink() = runBlocking<Unit> {
        val t = twoRows(10, 20)
        val ecu = Rows(10, 20)
        val wrote = java.util.Collections.synchronizedList(ArrayList<String>())
        val port = SlowLink(object : SdoPort {
            override suspend fun read(index: Int, sub: Int, block: Boolean) = ecu.read(index, sub, block)
            override suspend fun write(index: Int, sub: Int, data: ByteArray) { wrote += "$sub=${data[0].toLong() and 0xFF}"; ecu.write(index, sub, data) }
        }, stopAt = 2)
        val live = LiveTuning(port, t, snapRows(t, 10, 20), this, debounceMs = 10_000, verifyMs = 10_000)
        try { withTimeout(10_000) {
            t.setRaw(1, Cell(0, 0), 11); t.setRaw(1, Cell(1, 0), 21); live.onEdited(1); live.pending()
            val sending = async { live.flushAll() }
            port.reached.await()
            assertEquals(listOf("0=11"), wrote.toList())
            val r = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                live.restore(mapOf(1 to listOf(longArrayOf(10), longArrayOf(20))), commit = true)
            }
            port.gate.complete(Unit)
            sending.await()
            assertTrue(r.await().ok)
            assertEquals(listOf("0=11", "1=21", "0=10", "1=20"), wrote.toList())
            assertEquals(10L, t.rows(1)!![0][0]); assertEquals(20L, t.rows(1)!![1][0])
        } } finally { live.close() }
    }

    /** B2（同類）：互斥關衝突的寫入也在交付的那一刻再看鎖——關 1059 的那一筆還在等連線時，寫回備份鎖了它：不寫，要開的 AT 也不開；還原照做。 */
    @Test fun anInterlockWriteWaitingForTheLinkIsNotSentOnceACommittedRestoreLocks() = runBlocking<Unit> {
        val v = mapOf(14 to 0L, 1059 to 1L, 60 to 0L, 42 to 0L)
        val t = switches(v); val ecu = Bank(v).apply { writeGateId = 1059; writeGate = CompletableDeferred() }
        val live = bankLive(t, ecu, this)
        try { withTimeout(10_000) {
            t.setRaw(14, Cell(0, 0), 1)
            val w = async { live.writeTable(14) }
            ecu.writeGateReached.await()
            val backup = v.mapValues { listOf(longArrayOf(it.value)) }
            val r = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { live.restore(backup, commit = true) }
            ecu.writeGateId = null; ecu.writeGate!!.complete(Unit)
            val st = w.await()
            assertIs<LiveTuning.TableState.Failed>(st)
            assertTrue(st.reason.startsWith(LiveTuning.INTERLOCK) && "another ECU operation" in st.reason, st.reason)
            assertTrue(r.await().ok)
            assertTrue(ecu.log.isEmpty(), "還原前後都沒有多寫：${ecu.log}")
            assertEquals(1L, ecu.v[1059]); assertEquals(0L, ecu.v[14])
            assertEquals(0L, t.rows(14)!![0][0]); assertEquals(1L, t.rows(1059)!![0][0])
            assertTrue(live.held.value.isEmpty())
        } } finally { live.close() }
    }

    /**
     * B3：寫回備份會處理定義檔裡的學習開關——開始時讀不到、不在備份裡的也一樣（先確認關掉）。還原鎖的範圍要跟它寫的範圍同一批：
     * 開始時沒讀到的自動調校（14），儀表直寫「開 AT」停在送幀前的時候使用者確認了寫回備份——直寫真的要送的那一刻看到鎖，不送。
     * 之前還原的鎖濾掉開始時沒讀到的表、直寫也只看開始時讀到的表：AT 先被打開，還原才把它關掉。
     */
    @Test fun aDirectWriteDoesNotGetAheadOfARestoreForASwitchNotReadAtStart() = runBlocking<Unit> {
        val v = mapOf(14 to 0L, 1059 to 0L, 60 to 0L, 42 to 0L)
        val t = switches(v); val ecu = Bank(v)
        val live = bankLive(t, ecu, this, unreadable = setOf(14))
        try { withTimeout(10_000) {
            assertNull(live.ecuRows(14), "開始時沒讀到")
            val inBlock = CompletableDeferred<Unit>(); val go = CompletableDeferred<Unit>()
            val w = async { runCatching { live.externalWrite(listOf(14), turnsOn = mapOf(14 to 1L)) { beforeFrame -> inBlock.complete(Unit); go.await(); beforeFrame(); ecu.v[14] = 1 } } }
            inBlock.await()
            val backup = v.filterKeys { it != 14 }.mapValues { listOf(longArrayOf(it.value)) }
            val r = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { live.restore(backup, learning = Learning.tables(EcuPlatform.MINI_X), commit = true) }
            go.complete(Unit)
            val e = w.await().exceptionOrNull()
            assertNotNull(e); assertEquals(LiveTuning.HELD_FIRST, e.message)
            r.await()
            assertEquals(0L, ecu.v[14], "AT 沒有被打開過")
            assertTrue(ecu.log.none { it.startsWith("14=") }, ecu.log.toString())
            assertTrue(live.held.value.isEmpty(), "還原做完鎖都解開：${live.held.value}")
        } } finally { live.close() }
    }

    /**
     * B4：功能頁只按了一個位元（回火頁的怠速音效，表 42 的 bit 2）。同一格的 bit 4 是先前從表格編輯器打開、互斥沒過留著的修改：
     * 這次互斥又沒過，只把這個控制項的 bit 2 換回 ECU 上的值；bit 4 照表格那條路的規則留著，之後衝突解除了照常送出。
     * 之前換回的是整格裡所有沒開成的位元，bit 4 的待送一起被結清。
     */
    @Test fun aBlockedPageBitDoesNotRevertAnotherEditsBitInTheSameCell() = runBlocking<Unit> {
        val v = mapOf(14 to 1L, 1059 to 0L, 60 to 0L, 42 to 0x00L)
        val t = switches(v); val ecu = Bank(v).apply { refuse = setOf(14) }
        val live = bankLive(t, ecu, this)
        try { withTimeout(10_000) {
            // 表格編輯器：開 bit 4，互斥沒過，內容留著、標成失敗
            t.setRaw(42, Cell(0, 0), 0x10); live.onEdited(42)
            assertIs<LiveTuning.TableState.Failed>(live.flushAll()[42])
            assertEquals(0x10L, t.rows(42)!![0][0]); assertTrue(live.hasUnsent())
            // 功能頁：再開 bit 2
            t.setRaw(42, Cell(0, 0), 0x14); live.onEdited(42)
            val st = live.writeTable(42, revertBlocked = true, revertMask = 0x04)
            assertIs<LiveTuning.TableState.Failed>(st); assertTrue(st.reason.startsWith(LiveTuning.INTERLOCK), st.reason)
            assertEquals(0x10L, t.rows(42)!![0][0], "只換回 bit 2；bit 4 留著")
            assertTrue(live.hasUnsent(), "bit 4 還在待送")
            assertTrue(ecu.log.none { it.startsWith("42=") }, ecu.log.toString())
            // 這個控制項的位元不在沒開成的位元裡（按的是 bit 0，沒開成的是別筆修改的 bit 4）：什麼都不換回，照表格那條路標成失敗、內容留著
            t.setRaw(42, Cell(0, 0), 0x11); live.onEdited(42)
            assertIs<LiveTuning.TableState.Failed>(live.writeTable(42, revertBlocked = true, revertMask = 0x01))
            assertEquals(0x11L, t.rows(42)!![0][0]); assertIs<LiveTuning.TableState.Failed>(live.states.value[42])
            t.setRaw(42, Cell(0, 0), 0x10); live.onEdited(42)
            // 衝突解除（AT 在 ECU 上關了）：留著的 bit 4 照常送出
            ecu.v[14] = 0
            assertEquals(LiveTuning.TableState.Synced, live.flushAll()[42])
            assertEquals(listOf("42=16"), ecu.log.filter { it.startsWith("42=") })
            assertEquals(0x10L, ecu.v[42]); assertFalse(ecu.atWithIdleSound)
        } } finally { live.close() }
    }

    /**
     * 關衝突以最後整張重讀到的值為準，兩個方向都是：寫入收到 ACK、那一列讀回還開著，接著整張重讀已經關了（韌體慢一拍才生效）——算關了，要開的照開。
     * 之前看到那一列讀回還開著就回報失敗，拒絕一次已經可以安全繼續的切換。重讀也還開著的（回 ACK 但不收）照舊擋。
     */
    @Test fun aConflictThatIsOffAtTheFinalReReadDoesNotBlockEvenIfItsRowReadBackLagged() = runBlocking<Unit> {
        val v = mapOf(14 to 0L, 1059 to 1L, 60 to 0L, 42 to 0L)
        val t = switches(v); val ecu = Bank(v).apply { lazy = 1059 }
        val live = bankLive(t, ecu, this)
        try { withTimeout(10_000) {
            t.setRaw(14, Cell(0, 0), 1)
            assertEquals(LiveTuning.TableState.Synced, live.writeTable(14))
            assertEquals(listOf("1059=0", "14=1"), ecu.log.toList())
            assertEquals(0L, ecu.v[1059]); assertEquals(1L, ecu.v[14])
            assertEquals(0L, t.rows(1059)!![0][0]); assertEquals(1L, t.rows(14)!![0][0])
        } } finally { live.close() }
        run {
            val t2 = switches(v); val stuck = Bank(v).apply { this.stuck = setOf(1059) }
            val live2 = bankLive(t2, stuck, this)
            try { withTimeout(10_000) {
                t2.setRaw(14, Cell(0, 0), 1)
                val st = live2.writeTable(14)
                assertIs<LiveTuning.TableState.Failed>(st); assertTrue("still on" in st.reason, st.reason)
                assertEquals(0L, stuck.v[14])
            } } finally { live2.close() }
        }
    }

    // ---- 第 31 輪（Sol 第 30 輪）----

    /**
     * 關衝突：寫入收到 ACK，接著那一列的讀回逾時，最後整張重讀到的是關的——算關了，要開的照開（之前讀回一出錯就回報失敗，
     * 重讀已經把編輯器同步成關的了，AT 卻開不成）。寫入本身被拒的照舊擋（[aConflictThatCannotBeTurnedOffKeepsTheSwitchOff]）。
     */
    @Test fun aConflictWhoseRowReadBackTimesOutAfterTheAckIsJudgedByTheFinalReRead() = runBlocking<Unit> {
        val v = mapOf(14 to 0L, 1059 to 1L, 60 to 0L, 42 to 0L)
        val t = switches(v); val ecu = Bank(v).apply { readTimesOutAfterWrite = 1059 }
        val live = bankLive(t, ecu, this)
        try { withTimeout(10_000) {
            t.setRaw(14, Cell(0, 0), 1)
            assertEquals(LiveTuning.TableState.Synced, live.writeTable(14))
            assertEquals(listOf("1059=0", "14=1"), ecu.log.toList())
            assertEquals(0L, t.rows(1059)!![0][0]); assertEquals(1L, t.rows(14)!![0][0])
            assertFalse(ecu.bothOn)
        } } finally { live.close() }
        // 讀回讀不到、整張重讀也讀不到：確認不了，不開；那張表鎖著等重讀
        run {
            val t2 = switches(v); val ecu2 = Bank(v).apply { unreadableAfterWrite = 1059 }
            val live2 = bankLive(t2, ecu2, this)
            try { withTimeout(10_000) {
                t2.setRaw(14, Cell(0, 0), 1)
                val st = live2.writeTable(14)
                assertIs<LiveTuning.TableState.Failed>(st)
                assertTrue(st.reason.startsWith(LiveTuning.INTERLOCK), st.reason)
                assertEquals(listOf("1059=0"), ecu2.log.toList()); assertEquals(0L, ecu2.v[14])
                assertTrue(1059 in live2.held.value, "寫過、沒重讀到：鎖著")
            } } finally { live2.close() }
        }
    }
}
