package xb.container

import okio.FileSystem
import okio.Path.Companion.toOkioPath
import okio.use
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/** 新的 ZIP 讀寫跟 JDK 的 java.util.zip 互通，結果逐 byte 一樣。 */
class ZipCompatTest {
    @Test fun readsWhatJdkWrites() {
        val members = linkedMapOf("mimetype" to "m".toByteArray(), "a/b.txt" to ByteArray(20_000) { (it % 13).toByte() }, "中文.txt" to "嗨".toByteArray())
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z -> for ((k, v) in members) { z.putNextEntry(ZipEntry(k)); z.write(v); z.closeEntry() } }
        val z = ZipArchive.open(BytesRead(out.toByteArray()), 10)
        assertEquals(members.keys.toList(), z.entries.map { it.name })
        for (e in z.entries) assertContentEquals(members.getValue(e.name), z.readBytes(e, 1L shl 20))
    }

    @Test fun jdkReadsWhatWeWrite() {
        val w = ZipWriter(1L shl 20)
        w.add("mimetype", "m".toByteArray(), deflate = false)
        w.add("x/y.bin", ByteArray(30_000) { (it * 7).toByte() }, deflate = true)
        w.add("中文.txt", "嗨".toByteArray(), deflate = true)
        val bytes = w.finish()
        val seen = LinkedHashMap<String, ByteArray>()
        ZipInputStream(bytes.inputStream()).use { z -> while (true) { val e = z.nextEntry ?: break; seen[e.name] = z.readBytes() } }
        assertEquals(listOf("mimetype", "x/y.bin", "中文.txt"), seen.keys.toList())
        assertContentEquals(ByteArray(30_000) { (it * 7).toByte() }, seen["x/y.bin"])
        val f = File.createTempFile("xb-zip-", ".zip")
        try {
            f.writeBytes(bytes)
            ZipFile(f).use { zf -> assertEquals(3, zf.size()); assertContentEquals("嗨".toByteArray(), zf.getInputStream(zf.getEntry("中文.txt")).readBytes()) }
        } finally { f.delete() }
    }

    /** 使用者自己的 XTune 安裝檔：每個成員（含巢狀 APK 裡的）都跟 JDK 讀到的一樣。沒有這個檔就略過。 */
    @Test fun realXapkMatchesJdkMemberByMember() {
        val path = System.getProperty("xb.xtune")?.let(::File)?.takeIf { it.isFile } ?: return
        val jdk = LinkedHashMap<String, Pair<Long, Long>>()
        ZipFile(path).use { zf ->
            for (e in zf.entries()) {
                jdk[e.name] = e.size to e.crc
                if (e.name.endsWith(".apk")) ZipInputStream(zf.getInputStream(e)).use { inner ->
                    while (true) { val ie = inner.nextEntry ?: break; val b = inner.readBytes(); jdk["${e.name}!/${ie.name}"] = b.size.toLong() to java.util.zip.CRC32().also { it.update(b) }.value }
                }
            }
        }
        val ours = LinkedHashMap<String, Pair<Long, Long>>()
        FileSystem.SYSTEM.openReadOnly(path.toOkioPath()).use { h ->
            val z = ZipArchive.open(FileHandleRead(h), 100_000)
            for (e in z.entries) {
                ours[e.name] = e.size to e.crc
                if (e.name.endsWith(".apk")) {
                    val inner = ZipArchive.open(z.storedView(e, 1L shl 30) ?: BytesRead(z.readBytes(e, 1L shl 30)), 100_000)
                    for (ie in inner.entries) { val n = inner.drain(ie, 1L shl 30); ours["${e.name}!/${ie.name}"] = n to ie.crc }
                }
            }
        }
        assertEquals(jdk.keys.toList(), ours.keys.toList())
        for ((k, v) in jdk) assertEquals(v, ours[k], k)
    }
}
