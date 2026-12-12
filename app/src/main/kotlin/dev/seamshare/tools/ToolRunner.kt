package dev.seamshare.tools

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.core.content.FileProvider
import dev.seamshare.core.ItemBody
import dev.seamshare.core.ItemMeta
import dev.seamshare.core.Tool
import dev.seamshare.core.ZipSource
import dev.seamshare.core.outputName
import dev.seamshare.core.zipTo
import dev.seamshare.stage.CachedFile
import dev.seamshare.stage.MAX_COPY_BYTES
import dev.seamshare.stage.MIN_FREE_BYTES
import dev.seamshare.stage.OutItem
import dev.seamshare.stage.OutgoingCache
import dev.seamshare.stage.UriSource
import dev.seamshare.stage.copyBounded
import dev.seamshare.stage.kindForMime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.Collections
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/** A tool did not produce its result; [message] is the one line the Stage shows. */
class ToolFailed(message: String) : Exception(message)

/** The authority of SeamShare's own FileProvider: tool results only (`cache-path tools/`). */
const val FILES_AUTHORITY = "dev.seamshare.files"

/** `PDF is locked`: a password-protected PDF. */
const val PDF_LOCKED = "PDF is locked"

/** Shown when no output was smaller than its input: the card stays as it was. */
const val ALREADY_SMALL = "Already small"

/** Largest total input of one tool run: as declared, and as actually read ([ReadBudget]). */
internal const val MAX_TOOL_INPUT_BYTES = 4L shl 30

/** Largest total input of `Merge PDF` and `Shrink PDF` as declared, and largest PDF they actually read. */
internal const val MAX_PDF_INPUT_BYTES = 200L shl 20

/** Most pages `Merge PDF` writes and `Shrink PDF` reads. */
internal const val MAX_PDF_PAGES = 500

/** A results folder untouched this long is deleted by [ToolRunner.clearOld]. */
internal const val TOOL_OUTPUT_MAX_AGE_MS = 24L * 60 * 60 * 1000

/**
 * Runs the Stage's tools on the phone. Every result is written to `cacheDir/tools/<uuid>/` (one
 * folder per run) and served by the [FILES_AUTHORITY] FileProvider, which grants nothing by
 * itself. Inputs are untrusted files: every decode is bounded (see [checkInputCaps],
 * [checkImageSize], [checkPageCount]). Nothing from file names or contents is logged.
 */
