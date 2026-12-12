package dev.seamshare.tools

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.multipdf.PDFMergerUtility
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import dev.seamshare.core.Tool
import dev.seamshare.core.normalizedMime
import dev.seamshare.core.outputName
import dev.seamshare.stage.OutItem
import kotlinx.coroutines.ensureActive
import java.io.IOException
import kotlin.math.max
import kotlin.math.roundToInt

/** `Shrink PDF` renders pages at this resolution ... */
internal const val SHRINK_DPI = 150

/** ... with the long side at most this many pixels. */
internal const val SHRINK_LONG_SIDE = 2000

private const val SHRINK_QUALITY = 70
private const val PDF = "application/pdf"

/** The bitmap size for rendering a [wPt]×[hPt]-point page at [SHRINK_DPI], the long side capped at [SHRINK_LONG_SIDE]. */
internal fun renderSize(wPt: Float, hPt: Float): Px {
    var w = wPt * SHRINK_DPI / 72.0
    var h = hPt * SHRINK_DPI / 72.0
    val long = max(w, h)
    if (long > SHRINK_LONG_SIDE) {
        val f = SHRINK_LONG_SIDE / long
        w *= f
        h *= f
    }
    return Px(w.roundToInt().coerceIn(1, SHRINK_LONG_SIDE), h.roundToInt().coerceIn(1, SHRINK_LONG_SIDE))
}

/**
 * The PDF tools. PDFs are written with PdfBox, backed by temp files in the run's scratch folder,
 * and images go in as JPEG pages (DCT, stored as encoded); one bitmap or page is in memory at a
 * time. Every document, renderer, page and descriptor is closed on every path.
 */
internal object PdfTools {
    /** `To PDF`: one page per image, in card order. */
    fun imagesToPdf(work: ToolWork, items: List<OutItem>): List<OutItem> = pdfBox(work.tool) {
        val out = work.output(outputName(Tool.TO_PDF, items.map { it.meta.name }))
        newDocument(work).use { doc ->
            items.forEachIndexed { i, item ->
                step(work, i, items.size)
                ImageTools.addImagePage(work, doc, item)
            }
            work.ensureRoom(items.sumOf { it.meta.size })
            doc.save(out)
        }
        listOf(work.result(out, PDF))
    }

    /**
     * `Merge PDF`: every input in card order, an image as one page made as for `To PDF`, a PDF with
     * all its pages ([PDFMergerUtility.appendDocument]). Sources stay open until the result is
     * saved, as PdfBox needs. A PDF that needs a password fails with [PDF_LOCKED].
     */
    fun merge(work: ToolWork, items: List<OutItem>): List<OutItem> = pdfBox(work.tool) {
        val out = work.output(outputName(Tool.MERGE_PDF, items.map { it.meta.name }))
        val sources = ArrayList<PDDocument>()
        try {
            newDocument(work).use { dest ->
                val merger = PDFMergerUtility()
                var pages = 0
                items.forEachIndexed { i, item ->
                    step(work, i, items.size)
                    if (normalizedMime(item.meta.mime).startsWith("image/")) {
                        ImageTools.addImagePage(work, dest, item)
                        pages++
                    } else {
                        val source = load(work, item).also(sources::add)
                        pages += source.numberOfPages
                        checkPageCount(pages, work.tool)
                        merger.appendDocument(dest, source)
                    }
                    checkPageCount(pages, work.tool)
                }
                work.ensureRoom(items.sumOf { it.meta.size })
                dest.save(out)
            }
        } finally {
            for (source in sources) {
                try {
                    source.close()
                } catch (_: Exception) { // the result is already saved, or the run already failed
                }
            }
        }
        listOf(work.result(out, PDF))
    }

