package dev.seamshare.core

/** Largest clipboard text, in UTF-8 bytes, sent as text; anything larger is sent as a file. */
const val MAX_TEXT_BYTES = 1_048_576

private const val MAX_FILE_NAME_CHARS = 120

/** Well under the 255-byte NAME_MAX of ext4/f2fs, leaving room for a collision suffix. */
private const val MAX_FILE_NAME_BYTES = 200L

private const val FALLBACK_FILE_NAME = "file"
private val LINK = Regex("^https?://\\S+$", RegexOption.IGNORE_CASE)

sealed interface ClipClass {
    data object Empty : ClipClass
    /** [s] is the original, untrimmed text. */
    data class Text(val s: String) : ClipClass
    /** [s] is the trimmed URL. */
    data class Link(val s: String) : ClipClass
    data class AsFile(val s: String) : ClipClass
}

fun classifyClipboardText(s: String?): ClipClass {
    if (s.isNullOrBlank()) return ClipClass.Empty
    // UTF-8 is never shorter than the UTF-16 length, so the cheap check settles most big texts.
    if (s.length > MAX_TEXT_BYTES || utf8Length(s) > MAX_TEXT_BYTES) return ClipClass.AsFile(s)
    val trimmed = s.trim()
    if (trimmed.none { it.isWhitespace() } && LINK.matches(trimmed)) return ClipClass.Link(trimmed)
    return ClipClass.Text(s)
}

/**
 * Makes a peer-supplied name safe to use as a single file name: drops any directory part,
 * replaces unsafe characters with `_` (Unicode letters and digits are kept), strips leading
 * dots and caps the length at 120 characters and 200 UTF-8 bytes, keeping the extension.
 */
fun sanitizeFileName(raw: String): String {
    val base = raw.substringAfterLast('/').substringAfterLast('\\')
    val cleaned = buildString {
        base.codePoints().forEach { cp ->
            if (isAllowedFileNameChar(cp)) appendCodePoint(cp) else append('_')
        }
    }.trimStart('.')
    if (cleaned.isBlank()) return FALLBACK_FILE_NAME
    return capLength(cleaned)
}

private fun isAllowedFileNameChar(cp: Int): Boolean =
    if (cp < 0x80) {
        cp.toChar().let { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it in "._ ()-" }
    } else {
        Character.isLetterOrDigit(cp)
    }

/**
 * Caps [name] (non-empty, not starting with a dot) at [MAX_FILE_NAME_CHARS] characters and
 * [MAX_FILE_NAME_BYTES] UTF-8 bytes. The extension is kept when at least one code point of the
 * base name still fits beside it; otherwise the whole name is cut, so the result never starts
 * with a dot and an over-long extension is truncated.
 */
private fun capLength(name: String): String {
    if (fits(name, MAX_FILE_NAME_CHARS, MAX_FILE_NAME_BYTES)) return name
    val dot = name.lastIndexOf('.')
    if (dot > 0) {
        val ext = name.substring(dot)
        val base = longestPrefix(
            name.substring(0, dot),
            MAX_FILE_NAME_CHARS - ext.length,
            MAX_FILE_NAME_BYTES - utf8Length(ext),
        )
        if (base.isNotEmpty()) return base + ext
    }
    return longestPrefix(name, MAX_FILE_NAME_CHARS, MAX_FILE_NAME_BYTES)
}

/**
 * [base] cut by whole code points so that `base + tail` stays within the file-name limits; [tail]
 * (a suffix and/or extension) is kept whole when it fits. If [tail] alone is over the limits,
 * the result is [tail]'s longest prefix within them (no part of [base]). Never over the limits.
 */
internal fun fitWithTail(base: String, tail: String): String {
    if (!fits(tail, MAX_FILE_NAME_CHARS, MAX_FILE_NAME_BYTES)) return longestPrefix(tail, MAX_FILE_NAME_CHARS, MAX_FILE_NAME_BYTES)
    return longestPrefix(base, MAX_FILE_NAME_CHARS - tail.length, MAX_FILE_NAME_BYTES - utf8Length(tail)) + tail
}

/**
 * Base names Windows reserves for devices, with or without an extension (compared without case),
 * superscript-digit ports and the console's input and output included. ([sanitizeFileName]
 * already turns `$` and superscript digits into `_`; these are covered for any other caller.)
 */
private val WINDOWS_RESERVED: Set<String> =
    setOf("CON", "PRN", "AUX", "NUL", "CONIN$", "CONOUT$") +
        (listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "¹", "²", "³").flatMap { listOf("COM$it", "LPT$it") })

/**
 * [name] (already sanitised) with a leading `_` when its base (up to the first dot, trailing
 * spaces ignored) is a Windows device name such as `CON` or `com1.txt`; still within the limits.
 */
internal fun avoidReservedName(name: String): String {
    val base = name.substringBefore('.').trimEnd(' ').uppercase(java.util.Locale.ROOT)
    return if (base in WINDOWS_RESERVED) capLength("_$name") else name
}

private fun fits(s: String, maxChars: Int, maxBytes: Long): Boolean =
    s.length <= maxChars && utf8Length(s) <= maxBytes

/** Longest whole-code-point prefix of [s] within both limits; never splits a surrogate pair. */
private fun longestPrefix(s: String, maxChars: Int, maxBytes: Long): String {
    var chars = 0
    var bytes = 0L
    var i = 0
    while (i < s.length) {
        val cp = s.codePointAt(i)
        val nextChars = chars + Character.charCount(cp)
        val nextBytes = bytes + utf8Length(cp)
        if (nextChars > maxChars || nextBytes > maxBytes) break
        chars = nextChars
        bytes = nextBytes
        i += Character.charCount(cp)
    }
    return s.substring(0, i)
}

/** UTF-8 length of [s] without encoding it. */
private fun utf8Length(s: String): Long {
    var bytes = 0L
    var i = 0
    while (i < s.length) {
        val cp = s.codePointAt(i)
        bytes += utf8Length(cp)
        i += Character.charCount(cp)
    }
    return bytes
}

/** A lone surrogate counts as 3 bytes, the size of the U+FFFD replacement character. */
private fun utf8Length(cp: Int): Int = when {
    cp < 0x80 -> 1
    cp < 0x800 -> 2
    cp < 0x10000 -> 3
    else -> 4
}
