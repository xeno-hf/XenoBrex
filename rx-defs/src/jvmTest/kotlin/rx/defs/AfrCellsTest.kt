package rx.defs

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 每格空燃比統計。紀錄都是這裡自己編的，數值沒有意義。 */
class AfrCellsTest {
    /** 一筆：時間（毫秒）、轉速、油門、進氣壓力、實測、目標。 */
    private class R(val ms: Double, val rpm: Double, val tps: Double, val ap: Double, val afr: Double, val target: Double = 13.0, val extra: Map<String, Double> = emptyMap())

    private fun loga(rows: List<R>, extra: List<String> = emptyList(), drop: Set<String> = emptySet(), junk: List<String> = emptyList()): Loga {
        val base = listOf<Pair<String, (R) -> Double>>(
            "Time" to { it.ms }, "RPM" to { it.rpm }, "TPS_Percent" to { it.tps }, "Cyl1_Eng_AP" to { it.ap },
            "AFR_WBO2" to { it.afr }, "AFR_Target" to { it.target }, "Vehicle_Speed" to { 40.0 },
        ).filter { it.first !in drop } + extra.map { n -> n to { r: R -> r.extra[n] ?: 0.0 } }
        val names = base.map { it.first }
        val text = buildString {
            append("<aRacer MX APP Log File>\nCreated Date:2026-01-01 00:00:00\n\n")
            append("<VAR ID>\n").append(names.indices.joinToString(",")).append("\n<VAR GROUP>\n").append(names.joinToString(",") { "g" })
            append("\n<VAR NAME>\n").append(names.joinToString(",")).append("\n<DATA START>\n")
            for (r in rows) append(base.joinToString(",") { (_, f) -> f(r).toString() }).append('\n')
            for (j in junk) append(j).append('\n')
        }
        return Loga.parse(text.encodeToByteArray())
    }

    private fun run(rows: List<R>, axis: AfrCells.Axis = AfrCells.Axis.Throttle, extra: List<String> = emptyList(), drop: Set<String> = emptySet()) =
        AfrCells.analyze(AfrSamples.of(loga(rows, extra, drop)), AfrAxes.default(axis))

    /** 每 100 ms 一筆的定速。 */
    private fun steady(n: Int, from: Double = 0.0, rpm: Double = 4000.0, tps: Double = 20.0, ap: Double = 60.0, afr: (Int) -> Double = { if (it % 2 == 0) 12.8 else 13.2 }) =
        List(n) { R(from + it * 100.0, rpm, tps, ap, afr(it)) }

    private fun near(want: Double, got: Double, eps: Double = 1e-9) = assertEquals(want, got, eps)

    @Test fun meanIsWeightedByTime() {
        // 12.0 停 0.1 秒、14.0 停 0.3 秒 → (1.2＋4.2)／0.4＝13.5；算術平均會是 13.0
        val r = run(listOf(R(0.0, 4000.0, 20.0, 60.0, 12.0, 12.5), R(100.0, 4000.0, 20.0, 60.0, 14.0, 13.5), R(400.0, 4000.0, 20.0, 60.0, 9.0)))
        assertNull(r.problem)
        val (at, c) = r.cells.entries.single()
        assertEquals(AfrReport.At(4, 4), at) // 油門 20％、4000 rpm
        near(13.5, c.afr); near(0.4, c.seconds); assertEquals(2, c.samples)
        near((12.5 * 0.1 + 13.5 * 0.3) / 0.4, c.target!!); near(c.afr - c.target!!, c.difference!!)
        near(0.4, r.seconds); assertEquals(2, r.used.samples)
    }

    @Test fun gapsDoNotInflateACell() {
        // 斷線 60 秒：斷線前最後一筆只算平常的間隔 0.1 秒
        val a = steady(11)
        val r = run(a + steady(11, from = 61_000.0, rpm = 5600.0))
        near(1.0 + 0.1, r.cells.getValue(AfrReport.At(4, 4)).seconds)
        near(1.0, r.cells.getValue(AfrReport.At(4, 6)).seconds)
        near(62.0, r.seconds)
    }