    /**
     * `Shrink PDF`: each page rendered at 150 dpi (long side at most 2000 px) and stored as a
     * JPEG (quality 70) page of the same size in points. The original stays if the result is not
     * smaller. A PDF that needs a password fails with [PDF_LOCKED].
     */
    fun shrink(work: ToolWork, items: List<OutItem>): List<OutItem> = pdfBox(work.tool) {
        val item = items.single()
        val input = work.localFile(item, MAX_PDF_INPUT_BYTES)
        val out = work.output(outputName(Tool.SHRINK_PDF, listOf(item.meta.name)))
        val descriptor = ParcelFileDescriptor.open(input, ParcelFileDescriptor.MODE_READ_ONLY)
        val renderer = try {
            PdfRenderer(descriptor) // owns the descriptor from here on
        } catch (e: SecurityException) { // password protected
            descriptor.close()
            throw ToolFailed(PDF_LOCKED)
        } catch (e: Exception) {
            descriptor.close()
            throw e
        }
        renderer.use { r ->
            val count = r.pageCount
            if (count <= 0) throw failed(work.tool)
            checkPageCount(count, work.tool)
            newDocument(work).use { doc ->
                for (i in 0 until count) {
                    step(work, i, count)
                    val jpeg: ByteArray
                    val widthPt: Float
                    val heightPt: Float
                    r.openPage(i).use { page ->
                        widthPt = page.width.toFloat()
                        heightPt = page.height.toFloat()
                        val size = renderSize(widthPt, heightPt)
                        val bitmap = Bitmap.createBitmap(size.width, size.height, Bitmap.Config.ARGB_8888)
                        jpeg = try {
                            bitmap.eraseColor(Color.WHITE) // the renderer leaves the background transparent
                            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            jpegBytes(bitmap, SHRINK_QUALITY)
                        } finally {
                            bitmap.recycle()
                        }
                    }
                    addJpegPage(doc, jpeg, widthPt, heightPt)
                }
                work.ensureRoom(input.length())
                doc.save(out)
            }
        }
        if (!keepOutput(out.length(), item.meta.size)) {
            out.delete()
            items
        } else {
            listOf(work.result(out, PDF))
        }
    }

    private fun step(work: ToolWork, i: Int, count: Int) {
        work.job.ensureActive()
        work.ensureRoom()
        work.progress.item(i, count)
    }

    private fun load(work: ToolWork, item: OutItem): PDDocument =
        try {
            // Copied into a scratch file as it loads (no whole PDF in memory), at most MAX_PDF_INPUT_BYTES of it.
            work.open(item, MAX_PDF_INPUT_BYTES).use { PDDocument.load(it, "", memory(work)) }
        } catch (e: InvalidPasswordException) {
            throw ToolFailed(PDF_LOCKED)
        }

    private fun newDocument(work: ToolWork): PDDocument {
        ensurePdfBox(work.app)
        return PDDocument(memory(work))
    }

    private fun memory(work: ToolWork): MemoryUsageSetting {
        work.scratch.mkdirs()
        return MemoryUsageSetting.setupTempFileOnly().setTempDir(work.scratch)
    }

    /** PdfBox's resources are loaded on first use, not at app start. */
    @Synchronized
    private fun ensurePdfBox(context: Context) {
        if (!PDFBoxResourceLoader.isReady()) PDFBoxResourceLoader.init(context.applicationContext)
    }
}

/**
 * Runs PdfBox work for [tool]: a [StackOverflowError] (a deeply nested or looping PDF) is the
 * tool's failure, not a crash. A PDF locked with a certificate says [PDF_LOCKED], like a
 * password-locked one: PdfBox then fails with a [LinkageError] (Bouncy Castle is left out of the
 * app) or an [IOException] saying it has no security handler ([isLockedPdfFailure]).
 */
internal inline fun <T> pdfBox(tool: Tool, block: () -> T): T =
    try {
        block()
    } catch (e: StackOverflowError) {
        throw failed(tool)
    } catch (e: LinkageError) {
        throw ToolFailed(PDF_LOCKED)
    } catch (e: IOException) {
        if (isLockedPdfFailure(e)) throw ToolFailed(PDF_LOCKED)
        throw e
    }

/**
 * Whether [e], thrown by PdfBox while opening a PDF, means it is locked in a way this app cannot
 * open: no security handler for its encryption (a certificate lock), or the crypto classes it
 * needs are not in the app.
 */
internal fun isLockedPdfFailure(e: Throwable): Boolean =
    e is LinkageError || (e is IOException && e.message?.contains("security handler", ignoreCase = true) == true)
