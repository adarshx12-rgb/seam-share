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
 * overrides, embeddings and isolates (U+202A–U+202E, U+2066–U+2069), invisible format characters
 * with no display role (U+200B, U+2060, U+FEFF, U+206A–U+206F), control characters and lone
 * surrogates are removed (ZWJ and ZWNJ stay: emoji and scripts need them); the direction marks Hebrew and Arabic text needs (LRM, RLM, ALM)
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
            isDirectionOverride(cp) || isInvisibleFormat(cp) || Character.isISOControl(cp) || isLoneSurrogate(cp) -> Unit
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
 * printable ASCII becomes U+FFFD. Longer than [MAX_DISPLAY_HOST]: cut from the left, at a label
 * boundary only if what stays is at least [MIN_LABELS_AFTER_CUT] labels or
 * [MIN_CHARS_AFTER_CUT] chars (`…b…b.secure.attacker.net`); otherwise inside the label, so the end
 * of a long label stays beside the suffix (`…tail-of-label.co.uk`, never just `…co.uk`).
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
    if (label in 0 until tail.length - 1) {
        val rest = tail.substring(label + 1)
        if (rest.count { it == '.' } + 1 >= MIN_LABELS_AFTER_CUT || rest.length >= MIN_CHARS_AFTER_CUT) return "…$rest"
    }
    return "…$tail"
}

/** A host cut at a label boundary keeps at least this many labels ... */
private const val MIN_LABELS_AFTER_CUT = 3

/** ... or at least this many chars; otherwise it is cut inside the label. */
private const val MIN_CHARS_AFTER_CUT = 24

private const val REPLACEMENT = 0xFFFD

private fun isDirectionOverride(cp: Int): Boolean =
    cp in 0x202A..0x202E || // LRE, RLE, PDF, LRO, RLO
        cp in 0x2066..0x2069 // LRI, RLI, FSI, PDI

/** Invisible format characters with no legitimate display role: ZWSP, WJ, BOM/ZWNBSP, U+206A–U+206F. */
private fun isInvisibleFormat(cp: Int): Boolean =
    cp == 0x200B || cp == 0x2060 || cp == 0xFEFF || cp in 0x206A..0x206F

private fun isLoneSurrogate(cp: Int): Boolean = Character.getType(cp) == Character.SURROGATE.toInt()

private fun isUnsafe(cp: Int): Boolean =
    Character.isISOControl(cp) ||
        cp == 0x061C || cp == 0x200E || cp == 0x200F || // ALM, LRM, RLM
        cp in 0x202A..0x202E || // LRE, RLE, PDF, LRO, RLO
        cp in 0x2066..0x2069 || // LRI, RLI, FSI, PDI
        cp == 0x2028 || cp == 0x2029 || // line and paragraph separators
        Character.getType(cp) == Character.SURROGATE.toInt() // a lone surrogate
