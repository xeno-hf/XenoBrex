package xb.calui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.coerceIn
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import rx.defs.AfrAxes
import rx.defs.AfrCell
import rx.defs.AfrCells
import rx.defs.AfrLimits
import rx.defs.AfrProblem
import rx.defs.AfrReport
import rx.defs.AfrSamples
import rx.defs.AfrSkip
import rx.defs.LogaReader
import rx.defs.LogaTooLongException
import kotlinx.coroutines.CancellationException

/** 讀進來的一份騎乘紀錄（只留算空燃比用得到的通道）。 */
class AfrRide(val name: String, val samples: AfrSamples, val damagedRows: Int) {
    companion object {
        /** 讀一份 loga：[source] 把內容依序餵給它收到的函式（位元組、起點、長度）。不是 loga 丟 [IllegalArgumentException]。 */
        fun read(name: String, source: (feed: (ByteArray, Int, Int) -> Unit) -> Unit): AfrRide {
            val reader = LogaReader(AfrSamples::needs)
            source { b, at, n -> reader.feed(b, at, at + n) }
            val loga = reader.finish()
            return AfrRide(name, AfrSamples.of(loga), loga.rejectedRows)
        }

        /** 同 [read]，讀不了就回原因；只有取消會丟例外。 */
        fun load(name: String, source: (feed: (ByteArray, Int, Int) -> Unit) -> Unit): AfrLoad = try {
            AfrLoad.Ready(read(name, source))
        } catch (e: CancellationException) {
            throw e
        } catch (e: LogaTooLongException) {
            AfrLoad.TooLong(name)
        } catch (e: IllegalArgumentException) {
            AfrLoad.Failed(name, null)
        } catch (e: Exception) {
            AfrLoad.Failed(name, e.message ?: e::class.simpleName ?: "error")
        } catch (e: Error) {
            // 記憶體不夠：是 Error 不是 Exception，不接住整個 App 會結束
            AfrLoad.TooLong(name)
        }
    }
}

/** 紀錄讀到哪了。 */
sealed interface AfrLoad {
    val name: String
    class Loading(override val name: String) : AfrLoad
    /** [reason]＝null：這個檔案不是騎乘紀錄。 */
    class Failed(override val name: String, val reason: String?) : AfrLoad
    /** 太長，放不進記憶體。 */
    class TooLong(override val name: String) : AfrLoad
    class Ready(val ride: AfrRide) : AfrLoad { override val name: String get() = ride.name }
}

/** 桌面版的捲軸；觸控平台不用。 */
typealias AfrScrollbars = @Composable BoxScope.(horizontal: ScrollState, vertical: ScrollState) -> Unit

private val MIN_SECONDS = listOf(0.3, 1.0, 3.0)

/**
 * 每格空燃比（只看不改）。ReX 與 XenoBrex 共用：窄的時候由上往下捲，夠寬就把明細放在右邊。
 * [tables]：開著的調校檔裡油圖的軸（[xb.link.AfrTables]），[tablesFrom]＝它從哪裡來；空的就用內建預設軸，畫面上會寫明。
 * [limits]：上次用的上下限，改了就回呼 [onLimits]。
 */
@Composable
fun AfrCellsPage(
    load: AfrLoad,
    tables: List<AfrAxes>,
    tablesFrom: String,
    lang: String,
    colors: CalColors,
    limits: AfrLimits,
    onLimits: (AfrLimits) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    scrollbars: AfrScrollbars? = null,
    actions: @Composable RowScope.() -> Unit = {},
) {
    CompositionLocalProvider(LocalCalColors provides colors) {
        val c = colors
        fun t(key: String, vararg a: Any) = CalText.format(key, lang, *a)
        Column(modifier.fillMaxSize().padding(horizontal = 10.dp, vertical = 4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onBack, modifier = Modifier.testTag("afrBack")) { Text("‹", fontSize = 22.sp, color = c.brand) }
                Column(Modifier.weight(1f)) {
                    Text(t("afr_title"), fontWeight = FontWeight.SemiBold, fontSize = 16.sp, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(load.name, fontSize = 11.sp, color = c.muted, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag("afrName"))
                }
                actions()
            }
            when (load) {
                is AfrLoad.Loading -> Message(t("afr_loading"), c.muted)
                is AfrLoad.Failed -> Message(load.reason?.let { t("afr_failed", it) } ?: t("afr_not_loga"), c.danger)
                is AfrLoad.TooLong -> Message(t("afr_too_long"), c.danger)
                is AfrLoad.Ready -> Loaded(load.ride, tables, tablesFrom, lang, limits, onLimits, scrollbars)
            }
        }
    }
}

