package xb.app

import java.io.File
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class I18nTest {
    private val placeholder = Regex("\\{(\\d+)}")

    @Test fun allLanguagesHaveTheSameKeysAndArguments() {
        val en = I18n.table(Lang.EN)
        assertTrue(en.size > 200, "English table looks empty: ${en.size}")
        for (l in Lang.entries) {
            val t = I18n.table(l)
            assertEquals(en.keys.sorted(), t.keys.sorted(), "keys of ${l.tag}")
            for ((k, v) in en) {
                val want = placeholder.findAll(v).map { it.value }.toSet()
                val got = placeholder.findAll(t.getValue(k)).map { it.value }.toSet()
                assertEquals(want, got, "arguments of $k in ${l.tag}")
            }
        }
    }

    @Test fun everyKeyUsedInTheCodeExists() {
        // 共用（commonMain）、桌面（jvmMain）、iPad（iosMain）的畫面都要掃
        val files = File("src").listFiles()!!.filter { it.name.endsWith("Main") }.flatMap { File(it, "kotlin/xb/app").listFiles()?.toList() ?: emptyList() }
        assertTrue(files.any { it.path.contains("commonMain") } && files.any { it.path.contains("jvmMain") }, "source folders not found")
        val used = files.filter { it.extension == "kt" }.flatMap { f -> Regex("tr\\(\"([^\"$]+)\"").findAll(f.readText()).map { it.groupValues[1] }.toList() }.toSet() +
            ThemeChoice.entries.map { "theme.${it.name}" }
        val missing = used - I18n.table(Lang.EN).keys
        assertTrue(missing.isEmpty(), "keys used but not defined: $missing")
    }

    @Test fun systemLocaleMapsToALanguage() {
        assertEquals(Lang.ZH_HANT, Lang.ofLocale(Locale.forLanguageTag("zh-TW")))
        assertEquals(Lang.ZH_HANT, Lang.ofLocale(Locale.forLanguageTag("zh-Hant-HK")))
        assertEquals(Lang.ZH_HANS, Lang.ofLocale(Locale.forLanguageTag("zh-CN")))
        assertEquals(Lang.ZH_HANS, Lang.ofLocale(Locale.forLanguageTag("zh-Hans")))
        assertEquals(Lang.JA, Lang.ofLocale(Locale.JAPAN))
        assertEquals(Lang.EN, Lang.ofLocale(Locale.GERMANY))
        assertEquals(Lang.EN, Lang.resolve("en"))
    }

    @Test fun argumentsAndLeadingSpacesSurvive() {
        val before = I18n.lang
        try {
            I18n.lang = Lang.EN
            assertEquals(" · ", tr("sep.parts"))
            assertEquals("Opened a.amx: Mini X, 3 tables", tr("msg.opened", "a.amx", "Mini X", 3))
            I18n.lang = Lang.JA
            assertEquals("a.amx を開きました：Mini X、3 テーブル", tr("msg.opened", "a.amx", "Mini X", 3))
        } finally { I18n.lang = before }
    }

    /** 共用版的 .properties 解析（iPad 也用它）跟 java.util.Properties 讀出來一模一樣。 */
    @Test fun propertiesParserMatchesJava() {
        for (l in Lang.entries) {
            val bytes = File("src/jvmMain/resources/i18n/${l.tag}.properties").readBytes()
            val java = java.util.Properties().apply { load(bytes.inputStream().reader(Charsets.UTF_8)) }
            val want = java.stringPropertyNames().associateWith { java.getProperty(it) }
            assertEquals(want, parseProperties(bytes.decodeToString()), "parse of ${l.tag}")
        }
        val tricky = listOf(
            "a=1\\\n  b\n# c\n! d\nkey\\ with\\ space : v\\u00e9\\t\\n\ne\n  f = g\\\\\nh:i\n",
            // 只有反斜線的一行：接下來的 # 行仍是註解，空行也一樣結束
            "\\\n#x=1\ny=2\n", "\\\n\nz=3\n", "  \\\n  !c\nw=4", "k=v\\", "k=a\\\n\nm=n\n", "\\", "\\\n", "\\\n\\", "x=1\n  \\",
            // 檔尾的續行：只有「反斜線＋單獨一個換行字元」或直接結束才算一筆（JDK 21 實測）
            "\\\n\n", "\\\n  ", "\\\n#c", "x=1\n\\\n", "\\\r\n", "\\\r", "a\\\n", "\\\n\\\n", "\\\\",
        )
        for (t in tricky) {
            val java = java.util.Properties().apply { load(t.reader()) }
            assertEquals(java.stringPropertyNames().associateWith { java.getProperty(it) }, parseProperties(t), "parse of ${t.replace("\n", "⏎")}")
        }
        // \\u 後面不是 4 個十六進位字元：兩邊都拒絕
        for (bad in listOf("a=\\u123", "a=\\u12G4", "a=\\u+ABC", "a=\\u")) {
            assertTrue(runCatching { java.util.Properties().load(bad.reader()) }.isFailure, "java accepts $bad")
            assertTrue(runCatching { parseProperties(bad) }.isFailure, "parser accepts $bad")
        }
    }
}