    @Test fun repeatedOrBackwardTimeIsNotUsed() {
        val r = run(listOf(R(0.0, 4000.0, 20.0, 60.0, 12.0), R(0.0, 4000.0, 20.0, 60.0, 13.0), R(100.0, 4000.0, 20.0, 60.0, 14.0), R(50.0, 4000.0, 20.0, 60.0, 12.5), R(150.0, 4000.0, 20.0, 60.0, 9.0)))
        assertEquals(2, r.skipped.getValue(AfrSkip.BadTime).samples)
        assertEquals(2, r.cells.values.single().samples)
        // 50→150 ms 只有 100 ms 之後的一半沒算過
        near((13.0 * 0.1 + 12.5 * 0.05) / 0.15, r.cells.values.single().afr)
    }

    @Test fun exclusionRules() {
        val cut = mapOf("Mode1.Inj_Cut" to 1.0)
        val rows = steady(5) + listOf(
            R(500.0, 200.0, 20.0, 100.0, 13.0),                 // 引擎沒轉
            R(600.0, 4000.0, 20.0, 60.0, 20.0, extra = cut),     // 斷油
            R(700.0, 4000.0, 0.5, 30.0, 19.0),                   // 收油滑行（油門變化也很大：算前面的原因）
            R(800.0, 4000.0, 0.5, 30.0, 25.5),                   // 收油滑行（讀值也無效：算前面的原因）
            R(900.0, 2000.0, 0.5, 30.0, 25.5),                   // 低轉速，讀值無效
            R(1000.0, 2000.0, 0.5, 30.0, 7.9),                   // 讀值低得不合理
            R(1100.0, 2000.0, 0.5, 30.0, 13.1),                  // 低轉速關油門：採用（怠速）
            R(1200.0, 2000.0, 9.8, 40.0, 13.1),                  // 0.1 秒開 9.3％：正在加油
            R(1300.0, 2000.0, 9.8, 40.0, 13.4),                  // 穩住了：採用
            R(1400.0, 2000.0, 9.8, 40.0, 13.4),
        )
        val r = run(rows, extra = listOf("Mode1.Inj_Cut"))
        assertEquals(mapOf(AfrSkip.EngineOff to 1, AfrSkip.FuelCut to 1, AfrSkip.Coasting to 2, AfrSkip.NoReading to 2, AfrSkip.ThrottleMoving to 1), r.skipped.mapValues { it.value.samples })
        assertEquals(rows.size - 1, r.used.samples + r.skipped.values.sumOf { it.samples }, "最後一筆沒有下一筆，不算")
        near(r.seconds, r.used.seconds + r.skipped.values.sumOf { it.seconds })
        near(13.1, r.cells.getValue(AfrReport.At(0, 1)).afr); near(13.4, r.cells.getValue(AfrReport.At(3, 1)).afr)
        assertEquals(3, r.cells.size)
    }

    @Test fun thresholdsAreExact() {
        // 油門剛好 1％ 不算全關；轉速剛好 2500 不算滑行；每秒剛好 40％ 不算在動；25.4 無效、8 有效
        val r = run(listOf(
            R(0.0, 4000.0, 1.0, 30.0, 13.0), R(100.0, 2500.0, 0.0, 30.0, 12.0), R(200.0, 2500.0, 4.0, 30.0, 8.0),
            R(300.0, 2500.0, 4.0, 30.0, 25.4), R(400.0, 300.0, 4.0, 30.0, 13.0), R(500.0, 299.0, 4.0, 30.0, 13.0), R(600.0, 0.0, 4.0, 30.0, 13.0)))
        assertEquals(mapOf(AfrSkip.NoReading to 1, AfrSkip.EngineOff to 1), r.skipped.mapValues { it.value.samples })
        assertEquals(4, r.used.samples)
    }

