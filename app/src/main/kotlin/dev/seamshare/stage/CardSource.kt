package dev.seamshare.stage

import android.content.ClipboardManager
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import android.webkit.MimeTypeMap
import dev.seamshare.core.ClipClass
import dev.seamshare.core.ItemBody
import dev.seamshare.core.ItemMeta
import dev.seamshare.core.Kind
import dev.seamshare.core.classifyClipboardText
import dev.seamshare.core.sanitizeFileName
import dev.seamshare.tools.ToolFile
import dev.seamshare.tools.ToolOutputs
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.util.Collections
import java.util.UUID

/** One item to send. [text] (texts and links) and [uri] (files) go into the Shelf row. */
data class OutItem(val meta: ItemMeta, val body: ItemBody, val text: String?, val uri: String?)

/**
 * What the Stage would send. [Ready.label] is shown on the card; [Ready.thumbnail] is set for a
 * single image; [Ready.note] says what was left out; [Ready.result] is set only for a card a tool
 * made (`Save` and the size caption). [Unreadable]: nothing could (or may) be read; its message
 * is shown in place of the empty hint.
 */
sealed interface Card {
    object None : Card
    data class Ready(
        val items: List<OutItem>,
        val label: String,
        val thumbnail: Uri?,
        val note: String? = null,
        val result: ToolResult? = null,
    ) : Card
    data class Unreadable(val message: String) : Card
}

/** A card a tool made: [caption] is `<before> → <after>` (plus what changed, if anything). */
data class ToolResult(val caption: String)

/**
 * Builds cards from the clipboard, picked documents and share intents. Every function does I/O
 * (binder calls, content queries, possibly a copy): call them off the main thread. Intents and
 * URIs come from other apps and are treated as untrusted: only `content:` URIs are read, one that
 * cannot be queried or opened is skipped (and the card says so), and never more than
 * [MAX_SHARE_ITEMS] are taken. A copy stops when the calling thread is interrupted.
 */
object CardSource {
    /** Call only while the Stage's window has focus (Android 10+ refuses clipboard reads otherwise). */
    fun fromClipboard(context: Context): Card {
        val clip = try {
            context.getSystemService(ClipboardManager::class.java).primaryClip
        } catch (e: RuntimeException) { // SecurityException: no focus after all
            Log.w(TAG, "cannot read the clipboard: ${e.javaClass.simpleName}")
            null
        } ?: return Card.None
        if (clip.itemCount == 0) return Card.None
        val first = clip.getItemAt(0)
        first.text?.toString()?.let { return cardForText(it) }
        val uri = first.uri?.takeIf(::isContentUri) ?: return Card.None
        // Any app in front can put a URI there: SeamShare's own documents are refused, as for a
        // share, and so are media files SeamShare saved (nothing says who put it there).
        val own = refusedFromOutside(context, caller = null)
        // Refused silently: only a share says so (the clipboard shows the empty hint).
        if (own(uri)) return Card.None
        val mime = try {
            context.contentResolver.getType(uri)
        } catch (e: RuntimeException) {
            null
        }
        if (mime?.startsWith("image/") != true) return Card.None
        // A clipboard image that cannot be read (long gone) is no reason to say so on every open.
        return cardFromUris(context, listOf(uri)).takeUnless { it is Card.Unreadable } ?: Card.None
    }

    /** Picked documents (the user's own choice); any that cannot be read are left out, and the card says so. */
    fun fromUris(context: Context, uris: List<Uri>): Card = cardFromUris(context, uris)

    /**
     * The card for [uris]; those [refused] are left out, and the card says so ([withRefused]):
     * a share must not be silent about a file it was not allowed to take.
     */
    private fun cardFromUris(context: Context, uris: List<Uri?>, refused: (Uri) -> Boolean = { false }): Card {
        val distinct = uris.filterNotNull().filter(::isContentUri).distinct()
        // The cap first, so at most MAX_SHARE_ITEMS are checked and read.
        val (refusedUris, allowed) = acceptedUris(distinct).partition(refused)
        val reads = allowed.map { readUri(context, it) }
        val card = cardOf(
            reads.mapNotNull { (it as? Read.Ok)?.item },
            failedNames = reads.mapNotNull { it as? Read.Failed }.map { it.name },
            capped = distinct.size > MAX_SHARE_ITEMS,
        )
        return withRefused(card, refusedUris.size)
    }

