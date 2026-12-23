package xb.app

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import okio.Path.Companion.toOkioPath
import org.jetbrains.skia.EncodedImageFormat
import rx.defs.AfrAxes
import rx.defs.AfrCells
import rx.defs.AfrLimits
import xb.calui.AfrCellsPage
import xb.calui.AfrLoad
import xb.calui.CalText
import xb.link.AfrTables
import java.io.File
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** 每格空燃比的畫面。紀錄、定義檔、調校檔都是編的，任何機器都能跑。 */
@OptIn(ExperimentalTestApi::class)
class AfrUiTest {
    private val sample = File(System.getProperty("xb.sample")!!)
    private val shots = File(System.getProperty("xb.shots")!!, "afr").also { it.mkdirs() }

    private class Rides(var ride: File?) : FilePicker {
        override fun openTune(startDir: String?): File? = null
        override fun saveTune(startDir: String?, suggestedName: String): File? = null
        override fun chooseFolder(startDir: String?): File? = null
        override fun openPackage(startDir: String?): File? = null
        override fun openRide(startDir: String?): File? = ride
    }

    /** 編一份十分鐘的紀錄：轉速與油門慢慢來回，空燃比依位置變化，中間有幾段超出 12～13。 */
    private fun ride(dir: File, name: String = "demo_ride.loga", afr: (Double, Double, Int) -> Double = { rpm, tps, i ->
        12.7 + (if (tps in 15.0..45.0 && rpm > 6000) 0.75 else 0.0) - (if (tps > 70) 0.95 else 0.0) + 0.12 * sin(i / 5.0)
    }): File {
        val rows = (0 until 6000).joinToString("") { i ->
            val a = i / 6000.0
            val tps = if (i % 900 > 860) 0.0 else (50 - 50 * sin(2 * PI * a * 7 + 0.6)) * (0.35 + 0.65 * sin(PI * a * 3) * sin(PI * a * 3))
            val rpm = if (i < 60) 0.0 else 1700 + 65 * tps + 1500 * (1 + sin(2 * PI * a * 11))
            val ap = 30 + 0.68 * tps + 4 * sin(i / 40.0)
            val f = { v: Double -> "%.2f".format(java.util.Locale.ROOT, v) }
            "${i * 100}.0,${f(rpm)},${f(tps)},${f(ap)},${f(afr(rpm, tps, i))},${if (tps > 60) 12.8 else 13.0},${if (i in 2000..2020) 1 else 0},1\n"
        }
        return File(dir, name).also {
            it.writeText("<aRacer MX APP Log File>\n<VAR ID>\n-1,26,34,45,55,20,-96,-40\n<VAR GROUP>\n_,_,_,_,_,_,_,_\n<VAR NAME>\nTime,RPM,TPS_Percent,Cyl1_Eng_AP,AFR_WBO2,AFR_Target,Mode1.Inj_Cut,Fuel5.WBO2_Ready\n<DATA START>\n" + rows)
        }
    }

    /** 示範檔改一改：表 1 是轉速×壓力、表 4 是轉速×油門。 */
    private fun state(name: String, open: Boolean = true): Pair<AppState, File> {
        val dir = File(shots, "work_$name").also { it.deleteRecursively(); it.mkdirs() }
        val defs = File(dir, "definitions")
        File(sample, "definitions").copyRecursively(defs)
        fun edit(f: File, vararg p: Pair<String, String>) = f.writeText(p.fold(f.readText()) { s, (a, b) -> assertTrue(a in s, a); s.replace(a, b) })
        edit(File(defs, "ControlFile_S3.xml"), "<Tinf>1,12,8,1,0,0," to "<Tinf>1,12,8,1,26-45,0,", "<Tinf>4,12,8,1,0,0,Dyna-2-RPM,LOAD-1" to "<Tinf>4,12,8,1,26-34,0,Dyna-2-RPM,TPS-1", "Demo_Spark_Map" to "Demo_Fuel_TPS")
        edit(File(defs, "ScaleData.xml"), "</TableScale>" to "<TPS><scale size=\"8\" value=\"0,2,5,10,20,40,70,100\">TPS-1</scale></TPS></TableScale>")
        val tune = File(dir, "Demo.amx").also { File(sample, "Demo.amx").copyTo(it); edit(it, "Demo_Spark_Map" to "Demo_Fuel_TPS") }
        val s = AppState(Settings(File(dir, "settings.properties")), defs, File(dir, "no-keys.properties"))
        s.logToFile = false
        if (open) assertEquals(true, s.open(tune), s.error)
        return s to dir
    }