@Composable
private fun Message(text: String, color: Color) {
    Box(Modifier.fillMaxWidth().heightIn(min = 120.dp).padding(16.dp), contentAlignment = Alignment.Center) {
        Text(text, color = color, fontSize = 14.sp, modifier = Modifier.testTag("afrMessage"))
    }
}

@Composable
private fun ColumnScope.Loaded(ride: AfrRide, tables: List<AfrAxes>, tablesFrom: String, lang: String, limits: AfrLimits, onLimits: (AfrLimits) -> Unit, scrollbars: AfrScrollbars?) {
    val c = LocalCalColors.current
    fun t(key: String, vararg a: Any) = CalText.format(key, lang, *a)
    var axis by remember(ride) {
        mutableStateOf(if (ride.samples.throttle == null && ride.samples.pressure != null) AfrCells.Axis.Pressure else AfrCells.Axis.Throttle)
    }
    val own = remember(tables, axis) { tables.filter { it.axis == axis } }
    var pick by remember(own) { mutableIntStateOf(0) }
    val axes = remember(own, pick, axis) { own.getOrNull(pick) ?: AfrAxes.default(axis) }
    val report = remember(ride, axes) { AfrCells.analyze(ride.samples, axes) }
    var whole by remember { mutableStateOf(false) }
    var selected by remember(report) { mutableStateOf<AfrReport.At?>(null) }

    // 沒有實測值的紀錄：上下限、軸都用不到，只留說明
    val noAfr = report.problem != null && report.problem !is AfrProblem.MissingChannel
    val controls: @Composable () -> Unit = {
        if (!noAfr) Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            FlowRowSimple {
                Pill(t("afr_by_throttle"), on = axis == AfrCells.Axis.Throttle, modifier = Modifier.testTag("afrTps")) { axis = AfrCells.Axis.Throttle }
                Pill(t("afr_by_pressure"), on = axis == AfrCells.Axis.Pressure, modifier = Modifier.testTag("afrMap")) { axis = AfrCells.Axis.Pressure }
            }
            LimitsRow(limits, lang, onLimits)
            Column {
                val tb = axes.table
                Text(
                    when {
                        tb != null -> t("afr_axes_from", tb.name, tb.id, tablesFrom)
                        tables.isEmpty() -> t("afr_axes_default")
                        else -> t("afr_axes_default_chosen")
                    },
                    color = if (tb == null) c.warn else c.muted, fontSize = 11.5.sp, modifier = Modifier.testTag("afrAxes"),
                )
                if (axis == AfrCells.Axis.Pressure && ride.samples.pressureWasPsi) Text(t("afr_psi"), color = c.muted, fontSize = 11.5.sp, modifier = Modifier.testTag("afrPsi"))
                Spacer(Modifier.height(4.dp))
                FlowRowSimple {
                    if (own.isNotEmpty()) {
                        own.forEachIndexed { i, a -> Pill("${a.table?.name}", on = pick == i, modifier = Modifier.testTag("afrTable.${a.table?.id}")) { pick = i } }
                        Pill(t("afr_axes_default_pill"), on = pick == own.size, modifier = Modifier.testTag("afrTable.default")) { pick = own.size }
                    }
                    if (report.cells.isNotEmpty()) Pill(t("afr_full"), on = whole, modifier = Modifier.testTag("afrWhole")) { whole = !whole }
                }
            }
        }
    }
    val problem = report.problem?.let { problemText(it, lang) } ?: if (report.cells.isEmpty()) t("afr_all_skipped") else null
    val details: @Composable ColumnScope.() -> Unit = {
        if (problem == null) {
            CellDetail(report, selected, limits, lang)
            Outside(report, limits, lang, selected) { selected = it }
        }
        if (report.problem == null) Skipped(ride, report, lang)
        Note(t("afr_note"))
    }

    BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
        if (maxWidth >= 840.dp) Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                controls()
                if (problem != null) Message(problem, c.warn)
                else {
                    Grid(report, limits, whole, selected, lang, Modifier.weight(1f, fill = false), scrollbars) { selected = it }
                    Legend(limits, lang)
                }
            }
            Column(Modifier.width(330.dp).fillMaxHeight().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp), content = details)
        } else {
            val gridMax = maxOf(220.dp, maxHeight * 0.62f)
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                controls()
                if (problem != null) Message(problem, c.warn)
                else {
                    Grid(report, limits, whole, selected, lang, Modifier.heightIn(max = gridMax), scrollbars) { selected = it }
                    Legend(limits, lang)
                }
                details()
                Spacer(Modifier.height(8.dp))
            }
        }
    }
}

