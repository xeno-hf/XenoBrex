package xb.app

import okio.Path.Companion.toOkioPath

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import rx.protocol.CanId
import rx.protocol.Frame
import rx.protocol.FrameParser
import xb.link.Amc
import xb.link.EcuLink
import xb.link.LiveTuning
import xb.link.Transport
import xb.tune.Cell
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * 關視窗的防護、存檔後的基準，以及金鑰樣本的讀取上限。
 * 用自造的定義、單表與管線；不開網路，也不需要素材。
 */
class CloseAndRebaseTest {
    /** 表 20 有 256 列、每列 4 bytes：整包寫入會超過一塊，中途才有東西可以打斷。 */
    private class Fixture : AutoCloseable {
        val dir = Files.createTempDirectory("xb-close-test").toFile()
        val defs = File(dir, "defs").apply { mkdirs() }
        val file = File(dir, "synthetic.xml")
        val values: Map<Int, List<LongArray>> = linkedMapOf(
            1 to listOf(longArrayOf(10)),
            20 to List(256) { longArrayOf(it.toLong()) },
            1001 to listOf(longArrayOf(2561)),
            1002 to listOf(longArrayOf(1)),
            1016 to listOf(longArrayOf(7)),
        )
        val widths = mapOf(1 to 1, 20 to 4, 1001 to 4, 1002 to 1, 1016 to 1)
        val state: AppState

        init {
            fun tinf(id: Int, x: Int, y: Int, cell: Int, max: String) =
                "$id,$x,$y,$cell,0,0,0,0,$max,0,1,1,0,_,_,Others,0,_,_,_,_,_,_,_,_"
            val shapes = mapOf(1 to tinf(1, 0, 0, 1, "255"), 20 to tinf(20, 1, 256, 4, "255"),
                1001 to tinf(1001, 0, 0, 4, "4294967295"), 1002 to tinf(1002, 0, 0, 1, "255"), 1016 to tinf(1016, 0, 0, 1, "255"))
            val tabs = shapes.entries.joinToString("") { (id, inf) ->
                """<Tab name="Synthetic$id" absid="$id"><Tinf>$inf</Tinf><Ver c_version="7" status="En"><Model name="Synthetic" mid="10">1</Model></Ver></Tab>"""
            }
            File(defs, "ControlFile_S3.xml").writeText("<ECUControlFile><Parameters>$tabs</Parameters></ECUControlFile>")
            File(defs, "ScaleData.xml").writeText("<ScaleData/>")
            val rows = values.entries.joinToString("") { (id, list) ->
                "<Table name=\"Synthetic$id\" absid=\"$id\">\n" + list.joinToString("\n") { it.joinToString(",") } + "\n</Table>"
            }
            file.writeText("<AMC_File><MAP_Type>AMX</MAP_Type><V_Code>1</V_Code><C_Code>7</C_Code><A_Code>1</A_Code><Table_ID>00_00_10_01</Table_ID><LastSaveTime/><CarNote/><IO_Config/><TableValue>$rows</TableValue></AMC_File>")
            state = AppState(Settings(File(dir, "settings.properties")), defs, File(dir, "no-keys"))
            state.logToFile = false
            state.ecuBackupDir = File(dir, "backups").toOkioPath()
            assertTrue(state.open(file), state.error)
        }

        override fun close() { dir.deleteRecursively() }
    }

    /** 只有表、沒有監控串流的 ECU。 */
    private class Wire(private val rows: Map<Int, List<LongArray>>, private val widths: Map<Int, Int>) : Transport {
        private val input = Channel<ByteArray>(Channel.UNLIMITED)
        private val table = LinkedHashMap<Int, MutableMap<Int, ByteArray>>()
        val sent = ArrayList<Frame>()
        var cCode = 7
        var writes = 0
        var amcBlocks = 0
        var amcCompleted = false
        /** 這一塊的第一個資料幀先停住，讓測試從中要求關視窗。 */
        var pauseBlock: Int? = null
        /** 整包寫完後的讀回全部都失敗（驗證不通過）。 */
        var failAfterAmc = false
        val paused = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        private var expectedBlocks = 1
        /** 目前收到第幾塊（只有每塊的第一幀帶著塊號）。 */
        private var currentBlock = 0

        init {
            for ((id, list) in rows) {
                val w = widths.getValue(id)
                val bySub = LinkedHashMap<Int, ByteArray>()
                for ((sub, row) in list.withIndex()) bySub[sub] = ByteArray(w) { k -> (row[0] ushr (8 * k)).toByte() }
                table[0x3000 + id] = bySub
            }
            reply(Frame(CanId.ecuHeartbeat(1), byteArrayOf(5)))
        }

        fun cell(absId: Int, sub: Int = 0): Long {
            val bytes = table.getValue(0x3000 + absId).getValue(sub)
            var v = 0L
            for (k in bytes.indices) v = v or ((bytes[k].toLong() and 0xFF) shl (8 * k))
            return v
        }

        private fun reply(f: Frame) { input.trySend(f.encode()) }

        private fun upload(f: Frame, bytes: ByteArray) {
            val data = byteArrayOf((0x43 or ((4 - bytes.size) shl 2)).toByte(), f.data[1], f.data[2], f.data[3]) + bytes + ByteArray(4 - bytes.size)
            reply(Frame(CanId.rpcReply(1), data))
        }

