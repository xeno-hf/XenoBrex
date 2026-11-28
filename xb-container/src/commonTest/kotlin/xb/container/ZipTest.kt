package xb.container

import okio.IOException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** ZIP 讀寫（跨平台；iOS 模擬器也跑）。 */
class ZipTest {
    private fun sample(n: Int) = ByteArray(n) { (it * 31 + 7).toByte() }

    private fun zip(vararg members: Pair<String, ByteArray>, deflate: Boolean = true): ByteArray {
        val w = ZipWriter(1L shl 30)
        for ((k, v) in members) w.add(k, v, deflate)
        return w.finish()
    }

    @Test fun roundTripsStoredAndDeflatedMembers() {
        val a = sample(10_000); val b = "hello".encodeToByteArray(); val empty = ByteArray(0)
        val w = ZipWriter(1L shl 20)
        w.add("mimetype", b, deflate = false)
        w.add("dir/a.bin", a, deflate = true)
        w.add("empty", empty, deflate = true)
        val z = ZipArchive.open(BytesRead(w.finish()), 10)
        assertEquals(listOf("mimetype", "dir/a.bin", "empty"), z.entries.map { it.name })
        assertEquals(ZipArchive.STORED, z.entries[0].method)
        assertEquals(ZipArchive.DEFLATED, z.entries[1].method)
        assertContentEquals(b, z.readBytes(z.entries[0], 100))
        assertContentEquals(a, z.readBytes(z.entries[1], 1L shl 20))
        assertContentEquals(empty, z.readBytes(z.entries[2], 0))
    }

    @Test fun writerIsDeterministic() {
        val m = "x" to sample(5000)
        assertContentEquals(zip(m), zip(m))
    }

    @Test fun storedMemberIsAZeroCopyViewAndNestsAsAZip() {
        val inner = zip("assets/ECUFile/ScaleData.xml" to "<x/>".encodeToByteArray(), "lib/a.so" to sample(300))
        val outer = zip("base.apk" to inner, "icon.png" to sample(50), deflate = false)
        val z = ZipArchive.open(BytesRead(outer), 10)
        val view = assertNotNull(z.storedView(z.entries[0], 1L shl 20))
        assertEquals(inner.size.toLong(), view.size)
        val nested = ZipArchive.open(view, 10)
        assertEquals(listOf("assets/ECUFile/ScaleData.xml", "lib/a.so"), nested.entries.map { it.name })
        assertContentEquals(sample(300), nested.readBytes(nested.entries[1], 1000))
    }

    @Test fun deflatedMemberHasNoStoredView() {
        val z = ZipArchive.open(BytesRead(zip("a" to sample(100))), 10)
        assertNull(z.storedView(z.entries[0], 1000))
    }

    @Test fun limitsCountActualBytesNotDeclaredSizes() {
        val z = ZipArchive.open(BytesRead(zip("a" to ByteArray(4096))), 10)
        assertFailsWith<IOException> { z.readBytes(z.entries[0], 4095) }
        assertEquals(4096, z.readBytes(z.entries[0], 4096).size)
    }

    @Test fun detectsCorruptedContentByCrc() {
        val bytes = zip("a" to sample(64), deflate = false)
        // 本地標頭 30 + 檔名 1 之後就是內容；改一個位元組
        bytes[31 + 10] = (bytes[31 + 10] + 1).toByte()
        val z = ZipArchive.open(BytesRead(bytes), 10)
        assertFailsWith<IOException> { z.readBytes(z.entries[0], 1000) }
    }

    @Test fun lyingDeclaredSizeIsRejected() {
        val bytes = zip("a" to sample(64))
        // 中央目錄裡宣告的解壓後大小改小：實際解出來比宣告多，要擋
        val cd = (0 until bytes.size - 4).first { bytes.u32le(it) == 0x02014b50L }
        bytes[cd + 24] = 10; bytes[cd + 25] = 0; bytes[cd + 26] = 0; bytes[cd + 27] = 0
        val z = ZipArchive.open(BytesRead(bytes), 10)
        assertFailsWith<IOException> { z.readBytes(z.entries[0], 1000) }
    }

    @Test fun tooManyEntriesIsRejectedBeforeReading() {
        val bytes = zip("a" to ByteArray(1), "b" to ByteArray(1), "c" to ByteArray(1))
        assertFailsWith<IOException> { ZipArchive.open(BytesRead(bytes), 2) }
    }

    @Test fun notAZip() {
        assertFailsWith<IOException> { ZipArchive.open(BytesRead("not a zip at all, just text".encodeToByteArray()), 10) }
        assertFailsWith<IOException> { ZipArchive.open(BytesRead(ByteArray(0)), 10) }
    }

    @Test fun writerEnforcesItsSizeLimit() {
        val w = ZipWriter(200)
        assertFailsWith<IOException> { w.add("a", sample(1000), deflate = false) }
    }

    @Test fun crc32MatchesKnownValue() {
        assertEquals(0xCBF43926L, Crc32.of("123456789".encodeToByteArray()))
    }

    @Test fun propertiesTextReadsJdkStyleFiles() {
        val p = PropertiesText.parse("#c\n! c2\nkey1.hex=00ff\nkey2.hex : abcd\nsp\\ ace=a\\tb\\u0041\nlong=one\\\n    two\n")
        assertEquals("00ff", p["key1.hex"]); assertEquals("abcd", p["key2.hex"])
        assertEquals("a\tbA", p["sp ace"]); assertEquals("onetwo", p["long"])
    }
}
