package dev.seamshare.core

import java.io.BufferedOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** What the Tools panel can do with the selected items. Declaration order is display order. */
enum class Tool { COMPRESS_IMAGES, TO_JPEG, TO_PNG, TO_PDF, MERGE_PDF, SHRINK_PDF, COMPRESS_VIDEO, ZIP }

private const val ZIP_BUFFER_BYTES = 64 * 1024

/**
 * Tools that apply to [items], in [Tool] order. Nothing applies to an empty list or to a list
 * holding any text or link. Mime types are compared case-insensitively.
 */
fun availableTools(items: List<ItemMeta>): List<Tool> {
    if (items.isEmpty() || items.any { it.kind == Kind.TEXT || it.kind == Kind.LINK }) return emptyList()
    val mimes = items.map { it.mime.lowercase(Locale.ROOT) }
    val isImage = { m: String -> m.startsWith("image/") }
    val isPdf = { m: String -> m == "application/pdf" }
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
        mimes.all { it.startsWith("video/") } -> tools += Tool.COMPRESS_VIDEO
    }
    if (!(mimes.size == 1 && mimes[0] == "application/zip")) tools += Tool.ZIP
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
    return sanitizeFileName(name)
}

/** One file to put in an archive. [name] is untrusted; [open] is called once, when its turn comes. */
class ZipSource(val name: String, val open: () -> InputStream)

/**
 * Writes [entries] to [out] as a zip archive, streaming with a 64 KiB buffer (constant memory).
 *
 * Entry names are [sanitizeFileName]d to a single path segment; a repeat (compared
 * case-insensitively) becomes `a (2).txt`, `a (3).txt`, … within the same limits. Sources are
 * opened, copied and closed one at a time, in order. [onProgress] gets the running total of bytes
 * read from the sources after each chunk; throwing from it (for example on cancellation) stops the
 * copy like any other failure.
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
    val names = uniqueNames(entries.map { sanitizeFileName(it.name) })
    val sink = GuardedOutputStream(out)
    val zip = ZipOutputStream(BufferedOutputStream(sink, ZIP_BUFFER_BYTES))
    try {
        val buffer = ByteArray(ZIP_BUFFER_BYTES)
        var total = 0L
        entries.forEachIndexed { i, source ->
            source.open().use { input ->
                zip.putNextEntry(ZipEntry(names[i]))
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    if (n == 0) continue
                    zip.write(buffer, 0, n)
                    total += n
                    onProgress(total)
                }
                zip.closeEntry()
            }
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

/** Keeps the first of each case-insensitive name and numbers the repeats `name (k).ext`. */
private fun uniqueNames(names: List<String>): List<String> {
    val taken = HashSet<String>()
    return names.map { name ->
        var candidate = name
        var k = 2
        while (!taken.add(candidate.lowercase(Locale.ROOT))) candidate = numbered(name, k++)
        candidate
    }
}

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