private fun problemText(p: AfrProblem, lang: String): String = when (p) {
    AfrProblem.Empty -> CalText.get("afr_empty", lang)
    AfrProblem.NoAfrChannel -> CalText.get("afr_no_channel", lang)
    AfrProblem.NoAfrReading -> CalText.get("afr_no_reading", lang)
    is AfrProblem.MissingChannel -> CalText.format("afr_missing", lang, p.name)
}

/** 上下限與每格至少停留幾秒。 */
@Composable
private fun LimitsRow(limits: AfrLimits, lang: String, onLimits: (AfrLimits) -> Unit) {
    val c = LocalCalColors.current
    // 打字中的文字留在這裡：打到一半（例如「12.」）不會被換掉
    var low by remember { mutableStateOf(limits.low?.let { num(it, 2) } ?: "") }
    var high by remember { mutableStateOf(limits.high?.let { num(it, 2) } ?: "") }
    fun parse(s: String): Double? = s.replace(',', '.').toDoubleOrNull()
    val bad = (low.isNotEmpty() && parse(low) == null) || (high.isNotEmpty() && parse(high) == null)
    fun changed() = onLimits(limits.copy(low = parse(low), high = parse(high)))
    FlowRowSimple {
        LimitField(CalText.get("afr_low", lang), low, "afrLow") { low = it; changed() }
        LimitField(CalText.get("afr_high", lang), high, "afrHigh") { high = it; changed() }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(CalText.get("afr_min_time", lang), color = c.muted, fontSize = 11.5.sp)
            for (s in MIN_SECONDS) Pill(CalText.format("afr_seconds", lang, num(s, 1)), on = limits.minSeconds == s, modifier = Modifier.testTag("afrMin.$s")) { onLimits(limits.copy(minSeconds = s)) }
        }
    }
    val hint = when {
        bad -> "afr_limits_bad" to c.danger
        limits.reversed -> "afr_limits_reversed" to c.danger
        !limits.active -> "afr_limits_hint" to c.muted
        else -> null
    }
    hint?.let { (key, color) -> Text(CalText.get(key, lang), color = color, fontSize = 11.5.sp, modifier = Modifier.testTag("afrLimitHint")) }
}