    /**
     * Tells whether a `content:` URI is served by one of SeamShare's own providers: another app must
     * not get SeamShare to read its own private data into a card (a confused deputy). Each
     * authority is looked up once per returned function.
     */
    private fun ownDocuments(context: Context): (Uri) -> Boolean {
        val known = HashMap<String, Boolean>()
        return { uri -> servingAuthority(uri.authority)?.let { known.getOrPut(it) { isOwnAuthority(context, it) } } ?: false }
    }

    /**
     * What a share or the clipboard may not hand SeamShare: its own documents ([ownDocuments]),
     * and media files the sender may not read itself ([mediaUriAllowed]: [caller] says what
     * Android tells of the sender, if anything; media files SeamShare itself saved are refused
     * unless a full check says the sender can read them).
     */
    private fun refusedFromOutside(context: Context, caller: CallerAccess?): (Uri) -> Boolean {
        val own = ownDocuments(context)
        return { uri ->
            own(uri) || (
                isMediaStoreUri(uri.authority) &&
                    !mediaUriAllowed(caller?.canRead(uri), caller?.conclusive == true, { mediaOwner(context, uri) }, context.packageName)
                )
        }
    }

    /** The app that owns MediaStore item [uri]; SeamShare's own package when that cannot be told (refused). */
    private fun mediaOwner(context: Context, uri: Uri): String? =
        try {
            context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.OWNER_PACKAGE_NAME), null, null, null)?.use { c ->
                if (!c.moveToFirst()) return context.packageName
                val i = c.getColumnIndex(MediaStore.MediaColumns.OWNER_PACKAGE_NAME)
                if (i < 0 || c.isNull(i)) null else c.getString(i)
            } ?: context.packageName
        } catch (e: RuntimeException) { // SecurityException: it could not be read anyway
            context.packageName
        }

    private fun isOwnAuthority(context: Context, authority: String): Boolean =
        try {
            context.packageManager.resolveContentProvider(authority, 0)?.packageName == context.packageName
        } catch (e: RuntimeException) {
            true // cannot tell: refuse
        }

    /**
     * `ACTION_SEND` (a `content:` stream, else the text), `ACTION_SEND_MULTIPLE` (streams) and
     * `PROCESS_TEXT`; anything else is [Card.None]. SeamShare's own documents are refused, and so
     * are media files the sender may not read itself ([caller]: what Android says about the
     * sender, if anything; see [refusedFromOutside]). A refusal is said: [REFUSED_SHARE] when
     * nothing was taken, [SOME_REFUSED] under a card that keeps the rest.
     */
    fun fromShareIntent(context: Context, intent: Intent, caller: CallerAccess? = null): Card =
        try {
            val own = refusedFromOutside(context, caller)
            when (intent.action) {
                Intent.ACTION_SEND -> {
                    val stream = intent.uriExtra(Intent.EXTRA_STREAM)?.takeIf(::isContentUri)
                    if (stream != null) {
                        cardFromUris(context, listOf(stream), own).let { card ->
                            // A refused stream with a text: the text is shared instead, and the card says the file was not taken.
                            val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
                            if (card == Card.Unreadable(REFUSED_SHARE)) (cardForText(text) as? Card.Ready)?.copy(note = REFUSED_SHARE) ?: card
                            else card
                        }
                    } else {
                        cardForText(intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString())
                    }
                }
                Intent.ACTION_SEND_MULTIPLE -> cardFromUris(context, intent.uriListExtra(Intent.EXTRA_STREAM), own)
                Intent.ACTION_PROCESS_TEXT -> cardForText(intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString())
                else -> Card.None
            }
        } catch (e: RuntimeException) { // a malformed parcel or an extra of the wrong type
            Log.w(TAG, "ignoring an unreadable share: ${e.javaClass.simpleName}")
            Card.None
        }

    /** One document: its item, or that it could not be read (with its display name, if known). */
    private sealed interface Read {
        class Ok(val item: OutItem) : Read
        class Failed(val name: String?) : Read
    }

    /** Name, size and type of [uri]; [Read.Failed] if it cannot be queried, opened or copied. */
    private fun readUri(context: Context, uri: Uri): Read {
        val resolver = context.contentResolver
        var shownName: String? = null
        return try {
            val (rawName, size) = queryNameAndSize(resolver, uri) ?: return Read.Failed(null)
            shownName = rawName?.takeIf { it.isNotBlank() }
            val name = shownName ?: uri.lastPathSegment?.takeIf { it.isNotBlank() } ?: "file"
            val mime = mimeFor(resolver.getType(uri), name)
            val kind = kindForMime(mime)
            if (size != null) {
                resolver.openAssetFileDescriptor(uri, "r")?.close() ?: return Read.Failed(shownName) // can it be opened at all?
                Read.Ok(OutItem(ItemMeta(kind, name, size, mime), ItemBody.Stream(UriSource(resolver, uri)), null, uri.toString()))
            } else {
                val copy = OutgoingCache.copy(context, resolver, uri) ?: return Read.Failed(shownName)
                Read.Ok(OutItem(ItemMeta(kind, name, copy.length(), mime), ItemBody.Stream(CachedFile(copy)), null, uri.toString()))
            }
        } catch (e: Exception) { // SecurityException, FileNotFoundException, IllegalArgumentException, …
            // Only the type: messages often name the document, which may come from the clipboard.
            Log.w(TAG, "skipping a document that cannot be read: ${e.javaClass.simpleName}")
            Read.Failed(shownName)
        }
    }

    /** Display name (may be null) and size (null when unknown); null when the query fails. */
    private fun queryNameAndSize(resolver: ContentResolver, uri: Uri): Pair<String?, Long?>? =
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (!c.moveToFirst()) return null
            val n = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            val s = c.getColumnIndex(OpenableColumns.SIZE)
            val name = if (n >= 0 && !c.isNull(n)) c.getString(n) else null
            val size = if (s >= 0 && !c.isNull(s)) c.getLong(s).takeIf { it >= 0 } else null
            name to size
        }

    private fun Intent.uriExtra(key: String): Uri? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) getParcelableExtra(key, Uri::class.java)
        else @Suppress("DEPRECATION") (getParcelableExtra<android.os.Parcelable>(key) as? Uri)

    private fun Intent.uriListExtra(key: String): List<Uri> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) getParcelableArrayListExtra(key, Uri::class.java).orEmpty().filterNotNull()
        else @Suppress("DEPRECATION") getParcelableArrayListExtra<android.os.Parcelable>(key).orEmpty().filterIsInstance<Uri>()

    private const val TAG = "SeamStage"
}

