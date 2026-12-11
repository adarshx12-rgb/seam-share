package dev.seamshare.stage

import dev.seamshare.core.Kind
import dev.seamshare.data.Direction
import dev.seamshare.data.ShelfItem
import dev.seamshare.data.ShelfState
import dev.seamshare.inbox.webUriOf
import dev.seamshare.overlay.cutAt
import dev.seamshare.overlay.humanSize
import dev.seamshare.overlay.linkHost
import dev.seamshare.ui.displayName
import dev.seamshare.ui.displayText
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Longest title a Shelf row shows, in chars. */
internal const val MAX_SHELF_TITLE = 80

/** Only this much of a text is looked at for its first line: texts may be a megabyte. */
private const val TITLE_SCAN_CHARS = 4_096

/**
 * What one Shelf row shows; see [shelfRow]. Everything from the row is already made safe to
 * show: peer names through [displayName], texts and names through [displayText].
 */
internal data class ShelfRow(
    /** `↑` sent, `↓` received. */
    val arrow: String,
    /** The arrow said aloud: `Sent` or `Received`. */
    val arrowLabel: String,
    /** The file name, or a text's or link's first line (at most [MAX_SHELF_TITLE] chars). */
    val title: String,
    /** A web link's real host, else null. */
    val host: String?,
    /** `to <name>` or `from <name>`. */
    val subtitle: String,
    /** Shown as `Failed` in red. */
    val failed: Boolean,
    /** A file's human-readable size, else null. */
    val size: String?,
    val tap: ShelfTap,
    /** `Send again` is in the row's menu. */
    val canResend: Boolean,
)

/** What a tap on a Shelf row does. */
internal sealed interface ShelfTap {
    /** Nothing (a failed item that cannot be copied or opened). */
    object Nothing : ShelfTap

    /** Copies [text] (the original, unsanitised) and says `Copied`; [offerOpen]: with an `Open` action. */
    data class Copy(val text: String, val offerOpen: Boolean) : ShelfTap

    /** Opens the file with [dev.seamshare.inbox.openIntentFor]. */
    object Open : ShelfTap
}

internal fun shelfRow(item: ShelfItem): ShelfRow {
    val sent = item.direction == Direction.SENT
    val textual = item.kind == Kind.TEXT || item.kind == Kind.LINK
    val title = if (textual) firstLine(item.text.orEmpty())?.let { cutAt(displayText(it), MAX_SHELF_TITLE) } else null
    return ShelfRow(
        arrow = if (sent) "↑" else "↓",
        arrowLabel = if (sent) "Sent" else "Received",
        title = title ?: cutAt(displayText(item.name), MAX_SHELF_TITLE),
        host = if (item.kind == Kind.LINK) linkHost(item.text) else null,
        subtitle = (if (sent) "to " else "from ") + displayName(item.peerName),
        failed = item.state == ShelfState.FAILED,
        size = if (textual) null else humanSize(item.size),
        tap = shelfTap(item),
        canResend = (item.state == ShelfState.OK || sent) && (!textual || item.text != null),
    )
}

/** The first line of [text] that is not blank, looked for in its first [TITLE_SCAN_CHARS] chars; null if none. */
private fun firstLine(text: String): String? =
    text.take(TITLE_SCAN_CHARS).lineSequence().firstOrNull { it.isNotBlank() }

/**
 * Text and links are copied (and a web link that arrived also opens); a failed one only when it
 * was sent, as a failed arrival has nothing to give. Files that arrived or went out open.
 */
internal fun shelfTap(item: ShelfItem): ShelfTap {
    val ok = item.state == ShelfState.OK
    return when (item.kind) {
        Kind.TEXT, Kind.LINK -> {
            val text = item.text
            if (text == null || !(ok || item.direction == Direction.SENT)) ShelfTap.Nothing
            else ShelfTap.Copy(text, offerOpen = item.kind == Kind.LINK && ok && webUriOf(text) != null)
        }
        Kind.IMAGE, Kind.VIDEO, Kind.FILE -> if (ok) ShelfTap.Open else ShelfTap.Nothing
    }
}

private const val MINUTE_MS = 60_000L
private const val HOUR_MS = 60 * MINUTE_MS
private const val DAY_MS = 24 * HOUR_MS

/**
 * When [atMs] was, against [nowMs]: `just now` under a minute (or up to a minute ahead, clocks
 * differ a little), `N min ago`, `N h ago` under a day, `yesterday` on the day before in [zone],
 * else a short date (with the year when it is not this year's). A time more than a minute ahead
 * (the clock was changed) shows its date too, never `just now`.
 */
internal fun relativeTime(atMs: Long, nowMs: Long, zone: ZoneId, locale: Locale): String {
    val ago = nowMs - atMs
    val day = Instant.ofEpochMilli(atMs).atZone(zone).toLocalDate()
    val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
    return when {
        ago < -MINUTE_MS -> shortDate(day, today, locale)
        ago < MINUTE_MS -> "just now"
        ago < HOUR_MS -> "${ago / MINUTE_MS} min ago"
        ago < DAY_MS -> "${ago / HOUR_MS} h ago"
        !day.isBefore(today) -> "${ago / HOUR_MS} h ago" // a 25-hour day (the clocks went back)
        day == today.minusDays(1) -> "yesterday"
        else -> shortDate(day, today, locale)
    }
}

/** `d MMM`, with the year when [day] is not in [today]'s year. */
private fun shortDate(day: LocalDate, today: LocalDate, locale: Locale): String =
    DateTimeFormatter.ofPattern(if (day.year == today.year) "d MMM" else "d MMM yyyy", locale).format(day)

/**
 * Whether the Shelf is open when the Stage is created: a restored Stage keeps what the user left
 * ([saved]), so `EXTRA_OPEN_SHELF` ([extra]) opens it once and a rotation never reopens it.
 */
internal fun shelfOpenOnCreate(extra: Boolean, saved: Boolean?): Boolean = saved ?: extra
