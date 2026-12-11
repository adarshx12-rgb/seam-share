package dev.seamshare.tools

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.PorterDuff
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.graphics.image.JPEGFactory
import dev.seamshare.core.ItemBody
import dev.seamshare.core.Tool
import dev.seamshare.core.normalizedMime
import dev.seamshare.core.outputName
import dev.seamshare.core.uniqueFileNames
import dev.seamshare.stage.CachedFile
import dev.seamshare.stage.OutItem
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import kotlinx.coroutines.ensureActive
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** A size in pixels. */
internal data class Px(val width: Int, val height: Int)

/** `Compress` scales the long side down to this, never up. */
internal const val COMPRESS_LONG_SIDE = 2560

/** A4 at 150 dpi: the box a PDF page made from an image fits in. */
internal const val A4_WIDTH_PX = 1240
internal const val A4_HEIGHT_PX = 1754

/** PDF pages made from images are at this resolution: 150 px make 72 pt. */
internal const val PDF_DPI = 150

/** Larger images are refused rather than decoded. */
internal const val MAX_IMAGE_PIXELS = 100_000_000L

private const val COMPRESS_QUALITY = 80
private const val JPEG_QUALITY = 92

/** [w]×[h] with the long side at most [maxLong], keeping the aspect ratio; never scaled up, never 0. */
internal fun scaledToLongSide(w: Int, h: Int, maxLong: Int): Px {
    val long = max(w, h)
    if (long <= maxLong) return Px(w, h)
    val f = maxLong.toDouble() / long
    return Px((w * f).roundToInt().coerceIn(1, maxLong), (h * f).roundToInt().coerceIn(1, maxLong))
}

/** The page (in pixels at [PDF_DPI]) for a [w]×[h] image: the image scaled to fit A4 (1240 × 1754), aspect kept. */
internal fun a4Fit(w: Int, h: Int): Px {
    val f = min(A4_WIDTH_PX.toDouble() / w, A4_HEIGHT_PX.toDouble() / h)
    return Px((w * f).roundToInt().coerceIn(1, A4_WIDTH_PX), (h * f).roundToInt().coerceIn(1, A4_HEIGHT_PX))
}

/** The pixels to decode for [page]: the page's size, or the image's own if that is smaller (never scaled up). */
internal fun decodeSizeFor(page: Px, w: Int, h: Int): Px =
    if (page.width.toLong() * page.height >= w.toLong() * h) Px(w, h) else page

/** [px] pixels at [PDF_DPI] in PDF points (1/72 inch). */
internal fun pagePoints(px: Int): Float = px * 72f / PDF_DPI

/** Refuses an image with no pixels or more than [MAX_IMAGE_PIXELS] (as [tool]'s failure). */
internal fun checkImageSize(w: Int, h: Int, tool: Tool) {
    if (w <= 0 || h <= 0 || w.toLong() * h > MAX_IMAGE_PIXELS) throw failed(tool)
}

/**
 * The image tools. One bitmap is in memory at a time and recycled after use. Decoding goes through
 * [ImageDecoder], which applies the EXIF orientation to the pixels and keeps no metadata (EXIF,
 * location) in what is encoded here; an animated image gives its first frame.
 */
internal object ImageTools {
    /** `Compress`, `To JPEG` and `To PNG`: one output per image; an image already in the target format, or not made smaller, stays. */
    fun convertEach(work: ToolWork, items: List<OutItem>): List<OutItem> {
        val tool = work.tool
        val names = uniqueFileNames(items.map { outputName(tool, listOf(it.meta.name)) })
        val toPng = tool == Tool.TO_PNG
        val outMime = if (toPng) "image/png" else "image/jpeg"
        return items.mapIndexed { i, item ->
            work.job.ensureActive()
            work.ensureRoom()
            work.progress.item(i, items.size)
            val mime = normalizedMime(item.meta.mime)
            if (tool != Tool.COMPRESS_IMAGES && mime == outMime) return@mapIndexed item
            val file = work.output(names[i])
            val bitmap = decode(work, item) { w, h -> if (tool == Tool.COMPRESS_IMAGES) scaledToLongSide(w, h, COMPRESS_LONG_SIDE) else Px(w, h) }
            try {
                if (toPng) encode(bitmap, Bitmap.CompressFormat.PNG, 100, file)
                else encode(onWhite(bitmap), Bitmap.CompressFormat.JPEG, if (tool == Tool.COMPRESS_IMAGES) COMPRESS_QUALITY else JPEG_QUALITY, file)
            } finally {
                bitmap.recycle()
            }
            if (tool == Tool.COMPRESS_IMAGES && !keepOutput(file.length(), item.meta.size)) {
                file.delete()
                item
            } else {
                work.result(file, outMime)
            }
        }
    }