/**
 * What Android says about the app that launched the Stage (see [dev.seamshare.stage.StageActivity]):
 * [canRead] is whether it could read a URI itself (null when that cannot be told). [conclusive]
 * only for Android 15+'s full check (`ComponentCaller.checkContentUriPermission`); Android 14's
 * `Context.checkUriPermission` by uid is shallow (it may say yes for any MediaStore item), so a
 * "yes" from it does not settle anything.
 */
class CallerAccess(val conclusive: Boolean, private val check: (Uri) -> Boolean?) {
    fun canRead(uri: Uri): Boolean? = check(uri)
}

/** Whether [authority] (as in a `content:` URI) is MediaStore's, `userId@` prefix or not. */
internal fun isMediaStoreUri(authority: String?): Boolean = servingAuthority(authority) == MediaStore.AUTHORITY

/**
 * Whether a MediaStore URI handed over by a share or the clipboard may be read (a confused
 * deputy otherwise: an app with no access to a photo could have SeamShare, which owns the files
 * it received, read it out). The sender's access ([callerCanRead], when Android tells) only ever
 * tightens: a "no" refuses; a "yes" lets the file through only from a [conclusive] check.
 * Otherwise a file owned by SeamShare itself ([ownerPackage] == [ownPackage]) is refused and any
 * other is read (SeamShare can read it only with a grant from the sender).
 */
