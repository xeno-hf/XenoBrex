package xb.cli

import okio.Path.Companion.toOkioPath
import rx.defs.AfrAxes
import rx.defs.AfrCells
import rx.defs.AfrLimits
import rx.defs.AfrProblem
import rx.defs.AfrReport
import rx.defs.AfrSamples
import rx.defs.AfrSkip
import rx.defs.LogaReader
import rx.defs.LogaTooLongException
import xb.container.RideFile
import xb.container.XbxException
import xb.link.AfrTables
import java.io.File

internal const val RIDE_AFR_USAGE = """  xbrex ride afr <log> [options]              Average measured AFR in each cell. <log> is a .loga, an .xbl or XTune's shared ZIP.
      --by tps|map                            RPM by throttle (default) or by intake pressure
      --low <n> --high <n>                    Mark cells below / above these limits
      --min-time <s>                          Shortest time in a cell to show it (default 1)
      --tune <tune> [--table <id>]            Use the axes of this tune's table (default: 4 for tps, 1 for map);
                                              without --tune, built-in axes are used"""

private fun f(v: Double, digits: Int) = "%.${digits}f".format(java.util.Locale.ROOT, v)
private fun axisText(v: Double) = f(v, 2).trimEnd('0').trimEnd('.')

/** `xbrex ride afr`：每格平均實測空燃比，文字輸出。只讀。 */
internal fun rideAfr(args: List<String>) {
    var path: String? = null
    val opt = HashMap<String, String>()
    var i = 0
    while (i < args.size) {
        val a = args[i++]
        if (a in setOf("--by", "--low", "--high", "--min-time", "--tune", "--table")) opt[a] = args.getOrNull(i++) ?: fail("$a needs a value")
        else if (a.startsWith("--") || path != null) fail("Unknown argument: $a\n$RIDE_AFR_USAGE")
        else path = a
    }
    if (path == null) fail("Usage:\n$RIDE_AFR_USAGE")
    fun number(k: String): Double? = opt[k]?.let { v -> v.toDoubleOrNull()?.takeIf { it.isFinite() } ?: fail("$k: not a number: $v") }
    val limits = AfrLimits(number("--low"), number("--high"), number("--min-time") ?: AfrLimits.DEFAULT_MIN_SECONDS)
    if (limits.minSeconds < 0) fail("--min-time cannot be negative")
    if (limits.reversed) fail("--low is higher than --high")

    val reader = LogaReader(AfrSamples::needs)
    val loga = try {
        RideFile.readLoga(File(path).absoluteFile.toOkioPath()) { b, at, n -> reader.feed(b, at, at + n) }
        reader.finish()
    } catch (e: XbxException) { fail("$path: ${e.message}") } catch (e: IllegalArgumentException) { fail("$path: ${e.message}") }
        catch (e: LogaTooLongException) { fail("$path: ${e.message}") }
    val samples = try { AfrSamples.of(loga) } catch (e: IllegalArgumentException) { fail("$path: ${e.message}") }

    val table = opt["--table"]?.let { it.toIntOrNull() ?: fail("--table: not a table id: $it") }
    if (table != null && "--tune" !in opt) fail("--table needs --tune")
    var axis = when (opt["--by"]) { null, "tps" -> AfrCells.Axis.Throttle; "map" -> AfrCells.Axis.Pressure; else -> fail("--by must be tps or map") }
    val axes = opt["--tune"]?.let { t ->
        val tune = open(t, pack()).tune
        if (table != null) AfrTables.of(tune, table)?.also {
            if ("--by" in opt && it.axis != axis) fail("Table $table does not have the axes asked for with --by")
            axis = it.axis
        } ?: fail("Table $table has no RPM by throttle or RPM by intake pressure axes")
        else AfrTables.of(tune).firstOrNull { it.axis == axis } ?: fail("$t has no usable fuel table axes for --by ${opt["--by"] ?: "tps"}")
    } ?: AfrAxes.default(axis)

    val r = AfrCells.analyze(samples, axes)
    println("${File(path).name}: ${f(r.seconds, 0)} s, ${loga.rows.size} rows" + if (loga.rejectedRows > 0) ", ${loga.rejectedRows} damaged rows not read" else "")
    println("  Axes: " + (axes.table?.let { "table ${it.id} ${it.name} from ${File(opt.getValue("--tune")).name}" } ?: "built-in (no tune given; cells may not match your table)"))
    when (val p = r.problem) {
        null -> Unit
        AfrProblem.Empty -> fail("  The recording has no data")
        AfrProblem.NoAfrChannel -> fail("  No usable measured AFR: the wideband O2 channel (AFR_WBO2) was not recorded")
        AfrProblem.NoAfrReading -> fail("  No usable measured AFR: the wideband O2 sensor (AFR_WBO2) gave no valid reading. Target AFR and the narrowband sensor are not used in its place")
        is AfrProblem.MissingChannel -> fail("  The recording does not have the channel ${p.name}")
    }
    println("  Used ${r.used.samples} samples, ${f(r.used.seconds, 1)} s")
    for (w in AfrSkip.entries) r.skipped[w]?.let { println("  Left out: ${reason(w)}: ${it.samples} samples, ${f(it.seconds, 1)} s") }
    if (axis == AfrCells.Axis.Pressure && samples.pressureWasPsi) println("  Intake pressure in this log looks like psi; converted to kPa")
    if (samples.throttle == null) println("  The throttle was not recorded: coasting and quick throttle changes could not be left out")
    if (samples.fuelCut == null) println("  Fuel cut was not recorded: it could not be left out")
    if (r.cells.isEmpty()) { println("  No cell has a value"); return }

    val y = if (axis == AfrCells.Axis.Throttle) "TPS %" else "kPa"
    println()
    println("Average measured AFR (. = less than ${axisText(limits.minSeconds)} s" + (if (limits.active) ", ^ = above ${limits.high?.let(::axisText) ?: "-"}, v = below ${limits.low?.let(::axisText) ?: "-"}" else "") + ")")
    val c0 = r.cells.keys.minOf { it.col }; val c1 = r.cells.keys.maxOf { it.col }
    val r0 = r.cells.keys.minOf { it.row }; val r1 = r.cells.keys.maxOf { it.row }
    println("%8s".format(y) + (c0..c1).joinToString("") { "%7s".format(axisText(axes.rpm[it])) } + "  rpm")
    for (row in r0..r1) println("%8s".format(axisText(axes.y[row])) + (c0..c1).joinToString("") { col ->
        val c = r.cells[AfrReport.At(row, col)]
        "%7s".format(when (c?.let(limits::mark)) {
            null -> " "
            AfrLimits.Mark.TooShort -> ". "
            AfrLimits.Mark.Above -> f(c.afr, 1) + "^"
            AfrLimits.Mark.Below -> f(c.afr, 1) + "v"
            AfrLimits.Mark.None -> f(c.afr, 1) + " "
        })
    })
    if (!limits.active) return
    val out = r.outside(limits)
    println()
    println("Cells outside the limits: ${out.size}")
    if (out.isEmpty()) return
    println("%8s%8s%10s%9s%8s%9s%9s".format("rpm", y, "measured", "target", "diff", "seconds", "samples"))
    for ((at, c) in out) println("%8s%8s%10s%9s%8s%9s%9d  %s".format(axisText(axes.rpm[at.col]), axisText(axes.y[at.row]), f(c.afr, 2), c.target?.let { f(it, 2) } ?: "-",
        c.difference?.let { (if (it > 0) "+" else "") + f(it, 2) } ?: "-", f(c.seconds, 1), c.samples, if (limits.mark(c) == AfrLimits.Mark.Above) "above" else "below"))
}

private fun reason(w: AfrSkip) = when (w) {
    AfrSkip.EngineOff -> "engine not running"
    AfrSkip.FuelCut -> "fuel cut"
    AfrSkip.Coasting -> "throttle closed, coasting"
    AfrSkip.ThrottleMoving -> "throttle changing quickly"
    AfrSkip.NoReading -> "no valid wideband reading"
    AfrSkip.BadTime -> "bad time stamp"
}