    private fun ComposeUiTest.ready(tag: String = "afrGrid") = waitUntil(timeoutMillis = 10_000) { runCatching { onNodeWithTag(tag).assertExists() }.isSuccess }

    @Test fun axesComeFromTheOpenTune() {
        val (s, _) = state("axes")
        val t = AfrTables.of(s.tune!!)
        assertEquals(listOf(AfrCells.Axis.Throttle to 4, AfrCells.Axis.Pressure to 1), t.map { it.axis to it.table!!.id })
        assertContentEquals(doubleArrayOf(1000.0, 1500.0, 2000.0, 3000.0, 4000.0, 5000.0, 6000.0, 7000.0, 8000.0, 9000.0, 10000.0, 11000.0), t[0].rpm)
        assertContentEquals(doubleArrayOf(0.0, 2.0, 5.0, 10.0, 20.0, 40.0, 70.0, 100.0), t[0].y)
        assertEquals(t, AfrTables.of(s.tune!!), "內容一樣就相等")
        assertEquals(null, AfrTables.of(s.tune!!, 3), "表 3 沒有準星變數，不能用")
        // 刻度所在的那張軸表沒從 ECU 讀到：不能拿範本的刻度當成 ECU 的
        val tune = s.tune!!
        val source = t.firstNotNullOf { a -> tune.definition(a.table!!.id)!!.let { d -> listOf(tune.axisX(d), tune.axisY(d)).firstNotNullOfOrNull { (it as? xb.tune.AxisLookup.Found)?.axis?.sourceTable } } }
        assertTrue(AfrTables.of(tune, tune.definitions.tables.keys - source).size < t.size)
        assertEquals(1, AfrTables.of(s.tune!!, 1)!!.table!!.id)
        assertNotEquals(t[0], AfrAxes.default(AfrCells.Axis.Throttle))
        // 倒著排、全部一樣、只有一格的軸都不用
        fun axes(y: FloatArray) = AfrTables.axes(AfrCells.Axis.Throttle, floatArrayOf(1f, 2f), 2, y, y.size, 4, "x")
        assertEquals(listOf(null, null, null), listOf(floatArrayOf(2f, 1f), floatArrayOf(1f, 1f), floatArrayOf(1f)).map(::axes))
    }