class ToolRunner internal constructor(
    context: Context,
    private val nowMs: () -> Long,
    /** The `content:` URI of a result file; the [FILES_AUTHORITY] FileProvider's (a fake in unit tests, which have no manifest). */
    private val uriFor: (Context, File) -> Uri,
) {
    constructor(context: Context) : this(context, System::currentTimeMillis, { c, f -> FileProvider.getUriForFile(c, FILES_AUTHORITY, f) })

    private val app = context.applicationContext

    init {
        ToolOutputs.root = toolsRoot(app).absoluteFile
    }

    /**
     * Runs [tool] over [items] on an IO thread and returns the new card's items: an input that is
     * kept as it is (already in the target format, or not made smaller) is returned itself. Throws
     * [ToolFailed] with the text to show; cancellable (checked between items and pages). On
     * failure or cancellation the whole run folder is deleted, so no partial output is left; so
     * it is when the cancellation lands just as the result comes back (the caller never gets it).
     * [onProgress] gets 0f..1f across all items, never going down, from background threads.
     */
    suspend fun run(tool: Tool, items: List<OutItem>, onProgress: (Float) -> Unit): List<OutItem> {
        val dir = File(toolsRoot(app), UUID.randomUUID().toString())
        ToolOutputs.track(dir)
        var kept = false
        var handedOver = false
        try {
            val out = withContext(Dispatchers.IO) {
                val job = coroutineContext.job
                try {
                    if (!dir.mkdirs()) throw IOException("cannot make the results folder")
                    checkInputCaps(tool, items)
                    val work = ToolWork(app, tool, dir, job, Progress(onProgress), uriFor)
                    val out = when (tool) {
                        Tool.COMPRESS_IMAGES, Tool.TO_JPEG, Tool.TO_PNG -> ImageTools.convertEach(work, items)
                        Tool.TO_PDF -> PdfTools.imagesToPdf(work, items)
                        Tool.MERGE_PDF -> PdfTools.merge(work, items)
                        Tool.SHRINK_PDF -> PdfTools.shrink(work, items)
                        Tool.COMPRESS_VIDEO -> VideoTools.compress(work, items)
                        Tool.ZIP -> listOf(zip(work, items))
                    }
                    job.ensureActive()
                    work.clearScratch()
                    work.progress.report(1f)
                    kept = out.any { o -> items.none { it === o } }
                    out
                } catch (e: Throwable) {
                    if (e is CancellationException || !job.isActive) throw (e as? CancellationException ?: CancellationException("cancelled").apply { initCause(e) })
                    // A StackOverflowError or OutOfMemoryError from a hostile or huge input is the
                    // tool's failure, like any exception; other errors still go up.
                    if (e !is Exception && e !is OutOfMemoryError && e !is StackOverflowError) throw e
                    // Only the type: a message may name the file.
                    Log.w(TAG, "${tool.name} failed: ${e.javaClass.simpleName}")
                    throw ToolFailed(failureText(tool, e)).apply { if (e !== this) initCause(e) }
                }
            }
            // No suspension from here to the caller: the result is in its hands.
            handedOver = true
            return out
        } finally {
            // Nothing new was made, the run failed, or a cancellation landed as the result came
            // back (withContext then throws instead of returning it): the folder goes.
            if (!handedOver || !kept) withContext(NonCancellable + Dispatchers.IO) { ToolOutputs.release(dir) }
        }
    }

    /** Deletes result folders in `cacheDir/tools` untouched for 24 h, except those of a card in use. Disk I/O: off the main thread. */
    fun clearOld() {
        clearOldIn(toolsRoot(app), nowMs(), ToolOutputs.live())
    }

    private fun zip(work: ToolWork, items: List<OutItem>): OutItem {
        val total = items.sumOf { it.meta.size }.coerceAtLeast(1)
        // An archive is about as big as what goes in (most of a phone's files are stored as they are).
        work.ensureRoom(total)
        val out = work.output(outputName(Tool.ZIP, items.map { it.meta.name }))
        var nextRoomCheck = 0L
        out.outputStream().use { stream ->
            zipTo(stream, items.map { item -> ZipSource(item.meta.name) { work.open(item) } }) { read ->
                work.job.ensureActive() // throws CancellationException: zipTo stops and closes its source
                if (read >= nextRoomCheck) {
                    work.ensureRoom()
                    nextRoomCheck = read + ROOM_CHECK_BYTES
                }
                work.progress.report(read.toFloat() / total)
            }
        }
        return work.result(out, "application/zip")
    }

    private companion object {
        const val TAG = "SeamTools"

        /** Free space is checked again after every this many zipped bytes. */
        const val ROOM_CHECK_BYTES = 8L shl 20
    }
}

/** `cacheDir/tools`. */
internal fun toolsRoot(context: Context) = File(context.cacheDir, "tools")

/** Opens [item]'s bytes (each call a new stream). */
internal fun openItem(item: OutItem): InputStream = when (val body = item.body) {
    is ItemBody.Stream -> body.open()
    is ItemBody.Text -> body.text.toByteArray(Charsets.UTF_8).inputStream()
}

/**
 * One run of a tool: its results folder [dir] (scratch files go in [scratch]), its [job] (checked
 * between items and pages), its [progress], and the [budget] of bytes it may read from its inputs.
 */
