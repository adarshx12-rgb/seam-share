package dev.seamshare.inbox

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns
import android.util.Log
import android.webkit.MimeTypeMap
import dev.seamshare.core.Clock
import dev.seamshare.core.FileSink
import dev.seamshare.core.Inbox
import dev.seamshare.core.ItemMeta
import dev.seamshare.core.Kind
import dev.seamshare.core.PeerInfo
import dev.seamshare.core.sanitizeFileName
import dev.seamshare.data.Direction
import dev.seamshare.data.ShelfItem
import dev.seamshare.data.ShelfRepository
import dev.seamshare.data.ShelfState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Where received items go: files are saved through MediaStore under `SeamShare` folders, every
 * item gets a Shelf row, and text and links are copied to the clipboard. Created once per process.
 *
 * Shelf rows are written by one coroutine, in the order the items arrived, from a queue that
 * never drops; the server's threads only enqueue. [text] waits for its row; [FileSink.commit] and
 * [failed] do not.
 */
class MediaStoreInbox(
    context: Context,
    private val shelf: ShelfRepository,
    private val clock: Clock,
    /** Free bytes in shared storage; a parameter for tests. */
    private val freeBytes: () -> Long = { sharedStorageFreeBytes(context) },
) : Inbox {
    private val context = context.applicationContext
    private val resolver: ContentResolver = this.context.contentResolver

    private val arrivalsOut = MutableSharedFlow<Arrival>(
        extraBufferCapacity = ARRIVALS_BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** One emission per item received OK, after its Shelf row is stored (with its row id). */
    val arrivals: SharedFlow<Arrival> = arrivalsOut.asSharedFlow()

    private class Record(val item: ShelfItem, val copy: Boolean, val done: CompletableDeferred<Unit>?)

    private val records = Channel<Record>(Channel.UNLIMITED)

    init {
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            for (r in records) store(r)
        }
    }

    override suspend fun text(from: PeerInfo, meta: ItemMeta, text: String) {
        val item = ShelfItem(
            rowId = 0, direction = Direction.RECEIVED, peerId = from.id, peerName = from.name, kind = meta.kind,
            name = sanitizeFileName(meta.name), size = text.toByteArray(Charsets.UTF_8).size.toLong(),
            mime = ClipDescription.MIMETYPE_TEXT_PLAIN, text = text, uri = null, state = ShelfState.OK,
            atMs = clock.nowMs(),
        )
        val done = CompletableDeferred<Unit>()
        records.trySend(Record(item, copy = true, done))
        done.await()
    }

    /**
     * Inserts a pending MediaStore row; throws [IOException] when it or its stream cannot be
     * created, and before that when the declared size would leave less than [RECEIVE_RESERVE_BYTES]
     * free (the server then answers 507 without reading the body).
     */
    override fun openFile(from: PeerInfo, meta: ItemMeta): FileSink {
        if (!roomFor(meta.size, freeBytes())) throw IOException("not enough free space")
        val name = sanitizeFileName(meta.name)
        val mime = chooseMime(meta.mime, name)
        val pending = createPendingMedia(resolver, name, mime)
        return Sink(from, meta, name, mime, pending.uri, pending.out)
    }

    override fun failed(from: PeerInfo, meta: ItemMeta) {
        val name = sanitizeFileName(meta.name)
        val mime = if (meta.kind == Kind.TEXT || meta.kind == Kind.LINK) ClipDescription.MIMETYPE_TEXT_PLAIN else chooseMime(meta.mime, name)
        enqueue(
            ShelfItem(
                rowId = 0, direction = Direction.RECEIVED, peerId = from.id, peerName = from.name, kind = meta.kind,
                name = name, size = meta.size, mime = mime, text = null, uri = null, state = ShelfState.FAILED,
                atMs = clock.nowMs(),
            ),
        )
    }

    /**
     * Deletes this app's pending rows in the SeamShare folders that are older than an hour: files
     * whose transfer was cut short by a crash. Pending rows are visible only to the app that made
     * them. Does disk I/O: call it off the main thread.
     */
    fun deleteStalePending() {
        val cutoffSec = (clock.nowMs() - STALE_PENDING_MS) / 1000
        for (folder in Folder.entries) {
            try {
                val collection = folder.collection()
                val selection = "${MediaColumns.IS_PENDING} = 1 AND ${MediaColumns.RELATIVE_PATH} = ? AND ${MediaColumns.DATE_ADDED} < ?"
                val args = arrayOf(folder.relativePath, cutoffSec.toString())
                val ids = ArrayList<Long>()
                queryPending(collection, selection, args)?.use { c -> while (c.moveToNext()) ids += c.getLong(0) }
                ids.forEach { deleteQuietly(ContentUris.withAppendedId(collection, it)) }
                if (ids.isNotEmpty()) Log.i(TAG, "deleted ${ids.size} unfinished file(s) in ${folder.relativePath}")
            } catch (e: Exception) {
                Log.w(TAG, "cannot clean ${folder.relativePath}", e)
            }
        }
    }

    private fun queryPending(collection: Uri, selection: String, args: Array<String>) =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val query = Bundle().apply {
                putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
                putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, args)
                putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            }
            resolver.query(collection, arrayOf(MediaColumns._ID), query, null)
        } else {
            @Suppress("DEPRECATION") // the only way to see pending rows on Android 10
            resolver.query(MediaStore.setIncludePending(collection), arrayOf(MediaColumns._ID), selection, args, null)
        }

    private fun deleteQuietly(uri: Uri) = deleteMediaQuietly(resolver, uri)

    private fun enqueue(item: ShelfItem) {
        records.trySend(Record(item, copy = false, done = null)) // an unlimited channel: never refused
    }

    /** Runs on the writer coroutine, one record at a time. */
    private suspend fun store(r: Record) {
        try {
            val stored = r.item.copy(rowId = shelf.add(r.item))
            val copied = r.copy && copyToClipboard(stored)
            if (stored.state == ShelfState.OK) arrivalsOut.tryEmit(Arrival(stored, copied)) // never refused: drops the oldest
            r.done?.complete(Unit)
        } catch (e: Exception) {
            Log.w(TAG, "cannot record a received item", e)
            r.done?.completeExceptionally(e)
        }
    }

    /**
     * Puts a received text on the clipboard; false if it did not take it (some phones refuse
     * clipboard writes from the background, and a big text is over the clip's size limit). The
     * item is on the Shelf either way.
     */
    private fun copyToClipboard(item: ShelfItem): Boolean {
        val text = item.text ?: return false
        return try {
            // A peer-supplied link is attached as a URI only when it is a web address: a file: URI
            // makes setPrimaryClip throw, and a content: URI could hand the pasting app a grant.
            val web = if (item.kind == Kind.LINK) webUriOf(text) else null
            val clip = if (web != null) {
                ClipData(
                    ClipDescription(CLIP_LABEL, arrayOf(ClipDescription.MIMETYPE_TEXT_PLAIN, ClipDescription.MIMETYPE_TEXT_URILIST)),
                    ClipData.Item(text, null, web),
                )
            } else {
                ClipData.newPlainText(CLIP_LABEL, text)
            }
            context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
            true
        } catch (e: Exception) { // only the type: the message may quote the text
            Log.w(TAG, "the clipboard refused the item: ${e.javaClass.simpleName}")
            false
        }
    }

    /**
     * One incoming file: a pending MediaStore row. Ends in exactly one of commit or abort; abort
     * is safe after a failed commit and when repeated, and does nothing after a successful commit.
     */
    private inner class Sink(
        private val from: PeerInfo,
        private val meta: ItemMeta,
        private val name: String,
        private val mime: String,
        private val uri: Uri,
        stream: OutputStream,
    ) : FileSink {
        private val counting = CountingOutputStream(stream)
        override val out: OutputStream get() = counting
        private var committed = false
        private var aborted = false

        @Synchronized
        override fun commit(): String {
            check(!committed && !aborted) { "sink already settled" }
            counting.close() // IOException: the server aborts
            publishPendingMedia(resolver, uri)
            committed = true
            val (savedName, savedSize) = savedNameAndSize(uri) ?: (name to counting.count)
            enqueue(
                ShelfItem(
                    rowId = 0, direction = Direction.RECEIVED, peerId = from.id, peerName = from.name, kind = meta.kind,
                    name = savedName, size = savedSize, mime = mime, text = null, uri = uri.toString(),
                    state = ShelfState.OK, atMs = clock.nowMs(),
                ),
            )
            return uri.toString()
        }

        /**
         * The name MediaStore actually stored (it may add ` (1)` or an extension) and the size it
         * reports; the size falls back to the bytes counted, also when MediaStore reports 0 for a
         * file that is not empty (it may not have measured it yet). Null if the row cannot be read.
         */
        private fun savedNameAndSize(uri: Uri): Pair<String, Long>? =
            try {
                resolver.query(uri, arrayOf(MediaColumns.DISPLAY_NAME, MediaColumns.SIZE), null, null, null)?.use { c ->
                    if (!c.moveToFirst()) return@use null
                    val stored = c.getColumnIndex(MediaColumns.DISPLAY_NAME).takeIf { it >= 0 && !c.isNull(it) }
                        ?.let(c::getString)?.takeIf { it.isNotBlank() } ?: return@use null
                    val size = c.getColumnIndex(MediaColumns.SIZE).takeIf { it >= 0 && !c.isNull(it) }
                        ?.let(c::getLong)?.takeIf { it > 0 || (it == 0L && counting.count == 0L) } ?: counting.count
                    stored to size
                }
            } catch (e: Exception) {
                Log.w(TAG, "cannot read back the saved file's name", e)
                null
            }

        @Synchronized
        override fun abort() {
            if (committed || aborted) return
            aborted = true
            try {
                counting.close()
            } catch (_: IOException) {
                // The row is deleted anyway.
            }
            deleteQuietly(uri)
        }
    }

    private companion object {
        const val TAG = "SeamInbox"
        const val CLIP_LABEL = "SeamShare"
        const val ARRIVALS_BUFFER = 64
        const val STALE_PENDING_MS = 60 * 60 * 1000L
    }
}

