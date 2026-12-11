package dev.seamshare.tools

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import dev.seamshare.core.ItemBody
import dev.seamshare.core.ItemMeta
import dev.seamshare.core.Kind
import dev.seamshare.core.Tool
import dev.seamshare.stage.CachedFile
import dev.seamshare.stage.OutItem
import dev.seamshare.stage.OutgoingCache
import dev.seamshare.stage.releaseItems
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Real Bitmap and ImageDecoder code (Robolectric's native graphics): sizes and formats of the image tools. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ImageToolsRoundTripTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val runner = testRunner(context)

    @Before
    fun plentyOfRoom() {
        OutgoingCache.freeSpace = { Long.MAX_VALUE / 4 }
    }

    @After
    fun restore() {
        OutgoingCache.freeSpace = File::getUsableSpace
    }

    /** A [w]×[h] PNG of noise (so it does not compress to nothing), as a picked document's cache copy. */
    private fun png(name: String, w: Int, h: Int, alpha: Boolean = false): OutItem {
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val random = java.util.Random(1)
        val pixels = IntArray(w * h) { if (alpha) Color.TRANSPARENT else (0xFF000000.toInt() or random.nextInt(0xFFFFFF)) }
        bitmap.setPixels(pixels, 0, w, 0, 0, w, h)
        val file = File.createTempFile("input", ".png", context.cacheDir)
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        return OutItem(ItemMeta(Kind.IMAGE, name, file.length(), "image/png"), ItemBody.Stream(CachedFile(file)), null, null)
    }

    private fun bounds(item: OutItem): Pair<Int, Int> {
        val file = ((item.body as ItemBody.Stream).open as ToolFile).file
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, o)
        return o.outWidth to o.outHeight
    }

    @Test
    fun compressScalesALargeImageDownToJpeg() = runBlocking {
        val out = runner.run(Tool.COMPRESS_IMAGES, listOf(png("big.png", 3000, 2000)), {}).single()
        assertEquals("big-small.jpg", out.meta.name)
        assertEquals("image/jpeg", out.meta.mime)
        assertEquals(2560 to 1707, bounds(out))
        releaseItems(listOf(out))
    }

    @Test
    fun toJpegKeepsTheSizeAndPassesJpegsThrough() = runBlocking {
        val small = png("a.png", 40, 30, alpha = true)
        val out = runner.run(Tool.TO_JPEG, listOf(small), {}).single()
        assertEquals("a.jpg", out.meta.name)
        assertEquals(40 to 30, bounds(out))
        val again = runner.run(Tool.TO_JPEG, listOf(out, png("b.png", 10, 10)), {})
        assertSame(out, again[0])
        assertEquals("b.jpg", again[1].meta.name)
        releaseItems(again)
    }

    @Test
    fun namesThatWouldCollideAreNumbered() = runBlocking {
        val out = runner.run(Tool.TO_PNG, listOf(jpegItem("a.jpg"), jpegItem("a.jpeg")), {})
        assertEquals(listOf("a.png", "a (2).png"), out.map { it.meta.name })
        releaseItems(out)
    }

    @Test
    fun toPdfMakesOnePageFittedToA4PerImage() = runBlocking {
        val out = runner.run(Tool.TO_PDF, listOf(png("a.png", 400, 300), png("b.png", 1000, 2000)), {}).single()
        assertEquals("images.pdf", out.meta.name)
        assertEquals("application/pdf", out.meta.mime)
        val sizes = pdfPages(out)
        assertEquals(listOf(595 to 446, 421 to 842), sizes) // 1240×930 and 877×1754 px at 150 dpi
        releaseItems(listOf(out))
    }

    @Test
    fun mergeKeepsCardOrderAndTurnsImagesIntoPages() = runBlocking {
        val two = runner.run(Tool.TO_PDF, listOf(png("a.png", 40, 30), png("b.png", 40, 30)), {}).single()
        val merged = runner.run(Tool.MERGE_PDF, listOf(png("c.png", 30, 60), two), {}).single()
        assertEquals("merged.pdf", merged.meta.name)
        assertEquals(3, pdfPages(merged).size)
        assertEquals(listOf(421 to 842, 595 to 446, 595 to 446), pdfPages(merged)) // the image first, then the two pages
        releaseItems(listOf(two, merged))
    }

    @Test
    fun aPasswordProtectedPdfIsLocked() {
        com.tom_roush.pdfbox.android.PDFBoxResourceLoader.init(context)
        val file = File.createTempFile("locked", ".pdf", context.cacheDir)
        com.tom_roush.pdfbox.pdmodel.PDDocument().use { doc ->
            doc.addPage(com.tom_roush.pdfbox.pdmodel.PDPage())
            val policy = com.tom_roush.pdfbox.pdmodel.encryption.StandardProtectionPolicy(
                "owner", "user", com.tom_roush.pdfbox.pdmodel.encryption.AccessPermission(),
            ).apply { encryptionKeyLength = 128 }
            doc.protect(policy)
            doc.save(file)
        }
        val locked = OutItem(ItemMeta(Kind.FILE, "locked.pdf", file.length(), "application/pdf"), ItemBody.Stream(CachedFile(file)), null, null)
        val other = runBlocking { runner.run(Tool.TO_PDF, listOf(png("a.png", 10, 10)), {}).single() }
        val e = org.junit.Assert.assertThrows(ToolFailed::class.java) {
            runBlocking { runner.run(Tool.MERGE_PDF, listOf(other, locked), {}) }
        }
        assertEquals("PDF is locked", e.message)
        releaseItems(listOf(other))
    }

    /** Each page's size in points, rounded. */
    private fun pdfPages(item: OutItem): List<Pair<Int, Int>> {
        val file = ((item.body as ItemBody.Stream).open as ToolFile).file
        return com.tom_roush.pdfbox.pdmodel.PDDocument.load(file).use { doc ->
            doc.pages.map { Math.round(it.mediaBox.width) to Math.round(it.mediaBox.height) }
        }
    }

    private fun jpegItem(name: String): OutItem {
        val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        val file = File.createTempFile("input", ".jpg", context.cacheDir)
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        bitmap.recycle()
        return OutItem(ItemMeta(Kind.IMAGE, name, file.length(), "image/jpeg"), ItemBody.Stream(CachedFile(file)), null, null)
    }
}