@Composable
private fun LimitField(label: String, value: String, tag: String, onValue: (String) -> Unit) {
    val c = LocalCalColors.current
    val shape = RoundedCornerShape(8.dp)
    Row(
        Modifier.heightIn(min = 34.dp).background(c.card, shape).border(1.dp, if (value.isEmpty()) c.line else c.brand, shape).padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = c.muted, fontSize = 11.5.sp)
        Spacer(Modifier.width(6.dp))
        BasicTextField(
            value = value,
            onValueChange = { s -> onValue(s.filter { it in '0'..'9' || it == '.' || it == ',' }.take(5)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
            textStyle = TextStyle(color = c.text, fontSize = 14.sp, fontFamily = c.digits),
            cursorBrush = SolidColor(c.brand),
            modifier = Modifier.width(46.dp).testTag(tag).semantics { contentDescription = label },
        )
    }
}

@Composable
private fun Legend(limits: AfrLimits, lang: String) {
    Text(CalText.get(if (limits.active) "afr_legend" else "afr_legend_no_limits", lang), color = LocalCalColors.current.muted, fontSize = 11.5.sp)
}

private fun unit(axis: AfrCells.Axis) = if (axis == AfrCells.Axis.Throttle) "%" else "kPa"

private fun cellName(r: AfrReport, at: AfrReport.At) = "${num(r.axes.rpm[at.col])} rpm × ${num(r.axes.y[at.row])} ${unit(r.axes.axis)}"

/**
 * 格子：上方轉速、左方油門或進氣壓力，兩條軸固定不動，內容可以捲。列的方向跟表格編輯器一樣（小的在上）。
 * 超出上下限的格子除了底色，角落還有三角（向上＝高於上限、向下＝低於下限）和框線。
 */
@Composable
private fun Grid(report: AfrReport, limits: AfrLimits, whole: Boolean, selected: AfrReport.At?, lang: String, modifier: Modifier, scrollbars: AfrScrollbars?, onSelect: (AfrReport.At) -> Unit) {
    val c = LocalCalColors.current
    val axes = report.axes
    val keys = report.cells.keys
    val r0 = if (whole) 0 else keys.minOf { it.row }
    val r1 = if (whole) axes.y.size - 1 else keys.maxOf { it.row }
    val c0 = if (whole) 0 else keys.minOf { it.col }
    val c1 = if (whole) axes.rpm.size - 1 else keys.maxOf { it.col }
    val rows = r1 - r0 + 1
    val cols = c1 - c0 + 1

    val measurer = rememberTextMeasurer(cacheSize = 512)
    val cellStyle = TextStyle(fontFamily = c.digits, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = c.text)
    val headStyle = TextStyle(fontFamily = c.digits, fontSize = 11.sp, color = c.muted)
    // 格子大小跟著字的大小：系統字型放大時數字不會被切掉
    val density = LocalDensity.current
    val (minCw, ch, head) = remember(density, c.digits) {
        val v = measurer.measure("88.8", cellStyle).size
        val h = measurer.measure("105.63", headStyle).size
        with(density) { Triple(maxOf(48.dp, v.width.toDp() + 22.dp), maxOf(30.dp, v.height.toDp() + 12.dp), maxOf(48.dp, h.width.toDp() + 10.dp)) }
    }
    val hs = rememberScrollState()
    val vs = rememberScrollState()
    val select by rememberUpdatedState(onSelect)
    val gridName = CalText.get("afr_title", lang)
    val shape = RoundedCornerShape(8.dp)
    BoxWithConstraints(modifier) {
        // 欄不多時放寬到用得上的寬度
        val cw = ((maxWidth - head - 4.dp) / cols).coerceIn(minCw, maxOf(minCw, 72.dp))
        Column(Modifier.background(c.card, shape).border(1.dp, c.line, shape).padding(1.dp).testTag("afrGrid")) {
            Row(Modifier.height(ch)) {
                Canvas(Modifier.size(head, ch)) { label(measurer, unit(axes.axis) + " \\ rpm", headStyle.copy(fontSize = 9.sp), Offset.Zero, size) }
                Box(Modifier.weight(1f, fill = false).clipToBounds().horizontalScroll(hs, enabled = false)) {
                    Canvas(Modifier.size(cw * cols, ch)) {
                        val w = cw.toPx()
                        for (x in 0 until cols) label(measurer, num(axes.rpm[c0 + x]), headStyle, Offset(x * w, 0f), Size(w, size.height))
                    }
                }
            }
            Row(Modifier.weight(1f, fill = false)) {
                Box(Modifier.width(head).clipToBounds().verticalScroll(vs, enabled = false)) {
                    Canvas(Modifier.size(head, ch * rows)) {
                        val h = ch.toPx()
                        for (y in 0 until rows) label(measurer, num(axes.y[r0 + y]), headStyle, Offset(0f, y * h), Size(size.width, h))
                    }
                }
                Box(Modifier.weight(1f, fill = false)) {
                    Box(Modifier.verticalScroll(vs).horizontalScroll(hs)) {
                        Canvas(
                            Modifier.size(cw * cols, ch * rows).testTag("afrBody").semantics { contentDescription = gridName }
                                .pointerInput(r0, c0, rows, cols, cw, ch) {
                                    detectTapGestures { p ->
                                        select(AfrReport.At(r0 + (p.y / ch.toPx()).toInt().coerceIn(0, rows - 1), c0 + (p.x / cw.toPx()).toInt().coerceIn(0, cols - 1)))
                                    }
                                },
                        ) {
                            val w = cw.toPx()
                            val h = ch.toPx()
                            for (y in 0 until rows) for (x in 0 until cols) {
                                val at = AfrReport.At(r0 + y, c0 + x)
                                cell(measurer, report.cells[at], limits, c, cellStyle, Offset(x * w, y * h), Size(w, h))
                            }
                            selected?.takeIf { it.row in r0..r1 && it.col in c0..c1 }?.let {
                                val b = 2.dp.toPx()
                                drawRect(c.text, Offset((it.col - c0) * w + b / 2, (it.row - r0) * h + b / 2), Size(w - b, h - b), style = Stroke(b))
                            }
                        }
                    }
                    if (scrollbars != null) Box(Modifier.matchParentSize()) { scrollbars(hs, vs) }
                }
            }
        }
    }
}

private fun markColor(m: AfrLimits.Mark, c: CalColors): Color? = when (m) {
    AfrLimits.Mark.Above -> c.danger
    AfrLimits.Mark.Below -> c.warn
    else -> null
}

private fun DrawScope.cell(measurer: TextMeasurer, v: AfrCell?, limits: AfrLimits, c: CalColors, style: TextStyle, o: Offset, s: Size) {
    val mark = v?.let(limits::mark)
    val strong = mark?.let { markColor(it, c) }
    if (strong != null) drawRect(strong.copy(alpha = 0.26f), o, s)
    else if (mark == AfrLimits.Mark.None) drawRect(c.text.copy(alpha = 0.08f), o, s)
    drawRect(c.line, o, s, style = Stroke(1f))
    if (v == null) return
    if (mark == AfrLimits.Mark.TooShort) { label(measurer, "·", style.copy(color = c.muted), o, s); return }
    if (strong != null) {
        val b = 1.5.dp.toPx()
        drawRect(strong, Offset(o.x + b / 2, o.y + b / 2), Size(s.width - b, s.height - b), style = Stroke(b))
        val d = 7.dp.toPx()
        val m = 3.dp.toPx()
        val right = o.x + s.width - m
        drawPath(Path().apply {
            if (mark == AfrLimits.Mark.Above) { val top = o.y + m; moveTo(right - d / 2, top); lineTo(right, top + d); lineTo(right - d, top + d) }
            else { val end = o.y + s.height - m; moveTo(right - d / 2, end); lineTo(right, end - d); lineTo(right - d, end - d) }
            close()
        }, strong)
    }
    label(measurer, fixed(v.afr, 1), if (strong != null) style.copy(fontWeight = FontWeight.Bold) else style, o, s)
}

private fun DrawScope.label(measurer: TextMeasurer, text: String, style: TextStyle, o: Offset, s: Size) {
    val l = measurer.measure(text, style, maxLines = 1, softWrap = false)
    drawText(l, topLeft = Offset(o.x + (s.width - l.size.width) / 2f, o.y + (s.height - l.size.height) / 2f))
}

private fun signed(v: Double): String = (if (v >= 0.005) "+" else "") + fixed(v, 2)

@Composable
private fun CellDetail(report: AfrReport, at: AfrReport.At?, limits: AfrLimits, lang: String) {
    val c = LocalCalColors.current
    if (at == null) { Note(CalText.get("afr_pick_cell", lang)); return }
    val cell = report.cells[at]
    Card(Modifier.testTag("afrDetail"), title = cellName(report, at)) {
        if (cell == null) { Text(CalText.get("afr_unvisited", lang), color = c.muted, fontSize = 13.sp); return@Card }
        val mark = limits.mark(cell)
        if (mark == AfrLimits.Mark.TooShort) Text(CalText.get("afr_too_short", lang), color = c.muted, fontSize = 13.sp)
        else {
            Value("afr_measured", fixed(cell.afr, 2), lang, strong = true)
            Value("afr_target", cell.target?.let { fixed(it, 2) } ?: "—", lang)
            Value("afr_difference", cell.difference?.let(::signed) ?: "—", lang)
        }
        Value("afr_time", CalText.format("afr_seconds", lang, fixed(cell.seconds, 1)), lang)
        Value("afr_samples", cell.samples.toString(), lang)
        markText(mark, lang)?.let { Text(it, color = markColor(mark, c) ?: c.text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold) }
    }
}

private fun markText(m: AfrLimits.Mark, lang: String): String? = when (m) {
    AfrLimits.Mark.Above -> "▲ " + CalText.get("afr_above", lang)
    AfrLimits.Mark.Below -> "▼ " + CalText.get("afr_below", lang)
    else -> null
}

@Composable
private fun Value(key: String, value: String, lang: String, strong: Boolean = false) {
    val c = LocalCalColors.current
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(CalText.get(key, lang), color = c.muted, fontSize = 13.sp, modifier = Modifier.weight(1f))
        Text(value, color = c.text, fontFamily = c.digits, fontSize = if (strong) 20.sp else 14.sp, fontWeight = if (strong) FontWeight.SemiBold else FontWeight.Medium, modifier = Modifier.testTag("$key.value"))
    }
}