/** One received item, after its Shelf row is stored; [copied]: a text or link was put on the clipboard. */
data class Arrival(val item: ShelfItem, val copied: Boolean)

/** Free space a received file must leave in shared storage. */
internal const val RECEIVE_RESERVE_BYTES = 200L shl 20

/** Whether a file of [size] bytes fits in [freeBytes] with [RECEIVE_RESERVE_BYTES] still free after it. */
internal fun roomFor(size: Long, freeBytes: Long): Boolean = size <= freeBytes - RECEIVE_RESERVE_BYTES

/** Free bytes on the volume of shared storage (this app's own folder there needs no permission). */
private fun sharedStorageFreeBytes(context: Context): Long =
    try {
        (context.getExternalFilesDir(null) ?: Environment.getDataDirectory()).usableSpace
    } catch (e: RuntimeException) { // cannot tell: let MediaStore decide
        Long.MAX_VALUE
    }

/** Counts the bytes written through it; writes arrays in one call, not byte by byte. */
private class CountingOutputStream(out: OutputStream) : FilterOutputStream(out) {
    var count = 0L
        private set

    override fun write(b: Int) {
        out.write(b)
        count++
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        out.write(b, off, len)
        count += len
    }
}

/** A pending (not yet visible) MediaStore file at [uri], open for writing through [out]. */
internal class PendingMedia(val uri: Uri, val out: OutputStream)