internal fun mediaUriAllowed(callerCanRead: Boolean?, conclusive: Boolean, ownerPackage: () -> String?, ownPackage: String): Boolean =
    when {
        callerCanRead == false -> false
        callerCanRead == true && conclusive -> true
        else -> ownerPackage() != ownPackage
    }

/** Said when a share's file may not be taken (SeamShare's own, or one the sender may not read). */
const val REFUSED_SHARE = "Can't take that file from another app — use + Files"

/** Said under a card when some of a share's files may not be taken. */
const val SOME_REFUSED = "Some files couldn't be added — use + Files"

/**
 * [card] after [refused] of its share's files were left out: nothing taken is [REFUSED_SHARE]
 * (in place of any other reason); a card that keeps the rest says [SOME_REFUSED] in its note.
 */
internal fun withRefused(card: Card, refused: Int): Card = when {
    refused <= 0 -> card
    card is Card.Ready -> card.copy(note = listOfNotNull(card.note, SOME_REFUSED).joinToString("\n"))
    else -> Card.Unreadable(REFUSED_SHARE)
}

/** Most items one card takes from a share or a pick. */
const val MAX_SHARE_ITEMS = 100

/** Largest copy of a document of unknown size. */
const val MAX_COPY_BYTES = 4L shl 30

/** A copy stops before it would leave less free space than this. */
const val MIN_FREE_BYTES = 500L shl 20

/** Free space is checked again after every this many copied bytes. */
private const val ROOM_CHECK_BYTES = 8L shl 20

/** Only `content:` URIs are read; `file:` and everything else is refused. */
internal fun isContentUri(uri: Uri?): Boolean = uri?.scheme?.lowercase() == ContentResolver.SCHEME_CONTENT

/**
 * The provider authority a `content:` URI is really served by: a `userId@` prefix (as in
 * `content://0@authority/…`) is dropped, as ContentResolver drops it. Null without an authority.
 */
internal fun servingAuthority(authority: String?): String? =
    authority?.substringAfterLast('@')?.takeIf { it.isNotEmpty() }

/** The content URIs of [uris], each once, at most [MAX_SHARE_ITEMS]. */
internal fun acceptedUris(uris: List<Uri?>): List<Uri> =
    uris.asSequence().filterNotNull().filter(::isContentUri).distinct().take(MAX_SHARE_ITEMS).toList()

internal fun kindForMime(mime: String): Kind = when {
    mime.startsWith("image/") -> Kind.IMAGE
    mime.startsWith("video/") -> Kind.VIDEO
    else -> Kind.FILE
}

/** The provider's type, else a guess from [name]'s extension, else `application/octet-stream`. */
internal fun mimeFor(declared: String?, name: String, guess: (String) -> String? = ::mimeFromExtension): String {
    declared?.trim()?.lowercase()?.takeIf { '/' in it && '*' !in it }?.let { return it }
    val ext = name.substringAfterLast('.', "").lowercase()
    return ext.takeIf { it.isNotEmpty() }?.let(guess) ?: "application/octet-stream"
}

private fun mimeFromExtension(ext: String): String? = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)

/** Clipboard or shared text: a text, a link named after its host, or `clipboard.txt` when too big; empty gives [Card.None]. */
internal fun cardForText(s: String?): Card {
    val item = when (val c = classifyClipboardText(s)) {
        ClipClass.Empty -> return Card.None
        is ClipClass.Text -> textItem(Kind.TEXT, "Text", c.s)
        is ClipClass.Link -> textItem(Kind.LINK, Uri.parse(c.s).host?.takeIf { it.isNotBlank() } ?: "Link", c.s)
        is ClipClass.AsFile -> {
            val bytes = c.s.toByteArray(Charsets.UTF_8)
            OutItem(ItemMeta(Kind.FILE, "clipboard.txt", bytes.size.toLong(), "text/plain"), ItemBody.Stream { bytes.inputStream() }, null, null)
        }
    }
    return cardOf(listOf(item))
}

private fun textItem(kind: Kind, name: String, text: String) =
    OutItem(ItemMeta(kind, name, text.toByteArray(Charsets.UTF_8).size.toLong(), "text/plain"), ItemBody.Text(text), text, null)