    @Test fun flagNamesFromBothApps() {
        val on = mapOf("x" to 1.0)
        for (name in listOf("Mode1.Inj_Cut")) {
            val rows = steady(4) + List(3) { R(400.0 + it * 100, 4000.0, 20.0, 60.0, 21.0, extra = mapOf(name to on.getValue("x"))) }
            val r = run(rows, extra = listOf(name))
            assertEquals(2, r.skipped.getValue(AfrSkip.FuelCut).samples, name)
            near(13.0, r.cells.values.single().afr)
        }
        for (name in listOf("Fuel5.WBO2_Ready", "WBO2_Ready")) {
            val rows = List(4) { R(it * 100.0, 4000.0, 20.0, 60.0, 14.7) } + List(3) { R(400.0 + it * 100, 4000.0, 20.0, 60.0, 12.0 + it, extra = mapOf(name to 1.0)) }
            val r = run(rows, extra = listOf(name))
            assertEquals(4, r.skipped.getValue(AfrSkip.NoReading).samples, name)
            near(12.5, r.cells.values.single().afr)
        }
        // 名稱只是像：不認
        val r = run(steady(5).map { R(it.ms, it.rpm, it.tps, it.ap, it.afr, extra = mapOf("Other.Inj_Cut" to 1.0)) }, extra = listOf("Other.Inj_Cut"))
        assertTrue(r.skipped.isEmpty())
    }

    @Test fun zeroInjectionTimeCountsAsFuelCut() {
        val pw = "Cyl1_Comn_FuelPW"
        val rows = steady(4).map { R(it.ms, it.rpm, it.tps, it.ap, it.afr, extra = mapOf(pw to 3.2)) } + List(3) { R(400.0 + it * 100, 4000.0, 20.0, 60.0, 22.0) }
        assertEquals(2, run(rows, extra = listOf(pw)).skipped.getValue(AfrSkip.FuelCut).samples)
        // 整份都是 0：這台沒有這個值，不能當成一直在斷油
        val none = run(steady(5), extra = listOf(pw))
        assertTrue(none.skipped.isEmpty()); assertEquals(4, none.used.samples)
    }

    @Test fun nearestAxisPoint() {
        val a = doubleArrayOf(800.0, 1600.0, 2400.0)
        assertEquals(listOf(0, 0, 0, 1, 1, 2, 2), listOf(-5.0, 800.0, 1200.0, 1200.1, 1600.0, 2400.0, 99999.0).map { AfrCells.nearest(a, it) })
        assertEquals(0, AfrCells.nearest(doubleArrayOf(5.0), 100.0))
        assertEquals(1, AfrCells.nearest(doubleArrayOf(0.0, 10.0, 10.0, 20.0), 10.0), "重複的刻度取第一個")
        assertFailsWith<IllegalArgumentException> { AfrAxes(AfrCells.Axis.Throttle, doubleArrayOf(2.0, 1.0), a) }
        assertFailsWith<IllegalArgumentException> { AfrAxes(AfrCells.Axis.Throttle, a, DoubleArray(0)) }
    }

    @Test fun pressureAxis() {
        val r = run(steady(3, ap = 27.0) + steady(3, from = 300.0, ap = 130.0) + steady(3, from = 600.0, ap = 58.0), AfrCells.Axis.Pressure)
        assertEquals(setOf(0, 25, 10), r.cells.keys.map { it.row }.toSet())
    }

    @Test fun ownAxesAreUsed() {
        val axes = AfrAxes(AfrCells.Axis.Throttle, doubleArrayOf(3000.0, 4100.0), doubleArrayOf(0.0, 15.0, 30.0), AfrAxes.Table(4, "Demo"))
        val r = AfrCells.analyze(AfrSamples.of(loga(steady(4))), axes)
        assertEquals(AfrReport.At(1, 1), r.cells.keys.single())
        assertEquals(4, r.axes.table!!.id)
    }

    @Test fun recordingsWithoutAWidebandSaySo() {
        // 沒接：XTune 記 25.5、ReX 記 25.6；目標與窄域都有值也不能代替
        for (v in listOf(25.5, 25.55, 25.6, 0.0)) {
            val r = run(steady(50) { v }, extra = listOf("NBO2_Volt"))
            assertEquals(AfrProblem.NoAfrReading, r.problem); assertTrue(r.cells.isEmpty())
        }
        assertEquals(AfrProblem.NoAfrChannel, run(steady(50), drop = setOf("AFR_WBO2")).problem)
        // 引擎轉了 30 秒以上，讀值一動也不動
        assertEquals(AfrProblem.NoAfrReading, run(steady(400) { 14.7 }).problem)
        assertNull(run(steady(400) { if (it == 200) 14.6 else 14.7 }).problem)
        // 感知器一直沒準備好
        assertEquals(AfrProblem.NoAfrReading, run(steady(50), extra = listOf("WBO2_Ready")).problem)
    }