/**
 * A new pending file named [name] in the SeamShare folder for [mime] ([folderFor]), or in
 * `Download/SeamShare` if MediaStore refuses it there, open for writing. MediaStore resolves a
 * name already taken (`photo (1).jpg`). Throws [IOException] when it cannot be created.
 */
internal fun createPendingMedia(resolver: ContentResolver, name: String, mime: String): PendingMedia {
    val primary = folderFor(mime)
    val uri = insertPending(resolver, primary, name, mime)
        ?: primary.takeIf { it != Folder.DOWNLOAD }?.let { insertPending(resolver, Folder.DOWNLOAD, name, mime) }
        ?: throw IOException("MediaStore refused the file")
    val stream = try {
        resolver.openOutputStream(uri, "w")
    } catch (e: Exception) { // FileNotFoundException, SecurityException, IllegalStateException
        null.also { Log.w(MEDIA_TAG, "cannot open the saved file", e) }
    }
    if (stream == null) {
        deleteMediaQuietly(resolver, uri)
        throw IOException("cannot write the saved file")
    }
    return PendingMedia(uri, stream)
}

/** Makes the pending file [uri] visible; throws [IOException] if MediaStore does not. */
internal fun publishPendingMedia(resolver: ContentResolver, uri: Uri) {
    val published = try {
        resolver.update(uri, ContentValues().apply { put(MediaColumns.IS_PENDING, 0) }, null, null)
    } catch (e: Exception) {
        throw IOException("cannot publish the saved file", e)
    }
    if (published != 1) throw IOException("cannot publish the saved file")
}

