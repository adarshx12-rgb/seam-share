package dev.seamshare.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TextTest {
    @Test
    fun nullOrBlankIsEmpty() {
        assertEquals(ClipClass.Empty, classifyClipboardText(null))
        assertEquals(ClipClass.Empty, classifyClipboardText("  \n"))
    }

    @Test
    fun wholeUrlIsLink() {
        assertEquals(ClipClass.Link("https://a.com/x?y=1"), classifyClipboardText(" https://a.com/x?y=1 "))
    }

    @Test
    fun urlInsideSentenceIsText() {
        assertTrue(classifyClipboardText("see https://a.com now") is ClipClass.Text)
    }

    @Test
    fun nonHttpSchemeIsText() {
        assertTrue(classifyClipboardText("ftp://a.com") is ClipClass.Text)
    }

    @Test
    fun over1MbBecomesFile() {
        assertTrue(classifyClipboardText("x".repeat(MAX_TEXT_BYTES + 1)) is ClipClass.AsFile)
    }

    @Test
    fun sanitize() {
        assertEquals("x", sanitizeFileName("../../x"))
        assertEquals("b.txt", sanitizeFileName("a/b.txt"))
        assertEquals("a_b.txt", sanitizeFileName("a:b.txt"))
        assertEquals("file", sanitizeFileName(""))
        assertEquals("file", sanitizeFileName(".."))
        assertTrue(sanitizeFileName("a".repeat(300) + ".mp4").length <= 120)
        assertTrue(sanitizeFileName("a".repeat(300) + ".mp4").endsWith(".mp4"))
    }

    @Test
    fun textKeepsOriginalUntrimmedString() {
        assertEquals(ClipClass.Text("  hello world \n"), classifyClipboardText("  hello world \n"))
    }

    @Test
    fun linkSchemeIsCaseInsensitive() {
        assertEquals(ClipClass.Link("HTTP://A.com"), classifyClipboardText("HTTP://A.com"))
    }

    @Test
    fun sizeLimitIsMeasuredInUtf8Bytes() {
        val twoByteChars = "é".repeat(MAX_TEXT_BYTES / 2 + 1)
        assertTrue(twoByteChars.length < MAX_TEXT_BYTES)
        assertTrue(classifyClipboardText(twoByteChars) is ClipClass.AsFile)
        assertTrue(classifyClipboardText("x".repeat(MAX_TEXT_BYTES)) is ClipClass.Text)
    }

    @Test
    fun sanitizeHandlesBackslashUnicodeAndControlChars() {
        assertEquals("c.txt", sanitizeFileName("a\\b\\c.txt"))
        assertEquals("résumé 日本.pdf", sanitizeFileName("résumé 日本.pdf"))
        assertEquals("a_b_c.txt", sanitizeFileName("a\u0000b‮c.txt"))
        assertEquals("x", sanitizeFileName("...x"))
        assertEquals(120, sanitizeFileName("a".repeat(300)).length)
    }
}
