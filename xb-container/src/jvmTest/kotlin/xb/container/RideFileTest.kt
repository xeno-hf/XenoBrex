package xb.container

import okio.Path.Companion.toOkioPath
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** 開騎乘紀錄：.loga、.xbl、ZIP 交出來的 loga 內容都一樣。 */
class RideFileTest {
    private val loga = ("<aRacer MX APP Log File>\n<VAR NAME>\nTime,RPM\n<DATA START>\n" + (0 until 20_000).joinToString("") { "$it.0,${1500 + it % 7}\n" }).toByteArray()

    private fun <T> file(name: String, bytes: ByteArray, block: (File) -> T): T {
        val dir = kotlin.io.path.createTempDirectory("ride").toFile()
        try { return block(File(dir, name).also { it.writeBytes(bytes) }) } finally { dir.deleteRecursively() }
    }

    private fun read(f: File): ByteArray = ByteArrayOutputStream().also { o -> RideFile.readLoga(f.toOkioPath()) { b, at, n -> o.write(b, at, n) } }.toByteArray()

    @Test fun readsEveryKindOfRideLog() {
        file("a.loga", loga) { assertContentEquals(loga, read(it)) }
        file("a.xbl", TestArchives.xbl(TestArchives.defaultRideMembers().map { if (it.first == "decoded.loga") it.first to loga else it })) { assertContentEquals(loga, read(it)) }
        file("a.zip", TestArchives.zip(listOf("notes.txt" to "x".toByteArray(), "log/RIDE.LOGA" to loga))) { assertContentEquals(loga, read(it)) }
    }

    @Test fun refusesDamagedOrUnrelatedFiles() {
        file("a.zip", TestArchives.zip(listOf("notes.txt" to "x".toByteArray()))) { f -> assertTrue(assertFailsWith<XbxException> { read(f) }.message!!.contains("no .loga")) }
        val members = TestArchives.defaultRideMembers()
        val wrong = members.toMap().mapValues { TestArchives.sha(it.value) } + ("decoded.loga" to TestArchives.sha("other".toByteArray()))
        file("a.xbl", TestArchives.xbl(members, wrong)) { f -> assertTrue(assertFailsWith<XbxException> { read(f) }.message!!.contains("checksum")) }
        file("a.zip", TestArchives.zip(listOf("a.loga" to loga)).let { it.copyOf(it.size - 40) }) { f -> assertFailsWith<XbxException> { read(f) } }
        assertFailsWith<XbxException> { read(File("/nonexistent/a.loga")) }
    }

    /** 收的那邊不收了（不是 loga、要取消）：原樣往外丟，不能說成檔案壞了；取消之後不再往下讀。 */
    @Test fun theReadersOwnErrorsAreKept() {
        val xbl = TestArchives.xbl(TestArchives.defaultRideMembers().map { if (it.first == "decoded.loga") it.first to loga else it })
        for ((name, bytes) in listOf("a.loga" to loga, "a.xbl" to xbl, "a.zip" to TestArchives.zip(listOf("a.loga" to loga)))) file(name, bytes) { f ->
            assertTrue(assertFailsWith<IllegalArgumentException>(name) { RideFile.readLoga(f.toOkioPath()) { _, _, _ -> throw IllegalArgumentException("not a loga") } }.message == "not a loga")
            var given = 0
            assertFailsWith<java.util.concurrent.CancellationException>(name) { RideFile.readLoga(f.toOkioPath(), { throw java.util.concurrent.CancellationException() }) { _, _, _ -> given++ } }
            assertTrue(given == 0, name)
        }
    }
}
