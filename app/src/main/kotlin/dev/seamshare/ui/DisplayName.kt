package dev.seamshare.ui

import java.net.IDN

/** Longest name shown for another device, in code points. */
const val MAX_DISPLAY_NAME = 64

/** Longest host shown for a link, in chars. */
const val MAX_DISPLAY_HOST = 64

/**
 * A device name from another phone, made safe to show in the UI or a notification. Peer names are
 * untrusted: control characters, line and paragraph separators and bidirectional-override
 * characters become U+FFFD, the result is cut to [MAX_DISPLAY_NAME] code points (the last one an
 * ellipsis when cut), and a blank name shows as `Unknown device`. Use this for every peer or
 * nearby-device name that is displayed.
 */
fun displayName(raw: String): String {
    val out = StringBuilder()
    var count = 0
    var i = 0
    while (i < raw.length) {
        val cp = raw.codePointAt(i)
        i += Character.charCount(cp)
        if (count == MAX_DISPLAY_NAME - 1 && i < raw.length) {
            out.append('…')
            count++
            break
        }
        out.appendCodePoint(if (isUnsafe(cp)) REPLACEMENT else cp)
        count++
    }
    return out.toString().ifBlank { "Unknown device" }
}

/**
 * Received text made safe to SHOW (never to copy: the clipboard gets the original): control,
 * separator and bidirectional-override characters become U+FFFD, as in [displayName], except
 * newlines and tabs when [keepLines]. Nothing is cut.
 */
fun displayText(raw: String, keepLines: Boolean = false): String {
    val out = StringBuilder(raw.length)
    var i = 0
    while (i < raw.length) {
        val cp = raw.codePointAt(i)
        i += Character.charCount(cp)
        val kept = keepLines && (cp == '\n'.code || cp == '\t'.code)
        out.appendCodePoint(if (!kept && isUnsafe(cp)) REPLACEMENT else cp)
    }
    return out.toString()
}

/**
 * A link's host as shown: always its END, which says where the link really goes. A non-ASCII
 * (IDN) host is shown in its ASCII `xn--` form, so a look-alike letter cannot pass for another;
 * anything outside printable ASCII left after that becomes U+FFFD. Longer than
 * [MAX_DISPLAY_HOST]: cut from the left, `…login.attacker.net`.
 */
fun displayHost(host: String): String {
    val ascii = try {
        IDN.toASCII(host, IDN.ALLOW_UNASSIGNED)
    } catch (_: IllegalArgumentException) { // a label too long, or not a valid IDN
        host
    }
    val safe = buildString(ascii.length) {
        ascii.codePoints().forEach { cp -> append(if (cp in 0x21..0x7E) cp.toChar() else REPLACEMENT.toChar()) }
    }
    return if (safe.length <= MAX_DISPLAY_HOST) safe else "…" + safe.takeLast(MAX_DISPLAY_HOST - 1)
}

private const val REPLACEMENT = 0xFFFD

private fun isUnsafe(cp: Int): Boolean =
    Character.isISOControl(cp) ||
        cp == 0x061C || cp == 0x200E || cp == 0x200F || // ALM, LRM, RLM
        cp in 0x202A..0x202E || // LRE, RLE, PDF, LRO, RLO
        cp in 0x2066..0x2069 || // LRI, RLI, FSI, PDI
        cp == 0x2028 || cp == 0x2029 || // line and paragraph separators
        Character.getType(cp) == Character.SURROGATE.toInt() // a lone surrogate