/** Longest text shown on a card, in chars. */
private const val MAX_LABEL = 300

/**
 * The card for [items]: its label, a thumbnail for a single image, and a note about documents
 * that could not be read ([failedNames], each null when its name is not known) or were left out
 * past [MAX_SHARE_ITEMS] ([capped]). Without items: [Card.Unreadable] if something failed, else [Card.None].
 */
internal fun cardOf(items: List<OutItem>, failedNames: List<String?> = emptyList(), capped: Boolean = false): Card {
    val unread = couldNotRead(failedNames)
    if (items.isEmpty()) return unread?.let(Card::Unreadable) ?: Card.None
    val note = listOfNotNull(unread, CAPPED_NOTE.takeIf { capped }).joinToString("\n").ifEmpty { null }
    val one = items.singleOrNull()
    val label = when {
        one == null -> "${items.size} items"
        one.text != null -> one.text.take(MAX_LABEL)
        else -> sanitizeFileName(one.meta.name)
    }
    val thumbnail = one?.takeIf { it.meta.kind == Kind.IMAGE }?.uri?.let(Uri::parse)
    return Card.Ready(items, label, thumbnail, note)
}

internal const val CAPPED_NOTE = "Only the first $MAX_SHARE_ITEMS were added"

/** `Couldn't read <name>` for one document, `Couldn't read that file` without a name, a count for more. */
internal fun couldNotRead(names: List<String?>): String? = when (names.size) {
    0 -> null
    1 -> names[0]?.takeIf { it.isNotBlank() }?.let { "Couldn't read ${sanitizeFileName(it)}" } ?: "Couldn't read that file"
    else -> "Couldn't read ${names.size} files"
}

/**
 * A shared document's bytes. [prepare] opens it ahead of the send, while the read grant still
 * holds (it ends with the Stage's task); the open descriptor keeps working afterwards. [invoke]
 * hands the prepared descriptor over (or opens one now); [release] closes one never handed over.
 */
internal class UriSource(private val resolver: ContentResolver, val uri: Uri) : () -> InputStream {
    private var prepared: InputStream? = null

    @Synchronized
    fun prepare() {
        if (prepared == null) prepared = open()
    }

    @Synchronized
    override fun invoke(): InputStream = (prepared ?: open()).also { prepared = null }

    @Synchronized
    fun release() {
        try {
            prepared?.close()
        } catch (_: IOException) {
        }
        prepared = null
    }

    private fun open(): InputStream {
        val afd = resolver.openAssetFileDescriptor(uri, "r") ?: throw FileNotFoundException("no descriptor")
        return try {
            afd.createInputStream() // closes the descriptor when closed
        } catch (e: IOException) {
            afd.close()
            throw e
        }
    }
}

/** A copy in [OutgoingCache] of a document whose size its provider did not say. */
internal class CachedFile(val file: File) : () -> InputStream {
    override fun invoke(): InputStream = FileInputStream(file)
}

/**
 * `cacheDir/outgoing/`: copies of documents of unknown size, made while the read grant holds.
 * Files made in this process stay until [release]; [sweep] deletes every other file there.
 */
internal object OutgoingCache {
    private val live: MutableSet<File> = Collections.synchronizedSet(HashSet())

    /** Free bytes in a folder; replaced in tests, which must not depend on the machine's free disk. */
    @Volatile internal var freeSpace: (File) -> Long = File::getUsableSpace

    private fun dir(context: Context) = File(context.cacheDir, "outgoing")

    /**
     * Copies [uri] into a new cache file; null (and nothing left behind) if it cannot be read, is
     * bigger than [MAX_COPY_BYTES], would leave less than [MIN_FREE_BYTES] free, or the load was
     * cancelled (the thread is interrupted, or the [StreamCloser] of this thread closed the stream).
     */
    fun copy(context: Context, resolver: ContentResolver, uri: Uri): File? =
        copyFrom(context, { resolver.openInputStream(uri) })