    @Test fun openLimitsAndDetails() {
        val (s, dir) = state("flow")
        val before = s.tune!!.rows(4)!!.map { it.copyOf() }
        runComposeUiTest {
            setContent { App(s, Rides(ride(dir))) }
            s.features = false
            onNodeWithTag("table:4").performClick()
            onNodeWithTag("gridBody").performMouseInput { click(Offset(35f, 14f)) }   // 後面的表格拿著鍵盤焦點
            onNodeWithTag("ride").performClick()
            ready()
            onNodeWithTag("afrName").assertTextEquals("demo_ride.loga")
            onNodeWithTag("afrAxes").assertTextContains("Demo_Fuel_TPS", substring = true)
            onNodeWithTag("afrLimitHint").assertExists(); onNodeWithTag("afrOutside").assertDoesNotExist()
            // 開著的時候打數字不會進到後面的表格
            onNodeWithTag("rideAfr").performKeyInput { pressKey(Key.Nine); pressKey(Key.Enter) }
            onNodeWithTag("afrLow").performTextInput("12"); onNodeWithTag("afrHigh").performTextInput("13")
            onNodeWithTag("afrOutside").assertExists(); onNodeWithTag("afrLimitHint").assertDoesNotExist()
            // 點一格看明細
            onNodeWithTag("afrBody").performMouseInput { click(Offset(24f, 15f)) }
            onNodeWithTag("afrDetail").assertExists(); onNodeWithTag("afr_samples.value").assertExists()
            // 換成進氣壓力、預設軸
            onNodeWithTag("afrMap").performClick()
            onNodeWithTag("afrAxes").assertTextContains("Demo_Fuel_Map", substring = true)
            onNodeWithTag("afrTable.default").performClick()
            onNodeWithTag("afrAxes").assertTextEquals(CalText.get("afr_axes_default_chosen", calLang()))
            onNodeWithTag("afrBack").performClick()
            onNodeWithTag("rideAfr").assertDoesNotExist()
        }
        assertFalse(s.hasChanges); assertTrue(before.zip(s.tune!!.rows(4)!!).all { (a, b) -> a.contentEquals(b) })
        assertEquals(12.0, s.settings.afrLow); assertEquals(13.0, s.settings.afrHigh); assertEquals(dir.path, s.settings.rideDir)
    }

    @Test fun withoutTuneOrWidebandItSaysSo() {
        val (s, dir) = state("nosensor", open = false)
        val picker = Rides(ride(dir, afr = { _, _, _ -> 25.5 }))
        runComposeUiTest {
            setContent { App(s, picker) }
            onNodeWithTag("rideBig").performClick()
            waitUntil(timeoutMillis = 10_000) { runCatching { onNodeWithTag("afrMessage").assertTextEquals(CalText.get("afr_no_reading", calLang())) }.isSuccess }
            onNodeWithTag("afrGrid").assertDoesNotExist(); onNodeWithTag("afrLow").assertDoesNotExist()
            picker.ride = ride(dir, "with_sensor.loga")
            onNodeWithTag("rideOpen").performClick()
            ready()
            onNodeWithTag("afrAxes").assertTextEquals(CalText.get("afr_axes_default", calLang()))
            picker.ride = File(dir, "notes.loga").also { it.writeText("hello\n") }
            onNodeWithTag("rideOpen").performClick()
            waitUntil(timeoutMillis = 10_000) { runCatching { onNodeWithTag("afrMessage").assertTextEquals(CalText.get("afr_not_loga", calLang())) }.isSuccess }
        }
    }

    @Test fun everyStringHasFourLanguages() {
        val keys = File("../xb-calui/src/commonMain/kotlin/xb/calui/CalStrings.kt").readLines().mapNotNull { Regex("^ {4}\"(afr_\\w+)\"").find(it)?.groupValues?.get(1) }
        assertTrue(keys.size > 40)
        val src = File("../xb-calui/src/commonMain/kotlin/xb/calui/AfrCellsPage.kt").readText()
        for (k in keys) {
            assertTrue("\"$k\"" in src || k == "afr_from_ecu", "$k is not used")
            val all = listOf("en-US", "zh-TW", "zh-CN", "ja-JP").map { CalText.get(k, it) }
            assertTrue(all.all { it.isNotBlank() && it != k }, k)
            assertEquals(setOf(Regex("%[sd]").findAll(all[0]).count()), all.map { t -> Regex("%[sd]").findAll(t).count() }.toSet(), "$k arguments")
        }
        for (k in Regex("\"(afr_\\w+)\"").findAll(src).map { it.groupValues[1] }) assertTrue(CalText.has(k), "$k is missing")
    }

    // ---- 給人看版面的截圖 ----

    private fun shot(name: String, w: Int, h: Int, density: Float, clicks: List<Offset> = emptyList(), content: @Composable () -> Unit) {
        val scene = ImageComposeScene(width = w, height = h, density = Density(density), content = content)
        var t = 0L
        fun settle() { repeat(6) { scene.render(t); t += 50_000_000L } }
        settle()
        for (p in clicks) { for (e in listOf(PointerEventType.Press, PointerEventType.Release)) scene.sendPointerEvent(e, p); settle() }
        File(shots, "$name.png").writeBytes(scene.render(t).encodeToData(EncodedImageFormat.PNG)!!.bytes)
        scene.close()
    }