        private val parser = FrameParser { f ->
            sent += f
            when {
                f.canId == CanId.SYS && f.u8(0) == 0x88 -> reply(Frame(CanId.LOGIN_REPLY, byteArrayOf(0x89.toByte(), 0)))
                f.canId == CanId.SYS && f.u8(0) == Amc.REQUEST -> {
                    val size = (f.u8(3) shl 8) or f.u8(4)
                    expectedBlocks = (size + Amc.BLOCK - 1) / Amc.BLOCK
                    reply(Frame(CanId.LOGIN_REPLY, byteArrayOf(0x31, 0)))
                }
                f.canId == CanId.SYS && f.u8(0) == Amc.DATA && f.u8(1) == 1 -> currentBlock = f.u8(2)
                f.canId == CanId.SYS && f.u8(0) == Amc.DATA && f.u8(1) == 171 -> {
                    val block = currentBlock
                    val last = block == expectedBlocks - 1
                    amcBlocks = block + 1
                    if (last) amcCompleted = true
                    reply(Frame(CanId.LOGIN_REPLY, byteArrayOf(0x33, block.toByte(), (if (last) 2 else 0).toByte())))
                }
                f.canId == CanId.rpc(1) && f.u8(0) == 0x40 -> {
                    val index = f.u8(1) or (f.u8(2) shl 8); val sub = f.u8(3)
                    when {
                        index == 0x1018 -> upload(f, byteArrayOf((if (sub == 8) cCode else 1).toByte()))
                        index == 0x1008 -> upload(f, byteArrayOf('S'.code.toByte()))
                        amcCompleted && failAfterAmc -> reply(Frame(CanId.rpcReply(1), byteArrayOf(0x80.toByte(), f.data[1], f.data[2], f.data[3], 0, 0, 2, 6)))
                        else -> upload(f, table[index]?.get(sub) ?: error("unexpected read: $index/$sub"))
                    }
                }
                f.canId == CanId.rpc(1) && f.u8(0) in setOf(0x23, 0x27, 0x2B, 0x2F) -> {
                    val index = f.u8(1) or (f.u8(2) shl 8); val sub = f.u8(3)
                    val n = 4 - ((f.u8(0) shr 2) and 3)
                    table.getOrPut(index) { LinkedHashMap() }[sub] = f.data.copyOfRange(4, 4 + n)
                    writes++
                    reply(Frame(CanId.rpcReply(1), byteArrayOf(0x60, f.data[1], f.data[2], f.data[3])))
                }
            }
        }

        /** 送出去的每一幀先看是不是要停住的那一幀，再交給上面那台 ECU。 */
        override suspend fun send(bytes: ByteArray) {
            var f: Frame? = null
            FrameParser { f = it }.feed(bytes)
            val frame = f
            if (frame != null && frame.canId == CanId.SYS && frame.u8(0) == Amc.DATA && frame.u8(1) == 1 && frame.u8(2) == pauseBlock) {
                pauseBlock = null
                paused.complete(Unit)
                release.await()
            }
            parser.feed(bytes)
        }

        override suspend fun receive(): ByteArray? = input.receiveCatching().getOrNull()

        /** App（EcuLink.close）關了幾次傳輸。 */
        @Volatile var closedByApp = 0
        override fun close() { closedByApp++; input.close() }
        /** 對方關掉連線：reader 收到 EOF；不算 App 關的。 */
        fun hangUp() { input.close() }
    }

    private fun controller(f: Fixture, wire: Wire): EcuController = EcuController(f.state) { _, _, scope, log ->
        EcuLink(wire, scope, EcuLink.Timing(0, 0, 60_000, 300, 300, 300), log)
    }

    private suspend fun awaitReady(state: AppState) = withTimeout(10_000) {
        while (state.ecu is EcuPhase.Connecting || state.ecu is EcuPhase.Reading) delay(5)
    }

    private suspend fun close(ctrl: EcuController, scope: CoroutineScope, state: AppState) {
        ctrl.disconnect(scope)
        withTimeout(10_000) { while (state.ecu != null) delay(5) }
    }

