package xb.container

import okio.Path
import okio.Path.Companion.toOkioPath
import java.net.HttpURLConnection
import java.net.URI
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

internal actual object ContainerPlatform {
    private val STX_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

    actual fun configDir(): Path = KeyStore.configDir().toOkioPath()

    /** 桌面版與 ReX Android：走 [SafeFiles]（拒絕使用者能動的符號連結、暫存檔一建立就限本人存取）。 */
    actual fun atomicWrite(target: Path, bytes: ByteArray, secret: Boolean, validate: (Path) -> Unit, noReplace: Boolean) =
        try {
            SafeFiles.atomicWrite(target.toNioPath(), secret, validate = { validate(it.toOkioPath()) }, noReplace = noReplace) { it.write(bytes) }
        } catch (e: java.nio.file.FileAlreadyExistsException) { throw TargetExistsException(target) }

    actual fun httpsGet(url: String, maxBytes: Long): ByteArray {
        val uri = URI(url)
        require(uri.scheme == "https") { "Official downloads require HTTPS" }
        val c = uri.toURL().openConnection() as HttpURLConnection
        c.instanceFollowRedirects = false
        c.connectTimeout = 15_000
        c.readTimeout = 60_000
        try {
            if (c.responseCode != 200) throw OfficialStock.NoBaselineException("Official server returned ${c.responseCode}: $url")
            if (c.contentLengthLong > maxBytes) throw OfficialStock.NoBaselineException("Official download is too large")
            return c.inputStream.use { input ->
                try { SafeFiles.boundedRead(input, maxBytes) }
                catch (e: SafeFiles.SizeLimitException) { throw OfficialStock.NoBaselineException("Official download exceeds its size limit") }
            }
        } finally {
            c.disconnect()
        }
    }

    actual fun localTimestamp(): String = LocalDateTime.now().format(STX_TIME)

    actual fun offsetTimestamp(): String = OffsetDateTime.now().truncatedTo(ChronoUnit.SECONDS).toString()

    private val FILE_TIME = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")

    actual fun fileTimestamp(): String = OffsetDateTime.now().format(FILE_TIME)

    actual fun appVersion(): String? = XbxProject::class.java.`package`?.implementationVersion
}