    /** Adds [item] as one page of [doc]: the image fitted to A4 at 150 dpi, stored as a JPEG. */
    fun addImagePage(work: ToolWork, doc: PDDocument, item: OutItem) {
        var page: Px? = null
        val bitmap = decode(work, item) { w, h -> a4Fit(w, h).also { page = it }.let { decodeSizeFor(it, w, h) } }
        val jpeg = try {
            jpegBytes(onWhite(bitmap), JPEG_QUALITY)
        } finally {
            bitmap.recycle()
        }
        val size = page!!
        addJpegPage(doc, jpeg, pagePoints(size.width), pagePoints(size.height))
    }

    /**
     * Decodes [item] at the size [target] picks from its (oriented) size, refusing it first if
     * [checkImageSize] does. Software, mutable, premultiplied.
     */
    private fun decode(work: ToolWork, item: OutItem, target: (Int, Int) -> Px): Bitmap {
        val source = sourceOf(work, item)
        return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            val w = info.size.width
            val h = info.size.height
            checkImageSize(w, h, work.tool)
            val t = target(w, h)
            if (t.width != w || t.height != h) decoder.setTargetSize(t.width, t.height)
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.isMutableRequired = true
        }
    }

    private fun sourceOf(work: ToolWork, item: OutItem): ImageDecoder.Source {
        val open = (item.body as? ItemBody.Stream)?.open
        val file: File? = (open as? CachedFile)?.file ?: (open as? ToolFile)?.file
        if (file != null) return ImageDecoder.createSource(file).also { work.charge(file) }
        // Read by the decoder itself, as far as the image needs (its size is checked first).
        work.contentUri(item)?.let { return ImageDecoder.createSource(work.app.contentResolver, it) }
        return ImageDecoder.createSource(work.localFile(item))
    }

    /** [bitmap] (mutable) with any transparency laid on white, as JPEG has none. */
    private fun onWhite(bitmap: Bitmap): Bitmap {
        if (bitmap.hasAlpha()) Canvas(bitmap).drawColor(Color.WHITE, PorterDuff.Mode.DST_OVER)
        return bitmap
    }

    private fun encode(bitmap: Bitmap, format: Bitmap.CompressFormat, quality: Int, file: File) {
        file.outputStream().use { out -> if (!bitmap.compress(format, quality, out)) throw IOException("cannot encode") }
    }
}

/** [bitmap] as JPEG bytes at [quality]. */
internal fun jpegBytes(bitmap: Bitmap, quality: Int): ByteArray {
    val bytes = ByteArrayOutputStream()
    if (!bitmap.compress(Bitmap.CompressFormat.JPEG, quality, bytes)) throw IOException("cannot encode")
    return bytes.toByteArray()
}

/** Adds a page of [widthPt]×[heightPt] points to [doc] filled with the JPEG [jpeg] (stored as it is, DCT). */
internal fun addJpegPage(doc: PDDocument, jpeg: ByteArray, widthPt: Float, heightPt: Float) {
    val page = PDPage(PDRectangle(widthPt, heightPt))
    doc.addPage(page)
    val image = JPEGFactory.createFromByteArray(doc, jpeg)
    PDPageContentStream(doc, page).use { it.drawImage(image, 0f, 0f, widthPt, heightPt) }
}