    @Test fun closeRequestDuringMultiBlockTransferNeitherCancelsNorExits() = runBlocking {
        Fixture().use { f ->
            val wire = Wire(f.values, f.widths); val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                assertIs<EcuPhase.Live>(f.state.ecu)
                wire.pauseBlock = 1
                ctrl.saveToEcu(this)
                val writing = assertIs<EcuPhase.Writing>(f.state.ecu)
                withTimeout(10_000) { wire.paused.await() }
                assertEquals(1, wire.amcBlocks) // 第一塊寫完了，第二塊正在送
                var exited = false
                assertFalse(ctrl.requestClose(this) { exited = true })
                assertFalse(exited)
                assertIs<EcuPhase.Writing>(f.state.ecu)
                assertTrue(writing.live.link.open.value)
                assertEquals(tr("close.waitWriting"), f.state.message)
                wire.release.complete(Unit)
                withTimeout(30_000) { while (f.state.ecu is EcuPhase.Writing) delay(5) }
                assertTrue(wire.amcCompleted)
                assertEquals(2, wire.amcBlocks)
                // 寫完而且驗證通過才真的關：連線收掉、回呼才發出
                withTimeout(10_000) { while (!exited) delay(5) }
                assertNull(f.state.ecu)
                assertFalse(writing.live.link.open.value)
            } finally { close(ctrl, this, f.state) }
        }
    }

    @Test fun closeDuringAFailedTransferKeepsTheAppOpen() = runBlocking {
        Fixture().use { f ->
            val wire = Wire(f.values, f.widths).apply { failAfterAmc = true }; val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                assertIs<EcuPhase.Live>(f.state.ecu)
                ctrl.saveToEcu(this)
                assertIs<EcuPhase.Writing>(f.state.ecu)
                var exited = false
                assertFalse(ctrl.requestClose(this) { exited = true })
                withTimeout(30_000) { while (f.state.ecu is EcuPhase.Writing) delay(5) }
                assertIs<EcuPhase.Recovery>(f.state.ecu)
                delay(200)
                assertFalse(exited, "寫入失敗時不能關掉")
                assertEquals(tr("close.writeStopped"), f.state.message)
            } finally { close(ctrl, this, f.state) }
        }
    }

    @Test fun closeAfterTheTransferStopsTheConnectionFirst() = runBlocking {
        Fixture().use { f ->
            val wire = Wire(f.values, f.widths); val ctrl = controller(f, wire)
            ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
            val p = assertIs<EcuPhase.Live>(f.state.ecu)
            var exited = false
            assertTrue(ctrl.requestClose(this) { exited = true })
            withTimeout(10_000) { while (!exited) delay(5) }
            assertNull(f.state.ecu)
            assertFalse(p.link.open.value)
            assertNull(f.state.liveValues)
        }
    }

    @Test fun revertAfterSavingLiveTuningTargetsTheSavedFile() = runBlocking {
        Fixture().use { f ->
            val wire = Wire(f.values, f.widths); val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                val p = assertIs<EcuPhase.Live>(f.state.ecu)
                val tune = f.state.tune!!
                f.state.select(1)
                f.state.setRaw(1, Cell(0, 0), 11, "synthetic")
                p.live.writeTable(1)
                assertEquals(11L, wire.cell(1))
                assertTrue(f.state.save())
                assertSame(tune, f.state.tune)
                assertFalse(f.state.hasChanges)
                val writes = wire.writes
                // 存完跟檔案一致：復原不動，也不會把舊的 10 排進 ECU
                f.state.revertTable()
                assertEquals(11L, tune.rows(1)!![0][0])
                assertEquals(writes, wire.writes)
                // 存檔後再改再復原：回到存檔的 11，不是檔案原本的 10
                f.state.setRaw(1, Cell(0, 0), 12, "synthetic")
                f.state.revertTable()
                assertEquals(11L, tune.rows(1)!![0][0])
                delay(1500) // 停手時間過了也不該送出任何東西
                assertEquals(writes, wire.writes)
                assertEquals(11L, wire.cell(1))
            } finally { close(ctrl, this, f.state) }
        }
    }

    @Test fun keySampleReadIsBounded() {
        val dir = Files.createTempDirectory("xb-key-sample").toFile()
        try {
            val chunk = ByteArray(64 * 1024) { 'A'.code.toByte() }
            val big = File(dir, "big.bin")
            big.outputStream().use { out -> var n = 0; while (n <= KeySample.LIMIT) { out.write(chunk); n += chunk.size } }
            val tooLarge = assertIs<KeySample.TooLarge>(KeySample.read(big))
            assertEquals(KeySample.LIMIT, tooLarge.limit)
            val small = File(dir, "small.bin").apply { writeText("QUJD") }
            assertEquals("QUJD", assertIs<KeySample.Bytes>(KeySample.read(small)).value.decodeToString())
            assertEquals(KeySample.Unreadable, KeySample.read(File(dir, "missing.bin")))
            assertEquals(KeySample.Unreadable, KeySample.read(null))
        } finally { dir.deleteRecursively() }
    }

    @Test fun oversizedEncryptedFileIsRejectedBeforeTheKeyPrompt() {
        Fixture().use { f ->
            val big = File(f.dir, "big.amx")
            val chunk = ByteArray(64 * 1024) { 'A'.code.toByte() }
            big.outputStream().use { out -> var n = 0; while (n <= KeySample.LIMIT) { out.write(chunk); n += chunk.size } }
            assertFalse(f.state.open(big))
            assertEquals(tr("keys.err.sampleTooLarge", KeySample.LIMIT / (1024 * 1024)), f.state.error)
            assertNull(f.state.keyPrompt?.sample)
        }
    }

    @Test fun liveWriteAfterSaveStillUsesTheSameTable() = runBlocking {
        Fixture().use { f ->
            val wire = Wire(f.values, f.widths); val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                val p = assertIs<EcuPhase.Live>(f.state.ecu)
                f.state.select(1)
                f.state.setRaw(1, Cell(0, 0), 11, "synthetic")
                assertTrue(f.state.save())
                f.state.setRaw(1, Cell(0, 0), 12, "synthetic")
                p.live.writeTable(1)
                assertEquals(12L, wire.cell(1))
                assertEquals(LiveTuning.TableState.Synced, p.live.states.value[1])
            } finally { close(ctrl, this, f.state) }
        }
    }
    // ---- iPad 進背景收尾、收尾合併、背景時間到期、QB 保活（Sol 第 2 輪 B1～B5） ----

    @Test fun settleDuringAWholeImageWriteWaitsForItAndReportsEachRequestOnce() = runBlocking {
        Fixture().use { f ->
            val wire = Wire(f.values, f.widths); val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                wire.pauseBlock = 1
                ctrl.saveToEcu(this)
                val writing = assertIs<EcuPhase.Writing>(f.state.ecu)
                withTimeout(10_000) { wire.paused.await() }
                val results = ArrayList<Boolean>()
                ctrl.settleAndDisconnect(this) { results += it }
                // 收尾中又來一次：合併到同一次，一起回報
                ctrl.settleAndDisconnect(this) { results += it }
                // 收尾中按斷線不會打斷寫入
                ctrl.disconnect(this)
                assertIs<EcuPhase.Writing>(f.state.ecu)
                assertEquals(tr("ecu.busyWriting"), f.state.message)
                // 收尾中的新寫入（整張全寫）不送
                val writes = wire.writes
                ctrl.writeTable(this, 1)
                delay(100)
                assertEquals(writes, wire.writes)
                wire.release.complete(Unit)
                withTimeout(30_000) { while (results.size < 2) delay(5) }
                delay(200)
                assertEquals(2, results.size, "每個請求恰好回報一次")
                assertTrue(wire.amcCompleted)
                assertNull(f.state.ecu)
                assertFalse(writing.live.link.open.value)
                // 整包寫入完成、讀回確認：兩個請求都回報已確認
                assertEquals(listOf(true, true), results)
            } finally { close(ctrl, this, f.state) }
        }
    }

    @Test fun anEditBlockedDuringSettleIsReportedUnconfirmed() = runBlocking {
        Fixture().use { f ->
            val wire = Wire(f.values, f.widths); val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                assertIs<EcuPhase.Live>(f.state.ecu)
                val writes = wire.writes
                val results = ArrayList<Boolean>()
                ctrl.settleAndDisconnect(this) { results += it }
                // 收尾已經開始（同一個主執行緒回合）才改：這筆不送，收尾回報未確認。
                // 直接改表再通知受測的控制器（AppState 自己的 ecuControl 是另一個實例）
                f.state.tune!!.setRaw(1, Cell(0, 0), 14)
                ctrl.edited(1)
                withTimeout(10_000) { while (results.isEmpty()) delay(5) }
                assertEquals(listOf(false), results)
                assertEquals(writes, wire.writes)
                assertEquals(10L, wire.cell(1))
            } finally { close(ctrl, this, f.state) }
        }
    }

    @Test fun settleAfterACleanSessionConfirmsAndDisconnects() = runBlocking {
        Fixture().use { f ->
            val wire = Wire(f.values, f.widths); val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                val p = assertIs<EcuPhase.Live>(f.state.ecu)
                f.state.tune!!.setRaw(1, Cell(0, 0), 12)
                ctrl.edited(1)
                // 還在停手計時就進背景：收尾把它整張送完、讀回確認
                val results = ArrayList<Boolean>()
                ctrl.settleAndDisconnect(this) { results += it }
                withTimeout(10_000) { while (results.isEmpty()) delay(5) }
                assertEquals(listOf(true), results)
                assertEquals(12L, wire.cell(1))
                assertNull(f.state.ecu)
                assertFalse(p.link.open.value)
                // 沒有連線時再要求收尾：立刻回報，不會卡住
                ctrl.settleAndDisconnect(this) { results += it }
                assertEquals(listOf(true, true), results)
            } finally { close(ctrl, this, f.state) }
        }
    }

    @Test fun expiredBackgroundTimeStartsNoFurtherTableAndIsUnconfirmed() = runBlocking {
        Fixture().use { f ->
            val wire = Wire(f.values, f.widths); val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                assertIs<EcuPhase.Live>(f.state.ecu)
                f.state.tune!!.setRaw(1, Cell(0, 0), 13)
                ctrl.edited(1)
                val writes = wire.writes
                ctrl.backgroundExpired()
                val results = ArrayList<Boolean>()
                ctrl.settleAndDisconnect(this) { results += it }
                withTimeout(10_000) { while (results.isEmpty()) delay(5) }
                assertEquals(listOf(false), results)
                assertEquals(writes, wire.writes, "到期之後不再開始下一張表")
                assertEquals(10L, wire.cell(1))
                ctrl.backgroundResumed()
            } finally { close(ctrl, this, f.state) }
        }
    }

    @Test fun closeRequestedWhileSettlingWaitsAndCallsBackOnce() = runBlocking {
        Fixture().use { f ->
            val wire = Wire(f.values, f.widths); val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                wire.pauseBlock = 1
                ctrl.saveToEcu(this)
                withTimeout(10_000) { wire.paused.await() }
                var settled = 0
                var exited = 0
                ctrl.settleAndDisconnect(this) { settled++ }
                assertFalse(ctrl.requestClose(this) { exited++ })
                wire.release.complete(Unit)
                withTimeout(30_000) { while (settled == 0 || exited == 0) delay(5) }
                delay(200)
                assertEquals(1, settled)
                assertEquals(1, exited)
                assertNull(f.state.ecu)
            } finally { close(ctrl, this, f.state) }
        }
    }

    @Test fun qbSendsNothingWhenTheKeepAliveDoesNotStart() = runBlocking {
        Fixture().use { f ->
            val wire = Wire(f.values, f.widths); val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                val p = assertIs<EcuPhase.Live>(f.state.ecu)
                var stopped = 0
                ctrl.keepAliveStart = { _, _ -> "denied by test" }
                ctrl.keepAliveStop = { stopped++ }
                val id = xb.link.EcuSync.identity(p.link).label()
                val group = xb.link.QuickBurn.Group(xb.link.QuickBurn.Stage.values().first(), xb.link.QuickBurn.Kind.values().first(),
                    listOf(byteArrayOf(0x7E, 1, 2, 3)), byteArrayOf(0x7F))
                ctrl.offerQbForTest(EcuController.QbOffer("synthetic", "fw", "stock", 7, 7, listOf(group), 0, 0, 0, 0, p.link, p.link.generation, id))
                val sysBefore = wire.sent.count { it.canId == CanId.SYS }
                ctrl.runQb(this)
                withTimeout(10_000) { while (f.state.ecu is EcuPhase.Burning) delay(5) }
                assertSame(p, f.state.ecu, "保活開不起來：回到原本的即時調校")
                assertEquals(sysBefore, wire.sent.count { it.canId == CanId.SYS }, "一幀 QB 都不能送")
                assertTrue(f.state.error!!.contains("denied by test"))
                assertTrue(p.link.open.value)
                assertEquals(1, stopped)
            } finally { close(ctrl, this, f.state) }
        }
    }

    @Test fun preparedQbIsDroppedWhenTheConnectionChanges() = runBlocking {
        Fixture().use { f ->
            val wire = Wire(f.values, f.widths); val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                val p = assertIs<EcuPhase.Live>(f.state.ecu)
                val id = xb.link.EcuSync.identity(p.link).label()
                ctrl.offerQbForTest(EcuController.QbOffer("synthetic", "fw", "stock", 7, 7, emptyList(), 0, 0, 0, 0, p.link, p.link.generation, id))
                ctrl.disconnect(this)
                withTimeout(10_000) { while (f.state.ecu != null) delay(5) }
                assertNull(ctrl.qbOffer, "斷線就清掉準備好的 QB")
            } finally { close(ctrl, this, f.state) }
        }
    }

    @Test fun lostTcpDuringLiveTuningLeavesTheConnectedState() = runBlocking<Unit> {
        Fixture().use { f ->
            val wire = Wire(f.values, f.widths); val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                assertIs<EcuPhase.Live>(f.state.ecu)
                assertTrue(ctrl.connected)
                wire.hangUp() // 對方關掉連線（reader 收到 EOF）
                withTimeout(10_000) { while (f.state.ecu is EcuPhase.Live) delay(5) }
                assertFalse(ctrl.connected)
                assertIs<EcuPhase.Failed>(f.state.ecu)
                // 轉成 Failed 之前已經收線：傳輸被 App 關掉，心跳、讀取、監看都結束，scope 裡不留任何還在跑的工作
                assertTrue(wire.closedByApp >= 1, "EOF 之後 App 要關掉傳輸")
                val job = coroutineContext[kotlinx.coroutines.Job]!!
                val until = System.nanoTime() + 5_000_000_000L
                while (job.children.any { it.isActive }) {
                    check(System.nanoTime() < until) { "EOF 之後仍有工作沒結束（心跳？）: ${job.children.filter { it.isActive }.toList()}" }
                    delay(10)
                }
                val sentAfter = wire.sent.size
                delay(200)
                assertEquals(sentAfter, wire.sent.size, "EOF 之後不再送任何幀")
            } finally { close(ctrl, this, f.state) }
        }
    }

    /** 背景時間用完：停手計時到了也不送（拿到寫入鎖後的交易邊界擋下），功能頁的寫入不開始；讀照常；回前景才恢復。 */
    @Test fun expiredBackgroundTimeStopsTheDebouncedWriteAndFeatureWrites() = runBlocking<Unit> {
        Fixture().use { f ->
            val wire = Wire(f.values, f.widths); val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                val p = assertIs<EcuPhase.Live>(f.state.ecu)
                f.state.tune!!.setRaw(1, Cell(0, 0), 13)
                ctrl.edited(1)
                val writes = wire.writes
                ctrl.backgroundExpired()
                delay(1_800) // 超過停手時間（1200 ms）
                assertEquals(writes, wire.writes, "到期之後停手計時也不送")
                assertEquals(LiveTuning.TableState.Pending, p.live.states.value[1])
                assertTrue(ctrl.writeRefusal() != null)
                assertTrue(ctrl.writeAdmission() != null)
                assertTrue(runCatching { ctrl.liveOperation(p) { } }.isFailure, "功能頁的寫入不開始")
                ctrl.liveOperation(p, write = false) { } // 讀照常
                ctrl.backgroundResumed()
                assertNull(ctrl.writeAdmission())
                ctrl.edited(1)
                withTimeout(10_000) { while (wire.cell(1) != 13L) delay(10) }
                withTimeout(10_000) { while (p.live.states.value[1] != LiveTuning.TableState.Synced) delay(10) }
            } finally { close(ctrl, this, f.state) }
        }
    }

    /** 收尾中到期、接著馬上回前景：收尾期間不解除禁止，不會再開始下一張表；收完回報未確認，之後才解除。 */
    @Test fun resumingWhileSettlingAfterExpiryStartsNothingNew() = runBlocking<Unit> {
        Fixture().use { f ->
            val wire = Wire(f.values, f.widths); val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                assertIs<EcuPhase.Live>(f.state.ecu)
                f.state.tune!!.setRaw(1, Cell(0, 0), 14)
                ctrl.edited(1)
                val writes = wire.writes
                val results = ArrayList<Boolean>()
                ctrl.settleAndDisconnect(this) { results += it }
                ctrl.backgroundExpired()
                ctrl.backgroundResumed() // 收尾中：不解除
                assertTrue(ctrl.writeAdmission() != null)
                withTimeout(10_000) { while (results.isEmpty()) delay(5) }
                assertEquals(listOf(false), results)
                assertEquals(writes, wire.writes, "到期之後不再開始下一張表")
                // 有沒確認的表：斷線後留下附備份路徑的 Recovery（不是空白畫面）
                assertIs<EcuPhase.Recovery>(f.state.ecu)
                ctrl.backgroundResumed()
                assertNull(ctrl.writeAdmission())
            } finally { close(ctrl, this, f.state) }
        }
    }

    /** QB 還在等保活（一幀都沒送）時進背景：照一般收尾，取消燒錄、斷線、回報未確認，保活一定停掉。 */
    @Test fun settleCancelsAQbStillWaitingForTheKeepAlive() = runBlocking<Unit> {
        Fixture().use { f ->
            val wire = Wire(f.values, f.widths); val ctrl = controller(f, wire)
            var stopped = 0
            val waiting = CompletableDeferred<Unit>()
            ctrl.keepAliveStart = { _, _ -> waiting.complete(Unit); kotlinx.coroutines.awaitCancellation() }
            ctrl.keepAliveStop = { stopped++ }
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                val p = assertIs<EcuPhase.Live>(f.state.ecu)
                val id = xb.link.EcuSync.identity(p.link).label()
                ctrl.offerQbForTest(EcuController.QbOffer("synthetic", "fw", "stock", 7, 7, emptyList(), 0, 0, 0, 0, p.link, p.link.generation, id))
                ctrl.runQb(this)
                withTimeout(10_000) { waiting.await() }
                val b = assertIs<EcuPhase.Burning>(f.state.ecu)
                assertTrue(b.starting)
                ctrl.disconnect(this).also { assertIs<EcuPhase.Burning>(f.state.ecu) } // 斷線＝取消（下面等它收完）
                withTimeout(10_000) { while (f.state.ecu != null) delay(5) }
                // 再連一次，這次改由收尾取消
                val wire2 = Wire(f.values, f.widths)
                val ctrl2 = controller(f, wire2)
                val waiting2 = CompletableDeferred<Unit>()
                var stopped2 = 0
                ctrl2.keepAliveStart = { _, _ -> waiting2.complete(Unit); kotlinx.coroutines.awaitCancellation() }
                ctrl2.keepAliveStop = { stopped2++ }
                try {
                    ctrl2.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                    val p2 = assertIs<EcuPhase.Live>(f.state.ecu)
                    ctrl2.offerQbForTest(EcuController.QbOffer("synthetic", "fw", "stock", 7, 7, emptyList(), 0, 0, 0, 0, p2.link, p2.link.generation, id))
                    ctrl2.runQb(this)
                    withTimeout(10_000) { waiting2.await() }
                    val results = ArrayList<Boolean>()
                    ctrl2.settleAndDisconnect(this) { results += it }
                    withTimeout(10_000) { while (results.isEmpty()) delay(5) }
                    assertEquals(listOf(false), results)
                    assertNull(f.state.ecu)
                    assertFalse(p2.link.open.value)
                    assertEquals(1, stopped2)
                } finally { close(ctrl2, this, f.state) }
                assertEquals(1, stopped)
                assertFalse(p.link.open.value)
            } finally { close(ctrl, this, f.state) }
        }
    }

    /** 保活開起來時已經不准寫（等的期間背景時間用完）：送第一幀前重新確認，什麼都不送，回到原本的即時調校。 */
    @Test fun qbRechecksAdmissionAfterTheKeepAliveStarts() = runBlocking<Unit> {
        Fixture().use { f ->
            val wire = Wire(f.values, f.widths); val ctrl = controller(f, wire)
            ctrl.keepAliveStart = { _, _ -> ctrl.backgroundExpired(); null }
            ctrl.keepAliveStop = { }
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                val p = assertIs<EcuPhase.Live>(f.state.ecu)
                val id = xb.link.EcuSync.identity(p.link).label()
                ctrl.offerQbForTest(EcuController.QbOffer("synthetic", "fw", "stock", 7, 7, emptyList(), 0, 0, 0, 0, p.link, p.link.generation, id))
                val sysBefore = wire.sent.count { it.canId == CanId.SYS }
                ctrl.runQb(this)
                withTimeout(10_000) { while (f.state.ecu !is EcuPhase.Live) delay(5) }
                assertSame(p, f.state.ecu)
                assertFalse(p.live.closed, "即時調校沒有被停掉")
                assertTrue(p.link.calibrationEnabled)
                assertEquals(sysBefore, wire.sent.count { it.canId == CanId.SYS }, "沒有送出 QB 幀")
                assertTrue(f.state.error?.contains(tr("ecu.writesStopped")) == true, f.state.error)
                ctrl.backgroundResumed()
            } finally { close(ctrl, this, f.state) }
        }
    }

    private fun qbPlan() = listOf(xb.link.QuickBurn.Group(xb.link.QuickBurn.Stage.FIRMWARE, xb.link.QuickBurn.Kind.KEY, listOf(byteArrayOf(0x50)), byteArrayOf(0x51, 0)))
    private fun qbFrames(wire: Wire) = wire.sent.count { it.canId == CanId.SYS && it.dlc == 1 && it.u8(0) == 0x50 }

    /**
     * QB 有計畫、保活開好了、即時調校停了，排在連線鎖後面等的時候背景時間用完：鎖內第一幀的檢查擋下，一幀都不送；
     * 等的期間一直是可以取消的「準備開始」。即時調校已停，收線轉 Failed。
     */
    @Test fun qbQueuedBehindTheLinkIsRefusedAtTheFirstFrame() = runBlocking<Unit> {
        Fixture().use { f ->
            val wire = Wire(f.values, f.widths); val ctrl = controller(f, wire)
            val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            var holder: kotlinx.coroutines.Job? = null
            ctrl.keepAliveStop = { }
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                val p = assertIs<EcuPhase.Live>(f.state.ecu)
                // 保活開好的那一刻，別的操作先佔住連線鎖：QB 會排在它後面
                val outer: CoroutineScope = this
                ctrl.keepAliveStart = { _, _ -> holder = outer.launch { p.link.exclusive { entered.complete(Unit); release.await() } }; entered.await(); null }
                val id = xb.link.EcuSync.identity(p.link).label()
                ctrl.offerQbForTest(EcuController.QbOffer("synthetic", "fw", "stock", 7, 7, qbPlan(), 0, 0, 0, 0, p.link, p.link.generation, id))
                ctrl.runQb(this)
                withTimeout(10_000) { while (!p.live.closed) delay(5) }
                delay(100)
                assertTrue(assertIs<EcuPhase.Burning>(f.state.ecu).starting, "排隊等鎖時還沒開始燒")
                ctrl.backgroundExpired()
                release.complete(Unit); holder?.join()
                withTimeout(10_000) { while (f.state.ecu !is EcuPhase.Failed) delay(5) }
                assertEquals(0, qbFrames(wire))
                assertFalse(p.link.open.value)
                assertTrue(f.state.ecuLogLines.any { it.startsWith("QB start:") }, "走到了鎖內的第一幀檢查（不是開始前的檢查）")
                assertTrue(f.state.ecuLogLines.any { it.startsWith("QB not started:") && it.contains(tr("ecu.writesStopped")) }, f.state.ecuLogLines.takeLast(5).toString())
                ctrl.backgroundResumed()
            } finally { release.complete(Unit); close(ctrl, this, f.state) }
        }
    }

    /** 同上的排隊期間進背景收尾：收尾取消 QB、斷線、回報未確認；之後放開鎖也一幀都不送。 */
    @Test fun settleCancelsAQbQueuedBehindTheLink() = runBlocking<Unit> {
        Fixture().use { f ->
            val wire = Wire(f.values, f.widths); val ctrl = controller(f, wire)
            val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            var holder: kotlinx.coroutines.Job? = null
            ctrl.keepAliveStop = { }
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                val p = assertIs<EcuPhase.Live>(f.state.ecu)
                val outer: CoroutineScope = this
                ctrl.keepAliveStart = { _, _ -> holder = outer.launch { p.link.exclusive { entered.complete(Unit); release.await() } }; entered.await(); null }
                val id = xb.link.EcuSync.identity(p.link).label()
                ctrl.offerQbForTest(EcuController.QbOffer("synthetic", "fw", "stock", 7, 7, qbPlan(), 0, 0, 0, 0, p.link, p.link.generation, id))
                ctrl.runQb(this)
                withTimeout(10_000) { while (!p.live.closed) delay(5) }
                delay(100)
                val results = ArrayList<Boolean>()
                ctrl.settleAndDisconnect(this) { results += it }
                withTimeout(10_000) { while (results.isEmpty()) delay(5) }
                assertEquals(listOf(false), results)
                assertNull(f.state.ecu)
                release.complete(Unit); holder?.join()
                delay(100)
                assertEquals(0, qbFrames(wire))
                assertFalse(p.link.open.value)
            } finally { release.complete(Unit); close(ctrl, this, f.state) }
        }
    }

    /** 收尾送最後一張表時排在連線鎖後面，等的期間背景時間用完：那張表一幀都不送、留著沒送，收尾回報未確認。 */
    @Test fun expiryWhileTheLastTableWaitsForTheLinkSendsNothing() = runBlocking<Unit> {
        Fixture().use { f ->
            val wire = Wire(f.values, f.widths); val ctrl = controller(f, wire)
            val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                val p = assertIs<EcuPhase.Live>(f.state.ecu)
                f.state.tune!!.setRaw(1, Cell(0, 0), 15)
                ctrl.edited(1)
                withTimeout(10_000) { while (p.live.states.value[1] != LiveTuning.TableState.Pending) delay(5) }
                val holder = launch { p.link.exclusive { entered.complete(Unit); release.await() } }
                entered.await()
                val writes = wire.writes
                val results = ArrayList<Boolean>()
                ctrl.settleAndDisconnect(this) { results += it }
                delay(200) // 收尾的 flushAll 已經拿到 LiveTuning 的寫入鎖、排在連線鎖後面
                ctrl.backgroundExpired()
                release.complete(Unit); holder.join()
                withTimeout(10_000) { while (results.isEmpty()) delay(5) }
                assertEquals(listOf(false), results)
                assertEquals(writes, wire.writes, "到期之後那張表一幀都沒送")
                assertTrue(wire.cell(1) != 15L)
                assertTrue(f.state.ecuLogLines.any { it.contains("not sent (" + tr("ecu.writesStopped")) }, f.state.ecuLogLines.takeLast(5).toString())
                ctrl.backgroundResumed()
            } finally { release.complete(Unit); close(ctrl, this, f.state) }
        }
    }

    /** 等保活的時候 TCP 被對方關掉：不回到持有死連線的即時調校畫面，關掉傳輸、轉 Failed。 */
    @Test fun eofWhileQbIsStartingDoesNotLeaveADeadScreen() = runBlocking<Unit> {
        Fixture().use { f ->
            val wire = Wire(f.values, f.widths); val ctrl = controller(f, wire)
            ctrl.keepAliveStop = { }
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                val p = assertIs<EcuPhase.Live>(f.state.ecu)
                ctrl.keepAliveStart = { _, _ -> wire.hangUp(); withTimeout(5_000) { while (p.link.open.value) delay(5) }; null }
                val id = xb.link.EcuSync.identity(p.link).label()
                ctrl.offerQbForTest(EcuController.QbOffer("synthetic", "fw", "stock", 7, 7, qbPlan(), 0, 0, 0, 0, p.link, p.link.generation, id))
                ctrl.runQb(this)
                withTimeout(10_000) { while (f.state.ecu !is EcuPhase.Failed) delay(5) }
                assertEquals(0, qbFrames(wire))
                assertTrue(wire.closedByApp > 0, "App 關了傳輸")
                assertFalse(ctrl.connected)
            } finally { close(ctrl, this, f.state) }
        }
    }

    /** 斷線途中（校正權限已撤銷、畫面還是 Live）的修改沒送：收尾回報未確認。 */
    @Test fun anEditAfterCalibrationWasRevokedIsReportedUnconfirmed() = runBlocking<Unit> {
        Fixture().use { f ->
            val wire = Wire(f.values, f.widths); val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                val p = assertIs<EcuPhase.Live>(f.state.ecu)
                p.link.disableCalibration()
                f.state.tune!!.setRaw(1, Cell(0, 0), 16)
                ctrl.edited(1)
                val results = ArrayList<Boolean>()
                ctrl.settleAndDisconnect(this) { results += it }
                withTimeout(10_000) { while (results.isEmpty()) delay(5) }
                assertEquals(listOf(false), results)
            } finally { close(ctrl, this, f.state) }
        }
    }

    /** 等保活時 EOF、即時調校還有沒確認的表：跟即時調校中斷線一樣收尾——停掉即時調校、關傳輸、轉 Recovery（提示用備份重新連線）。 */
    @Test fun eofWhileQbIsStartingWithUnconfirmedTablesGoesToRecovery() = runBlocking<Unit> {
        Fixture().use { f ->
            val wire = Wire(f.values, f.widths); val ctrl = controller(f, wire)
            ctrl.keepAliveStop = { }
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                val p = assertIs<EcuPhase.Live>(f.state.ecu)
                ctrl.keepAliveStart = { _, _ ->
                    f.state.tune!!.setRaw(1, Cell(0, 0), 17); p.live.onEdited(1)
                    withTimeout(5_000) { while (!p.live.hasUnsent()) delay(5) }
                    wire.hangUp(); withTimeout(5_000) { while (p.link.open.value) delay(5) }; null
                }
                val id = xb.link.EcuSync.identity(p.link).label()
                ctrl.offerQbForTest(EcuController.QbOffer("synthetic", "fw", "stock", 7, 7, qbPlan(), 0, 0, 0, 0, p.link, p.link.generation, id))
                ctrl.runQb(this)
                withTimeout(10_000) { while (f.state.ecu !is EcuPhase.Recovery) delay(5) }
                assertTrue(p.live.closed, "即時調校停了（計時與驗證不留著）")
                assertEquals(0, qbFrames(wire))
                assertTrue(wire.closedByApp > 0, "App 關了傳輸")
                assertFalse(ctrl.connected)
            } finally { close(ctrl, this, f.state) }
        }
    }

    /** 等保活時 EOF、接著進背景收尾（收尾先取消 QB）：有沒確認的表照樣留下附備份路徑的 Recovery，回報未確認。 */
    @Test fun eofAndSettleWhileQbIsStartingStillShowRecovery() = runBlocking<Unit> {
        Fixture().use { f ->
            val wire = Wire(f.values, f.widths); val ctrl = controller(f, wire)
            ctrl.keepAliveStop = { }
            val dead = CompletableDeferred<Unit>()
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                val p = assertIs<EcuPhase.Live>(f.state.ecu)
                ctrl.keepAliveStart = { _, _ ->
                    f.state.tune!!.setRaw(1, Cell(0, 0), 18); p.live.onEdited(1)
                    withTimeout(5_000) { while (!p.live.hasUnsent()) delay(5) }
                    wire.hangUp(); withTimeout(5_000) { while (p.link.open.value) delay(5) }
                    dead.complete(Unit)
                    kotlinx.coroutines.awaitCancellation()   // 保活還沒回來
                }
                val id = xb.link.EcuSync.identity(p.link).label()
                ctrl.offerQbForTest(EcuController.QbOffer("synthetic", "fw", "stock", 7, 7, qbPlan(), 0, 0, 0, 0, p.link, p.link.generation, id))
                ctrl.runQb(this)
                withTimeout(5_000) { dead.await() }
                val results = ArrayList<Boolean>()
                ctrl.settleAndDisconnect(this) { results += it }
                withTimeout(10_000) { while (results.isEmpty()) delay(5) }
                assertEquals(listOf(false), results)
                val rec = assertIs<EcuPhase.Recovery>(f.state.ecu)
                assertTrue(rec.message.contains(p.backup.path), rec.message)
                assertEquals(0, qbFrames(wire))
                assertFalse(ctrl.connected)
            } finally { close(ctrl, this, f.state) }
        }
    }

    /**
     * 背景時間到期時擋下的修改，之後整包寫入整份讀回一致：不再算未確認，下一次收尾回報已確認、不留 Recovery。
     * （測試台的 Wire 不套用 AMC 資料，整包寫入只有內容跟 ECU 一樣時讀回才會一致：所以先把擋下的修改改回 ECU 現值再整包寫入。）
     */
    @Test fun aVerifiedWholeImageWriteClearsEditsBlockedEarlier() = runBlocking<Unit> {
        Fixture().use { f ->
            val wire = Wire(f.values, f.widths); val ctrl = controller(f, wire)
            try {
                ctrl.connect(this, "synthetic", 0, 888888); awaitReady(f.state)
                assertIs<EcuPhase.Live>(f.state.ecu)
                ctrl.backgroundExpired()
                f.state.tune!!.setRaw(1, Cell(0, 0), 15)
                ctrl.edited(1) // 擋下、沒送
                ctrl.backgroundResumed()
                assertEquals(10L, wire.cell(1))
                f.state.tune!!.setRaw(1, Cell(0, 0), 10) // 改回 ECU 現值（不叫 edited：這一筆也不經即時調校送出）
                ctrl.saveToEcu(this)
                withTimeout(30_000) { while (f.state.ecu is EcuPhase.Writing) delay(5) }
                assertIs<EcuPhase.Live>(f.state.ecu, "${(f.state.ecu as? EcuPhase.Recovery)?.message}")
                assertTrue(wire.amcCompleted, "真的整包寫過")
                assertEquals(10L, wire.cell(1))
                val results = ArrayList<Boolean>()
                ctrl.settleAndDisconnect(this) { results += it }
                withTimeout(10_000) { while (results.isEmpty()) delay(5) }
                assertEquals(listOf(true), results)
                assertNull(f.state.ecu, "不留 Recovery")
            } finally { close(ctrl, this, f.state) }
        }
    }
}
