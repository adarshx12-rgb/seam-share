package dev.seamshare.core

import java.io.BufferedOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.text.Normalizer
import java.util.Locale
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** What the Tools panel can do with the selected items. Declaration order is display order. */
enum class Tool { COMPRESS_IMAGES, TO_JPEG, TO_PNG, TO_PDF, MERGE_PDF, SHRINK_PDF, COMPRESS_VIDEO, ZIP }

private const val ZIP_BUFFER_BYTES = 64 * 1024

/** Still images Android decodes and re-encodes faithfully: the only ones offered image tools. */
private val STILL_IMAGES = setOf("image/jpeg", "image/png", "image/webp", "image/heic", "image/heif", "image/bmp")

/** Video containers Media3 Transformer reads: the only ones offered `Compress video`. */
private val VIDEOS = setOf("video/mp4", "video/3gpp", "video/webm", "video/quicktime", "video/x-matroska")

private const val PDF = "application/pdf"
private const val ZIP = "application/zip"

/**
 * [mime] without parameters, trimmed and lower-cased, with common aliases folded:
 * `image/jpg` and `image/pjpeg` are `image/jpeg`; `application/x-zip-compressed` and
 * `application/x-zip` are `application/zip`.
 */
fun normalizedMime(mime: String): String =
    when (val bare = mime.substringBefore(';').trim().lowercase(Locale.ROOT)) {
        "image/jpg", "image/pjpeg" -> "image/jpeg"
        "application/x-zip-compressed", "application/x-zip" -> ZIP
        else -> bare
    }

/**
 * Tools that apply to [items], in [Tool] order. Nothing applies to an empty list or to a list
 * holding any text or link. Mime types are compared after [normalizedMime]. Image tools are
 * offered only for [STILL_IMAGES] (not GIF, SVG, ICO or RAW) and `Compress video` only for
 * [VIDEOS]; anything else gets only `Zip`.
 */
fun availableTools(items: List<ItemMeta>): List<Tool> {
    if (items.isEmpty() || items.any { it.kind == Kind.TEXT || it.kind == Kind.LINK }) return emptyList()
    val mimes = items.map { normalizedMime(it.mime) }
    val isImage = { m: String -> m in STILL_IMAGES }
    val isPdf = { m: String -> m == PDF }
    val tools = mutableSetOf<Tool>()
    when {
        mimes.all(isImage) -> {
            tools += Tool.COMPRESS_IMAGES
            if (mimes.any { it != "image/jpeg" }) tools += Tool.TO_JPEG
            if (mimes.any { it != "image/png" }) tools += Tool.TO_PNG
            tools += Tool.TO_PDF
        }
        mimes.all(isPdf) -> tools += if (mimes.size >= 2) Tool.MERGE_PDF else Tool.SHRINK_PDF
        mimes.all { isImage(it) || isPdf(it) } -> tools += Tool.MERGE_PDF
        mimes.all { it in VIDEOS } -> tools += Tool.COMPRESS_VIDEO
    }
    if (!(mimes.size == 1 && mimes[0] == ZIP)) tools += Tool.ZIP
    return tools.sortedBy { it.ordinal }
}

/**
 * The file name [tool] gives its output for inputs named [inputNames] (non-empty). `base` is the
 * first input name, sanitised (so any directory part and leading dots go), without its last
 * extension. The base is shortened, never the suffix or extension, so the result already
 * satisfies [sanitizeFileName]'s limits.
 */
fun outputName(tool: Tool, inputNames: List<String>): String {
    require(inputNames.isNotEmpty()) { "no input names" }
    val first = sanitizeFileName(inputNames[0])
    val dot = first.lastIndexOf('.')
    val base = if (dot > 0) first.substring(0, dot) else first
    val several = inputNames.size > 1
    val name = when (tool) {
        Tool.COMPRESS_IMAGES -> fitWithTail(base, "-small.jpg")
        Tool.TO_JPEG -> fitWithTail(base, ".jpg")
        Tool.TO_PNG -> fitWithTail(base, ".png")
        Tool.TO_PDF -> if (several) "images.pdf" else fitWithTail(base, ".pdf")
        Tool.MERGE_PDF -> "merged.pdf"
        Tool.SHRINK_PDF -> fitWithTail(base, "-small.pdf")
        Tool.COMPRESS_VIDEO -> fitWithTail(base, "-small.mp4")
        Tool.ZIP -> if (several) "files.zip" else fitWithTail(base, ".zip")
    }
    return avoidReservedName(sanitizeFileName(name))
}

/**
 * [names] made safe and unique as files in one folder: each is [sanitizeFileName]d (a Windows
 * device name such as `CON` gets a leading `_`), and a repeat becomes `a (2).txt`, `a (3).txt`, …
 * within the same limits. Names count as repeats when they would collide on common file
 * systems: compared after NFC, case folding and dropping trailing dots and spaces.
 */
fun uniqueFileNames(names: List<String>): List<String> =
    uniqueNames(names.map { avoidReservedName(sanitizeFileName(it)) })

/** One file to put in an archive. [name] is untrusted; [open] is called once, when its turn comes. */
class ZipSource(val name: String, val open: () -> InputStream)

