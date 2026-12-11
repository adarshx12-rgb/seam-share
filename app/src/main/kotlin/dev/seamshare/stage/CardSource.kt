package dev.seamshare.stage

import android.content.ClipboardManager
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.util.Log
import android.webkit.MimeTypeMap
import dev.seamshare.core.ClipClass
import dev.seamshare.core.ItemBody
import dev.seamshare.core.ItemMeta
import dev.seamshare.core.Kind
import dev.seamshare.core.classifyClipboardText
import dev.seamshare.core.sanitizeFileName
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.util.Collections
import java.util.UUID

/** One item to send. [text] (texts and links) and [uri] (files) go into the Shelf row. */
data class OutItem(val meta: ItemMeta, val body: ItemBody, val text: String?, val uri: String?)

/** What the Stage would send. [label] is shown on the card; [thumbnail] is set for a single image. */
sealed interface Card {
    object None : Card
    data class Ready(val items: List<OutItem>, val label: String, val thumbnail: Uri?) : Card
}

/**
 * Builds cards from the clipboard, picked documents and share intents. Every function does I/O
 * (binder calls, content queries, possibly a copy): call them off the main thread. Intents and
 * URIs come from other apps and are treated as untrusted: only `content:` URIs are read, one that
 * cannot be queried or opened is skipped, and never more than [MAX_SHARE_ITEMS] are taken.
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
        val mime = try {
            context.contentResolver.getType(uri)
        } catch (e: RuntimeException) {
            null
        }
        if (mime?.startsWith("image/") != true) return Card.None
        return fromUris(context, listOf(uri))
    }

    /** Picked or shared documents; any that cannot be read are left out. */
    fun fromUris(context: Context, uris: List<Uri>): Card {
        val items = acceptedUris(uris).mapNotNull { readUri(context, it) }
        return cardOf(items)
    }

    /** `ACTION_SEND` (text or stream), `ACTION_SEND_MULTIPLE` (streams) and `PROCESS_TEXT`; anything else is [Card.None]. */
    fun fromShareIntent(context: Context, intent: Intent): Card =
        try {
            when (intent.action) {
                Intent.ACTION_SEND -> {
                    val stream = intent.uriExtra(Intent.EXTRA_STREAM)
                    if (stream != null) fromUris(context, listOf(stream))
                    else cardForText(intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString())
                }
                Intent.ACTION_SEND_MULTIPLE -> fromUris(context, intent.uriListExtra(Intent.EXTRA_STREAM))
                Intent.ACTION_PROCESS_TEXT -> cardForText(intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString())
                else -> Card.None
            }
        } catch (e: RuntimeException) { // a malformed parcel or an extra of the wrong type
            Log.w(TAG, "ignoring an unreadable share: ${e.javaClass.simpleName}")
            Card.None
        }

    /** Name, size and type of [uri], or null if it cannot be queried or opened. */
    private fun readUri(context: Context, uri: Uri): OutItem? {
        val resolver = context.contentResolver
        return try {
            val (rawName, size) = queryNameAndSize(resolver, uri) ?: return null
            val name = rawName?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment?.takeIf { it.isNotBlank() } ?: "file"
            val mime = mimeFor(resolver.getType(uri), name)
            val kind = kindForMime(mime)
            if (size != null) {
                resolver.openAssetFileDescriptor(uri, "r")?.close() ?: return null // can it be opened at all?
                OutItem(ItemMeta(kind, name, size, mime), ItemBody.Stream(UriSource(resolver, uri)), null, uri.toString())
            } else {
                val copy = OutgoingCache.copy(context, resolver, uri) ?: return null
                OutItem(ItemMeta(kind, name, copy.length(), mime), ItemBody.Stream(CachedFile(copy)), null, uri.toString())
            }
        } catch (e: Exception) { // SecurityException, FileNotFoundException, IllegalArgumentException, …
            // Only the type: messages often name the document, which may come from the clipboard.
            Log.w(TAG, "skipping a document that cannot be read: ${e.javaClass.simpleName}")
            null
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

/** Most items one card takes from a share or a pick. */
const val MAX_SHARE_ITEMS = 100

/** Only `content:` URIs are read; `file:` and everything else is refused. */
internal fun isContentUri(uri: Uri?): Boolean = uri?.scheme?.lowercase() == ContentResolver.SCHEME_CONTENT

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

/** [Card.None] for no items; otherwise the card's label and, for a single image, its thumbnail. */
internal fun cardOf(items: List<OutItem>): Card {
    if (items.isEmpty()) return Card.None
    val one = items.singleOrNull()
    val label = when {
        one == null -> "${items.size} items"
        one.text != null -> one.text.take(MAX_LABEL)
        else -> sanitizeFileName(one.meta.name)
    }
    val thumbnail = one?.takeIf { it.meta.kind == Kind.IMAGE }?.uri?.let(Uri::parse)
    return Card.Ready(items, label, thumbnail)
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

    private fun dir(context: Context) = File(context.cacheDir, "outgoing")

    /** Copies [uri] into a new cache file; null (and nothing left behind) if it cannot be read. */
    fun copy(context: Context, resolver: ContentResolver, uri: Uri): File? {
        val dir = dir(context).apply { mkdirs() }
        val file = File(dir, UUID.randomUUID().toString())
        live += file
        return try {
            val input = resolver.openInputStream(uri) ?: throw FileNotFoundException("no stream")
            input.use { src -> file.outputStream().use { src.copyTo(it) } }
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

/** Closes what [items] hold open and deletes their cache files. Safe to call more than once. */
internal fun releaseItems(items: List<OutItem>) {
    for (item in items) {
        when (val open = (item.body as? ItemBody.Stream)?.open) {
            is UriSource -> open.release()
            is CachedFile -> OutgoingCache.release(open.file)
        }
    }
}
