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
 * Received text made safe to SHOW (never to copy: the clipboard gets the original). Direction
 * overrides, embeddings and isolates (U+202A–U+202E, U+2066–U+2069), control characters and
 * lone surrogates are removed; the direction marks Hebrew and Arabic text needs (LRM, RLM, ALM)
 * are kept. Line breaks: with [keepLines], `\n` and tabs stay and line or paragraph separators
 * become `\n`; without it, each becomes a space, so words do not run together. Nothing is cut.
 */
fun displayText(raw: String, keepLines: Boolean = false): String {
    val out = StringBuilder(raw.length)
    var i = 0
    while (i < raw.length) {
        val cp = raw.codePointAt(i)
        i += Character.charCount(cp)
        when {
            cp == '\n'.code || cp == '\t'.code -> out.appendCodePoint(if (keepLines) cp else ' '.code)
            cp == 0x2028 || cp == 0x2029 -> out.append(if (keepLines) '\n' else ' ')
            cp == '\r'.code -> if (!keepLines) out.append(' ') // a `\r\n` keeps its `\n`
            isDirectionOverride(cp) || Character.isISOControl(cp) || isLoneSurrogate(cp) -> Unit
            else -> out.appendCodePoint(cp)
        }
    }
    return out.toString()
}

/**
 * A link's host as shown: always its END, which says where the link really goes. A non-ASCII
 * (IDN) host is shown in its ASCII `xn--` form, so a look-alike letter cannot pass for another;
 * a non-ASCII host that IDNA maps to plain ASCII instead (`ß` → `ss`) is shown as it came, its
 * non-ASCII characters replaced, so the mapped name is never shown for it. Anything outside
 * printable ASCII becomes U+FFFD. Longer than [MAX_DISPLAY_HOST]: cut from the left at a label
 * boundary where there is one, `…attacker.net`.
 */
fun displayHost(host: String): String {
    // Label by label, so a host with one `xn--` label cannot carry another label's mapped form.
    val shown = host.split('.', '。', '．', '｡').joinToString(".") { label ->
        val ascii = try {
            IDN.toASCII(label, IDN.ALLOW_UNASSIGNED)
        } catch (_: IllegalArgumentException) { // a label too long, or not a valid IDN
            label
        }
        val mapped = label.any { it.code >= 0x80 } && !ascii.startsWith("xn--", ignoreCase = true)
        if (mapped) label else ascii
    }
    val safe = buildString(shown.length) {
        shown.codePoints().forEach { cp -> append(if (cp in 0x21..0x7E) cp.toChar() else REPLACEMENT.toChar()) }
    }
    if (safe.length <= MAX_DISPLAY_HOST) return safe
    val tail = safe.takeLast(MAX_DISPLAY_HOST - 1)
    val label = tail.indexOf('.')
    return "…" + if (label in 0 until tail.length - 1) tail.substring(label + 1) else tail
}

private const val REPLACEMENT = 0xFFFD

private fun isDirectionOverride(cp: Int): Boolean =
    cp in 0x202A..0x202E || // LRE, RLE, PDF, LRO, RLO
        cp in 0x2066..0x2069 // LRI, RLI, FSI, PDI

private fun isLoneSurrogate(cp: Int): Boolean = Character.getType(cp) == Character.SURROGATE.toInt()

private fun isUnsafe(cp: Int): Boolean =
    Character.isISOControl(cp) ||
        cp == 0x061C || cp == 0x200E || cp == 0x200F || // ALM, LRM, RLM
        cp in 0x202A..0x202E || // LRE, RLE, PDF, LRO, RLO
        cp in 0x2066..0x2069 || // LRI, RLI, FSI, PDI
        cp == 0x2028 || cp == 0x2029 || // line and paragraph separators
        Character.getType(cp) == Character.SURROGATE.toInt() // a lone surrogate