    @Test fun missingChannels() {
        assertEquals(AfrProblem.MissingChannel("RPM"), run(steady(5), drop = setOf("RPM")).problem)
        assertEquals(AfrProblem.MissingChannel("TPS_Percent"), run(steady(5), drop = setOf("TPS_Percent")).problem)
        assertEquals(AfrProblem.MissingChannel("Cyl1_Eng_AP"), run(steady(5), AfrCells.Axis.Pressure, drop = setOf("Cyl1_Eng_AP")).problem)
        // 沒有油門通道仍可照進氣壓力分格；沒有目標值就沒有目標與差
        val r = run(steady(5), AfrCells.Axis.Pressure, drop = setOf("TPS_Percent", "AFR_Target"))
        assertNull(r.problem); assertNull(r.cells.values.single().target); assertNull(r.cells.values.single().difference)
        assertEquals(AfrProblem.Empty, run(emptyList()).problem); assertEquals(AfrProblem.Empty, run(steady(1)).problem)
        assertFailsWith<IllegalArgumentException> { AfrSamples.of(loga(steady(3), drop = setOf("Time"))) }
    }

    @Test fun damagedRowsAreDropped() {
        val l = loga(steady(4), junk = listOf("400.0,4000,20", "500.0,4000,x,60,13,13,40", "600.0,4000,NaN,60,13,13,40", "", "700.0,4000,20,60,13,13,40,1", "800.0,40"))
        assertEquals(5, l.rejectedRows); assertEquals(4, l.rows.size)
        assertEquals(3, AfrCells.analyze(AfrSamples.of(l), AfrAxes.default(AfrCells.Axis.Throttle)).used.samples)
    }

    @Test fun limitsMarkCells() {
        fun cell(afr: Double, s: Double = 5.0) = AfrCell(afr, 13.0, s, 10)
        val l = AfrLimits(12.0, 13.0, 1.0)
        assertEquals(listOf(AfrLimits.Mark.Below, AfrLimits.Mark.None, AfrLimits.Mark.None, AfrLimits.Mark.Above, AfrLimits.Mark.TooShort),
            listOf(cell(11.99), cell(12.0), cell(13.0), cell(13.01), cell(16.0, 0.9)).map(l::mark))
        assertEquals(AfrLimits.Mark.None, AfrLimits(high = 13.0).mark(cell(9.0))); assertEquals(AfrLimits.Mark.None, AfrLimits(low = 12.0).mark(cell(19.0)))
        assertEquals(listOf(AfrLimits.Mark.None, AfrLimits.Mark.Above, AfrLimits.Mark.None, AfrLimits.Mark.Below), listOf(cell(13.004), cell(13.006), cell(11.996), cell(11.994)).map(l::mark), "用顯示的兩位小數比")
        val back = AfrLimits(13.0, 12.0)
        assertTrue(back.reversed); assertEquals(AfrLimits.Mark.None, back.mark(cell(20.0)))
        // 十筆 0.1 秒加起來是 0.99999…，仍然算到 1 秒
        val r = run(steady(11)); assertEquals(AfrLimits.Mark.None, AfrLimits(minSeconds = 1.0).mark(r.cells.values.single()))
        val report = run(steady(12, rpm = 1600.0) { if (it % 2 == 0) 14.0 else 14.2 } + steady(12, from = 1200.0, rpm = 2400.0) { 15.0 } + steady(12, from = 2400.0, rpm = 3200.0) { 11.0 } + steady(3, from = 3600.0, rpm = 4000.0) { 18.0 })
        assertEquals(listOf(2, 1, 3), report.outside(l).map { it.first.col })
    }

