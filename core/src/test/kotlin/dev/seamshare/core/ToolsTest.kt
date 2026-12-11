package dev.seamshare.core

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipInputStream
import kotlin.random.Random
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ToolsTest {
    @Test
    fun nothingForEmptyOrText() {
        assertEquals(emptyList<Tool>(), availableTools(emptyList()))
        assertEquals(emptyList<Tool>(), availableTools(listOf(item("text/plain", Kind.TEXT))))
        assertEquals(emptyList<Tool>(), availableTools(listOf(item("image/jpeg"), item("text/plain", Kind.LINK))))
    }

    @Test
    fun imagesOfferCompressConvertPdfZip() {
        assertEquals(
            listOf(Tool.COMPRESS_IMAGES, Tool.TO_PNG, Tool.TO_PDF, Tool.ZIP),
            availableTools(listOf(item("image/jpeg"), item("image/jpeg"))),
        )
        assertEquals(
            listOf(Tool.COMPRESS_IMAGES, Tool.TO_JPEG, Tool.TO_PDF, Tool.ZIP),
            availableTools(listOf(item("image/png"))),
        )
        val heic = availableTools(listOf(item("image/heic")))
        assertTrue(Tool.TO_JPEG in heic)
        assertTrue(Tool.TO_PNG in heic)
    }

    @Test
    fun pdfsMergeOrShrink() {
        assertEquals(listOf(Tool.SHRINK_PDF, Tool.ZIP), availableTools(listOf(item(PDF))))
        assertEquals(listOf(Tool.MERGE_PDF, Tool.ZIP), availableTools(listOf(item(PDF), item(PDF))))
        assertEquals(listOf(Tool.MERGE_PDF, Tool.ZIP), availableTools(listOf(item(PDF), item("image/png"))))
    }

    @Test
    fun videosCompress() {
        assertEquals(listOf(Tool.COMPRESS_VIDEO, Tool.ZIP), availableTools(listOf(item("video/mp4", Kind.VIDEO))))
    }

    @Test
    fun mixedFilesOnlyZip() {
        assertEquals(listOf(Tool.ZIP), availableTools(listOf(item(PDF), item("video/mp4", Kind.VIDEO))))
        assertEquals(emptyList<Tool>(), availableTools(listOf(item("application/zip"))))
        assertEquals(availableTools(listOf(item("image/jpeg"))), availableTools(listOf(item("IMAGE/JPEG"))))
        assertEquals(listOf(Tool.ZIP), availableTools(listOf(item("application/zip"), item("application/zip"))))
    }

    @Test
    fun outputNames() {
        assertEquals("IMG 1.jpg", outputName(Tool.TO_JPEG, listOf("IMG 1.heic")))
        assertEquals("a.png", outputName(Tool.TO_PNG, listOf("a.jpg")))
        assertEquals("a-small.jpg", outputName(Tool.COMPRESS_IMAGES, listOf("a.png")))
        assertEquals("a.pdf", outputName(Tool.TO_PDF, listOf("a.jpg")))
        assertEquals("images.pdf", outputName(Tool.TO_PDF, listOf("a.jpg", "b.jpg")))
        assertEquals("merged.pdf", outputName(Tool.MERGE_PDF, listOf("a.pdf", "b.pdf")))
        assertEquals("r-small.pdf", outputName(Tool.SHRINK_PDF, listOf("r.pdf")))
        assertEquals("v-small.mp4", outputName(Tool.COMPRESS_VIDEO, listOf("v.mov")))
        assertEquals("a.zip", outputName(Tool.ZIP, listOf("a.txt")))
        assertEquals("files.zip", outputName(Tool.ZIP, listOf("a.txt", "b.txt")))
        assertEquals("x.jpg", outputName(Tool.TO_JPEG, listOf("../../x.png")))
        assertEquals("notes.zip", outputName(Tool.ZIP, listOf("notes")))
    }

    @Test
    fun outputNamesStripUnsafePartsBeforeTheExtension() {
        assertEquals("x.jpg", outputName(Tool.TO_JPEG, listOf("C:\\x.png")))
        assertEquals("a_b.zip", outputName(Tool.ZIP, listOf("a:b.txt")))
        assertEquals("bashrc.zip", outputName(Tool.ZIP, listOf(".bashrc")))
        assertEquals("file.zip", outputName(Tool.ZIP, listOf("..")))
    }

    @Test
    fun outputNameAtLengthLimitKeepsSuffixAndExtension() {
        val longAscii = outputName(Tool.COMPRESS_IMAGES, listOf("a".repeat(120) + ".png"))
        assertEquals("a".repeat(110) + "-small.jpg", longAscii)

        val longCjk = outputName(Tool.SHRINK_PDF, listOf("日".repeat(66) + ".pdf"))
        assertTrue(longCjk.endsWith("-small.pdf"))
        assertTrue(longCjk.length <= 120)
        assertTrue(utf8Bytes(longCjk) <= 200)
        assertEquals("日".repeat(63) + "-small.pdf", longCjk)
    }

    @Test
    fun zipRoundTrips() {
        val big = Random(7).nextBytes(3 * 1024 * 1024)
        val sources = listOf(
            "a.txt" to "hello".toByteArray(),
            "empty.bin" to ByteArray(0),
            "big.bin" to big,
        )
        val out = ByteArrayOutputStream()
        zipTo(out, sources.map { (name, bytes) -> ZipSource(name) { ByteArrayInputStream(bytes) } })

        val read = readZip(out.toByteArray())
        assertEquals(sources.map { it.first }, read.map { it.first })
        sources.zip(read).forEach { (expected, actual) -> assertArrayEquals(expected.second, actual.second) }
    }

    @Test
    fun zipMakesDuplicateNamesUnique() {
        val names = zipNames("a.txt", "a.txt", "a.txt")
        assertEquals(listOf("a.txt", "a (2).txt", "a (3).txt"), names)
    }

    @Test
    fun zipDuplicatesAreCaseInsensitiveAndAvoidTakenNames() {
        assertEquals(listOf("A.txt", "a (2).txt"), zipNames("A.txt", "a.txt"))
        assertEquals(listOf("a (2).txt", "a.txt", "a (3).txt"), zipNames("a (2).txt", "a.txt", "a.txt"))
        assertEquals(listOf("notes", "notes (2)"), zipNames("notes", "notes"))
    }

    @Test
    fun zipDuplicateAtLengthLimitStaysWithinLimits() {
        val long = "b".repeat(116) + ".txt"
        val names = zipNames(long, long)
        assertEquals(long, names[0])
        assertEquals("b".repeat(112) + " (2).txt", names[1])
    }

    @Test
    fun zipSanitisesEntryNames() {
        assertEquals(listOf("evil.txt"), zipNames("../../evil.txt"))
        assertEquals(listOf("b.txt", "x", "file", "hidden"), zipNames("a/b.txt", "C:\\x", "..", ".hidden"))
    }

    @Test
    fun zipProgressReachesTotal() {
        val sizes = listOf(100_000, 0, 200_001)
        val reports = mutableListOf<Long>()
        zipTo(
            ByteArrayOutputStream(),
            sizes.mapIndexed { i, n -> ZipSource("f$i") { ByteArrayInputStream(ByteArray(n)) } },
        ) { reports += it }

        assertTrue(reports.isNotEmpty())
        assertEquals(sizes.sum().toLong(), reports.last())
        reports.zipWithNext().forEach { (a, b) -> assertTrue(b >= a) }
    }

    @Test
    fun zipClosesSourcesWhenOneFails() {
        val first = TrackingStream(ByteArrayInputStream(ByteArray(10)))
        val second = TrackingStream(FailingStream())
        var thirdOpened = false
        val sources = listOf(
            ZipSource("1") { first },
            ZipSource("2") { second },
            ZipSource("3") { thirdOpened = true; ByteArrayInputStream(ByteArray(1)) },
        )

        val out = ByteArrayOutputStream()
        assertThrows(IOException::class.java) { zipTo(out, sources) }
        assertTrue(first.closed)
        assertTrue(second.closed)
        assertFalse(thirdOpened)
        assertFalse(hasEndOfArchiveRecord(out.toByteArray()), "a failed zip must not look complete")
    }

    @Test
    fun zipPropagatesOpenFailureAndClosesEarlierSources() {
        val first = TrackingStream(ByteArrayInputStream(ByteArray(10)))
        val sources = listOf(
            ZipSource("1") { first },
            ZipSource("2") { throw IOException("gone") },
        )

        val e = assertThrows(IOException::class.java) { zipTo(ByteArrayOutputStream(), sources) }
        assertEquals("gone", e.message)
        assertTrue(first.closed)
    }

    @Test
    fun zipLeavesOutputOpen() {
        val out = object : ByteArrayOutputStream() {
            var closed = false
            override fun close() { closed = true }
        }
        zipTo(out, listOf(ZipSource("a.txt") { ByteArrayInputStream("x".toByteArray()) }))
        assertFalse(out.closed)
        assertEquals(listOf("a.txt"), readZip(out.toByteArray()).map { it.first })
    }

    @Test
    fun zipRejectsEmptyEntryList() {
        assertThrows(IllegalArgumentException::class.java) { zipTo(ByteArrayOutputStream(), emptyList()) }
    }

    private class TrackingStream(inner: InputStream) : FilterInputStream(inner) {
        var closed = false
        override fun close() {
            closed = true
            super.close()
        }
    }

    /** Yields a few bytes, then fails, like a file whose provider disappears mid-read. */
    private class FailingStream : InputStream() {
        private var left = 5
        override fun read(): Int = if (left-- > 0) 1 else throw IOException("read failed")
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (left <= 0) throw IOException("read failed")
            val n = minOf(len, left)
            b.fill(1, off, off + n)
            left -= n
            return n
        }
    }

    private companion object {
        const val PDF = "application/pdf"

        fun item(mime: String, kind: Kind = Kind.FILE) = ItemMeta(kind, "x", 1, mime)

        fun utf8Bytes(s: String) = s.toByteArray(Charsets.UTF_8).size

        fun zipNames(vararg names: String): List<String> {
            val out = ByteArrayOutputStream()
            zipTo(out, names.map { ZipSource(it) { ByteArrayInputStream(ByteArray(0)) } })
            return readZip(out.toByteArray()).map { it.first }
        }

        /** Looks for the end-of-central-directory signature `PK\5\6`. */
        fun hasEndOfArchiveRecord(bytes: ByteArray): Boolean =
            (0..bytes.size - 4).any { i ->
                bytes[i] == 0x50.toByte() && bytes[i + 1] == 0x4B.toByte() && bytes[i + 2] == 5.toByte() && bytes[i + 3] == 6.toByte()
            }

        fun readZip(bytes: ByteArray): List<Pair<String, ByteArray>> =
            ZipInputStream(ByteArrayInputStream(bytes)).use { zin ->
                generateSequence { zin.nextEntry }.map { it.name to zin.readBytes() }.toList()
            }
    }
}