/**
 * Writes [entries] to [out] as a zip archive, streaming with a 64 KiB buffer (constant memory).
 * Blocks while it reads and writes: run it on an IO dispatcher.
 *
 * Entry names go through [uniqueFileNames]: one path segment each, repeats numbered `a (2).txt`.
 * Entries whose names end in an already-compressed type (JPEG, MP4, PDF, zip, …) are stored
 * without compression (still the DEFLATED method, at level 0), the rest deflated. Sources are
 * opened, copied and closed one at a time, in order. [onProgress] gets the running total of bytes
 * read from the sources after each chunk and at least once per entry (so an empty entry is a
 * cancellation point too); throwing from it (for example on cancellation) stops the copy like any
 * other failure. A source that gives 1,000 consecutive zero reads fails with [IOException]. A stalled `open`
 * or `read` is not interrupted by this function: only closing the source breaks it.
 *
 * [out] is flushed but NOT closed; the caller owns it. If anything throws, the exception propagates,
 * every source opened so far is closed, later sources are never opened, and nothing more is written
 * to [out], so the bytes already there are not a valid archive and should be discarded.
 * Entries over 4 GiB rely on [ZipOutputStream]'s own Zip64 handling.
 *
 * @throws IllegalArgumentException if [entries] is empty.
 */
fun zipTo(out: OutputStream, entries: List<ZipSource>, onProgress: (bytesRead: Long) -> Unit = {}) {
    require(entries.isNotEmpty()) { "nothing to zip" }
    val names = uniqueFileNames(entries.map { it.name })
    val sink = GuardedOutputStream(out)
    val zip = ZipOutputStream(BufferedOutputStream(sink, ZIP_BUFFER_BYTES))
    try {
        val buffer = ByteArray(ZIP_BUFFER_BYTES)
        var total = 0L
        entries.forEachIndexed { i, source ->
            source.open().use { input ->
                zip.setLevel(if (isCompressedAlready(names[i])) Deflater.NO_COMPRESSION else Deflater.DEFAULT_COMPRESSION)
                zip.putNextEntry(ZipEntry(names[i]))
                var zeros = 0
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    if (n == 0) {
                        if (++zeros >= MAX_ZERO_READS) throw IOException("the source stopped giving bytes")
                        continue
                    }
                    zeros = 0
                    zip.write(buffer, 0, n)
                    total += n
                    onProgress(total)
                }
                zip.closeEntry()
            }
            onProgress(total)
        }
        zip.finish()
    } catch (t: Throwable) {
        // Closing still has to free the native deflater, but must not write a valid-looking trailer.
        sink.discard = true
        runCatching { zip.close() }.exceptionOrNull()?.let(t::addSuppressed)
        throw t
    }
    zip.close()
}

/** Consecutive zero reads after which a source counts as stuck (the 1,000th fails). */
private const val MAX_ZERO_READS = 1_000

/** Extensions of files that deflate would not make smaller: stored as they are. */
private val COMPRESSED_EXTENSIONS = setOf(
    "jpg", "jpeg", "png", "webp", "heic", "heif", "gif", "mp4", "m4v", "mov", "3gp", "webm", "mkv",
    "mp3", "m4a", "aac", "ogg", "opus", "zip", "gz", "7z", "rar", "pdf", "docx", "xlsx", "pptx", "apk",
)

private fun isCompressedAlready(name: String): Boolean {
    val dot = name.lastIndexOf('.')
    return dot > 0 && name.substring(dot + 1).lowercase(Locale.ROOT) in COMPRESSED_EXTENSIONS
}

/** Keeps the first of each name (by [collisionKey]) and numbers the repeats `name (k).ext`. */
private fun uniqueNames(names: List<String>): List<String> {
    val taken = HashSet<String>()
    return names.map { name ->
        var candidate = name
        var k = 2
        while (!taken.add(collisionKey(candidate))) candidate = numbered(name, k++)
        candidate
    }
}

/** What two names must differ in not to collide on case-insensitive, Windows-like file systems. */
private fun collisionKey(name: String): String =
    Normalizer.normalize(name, Normalizer.Form.NFC).trimEnd('.', ' ').uppercase(Locale.ROOT).lowercase(Locale.ROOT)

private fun numbered(name: String, k: Int): String {
    val dot = name.lastIndexOf('.')
    if (dot > 0) {
        val stem = name.substring(0, dot)
        val withExt = fitWithTail(stem, " ($k)" + name.substring(dot))
        if (!withExt.startsWith(" ")) return withExt
    }
    // No extension, or one too long to keep beside a suffix: number the whole name.
    return fitWithTail(name, " ($k)")
}

/** Passes writes through to [out] until [discard] is set; close only flushes, leaving [out] open. */
private class GuardedOutputStream(private val out: OutputStream) : OutputStream() {
    var discard = false

    override fun write(b: Int) {
        if (!discard) out.write(b)
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        if (!discard) out.write(b, off, len)
    }

    override fun flush() {
        if (!discard) out.flush()
    }

    override fun close() = flush()
}