    @Test fun screens() {
        val (s, dir) = state("screens")
        val load = assertIs<AfrLoad.Ready>(readAfrRide(ride(dir).toOkioPath()))
        val limits = AfrLimits(12.0, 13.0)
        val before = I18n.lang
        try {
            @Composable
            fun page(theme: ThemeChoice, l: AfrLimits, tables: List<AfrAxes>, ld: AfrLoad = load) = XbTheme(theme) {
                Box(Modifier.fillMaxSize().xbBackground()) { AfrCellsPage(ld, tables, "Demo.amx", calLang(), xbCalColors(), l, {}, {}) }
            }
            val own = AfrTables.of(s.tune!!)
            // 直向手機 390×760（三倍密度）、平板直向 800×1200
            for (lang in Lang.entries) for (theme in listOf(ThemeChoice.EMERALD, ThemeChoice.TOPAZ)) {
                I18n.lang = lang
                shot("phone_${lang.tag}_${theme.name.lowercase()}", 1170, 2280, 3f, listOf(Offset(600f, 1300f))) { page(theme, limits, emptyList()) }
            }
            I18n.lang = Lang.EN
            shot("phone_long_en", 1080, 6000, 3f, listOf(Offset(600f, 1300f))) { page(ThemeChoice.EMERALD, limits, own) }
            I18n.lang = Lang.JA
            shot("phone_long_ja", 1080, 6000, 3f) { page(ThemeChoice.TOPAZ, limits, emptyList()) }
            shot("tablet_ja", 1600, 2400, 2f, listOf(Offset(700f, 900f))) { page(ThemeChoice.RUBY, limits, own) }
            I18n.lang = Lang.ZH_HANT
            shot("phone_landscape", 2280, 1080, 3f) { page(ThemeChoice.EMERALD, limits, own) }
            shot("phone_nosensor", 1170, 2280, 3f) { page(ThemeChoice.EMERALD, limits, emptyList(), assertIs<AfrLoad.Ready>(readAfrRide(ride(dir, "none.loga") { _, _, _ -> 25.6 }.toOkioPath()))) }
            // 還沒開檔的首頁
            val home = state("home", open = false).first
            I18n.lang = Lang.JA
            shot("desktop_home_ja", 940, 600, 1f) { App(home, Rides(null)) }
            // 桌面：整個 App，從工具列打開
            s.settings.afrLow = 12.0; s.settings.afrHigh = 13.0
            for ((lang, theme) in listOf(Lang.EN to ThemeChoice.EMERALD, Lang.ZH_HANT to ThemeChoice.TOPAZ, Lang.JA to ThemeChoice.RUBY)) {
                I18n.lang = lang; s.pickTheme(theme)
                shot("desktop_bar_${lang.tag}", 940, 600, 1f) { App(s, Rides(null)) }
                shot("desktop_${lang.tag}", 1280, 800, 1f, listOf(Offset(500f, 400f))) {
                    XbTheme(theme) { RideAfrDialog(s, File(dir, "demo_ride.loga").toOkioPath(), {}, {}, {}) }
                }
            }
        } finally { I18n.lang = before }
    }

    /** 手機在匯入中連上：等定義檔換好再給，不是當成沒有。 */
    @Test
    fun phoneSyncWaitsForTheImport() {
        val importing = java.util.concurrent.atomic.AtomicBoolean(true); val pack = java.util.concurrent.atomic.AtomicReference("old")
        val t = kotlin.concurrent.thread { Thread.sleep(150); pack.set("new"); importing.set(false) }
        assertEquals("new", afterImport({ importing.get() }) { pack.get() }); t.join()
        assertTrue(runCatching { afterImport({ true }, limitMs = 50) { pack.get() } }.exceptionOrNull() is java.io.IOException)
    }
}
