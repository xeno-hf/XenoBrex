package xb.container

/** 要開加密的檔案，但使用者還沒有提供金鑰。 */
class KeysRequiredException : Exception("This file is encrypted; keys are required to open it")

/** 使用者自己提供的兩段金鑰。 */
class UserKeys(val key1: ByteArray, val key2: ByteArray) {
    val container: TuneContainer by lazy { TuneContainer(key1, key2) }
    fun swapped() = UserKeys(key2, key1)
}

/**
 * 金鑰的文字格式：使用者貼上的內容與金鑰檔（`key1.hex=…`、`key2.hex=…`）。各平台存放的位置見 KeyStore。
 * 程式不帶金鑰，也不會把它送到任何地方。
 */
object KeyText {
    /**
     * 把使用者貼上的文字變成金鑰。接受兩種寫法：
     * - 兩段文字，中間用空白或換行分開；每一段可以是原文，或 `hex:` 開頭的十六進位。
     * - 金鑰檔的內容（`key1.hex=…`、`key2.hex=…`）。
     * 格式不對回 null。這裡不檢查金鑰對不對，那要拿加密的檔案試（[matching]）。
     */
    fun parse(text: String): UserKeys? {
        if (text.contains("key1.hex")) return fromFile(text)
        val parts = text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (parts.size != 2) return null
        val a = token(parts[0]) ?: return null
        val b = token(parts[1]) ?: return null
        return UserKeys(a, b)
    }

    /**
     * 拿一個加密的檔案試金鑰：照貼上的順序，不行就前後對調再試。
     * 能解開就回傳順序正確的金鑰，否則回 null。
     */
    fun matching(keys: UserKeys, sample: ByteArray): UserKeys? = when {
        keys.container.opens(sample) -> keys
        keys.swapped().container.opens(sample) -> keys.swapped()
        else -> null
    }

    /** 金鑰檔的內容（Java properties 格式，只用到兩個十六進位欄位）。 */
    fun fromFile(text: String): UserKeys? {
        val p = PropertiesText.parse(text)
        val a = unhex(p["key1.hex"] ?: return null) ?: return null
        val b = unhex(p["key2.hex"] ?: return null) ?: return null
        return if (a.isEmpty() || b.isEmpty()) null else UserKeys(a, b)
    }

    /** 寫成金鑰檔的內容。 */
    fun toFile(keys: UserKeys): String = "# XenoBrex keys\nkey1.hex=${hex(keys.key1)}\nkey2.hex=${hex(keys.key2)}\n"

    private fun token(s: String): ByteArray? {
        val bytes = if (s.startsWith("hex:", ignoreCase = true)) unhex(s.substring(4)) else s.encodeToByteArray()
        return bytes?.takeIf { it.isNotEmpty() }
    }

    internal fun hex(b: ByteArray) = b.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

    internal fun unhex(s: String): ByteArray? {
        val t = s.trim()
        if (t.length % 2 != 0 || !t.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) return null
        return ByteArray(t.length / 2) { t.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
}

/**
 * Java properties 檔的讀取（跨平台）：`#`／`!` 註解、`=`／`:`／空白分隔、行尾 `\` 接續、`\t \n \r \f \\ \uXXXX` 跳脫。
 * 桌面版的設定與金鑰檔是 JDK 的 Properties 寫的，iPad 版也要讀得懂。
 */
internal object PropertiesText {
    fun parse(text: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        val lines = text.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        var i = 0
        while (i < lines.size) {
            var line = lines[i++].trimStart(' ', '\t', '\u000C')
            if (line.isEmpty() || line[0] == '#' || line[0] == '!') continue
            while (endsWithContinuation(line) && i < lines.size) line = line.dropLast(1) + lines[i++].trimStart(' ', '\t', '\u000C')
            if (endsWithContinuation(line)) line = line.dropLast(1)
            var k = 0
            val key = StringBuilder()
            while (k < line.length) {
                val c = line[k]
                if (c == '\\' && k + 1 < line.length) { key.append(line, k, k + 2); k += 2; continue }
                if (c == '=' || c == ':' || c == ' ' || c == '\t' || c == '\u000C') break
                key.append(c); k++
            }
            while (k < line.length && (line[k] == ' ' || line[k] == '\t' || line[k] == '\u000C')) k++
            if (k < line.length && (line[k] == '=' || line[k] == ':')) k++
            while (k < line.length && (line[k] == ' ' || line[k] == '\t' || line[k] == '\u000C')) k++
            out[unescape(key.toString())] = unescape(line.substring(k))
        }
        return out
    }

    private fun endsWithContinuation(line: String): Boolean {
        var n = 0
        var j = line.length - 1
        while (j >= 0 && line[j] == '\\') { n++; j-- }
        return n % 2 == 1
    }

    private fun unescape(s: String): String {
        if ('\\' !in s) return s
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i++]
            if (c != '\\' || i >= s.length) { sb.append(c); continue }
            when (val e = s[i++]) {
                't' -> sb.append('\t')
                'n' -> sb.append('\n')
                'r' -> sb.append('\r')
                'f' -> sb.append('\u000C')
                'u' -> {
                    val hex = s.substring(i, minOf(i + 4, s.length))
                    val code = if (hex.length == 4) hex.toIntOrNull(16) else null
                    if (code == null) throw IllegalArgumentException("Malformed \\uXXXX encoding")
                    sb.append(code.toChar()); i += 4
                }
                else -> sb.append(e)
            }
        }
        return sb.toString()
    }
}
