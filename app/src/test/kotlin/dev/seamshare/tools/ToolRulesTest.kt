package dev.seamshare.tools

import dev.seamshare.core.ItemBody
import dev.seamshare.core.ItemMeta
import dev.seamshare.core.Kind
import dev.seamshare.core.Tool
import dev.seamshare.inbox.Folder
import dev.seamshare.inbox.folderFor
import dev.seamshare.stage.OutItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/** The tools' pure rules: sizes, caps, texts and the clean-up age. No codec runs here. */
class ToolRulesTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun compressScalesTheLongSideTo2560AndNeverUp() {
        assertEquals(Px(2560, 1920), scaledToLongSide(4000, 3000, COMPRESS_LONG_SIDE))
        assertEquals(Px(1440, 2560), scaledToLongSide(3024, 5376, COMPRESS_LONG_SIDE))
        assertEquals(Px(2000, 1000), scaledToLongSide(2000, 1000, COMPRESS_LONG_SIDE))
        assertEquals(Px(2560, 2560), scaledToLongSide(2560, 2560, COMPRESS_LONG_SIDE))
        assertEquals(Px(2560, 1), scaledToLongSide(10_000, 2, COMPRESS_LONG_SIDE)) // never 0
    }

    @Test
    fun aPdfPageFitsA4At150DpiKeepingTheAspectRatio() {
        assertEquals(Px(1240, 930), a4Fit(4000, 3000))
        assertEquals(Px(1240, 1754), a4Fit(2480, 3508))
        assertEquals(Px(877, 1754), a4Fit(1000, 2000))
        assertEquals(Px(1240, 1240), a4Fit(300, 300)) // the page fits A4; the pixels are never scaled up
        assertEquals(Px(300, 300), decodeSizeFor(Px(1240, 1240), 300, 300))
        assertEquals(Px(1240, 930), decodeSizeFor(Px(1240, 930), 4000, 3000))
        // 150 px is 72 pt.
        assertEquals(595.2f, pagePoints(1240), 0.01f)
        assertEquals(841.92f, pagePoints(1754), 0.01f)
    }

    @Test
    fun shrinkRendersAt150DpiWithTheLongSideCappedAt2000() {
        assertEquals(Px(1240, 1754), renderSize(595.2f, 841.92f)) // A4
        assertEquals(Px(2000, 1294), renderSize(1224f, 792f)) // tabloid landscape: 2550 px wide, capped
        assertEquals(Px(1, 1), renderSize(0.1f, 0.1f))
    }

    @Test
    fun videoShortSideBecomes720AndNeverGoesUp() {
        assertEquals(720, videoShortSideTarget(1920, 1080))
        assertEquals(720, videoShortSideTarget(1080, 1920))
        assertNull(videoShortSideTarget(1280, 720))
        assertNull(videoShortSideTarget(640, 480))
    }

    @Test
    fun anOutputIsKeptOnlyWhenItIsSmaller() {
        assertTrue(keepOutput(outBytes = 99, inBytes = 100))
        assertFalse(keepOutput(outBytes = 100, inBytes = 100))
        assertFalse(keepOutput(outBytes = 120, inBytes = 100))
    }

    @Test
    fun imagesOver100MegapixelsAreRefused() {
        checkImageSize(10_000, 10_000, Tool.COMPRESS_IMAGES) // exactly 100 MP is fine
        val e = assertThrows(ToolFailed::class.java) { checkImageSize(10_001, 10_000, Tool.TO_PNG) }
        assertEquals("Couldn't to png", e.message)
        assertThrows(ToolFailed::class.java) { checkImageSize(0, 10, Tool.TO_PDF) }
        assertThrows(ToolFailed::class.java) { checkImageSize(-1, 10, Tool.TO_PDF) }
    }

    @Test
    fun inputCaps() {
        checkInputCaps(Tool.ZIP, listOf(item(4L shl 30)))
        assertThrows(ToolFailed::class.java) { checkInputCaps(Tool.ZIP, listOf(item(4L shl 30), item(1))) }
        checkInputCaps(Tool.MERGE_PDF, listOf(item(100L shl 20), item(100L shl 20)))
        val e = assertThrows(ToolFailed::class.java) { checkInputCaps(Tool.MERGE_PDF, listOf(item(100L shl 20), item((100L shl 20) + 1))) }
        assertEquals("Couldn't merge pdf", e.message)
        assertThrows(ToolFailed::class.java) { checkInputCaps(Tool.SHRINK_PDF, listOf(item((200L shl 20) + 1))) }
        checkInputCaps(Tool.COMPRESS_VIDEO, listOf(item(300L shl 20))) // the 200 MB cap is for PDFs only
        checkPageCount(500, Tool.SHRINK_PDF)
        assertThrows(ToolFailed::class.java) { checkPageCount(501, Tool.MERGE_PDF) }
    }

    @Test
    fun failureTexts() {
        val expected = mapOf(
            Tool.COMPRESS_IMAGES to "Couldn't compress",
            Tool.TO_JPEG to "Couldn't to jpeg",
            Tool.TO_PNG to "Couldn't to png",
            Tool.TO_PDF to "Couldn't to pdf",
            Tool.MERGE_PDF to "Couldn't merge pdf",
            Tool.SHRINK_PDF to "Couldn't shrink pdf",
            Tool.COMPRESS_VIDEO to "Couldn't compress video",
            Tool.ZIP to "Couldn't zip",
        )
        expected.forEach { (tool, text) -> assertEquals(text, failureText(tool, IOException("disk"))) }
        assertEquals("Couldn't zip", failureText(Tool.ZIP, OutOfMemoryError()))
        assertEquals("PDF is locked", failureText(Tool.MERGE_PDF, ToolFailed(PDF_LOCKED)))
        assertEquals("Couldn't shrink pdf", failureText(Tool.SHRINK_PDF, ToolFailed("Couldn't shrink pdf")))
    }

    @Test
    fun labels() {
        assertEquals(
            listOf("Compress", "To JPEG", "To PNG", "To PDF", "Merge PDF", "Shrink PDF", "Compress video", "Zip"),
            Tool.entries.map(::toolLabel),
        )
    }

    @Test
    fun resultsAreSavedByMime() {
        assertEquals(Folder.PICTURES, folderFor("image/jpeg"))
        assertEquals(Folder.PICTURES, folderFor("image/png"))
        assertEquals(Folder.MOVIES, folderFor("video/mp4"))
        assertEquals(Folder.DOWNLOAD, folderFor("application/pdf"))
        assertEquals(Folder.DOWNLOAD, folderFor("application/zip"))
    }

    @Test
    fun clearOldDeletesDirectoriesUntouchedFor24HoursExceptLiveOnes() {
        val root = tmp.newFolder("tools")
        val now = 100L * DAY_MS
        fun dir(name: String, ageMs: Long) = File(root, name).apply {
            mkdirs()
            File(this, "out.jpg").writeBytes(byteArrayOf(1))
            setLastModified(now - ageMs)
        }
        val fresh = dir("fresh", DAY_MS - 1)
        val old = dir("old", DAY_MS + 1)
        val live = dir("live", 3 * DAY_MS)
        val stray = File(root, "stray.tmp").apply { writeBytes(byteArrayOf(2)); setLastModified(now - 2 * DAY_MS) }
        clearOldIn(root, now, live = setOf(live))
        assertTrue(fresh.exists())
        assertFalse(old.exists())
        assertTrue(live.exists())
        assertFalse(stray.exists())
        clearOldIn(File(root, "missing"), now, emptySet()) // nothing there: nothing happens
    }

    private fun item(size: Long) =
        OutItem(ItemMeta(Kind.FILE, "x.pdf", size, "application/pdf"), ItemBody.Stream { error("not read") }, null, null)

    private companion object {
        const val DAY_MS = 24L * 60 * 60 * 1000
    }
}
