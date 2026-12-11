package dev.seamshare.overlay

import android.os.Handler
import dev.seamshare.core.Kind
import dev.seamshare.data.ShelfItem
import dev.seamshare.inbox.webUriOf
import dev.seamshare.ui.displayName
import java.util.Locale

/** How long the arrival card stays after the most recent arrival. */
internal const val ARRIVAL_LINGER_MS = 6_000L

/** A received text shows at most this many lines ... */
internal const val MAX_PREVIEW_LINES = 4

/** ... and at most this many chars. */
internal const val MAX_PREVIEW_CHARS = 500

/** What the arrival card shows for one item; see [arrivalCard]. */
internal data class ArrivalCard(
    /** `From <name>`. */
    val header: String,
    /** The text's first lines, the link's host, or the file name. */
    val body: String,
    /** The link's address, a file's size; null otherwise. */
    val detail: String?,
    /** `Copied` for text and links (the inbox put them on the clipboard). */
    val caption: String?,
    /** `Open` and `Copy` buttons (links). */
    val linkButtons: Boolean,
    /** A thumbnail is loaded (images and videos). */
    val thumbnail: Boolean,
    /** A tap on the card opens the item (images, videos and files). */
    val opensOnTap: Boolean,
    /** Said once by accessibility services: `From <name>: <summary>`. */
    val announcement: String,
)

internal fun arrivalCard(item: ShelfItem): ArrivalCard {
    val from = displayName(item.peerName)
    val header = "From $from"
    return when (item.kind) {
        Kind.TEXT -> {
            val preview = previewText(item.text.orEmpty())
            ArrivalCard(header, preview, null, COPIED, false, false, false, "$header: $preview")
        }
        Kind.LINK -> {
            val url = previewText(item.text.orEmpty().trim()).replace('\n', ' ')
            val host = linkHost(item.text)
            ArrivalCard(header, host ?: url, url.takeIf { host != null }, COPIED, true, false, false, "$header: $url")
        }
        Kind.IMAGE, Kind.VIDEO ->
            ArrivalCard(header, item.name, null, null, false, true, true, "$header: ${item.name}")
        Kind.FILE ->
            ArrivalCard(header, item.name, humanSize(item.size), null, false, false, true, "$header: ${item.name}")
    }
}

internal const val COPIED = "Copied"
internal const val NO_APP = "No app can open this"

/** The first [MAX_PREVIEW_LINES] lines of [text], at most [MAX_PREVIEW_CHARS] chars (then `…`). */
internal fun previewText(text: String): String {
    val lines = text.take(MAX_PREVIEW_CHARS + 1).lineSequence().take(MAX_PREVIEW_LINES).joinToString("\n")
    if (lines.length <= MAX_PREVIEW_CHARS) return lines
    val end = if (Character.isHighSurrogate(lines[MAX_PREVIEW_CHARS - 1])) MAX_PREVIEW_CHARS - 1 else MAX_PREVIEW_CHARS
    return lines.substring(0, end) + "…"
}

/**
 * The host a link really goes to (after any `user@`), made safe to show; null unless the link is
 * a web address, as only those are ever opened.
 */
internal fun linkHost(text: String?): String? = webUriOf(text)?.host?.let(::displayName)

/** Bytes in binary units with one decimal (`2.0 MB`); below 1 KB in bytes (`512 B`). */
internal fun humanSize(bytes: Long): String {
    val b = bytes.coerceAtLeast(0)
    if (b < 1024) return "$b B"
    var value = b / 1024.0
    var unit = 0
    while (value >= 1024 && unit < SIZE_UNITS.lastIndex) {
        value /= 1024
        unit++
    }
    // 1023.96 KB would print as 1024.0 KB: that is 1.0 MB.
    if (Math.round(value * 10) >= 10_240 && unit < SIZE_UNITS.lastIndex) {
        value /= 1024
        unit++
    }
    return String.format(Locale.ROOT, "%.1f %s", value, SIZE_UNITS[unit])
}

private val SIZE_UNITS = listOf("KB", "MB", "GB", "TB", "PB", "EB")

/** The count badge of a stack: `N items` from two items on, none for one. */
internal fun stackBadge(count: Int): String? = if (count >= 2) "$count items" else null

/** Items shown since the card appeared; the card becomes a stack from the second on. */
internal class ArrivalStack {
    var count = 0
        private set

    /** One more arrival; returns the new count. */
    fun push(): Int = ++count

    /** The card left: the next arrival starts a new card. */
    fun clear() {
        count = 0
    }
}

/**
 * Decides where one arrival goes: while someone looks at the phone ([away] false) the overlay
 * tries to show it; when the phone is away or the overlay cannot show it, [notify] posts it.
 */
internal suspend fun deliverArrival(away: () -> Boolean, showOverlay: suspend () -> Boolean, notify: () -> Unit) {
    if (!away() && showOverlay()) return
    notify()
}

/** Runs [onExpire] [delayMs] after the most recent [restart] on [handler]'s thread; [cancel] stops it. */
internal class RestartingTimer(private val handler: Handler, private val delayMs: Long, private val onExpire: () -> Unit) {
    private val fire = Runnable { onExpire() }

    fun restart() {
        handler.removeCallbacks(fire)
        handler.postDelayed(fire, delayMs)
    }

    fun cancel() {
        handler.removeCallbacks(fire)
    }
}