    /** [copy] from any stream, with the limits and the free-space reading as parameters (for tests). */
    internal fun copyFrom(
        context: Context,
        open: () -> InputStream?,
        maxBytes: Long = MAX_COPY_BYTES,
        minFreeBytes: Long = MIN_FREE_BYTES,
        usableSpace: (File) -> Long = freeSpace,
    ): File? {
        val dir = dir(context).apply { mkdirs() }
        val file = File(dir, UUID.randomUUID().toString())
        live += file
        val closer = StreamCloser.current.get()
        return try {
            val input = open() ?: throw FileNotFoundException("no stream")
            // Cancelling the load closes the stream: that wakes a read blocked on a pipe or a stalled provider.
            closer?.register(input)
            try {
                input.use { src -> file.outputStream().use { copyBounded(src, it, maxBytes) { usableSpace(dir) - minFreeBytes } } }
            } finally {
                closer?.unregister(input)
            }
            file
        } catch (e: IOException) {
            Log.w("SeamStage", "cannot copy a document: ${e.javaClass.simpleName}")
            release(file)
            null
        } catch (e: RuntimeException) {
            release(file)
            throw e
        }
    }

    fun release(file: File) {
        file.delete()
        live -= file
    }

    /** Deletes cache files not in use by this process. Disk I/O: call it off the main thread. */
    fun sweep(context: Context) {
        dir(context).listFiles()?.forEach { f -> if (f !in live) f.delete() }
    }
}

/**
 * Closes the streams a card load is reading when the load is cancelled: interrupting the thread
 * does not wake a read that is blocked. [current] is the closer of the load running on this
 * thread (set by [use]); copies register their source with it. Thread-safe.
 */
internal class StreamCloser {
    private val open = HashSet<Closeable>()
    private var cancelled = false

    /** Closes [c] at once if already cancelled. */
    fun register(c: Closeable) {
        val now = synchronized(this) { if (cancelled) true else { open += c; false } }
        if (now) closeQuietly(c)
    }

    @Synchronized
    fun unregister(c: Closeable) {
        open -= c
    }

    /** Closes every registered stream, and any registered later. */
    fun cancel() {
        val all = synchronized(this) {
            cancelled = true
            open.toList().also { open.clear() }
        }
        all.forEach(::closeQuietly)
    }

    /** Runs [block] with this closer as the thread's [current]. */
    fun <T> use(block: () -> T): T {
        current.set(this)
        try {
            return block()
        } finally {
            current.remove()
        }
    }

    private fun closeQuietly(c: Closeable) {
        try {
            c.close()
        } catch (_: IOException) {
        }
    }

    companion object {
        val current = ThreadLocal<StreamCloser?>()
    }
}

/** A copy was refused: it would be too big or fill the disk. */
internal class CopyTooBigException : IOException("the document is too big to copy")

/**
 * Copies [src] to [out] in chunks. Throws [CopyTooBigException] before writing past [maxBytes] or
 * past what [room] (free bytes beyond the reserve; read at the start and every few MiB) allows,
 * and [InterruptedIOException] once the thread is interrupted. Returns the bytes copied.
 */
internal fun copyBounded(src: InputStream, out: OutputStream, maxBytes: Long, room: () -> Long): Long {
    val buffer = ByteArray(64 * 1024)
    var total = 0L
    var allowed = minOf(maxBytes, room())
    var nextCheck = ROOM_CHECK_BYTES
    while (true) {
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException("cancelled")
        val n = src.read(buffer)
        if (n < 0) return total
        if (total + n > allowed) throw CopyTooBigException()
        out.write(buffer, 0, n)
        total += n
        if (total >= nextCheck) {
            allowed = minOf(maxBytes, total + room())
            nextCheck = total + ROOM_CHECK_BYTES
        }
    }
}

/** Closes what [items] hold open and deletes their cache files (tool results too). Safe to call more than once. */
internal fun releaseItems(items: List<OutItem>) {
    for (item in items) {
        when (val open = (item.body as? ItemBody.Stream)?.open) {
            is UriSource -> open.release()
            is CachedFile -> OutgoingCache.release(open.file)
            is ToolFile -> ToolOutputs.release(open.file)
        }
    }
}
