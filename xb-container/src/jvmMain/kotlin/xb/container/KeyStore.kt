package xb.container

import java.io.File
import java.util.Properties

/**
 * 金鑰的來源與存放。
 * XenoBrex 不帶金鑰。使用者把自己取得的金鑰貼進來，存在自己電腦的設定資料夾裡；
 * 之後開檔、存檔都用這一份。程式不會把它送到任何地方。
 */
object KeyStore {
    private fun os() = System.getProperty("os.name").lowercase()
    private fun home() = File(System.getProperty("user.home"))

    /** 設定資料夾，各系統放在慣用的位置。 */
    fun configDir(): File = when {
        os().contains("win") -> File(System.getenv("APPDATA") ?: home().path, "XenoBrex")
        os().contains("mac") -> File(home(), "Library/Application Support/XenoBrex")
        else -> File(System.getenv("XDG_CONFIG_HOME") ?: File(home(), ".config").path, "xenobrex")
    }

    /** 金鑰檔的位置。環境變數 `XB_KEYS` 可以指到別的檔案。 */
    fun defaultFile(): File = System.getenv("XB_KEYS")?.let(::File) ?: File(configDir(), "keys.properties")

    fun load(file: File = defaultFile()): UserKeys? {
        if (!file.isFile) return null
        val p = Properties()
        runCatching { file.inputStream().use(p::load) }.getOrElse { return null }
        return fromProperties(p)
    }

    fun save(keys: UserKeys, file: File = defaultFile()) {
        val p = Properties()
        p.setProperty("key1.hex", KeyText.hex(keys.key1))
        p.setProperty("key2.hex", KeyText.hex(keys.key2))
        SafeFiles.atomicWrite(file.toPath(), secret = true) { p.store(it, "XenoBrex keys") }
    }

    fun clear(file: File = defaultFile()) { file.delete() }

    /** 見 [KeyText.parse]。 */
    fun parse(text: String): UserKeys? = KeyText.parse(text)

    /** 見 [KeyText.matching]。 */
    fun matching(keys: UserKeys, sample: ByteArray): UserKeys? = KeyText.matching(keys, sample)

    private fun fromProperties(p: Properties): UserKeys? {
        val a = KeyText.unhex(p.getProperty("key1.hex") ?: return null) ?: return null
        val b = KeyText.unhex(p.getProperty("key2.hex") ?: return null) ?: return null
        return if (a.isEmpty() || b.isEmpty()) null else UserKeys(a, b)
    }
}
