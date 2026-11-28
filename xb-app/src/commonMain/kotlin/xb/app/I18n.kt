package xb.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * 桌面版的語言。字串在 `resources/i18n/<tag>.properties`（UTF-8），四種語言同一組 key（測試會核對）。
 * [labelTag]：定義檔名稱檔（TabShortName、GroupDes）用的語言；日文名稱檔沒有，退回英文。
 */
enum class Lang(val tag: String, val native: String, val labelTag: String) {
    EN("en", "English", "en-US"),
    ZH_HANT("zh-Hant", "繁體中文", "zh-TW"),
    ZH_HANS("zh-Hans", "简体中文", "zh-CN"),
    JA("ja", "日本語", "en-US");

    companion object {
        /** 設定裡存的值：語言 tag，或 "system"＝跟系統。 */
        const val SYSTEM = "system"

        fun parse(s: String?): Lang? = entries.firstOrNull { it.tag == s }

        /** 系統語言對到的那一種；對不到就英文。[script]、[country] 沒有就給空字串。 */
        fun ofLocale(language: String, script: String, country: String): Lang = when (language) {
            "zh" -> if (script == "Hans" || (script.isEmpty() && country in setOf("CN", "SG", "MY"))) ZH_HANS else ZH_HANT
            "ja" -> JA
            else -> EN
        }

        fun resolve(setting: String?): Lang = parse(setting) ?: systemLocale().let { (l, s, c) -> ofLocale(l, s, c) }
    }
}

/**
 * 目前的語言與字串表。讀 [lang] 會訂閱 Compose 狀態，換語言時畫面自動重繪。
 * 找不到 key 時用英文，英文也沒有就顯示 key 本身（測試會擋）。
 */
object I18n {
    var lang by mutableStateOf(Lang.resolve(null))

    /**
     * 各語言的字串表（讀進來就不變）。寫入准入的拒絕原因會在收送的執行緒上翻譯（[EcuController.writeAdmission]），可能跟畫面同時第一次載入同一種語言：
     * 整張對照表換新的、不就地改（volatile＋寫時複製）——兩邊同時載入頂多各讀一次檔案，不會有人讀到改到一半的表。
     */
    @kotlin.concurrent.Volatile private var tables: Map<Lang, Map<String, String>> = emptyMap()

    fun table(l: Lang): Map<String, String> = tables[l]
        ?: (resourceText("i18n/${l.tag}.properties")?.let(::parseProperties) ?: emptyMap()).also { tables = tables + (l to it) }

    /** `{0}`、`{1}`… 換成 [args]。不用 MessageFormat：中文裡的單引號不該被當成跳脫字元。 */
    fun t(key: String, vararg args: Any?): String {
        val l = lang
        var s = table(l)[key] ?: table(Lang.EN)[key] ?: key
        for (i in args.indices) s = s.replace("{$i}", args[i].toString())
        return s
    }
}

/** 畫面文字。 */
fun tr(key: String, vararg args: Any?): String = I18n.t(key, *args)

/**
 * 讀 .properties 的內容（跟 java.util.Properties.load 一樣的規則）：`#`／`!` 開頭是註解，
 * `=`、`:` 或空白分開 key 與值，反斜線跳脫（`\n`、`\t`、`\uXXXX`…），行尾反斜線接下一行。
 */
internal fun parseProperties(text: String): Map<String, String> {
    val out = LinkedHashMap<String, String>()
    // 先把邏輯行接起來：行尾是奇數個反斜線就接下一行（下一行開頭的空白去掉）
    val lines = text.split("\r\n", "\n", "\r")
    val textEndsInContinuation = text.endsWith("\\\n") || text.endsWith("\\\r")
    var i = 0
    outer@ while (i < lines.size) {
        var line = lines[i++].trimStart(' ', '\t', '\u000C')
        if (line.isEmpty() || line[0] == '#' || line[0] == '!') continue
        // 續行反斜線就是檔案結尾（後面什麼都沒有，或只剩單獨一個 \n 或 \r）：
        // Java 照樣算一筆，即使內容是空的（\r\n 或後面還有空白就不算，這是 JDK 21 實測的行為）
        var endsInBackslash = false
        while (line.takeLastWhile { it == '\\' }.length % 2 == 1) {
            line = line.dropLast(1)
            if (i >= lines.size) { endsInBackslash = true; break }
            val next = lines[i++].trimStart(' ', '\t', '\u000C')
            if (i == lines.size && next.isEmpty() && textEndsInContinuation) { endsInBackslash = true; break }
            // 還沒有任何內容時接到的行，跟新的一行一樣看：註解或空行就跳過（同 Java）
            if (line.isEmpty() && (next.isEmpty() || next[0] == '#' || next[0] == '!')) continue@outer
            line += next
        }
        if (line.isEmpty() && !endsInBackslash) continue
        // key 到第一個沒跳脫的 = : 或空白為止
        var k = 0
        val key = StringBuilder()
        while (k < line.length) {
            val c = line[k]
            if (c == '\\' && k + 1 < line.length) { key.appendRange(line, k, k + 2); k += 2; continue }
            if (c == '=' || c == ':' || c == ' ' || c == '\t' || c == '\u000C') break
            key.append(c); k++
        }
        while (k < line.length && (line[k] == ' ' || line[k] == '\t' || line[k] == '\u000C')) k++
        if (k < line.length && (line[k] == '=' || line[k] == ':')) k++
        while (k < line.length && (line[k] == ' ' || line[k] == '\t' || line[k] == '\u000C')) k++
        out[unescapeProperty(key.toString())] = unescapeProperty(line.substring(k))
    }
    return out
}

private fun unescapeProperty(s: String): String {
    if ('\\' !in s) return s
    val sb = StringBuilder(s.length)
    var i = 0
    while (i < s.length) {
        val c = s[i++]
        if (c != '\\' || i >= s.length) { sb.append(c); continue }
        when (val e = s[i++]) {
            'n' -> sb.append('\n')
            't' -> sb.append('\t')
            'r' -> sb.append('\r')
            'f' -> sb.append('\u000C')
            'u' -> {
                // 一定要剛好 4 個 ASCII 十六進位字元，否則跟 Java 一樣當成格式錯誤
                val hex = s.substring(i, minOf(i + 4, s.length))
                require(hex.length == 4 && hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) { "Malformed \\uxxxx encoding." }
                sb.append(hex.toInt(16).toChar()); i += 4
            }
            else -> sb.append(e)
        }
    }
    return sb.toString()
}