internal class ToolWork(
    val app: Context,
    val tool: Tool,
    val dir: File,
    val job: Job,
    val progress: Progress,
    private val uriFor: (Context, File) -> Uri,
) {
    val scratch = File(dir, ".scratch")

    /** What the run's inputs may still give, as actually read: providers may say a wrong size. */
    val budget = ReadBudget(MAX_TOOL_INPUT_BYTES)

    /** A new output file named [name] in the results folder. */
    fun output(name: String): File = File(dir, name)

    /** A new scratch file (deleted with the run's scratch folder). */
    fun scratchFile(): File {
        scratch.mkdirs()
        return File(scratch, UUID.randomUUID().toString())
    }

    fun clearScratch() {
        scratch.deleteRecursively()
    }

    /** Throws unless [bytes] (an output about to be written; 0 for none) fit with the reserve ([MIN_FREE_BYTES]) still free. */
    fun ensureRoom(bytes: Long = 0) {
        if (OutgoingCache.freeSpace(dir) - MIN_FREE_BYTES < bytes.coerceAtLeast(0)) throw IOException("not enough free space")
    }

    /** The card item for the finished output [file] of type [mime]. */
    fun result(file: File, mime: String): OutItem {
        val uri = uriFor(app, file)
        return OutItem(ItemMeta(kindForMime(mime), file.name, file.length(), mime), ItemBody.Stream(ToolFile(file)), null, uri.toString())
    }

    /** [item]'s bytes, failing ([InputTooBigException]) past [maxBytes] of it or past the run's [budget]. */
    fun open(item: OutItem, maxBytes: Long = MAX_TOOL_INPUT_BYTES): InputStream = CappedInputStream(openItem(item), maxBytes, budget)

    /** A local input file of SeamShare's own (its size is known): counted against the [budget], refused past [maxBytes]. */
    fun charge(file: File, maxBytes: Long = MAX_TOOL_INPUT_BYTES) {
        val size = file.length()
        if (size > maxBytes) throw InputTooBigException()
        budget.take(size)
    }

    /**
     * [item] as a local file: its own cache file or tool result as it is, anything else copied into
     * the scratch folder (at most [maxBytes], counted against the [budget], with the free-space
     * reserve kept; stops when cancelled).
     */
    fun localFile(item: OutItem, maxBytes: Long = MAX_COPY_BYTES): File {
        when (val open = (item.body as? ItemBody.Stream)?.open) {
            is CachedFile -> return open.file.also { charge(it, maxBytes) }
            is ToolFile -> return open.file.also { charge(it, maxBytes) }
        }
        val copy = scratchFile()
        open(item, maxBytes).use { input ->
            copy.outputStream().use { out ->
                copyBounded(input, out, maxBytes) {
                    job.ensureActive()
                    OutgoingCache.freeSpace(scratch) - MIN_FREE_BYTES
                }
            }
        }
        return copy
    }

    /** [item]'s `content:` URI when it is a shared document, else null. */
    fun contentUri(item: OutItem): Uri? = ((item.body as? ItemBody.Stream)?.open as? UriSource)?.uri
}

/** 0f..1f across a whole run, never going down; [report] may be called from any thread. */
internal class Progress(private val sink: (Float) -> Unit) {
    private var last = 0f

    fun report(p: Float) {
        if (p.isNaN()) return
        val v = p.coerceIn(0f, 1f)
        val send = synchronized(this) { (v > last).also { if (it) last = v } }
        if (send) sink(v)
    }

    /** Item [index] of [count] is [fraction] done. */
    fun item(index: Int, count: Int, fraction: Float = 0f) = report((index + fraction.coerceIn(0f, 1f)) / count.coerceAtLeast(1))
}

/** A tool result's bytes: a file in `cacheDir/tools/<uuid>/`. */
class ToolFile(val file: File) : () -> InputStream {
    override fun invoke(): InputStream = FileInputStream(file)
}

/**
 * Result folders in use by this process: [ToolRunner.clearOld] never deletes them. A folder is
 * tracked from the start of its run until its results are released.
 */
internal object ToolOutputs {
    private val live: MutableSet<File> = Collections.synchronizedSet(HashSet())

    /** `cacheDir/tools` (absolute), set by [ToolRunner]: run folders are its children. */
    @Volatile var root: File? = null

    fun track(dir: File) {
        live += dir.absoluteFile
    }

    fun live(): Set<File> = synchronized(live) { live.toSet() }