/**
 * Saves [input]'s bytes as a new file named [name] (sanitised) of type [mime] in the SeamShare
 * folder for its type, as received files are; returns its URI. Blocking I/O. Throws
 * [IOException] on failure, and leaves nothing behind then. [input] is closed.
 */
internal fun saveToMediaStore(resolver: ContentResolver, name: String, mime: String, input: InputStream): Uri {
    val safeName = sanitizeFileName(name)
    val pending = input.use { src ->
        val p = createPendingMedia(resolver, safeName, chooseMime(mime, safeName))
        try {
            p.out.use { src.copyTo(it, 64 * 1024) }
            publishPendingMedia(resolver, p.uri)
        } catch (e: Exception) {
            deleteMediaQuietly(resolver, p.uri)
            throw e as? IOException ?: IOException("cannot save the file", e)
        }
        p
    }
    return pending.uri
}

/** A new pending row in [folder], or null if MediaStore refuses it there. */
private fun insertPending(resolver: ContentResolver, folder: Folder, name: String, mime: String): Uri? {
    val values = ContentValues().apply {
        put(MediaColumns.DISPLAY_NAME, name)
        put(MediaColumns.MIME_TYPE, mime)
        put(MediaColumns.RELATIVE_PATH, folder.relativePath)
        put(MediaColumns.IS_PENDING, 1)
    }
    return try {
        resolver.insert(folder.collection(), values)
    } catch (e: Exception) { // IllegalArgumentException for a type the collection does not take
        Log.w(MEDIA_TAG, "MediaStore refused a $mime file in ${folder.relativePath}", e)
        null
    }
}

internal fun deleteMediaQuietly(resolver: ContentResolver, uri: Uri) {
    try {
        resolver.delete(uri, null, null)
    } catch (e: Exception) {
        Log.w(MEDIA_TAG, "cannot delete an unfinished file", e)
    }
}

private const val MEDIA_TAG = "SeamInbox"

/** A SeamShare folder in shared storage, and the MediaStore collection that holds it. */
internal enum class Folder(val relativePath: String) {
    PICTURES("${Environment.DIRECTORY_PICTURES}/SeamShare/"),
    MOVIES("${Environment.DIRECTORY_MOVIES}/SeamShare/"),
    DOWNLOAD("${Environment.DIRECTORY_DOWNLOADS}/SeamShare/"),
    ;

    fun collection(): Uri = when (this) {
        PICTURES -> MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        MOVIES -> MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        DOWNLOAD -> MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    }
}

/** Images go to Pictures, videos to Movies, everything else to Download. */
internal fun folderFor(mime: String): Folder = when {
    mime.startsWith("image/") -> Folder.PICTURES
    mime.startsWith("video/") -> Folder.MOVIES
    else -> Folder.DOWNLOAD
}

/** `type/subtype` with RFC 6838 restricted-name characters, compared without case. */
private val MIME = Regex("[a-z0-9][a-z0-9!#$&^_.+-]{0,126}/[a-z0-9][a-z0-9!#$&^_.+-]{0,126}")

/**
 * The type to save a file as: the sender's [declared] type (parameters dropped) if it is a valid
 * media type, else a guess from [fileName]'s extension, else `application/octet-stream`.
 */
internal fun chooseMime(declared: String, fileName: String, guess: (String) -> String? = ::mimeFromExtension): String {
    val bare = declared.substringBefore(';').trim().lowercase()
    if (MIME.matches(bare)) return bare
    val ext = fileName.substringAfterLast('.', "").lowercase()
    val guessed = ext.takeIf { it.isNotEmpty() }?.let(guess)?.lowercase()
    return guessed?.takeIf { MIME.matches(it) } ?: "application/octet-stream"
}

private fun mimeFromExtension(ext: String): String? = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
