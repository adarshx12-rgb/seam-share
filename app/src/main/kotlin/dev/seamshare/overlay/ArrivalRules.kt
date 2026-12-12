package dev.seamshare.overlay

import android.os.Handler
import dev.seamshare.core.Kind
import dev.seamshare.data.ShelfItem
import dev.seamshare.inbox.webUriOf
import dev.seamshare.ui.displayHost
import dev.seamshare.ui.displayName
import dev.seamshare.ui.displayText
import java.util.Locale

/** How long the arrival card stays after the most recent arrival. */
internal const val ARRIVAL_LINGER_MS = 6_000L

/** A received text shows at most this many lines ... */
internal const val MAX_PREVIEW_LINES = 4

/** ... and at most this many chars. */
internal const val MAX_PREVIEW_CHARS = 500

/** How the card's main line is laid out. */
internal enum class ArrivalBody {
    /** A text's first lines (up to [MAX_PREVIEW_LINES]). */
    PREVIEW,

    /** A link's host: one bold line that always shows its end. */
    HOST,

    /** A file name: up to two lines, cut in the middle. */
    NAME,
}

/** What the arrival card shows for one item; see [arrivalCard]. The view renders this alone. */
internal data class ArrivalCard(
    /** `From <name>`. */
    val header: String,
    /** The text's first lines, the link's host, or the file name; made safe to show. */
    val body: String,
    val bodyStyle: ArrivalBody,
    /** The link's address, a file's size; null otherwise. One line. */
    val detail: String?,
    /** For text and links: `Copied` when the inbox put them on the clipboard, else [NOT_COPIED]. */
    val caption: String?,
    /** `Open` and `Copy` buttons (links). */
    val linkButtons: Boolean,
    /** What `Copy` puts on the clipboard: the link as received, trimmed (the address the card shows). */
    val copyText: String?,
    /** A thumbnail is loaded (images and videos). */
    val thumbnail: Boolean,
    /** A tap on the card opens the item (images, videos and files). */
    val opensOnTap: Boolean,
    /** Said once by accessibility services: `From <name>: <summary>`, the summary at most [MAX_ANNOUNCED_CHARS]. */
    val announcement: String,
)

/** The longest summary an accessibility service announces, in chars. */
internal const val MAX_ANNOUNCED_CHARS = 120

/** The card for [item]; [copied]: the inbox did put a text or link on the clipboard (see [arrivalCaption]). */
internal fun arrivalCard(item: ShelfItem, copied: Boolean = true): ArrivalCard {
    val header = "From ${displayName(item.peerName)}"
    fun announce(summary: String) = "$header: ${cutAt(summary, MAX_ANNOUNCED_CHARS)}"
    return when (item.kind) {
        Kind.TEXT -> {
            val preview = displayText(previewText(item.text.orEmpty()), keepLines = true)
            ArrivalCard(
                header, preview, ArrivalBody.PREVIEW, detail = null, caption = arrivalCaption(copied), linkButtons = false, copyText = null,
                thumbnail = false, opensOnTap = false, announcement = announce(preview),
            )
        }
        Kind.LINK -> {
            val link = item.text.orEmpty().trim()
            val url = displayText(previewText(link).replace('\n', ' '))
            val host = linkHost(link)
            ArrivalCard(
                header, host ?: url, if (host != null) ArrivalBody.HOST else ArrivalBody.PREVIEW, detail = url.takeIf { host != null },
                caption = arrivalCaption(copied), linkButtons = true, copyText = link, thumbnail = false, opensOnTap = false, announcement = announce(url),
            )
        }
        Kind.IMAGE, Kind.VIDEO -> ArrivalCard(
            header, item.name, ArrivalBody.NAME, detail = null, caption = null, linkButtons = false, copyText = null,
            thumbnail = true, opensOnTap = true, announcement = announce(item.name),
        )
        Kind.FILE -> ArrivalCard(
            header, item.name, ArrivalBody.NAME, detail = humanSize(item.size), caption = null, linkButtons = false, copyText = null,
            thumbnail = false, opensOnTap = true, announcement = announce(item.name),
        )
    }
}

internal const val COPIED = "Copied"

/** Said for a received text or link the clipboard did not take: it is still in the Shelf. */
const val NOT_COPIED = "Saved to Shelf — too large to copy"

/** What a received text or link says under it: `Copied` only when it really was put on the clipboard. */
fun arrivalCaption(copied: Boolean): String = if (copied) COPIED else NOT_COPIED
internal const val NO_APP = "No app can open this"

/** The first [MAX_PREVIEW_LINES] lines of [text], at most [MAX_PREVIEW_CHARS] chars (then `…`). */
internal fun previewText(text: String): String {
    val lines = text.take(MAX_PREVIEW_CHARS + 1).lineSequence().take(MAX_PREVIEW_LINES).joinToString("\n")
    if (lines.length <= MAX_PREVIEW_CHARS) return lines
    val end = if (Character.isHighSurrogate(lines[MAX_PREVIEW_CHARS - 1])) MAX_PREVIEW_CHARS - 1 else MAX_PREVIEW_CHARS
    return lines.substring(0, end) + "…"
}

/** [s] in at most [max] chars, the last an ellipsis when cut; never splits a surrogate pair. */
internal fun cutAt(s: String, max: Int): String {
    if (s.length <= max) return s
    val end = if (Character.isHighSurrogate(s[max - 2])) max - 2 else max - 1
    return s.substring(0, end) + "…"
}

/**
 * The host a link really goes to (after any `user@`), as [displayHost] shows it: its end kept,
 * an IDN host in `xn--` form; null unless the link is a web address, as only those are ever opened.
 */
internal fun linkHost(text: String?): String? = webUriOf(text)?.host?.let(::displayHost)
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

/** Where an arrival goes, decided again on the main thread at the moment it would show. */
internal enum class ArrivalRoute { OVERLAY, NOTIFICATION }

/**
 * The overlay only while someone looks at the phone ([away] false), the overlay permission is
 * still granted ([canOverlay]), and no pairing question is on screen ([promptOnScreen]: the
 * card must not cover it). Anything else gets the notification.
 */
internal fun arrivalRoute(away: Boolean, canOverlay: Boolean, promptOnScreen: Boolean): ArrivalRoute =
    if (!away && canOverlay && !promptOnScreen) ArrivalRoute.OVERLAY else ArrivalRoute.NOTIFICATION

/** How long the card stays: [ARRIVAL_LINGER_MS], or the user's accessibility timeout if longer. */
internal fun lingerMs(recommendedMs: Int): Long = maxOf(ARRIVAL_LINGER_MS, recommendedMs.toLong())

/** Runs [onExpire] [delayMs] after the most recent [restart] on [handler]'s thread; [cancel] stops it. */
internal class RestartingTimer(private val handler: Handler, var delayMs: Long, private val onExpire: () -> Unit) {
    private val fire = Runnable { onExpire() }

    fun restart() {
        handler.removeCallbacks(fire)
        handler.postDelayed(fire, delayMs)
    }

    fun cancel() {
        handler.removeCallbacks(fire)
    }
}