    /** Deletes [file] (a result, or a whole run folder) and its run folder once that is empty. */
    fun release(file: File) {
        val f = file.absoluteFile
        val parent = f.parentFile
        val runDir = parent != null && root != null && parent.parentFile == root
        val dir = if (runDir) parent else f
        if (runDir) f.delete() else f.deleteRecursively()
        if (dir.listFiles().isNullOrEmpty()) {
            dir.delete()
            live -= dir
        }
    }
}

/** An input gave more bytes than a tool may read. */
internal class InputTooBigException : IOException("the input is too big")

/** Bytes a run may still read from its inputs, across all of them. Thread-safe. */
internal class ReadBudget(private val maxBytes: Long) {
    private val used = AtomicLong()

    /** Counts [bytes] read; throws [InputTooBigException] once more than the budget was read. */
    fun take(bytes: Long) {
        if (used.addAndGet(bytes) > maxBytes) throw InputTooBigException()
    }
}

/**
 * [input] counted as it is read: fails with [InputTooBigException] once more than [maxBytes] came
 * from it, or [budget] is spent. The caps hold whatever size the provider declared.
 */
internal class CappedInputStream(input: InputStream, private val maxBytes: Long, private val budget: ReadBudget?) : FilterInputStream(input) {
    private var count = 0L

    override fun read(): Int = super.read().also { if (it >= 0) counted(1) }

    override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) counted(it.toLong()) }

    override fun skip(n: Long): Long = super.skip(n).also { if (it > 0) counted(it) }

    // No re-reading: every byte counts once.
    override fun markSupported(): Boolean = false

    override fun mark(readlimit: Int) {}

    override fun reset() = throw IOException("mark/reset not supported")

    private fun counted(n: Long) {
        count += n
        budget?.take(n)
        if (count > maxBytes) throw InputTooBigException()
    }
}

/** Deletes every entry of [root] last modified more than [TOOL_OUTPUT_MAX_AGE_MS] before [nowMs], except [live] folders. */
internal fun clearOldIn(root: File, nowMs: Long, live: Set<File>) {
    val keep = live.mapTo(HashSet()) { it.absoluteFile }
    root.listFiles()?.forEach { f ->
        if (f.absoluteFile !in keep && nowMs - f.lastModified() > TOOL_OUTPUT_MAX_AGE_MS) f.deleteRecursively()
    }
}

/** The label of [tool]'s end on the branch. */
fun toolLabel(tool: Tool): String = when (tool) {
    Tool.COMPRESS_IMAGES -> "Compress"
    Tool.TO_JPEG -> "To JPEG"
    Tool.TO_PNG -> "To PNG"
    Tool.TO_PDF -> "To PDF"
    Tool.MERGE_PDF -> "Merge PDF"
    Tool.SHRINK_PDF -> "Shrink PDF"
    Tool.COMPRESS_VIDEO -> "Compress video"
    Tool.ZIP -> "Zip"
}

/** What the Stage says when [tool] failed with [e]: a [ToolFailed]'s own text, else `Couldn't <label lower-case>`. */
fun failureText(tool: Tool, e: Throwable): String =
    (e as? ToolFailed)?.message ?: "Couldn't ${toolLabel(tool).lowercase(Locale.ROOT)}"

internal fun failed(tool: Tool) = ToolFailed(failureText(tool, IOException()))

/** Refuses a run whose input is over [MAX_TOOL_INPUT_BYTES], or over [MAX_PDF_INPUT_BYTES] for the PDF tools. */
internal fun checkInputCaps(tool: Tool, items: List<OutItem>) {
    val total = items.sumOf { it.meta.size.coerceAtLeast(0) }
    val cap = if (tool == Tool.MERGE_PDF || tool == Tool.SHRINK_PDF) MAX_PDF_INPUT_BYTES else MAX_TOOL_INPUT_BYTES
    if (total > cap) throw failed(tool)
}

/** Refuses more than [MAX_PDF_PAGES] pages. */
internal fun checkPageCount(pages: Int, tool: Tool) {
    if (pages > MAX_PDF_PAGES) throw failed(tool)
}

/** An output replaces its input only when it is smaller. */
internal fun keepOutput(outBytes: Long, inBytes: Long): Boolean = outBytes < inBytes
