package dev.seamshare.core

/** Largest clipboard text, in UTF-8 bytes, sent as text; anything larger is sent as a file. */
const val MAX_TEXT_BYTES = 1_048_576

private const val MAX_FILE_NAME_CHARS = 120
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
    if (s.toByteArray(Charsets.UTF_8).size > MAX_TEXT_BYTES) return ClipClass.AsFile(s)
    val trimmed = s.trim()
    if (trimmed.none { it.isWhitespace() } && LINK.matches(trimmed)) return ClipClass.Link(trimmed)
    return ClipClass.Text(s)
}

/**
 * Makes a peer-supplied name safe to use as a single file name: drops any directory part,
 * replaces unsafe characters with `_` (Unicode letters and digits are kept), strips leading
 * dots and caps the length at 120 characters, keeping the extension.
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

private fun capLength(name: String): String {
    if (name.length <= MAX_FILE_NAME_CHARS) return name
    val dot = name.lastIndexOf('.')
    if (dot <= 0 || name.length - dot >= MAX_FILE_NAME_CHARS) return safeTake(name, MAX_FILE_NAME_CHARS)
    val ext = name.substring(dot)
    return safeTake(name.substring(0, dot), MAX_FILE_NAME_CHARS - ext.length) + ext
}

/** First [n] chars of [s], without splitting a surrogate pair. */
private fun safeTake(s: String, n: Int): String {
    val cut = if (Character.isHighSurrogate(s[n - 1])) n - 1 else n
    return s.substring(0, cut)
}