    @Test fun readerInPiecesKeepsOnlyWhatIsNeeded() {
        val rows = steady(40)
        val whole = loga(rows, extra = listOf("WBO2_Ready"))
        val names = whole.names
        val text = "<aRacer MX APP Log File>\r\nTable ID:01\r\n<VAR ID>\r\n${names.indices.joinToString(",")}\r\n<VAR GROUP>\r\n${names.joinToString(",") { "g" }}\r\n<VAR NAME>\r\n${names.joinToString(",")}\r\n<DATA START>\r\n" +
            whole.rows.joinToString("") { r -> r.joinToString(",") + "\r\n" } + "1,2,3\r\n" + whole.rows.last().joinToString(",").replaceFirst("3900.0", "4000.0")
        val bytes = text.encodeToByteArray()
        for (step in listOf(1, 7, 4096)) {
            val rd = LogaReader(AfrSamples::needs)
            var i = 0
            while (i < bytes.size) { val to = minOf(bytes.size, i + step); rd.feed(bytes, i, to); i = to }
            val l = rd.finish()
            assertEquals(listOf("Time", "RPM", "TPS_Percent", "Cyl1_Eng_AP", "AFR_WBO2", "AFR_Target", "WBO2_Ready"), l.names)
            assertEquals(listOf(0, 1, 2, 3, 4, 5, 7), l.varIds); assertEquals(7, l.groups.size)
            assertEquals(41, l.rows.size); assertEquals(1, l.rejectedRows); assertEquals("01", l.header["Table ID"])
            assertContentEquals(whole.column("AFR_WBO2"), l.column("AFR_WBO2").copyOf(40))
        }
        assertIs<IllegalArgumentException>(runCatching { Loga.parse("hello\nworld".encodeToByteArray()) }.exceptionOrNull())
        assertNotNull(runCatching { LogaReader().run { val b = ByteArray(1 shl 20) { 65 }; repeat(20) { feed(b, 0, b.size) } } }.exceptionOrNull())
    }

    private fun log(names: String, rows: List<String>) =
        ("<VAR NAME>\n$names\n<DATA START>\n" + rows.joinToString("\n") + "\n").encodeToByteArray()

    /** 引擎與 MGU 各有一個 Inj_Cut：只有引擎的是斷油；名稱不帶容器時靠編號分辨，排在後面的也要認得。 */
    @Test fun onlyTheEnginesFuelCutCounts() {
        fun cut(names: String, ids: String): Int? {
            val rows = (0 until 40).map { "${it * 100},4000,20,${12.5 + it % 2 * 0.1},1,${if (it in 10..19) 1 else 0}" }
            val b = ("<VAR ID>\n-1,26,34,55,$ids\n<VAR NAME>\nTime,RPM,TPS_Percent,AFR_WBO2,$names\n<DATA START>\n" + rows.joinToString("\n") + "\n").encodeToByteArray()
            return AfrCells.analyze(AfrSamples.of(Loga.parse(b)), AfrAxes.default(AfrCells.Axis.Throttle)).skipped[AfrSkip.FuelCut]?.samples
        }
        assertEquals(10, cut("MGU_Mode1.Inj_Cut,Mode1.Inj_Cut", "-1596,-96"))
        assertEquals(10, cut("Inj_Cut,Inj_Cut", "-1596,-96"))
        assertNull(cut("Inj_Cut,Inj_Cut", "1,2"), "認不出是哪一個就不用")
        assertNull(cut("Inj_Cut,Inj_Cut", "-96x,-1596"), "編號壞掉不能讓後面的錯位")
    }

    /** 時間倒退：重疊的部分只算一次，採用的時間不會超過整份紀錄。 */
    @Test fun timeGoingBackIsNotCountedTwice() {
        val b = log("Time,RPM,TPS_Percent,AFR_WBO2,Inj_Cut", listOf(0, 400, 200, 600, 900).mapIndexed { i, t -> "$t,4000,20,${12.5 + i * 0.1},0" })
        val r = AfrCells.analyze(AfrSamples.of(Loga.parse(b)), AfrAxes.default(AfrCells.Axis.Throttle))
        assertEquals(0.9, r.seconds, 1e-9); assertEquals(0.9, r.used.seconds, 1e-9)
        assertEquals(1, r.skipped[AfrSkip.BadTime]?.samples)
    }