private const val LIST_MAX = 60

/** 超出上下限的格子，一格一列；點了就選那一格。 */
@Composable
private fun Outside(report: AfrReport, limits: AfrLimits, lang: String, selected: AfrReport.At?, onSelect: (AfrReport.At) -> Unit) {
    if (!limits.active) return
    val c = LocalCalColors.current
    val list = remember(report, limits) { report.outside(limits) }
    Card(Modifier.testTag("afrOutside"), title = CalText.format("afr_outside", lang, list.size)) {
        if (list.isEmpty()) Text(CalText.get("afr_none_outside", lang), color = c.muted, fontSize = 13.sp)
        for ((at, cell) in list.take(LIST_MAX)) {
            val mark = limits.mark(cell)
            Row(
                Modifier.fillMaxWidth().background(if (at == selected) c.brand.copy(alpha = 0.16f) else Color.Transparent, RoundedCornerShape(6.dp))
                    .clickable { onSelect(at) }.padding(horizontal = 4.dp, vertical = 5.dp).testTag("afrRow.${at.row}.${at.col}"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(if (mark == AfrLimits.Mark.Above) "▲" else "▼", color = markColor(mark, c) ?: c.text, fontSize = 12.sp, modifier = Modifier.width(20.dp))
                Column(Modifier.weight(1f)) {
                    Text(cellName(report, at), color = c.text, fontSize = 13.sp, fontFamily = c.digits)
                    Text(
                        CalText.get("afr_target", lang) + " " + (cell.target?.let { fixed(it, 2) } ?: "—") + " · " + CalText.format("afr_seconds", lang, fixed(cell.seconds, 1)),
                        color = c.muted, fontSize = 11.5.sp,
                    )
                }
                Text(fixed(cell.afr, 2), color = c.text, fontSize = 16.sp, fontFamily = c.digits, fontWeight = FontWeight.SemiBold)
            }
        }
        if (list.size > LIST_MAX) Text(CalText.format("afr_more", lang, list.size - LIST_MAX), color = c.muted, fontSize = 11.5.sp)
    }
}

/** 用了多少、排除了多少、為什麼。 */
@Composable
private fun Skipped(ride: AfrRide, report: AfrReport, lang: String) {
    val c = LocalCalColors.current
    Card(Modifier.testTag("afrSkipped"), title = CalText.format("afr_used", lang, fixed(report.used.seconds, 0), fixed(report.seconds, 0))) {
        if (report.skipped.isNotEmpty()) Text(CalText.get("afr_skipped", lang), color = c.muted, fontSize = 11.5.sp)
        for (why in AfrSkip.entries) {
            val a = report.skipped[why] ?: continue
            Row(Modifier.fillMaxWidth()) {
                Text(CalText.get(skipKey(why), lang), color = c.text, fontSize = 13.sp, modifier = Modifier.weight(1f))
                Text(CalText.format("afr_seconds", lang, fixed(a.seconds, 1)), color = c.text, fontSize = 13.sp, fontFamily = c.digits)
            }
        }
        if (ride.damagedRows > 0) Text(CalText.format("afr_damaged", lang, ride.damagedRows), color = c.muted, fontSize = 11.5.sp)
        if (ride.samples.throttle == null) Text(CalText.get("afr_no_throttle", lang), color = c.warn, fontSize = 11.5.sp)
        if (ride.samples.fuelCut == null) Text(CalText.get("afr_no_fuel_cut", lang), color = c.warn, fontSize = 11.5.sp)
    }
}

private fun skipKey(w: AfrSkip): String = when (w) {
    AfrSkip.EngineOff -> "afr_skip_engine_off"
    AfrSkip.FuelCut -> "afr_skip_fuel_cut"
    AfrSkip.Coasting -> "afr_skip_coasting"
    AfrSkip.ThrottleMoving -> "afr_skip_throttle"
    AfrSkip.NoReading -> "afr_skip_no_reading"
    AfrSkip.BadTime -> "afr_skip_bad_time"
}
