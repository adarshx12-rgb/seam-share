package dev.seamshare.ui

/** Longest name shown for another device, in code points. */
const val MAX_DISPLAY_NAME = 64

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

private const val REPLACEMENT = 0xFFFD

private fun isUnsafe(cp: Int): Boolean =
    Character.isISOControl(cp) ||
        cp == 0x061C || cp == 0x200E || cp == 0x200F || // ALM, LRM, RLM
        cp in 0x202A..0x202E || // LRE, RLE, PDF, LRO, RLO
        cp in 0x2066..0x2069 || // LRI, RLI, FSI, PDI
        cp == 0x2028 || cp == 0x2029 || // line and paragraph separators
        Character.getType(cp) == Character.SURROGATE.toInt() // a lone surrogate