    /** 太長的紀錄、沒有換行或沒有資料段的檔案：丟得出原因，不會先吃光記憶體；整份一次餵也一樣。 */
    @Test fun hugeFilesStopEarly() {
        val b = log("Time,RPM", (0 until 5000).map { "$it,1" })
        assertIs<LogaTooLongException>(runCatching { LogaReader({ true }, maxValues = 10_000).run { feed(b, 0, b.size); finish() } }.exceptionOrNull())
        assertEquals(5000, LogaReader({ true }).run { feed(b, 0, b.size); finish() }.rows.size)
        for (big in listOf(ByteArray(12 shl 20) { 65 }, ByteArray(12 shl 20) { if (it % 100 == 99) 10 else 65 }))
            assertIs<IllegalArgumentException>(runCatching { LogaReader().run { feed(big, 0, big.size) } }.exceptionOrNull())
    }

    /** 讀值一直不變、時間又一直倒退：重疊的時間不能湊成「超過 30 秒都沒變」。 */
    @Test fun overlappingTimeDoesNotMakeASensorLookStuck() {
        val b = log("Time,RPM,TPS_Percent,AFR_WBO2,Inj_Cut", (0 until 200).map { "${if (it % 2 == 0) 0 else 400},4000,20,12.5,0" })
        assertNull(AfrCells.analyze(AfrSamples.of(Loga.parse(b)), AfrAxes.default(AfrCells.Axis.Throttle)).problem)
    }

    @Test fun absurdColumnCountsAreRefused() {
        val b = log(List(5000) { "a" }.joinToString(","), listOf("0"))
        assertIs<IllegalArgumentException>(runCatching { Loga.parse(b) }.exceptionOrNull())
    }

    /** XTune 設成 psi 的紀錄：換成 kPa 再分格；kPa 的（包括只有怠速的）不動。 */
    @Test fun pressureInPsiIsConverted() {
        fun ap(vararg v: Double) = AfrSamples.of(loga(v.mapIndexed { i, p -> R(i * 100.0, 4000.0, 20.0, p, 12.5 + i * 0.1) }))
        val s = ap(2.2, 10.0, 10.0, 14.5); assertTrue(s.pressureWasPsi); near(68.94757, s.pressure!![1])
        val r = AfrCells.analyze(s, AfrAxes.default(AfrCells.Axis.Pressure))
        assertTrue(r.cells.keys.any { it.row == AfrCells.nearest(r.axes.y, 68.9) }, "${r.cells.keys}")
        assertTrue(ap(4.0, 14.0, 32.0).pressureWasPsi, "增壓")
        for (kpa in listOf(doubleArrayOf(15.0, 60.0, 100.2), doubleArrayOf(31.0, 33.0, 36.0), doubleArrayOf(15.4, 28.0, 38.0))) assertFalse(ap(*kpa).pressureWasPsi, "${kpa.toList()}")
        assertNull(ap(0.0, 0.0).pressure)
        // 零星的壞值不能改變整份的單位；引擎沒在轉的部分不看
        for (bad in listOf(0.0, 3.0, 250.0)) assertFalse(ap(*DoubleArray(300) { if (it == 150) bad else 34.0 + it % 3 }).pressureWasPsi, "$bad")
        assertFalse(ap(*DoubleArray(19) { if (it == 9) 3.0 else 34.0 }).pressureWasPsi, "很短的紀錄也一樣")
        assertTrue(ap(*DoubleArray(300) { if (it == 150) 100.0 else 6.0 + it % 8 }).pressureWasPsi)
    }

    /** 斷訊前只有一筆：不能靠補時間湊成一格有效的平均。 */
    @Test fun aSampleBeforeAGapDoesNotFillACell() {
        val r = run(steady(20) + listOf(R(2000.0, 8000.0, 20.0, 60.0, 11.0)) + steady(20, from = 5000.0))
        assertEquals(AfrLimits.Mark.TooShort, AfrLimits(minSeconds = 0.3).mark(r.cells.entries.single { it.key.col != 4 }.value))
        near(0.1, AfrSamples.of(loga(steady(2) + steady(1, from = 5100.0))).usualStep)
    }

    /** 平常就隔 0.8 秒的紀錄：每一筆算 0.5 秒，平均照樣算得出來。 */
    @Test fun slowLogsStillGiveAnAverage() {
        val r = run(List(10) { R(it * 800.0, 4000.0, 20.0, 60.0, 12.0 + it % 2) })
        val c = r.cells.values.single(); near(4.5, c.seconds); assertTrue(c.afr in 12.0..13.0)
    }
}
