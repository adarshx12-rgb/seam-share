package dev.seamshare.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayNameTest {
    @Test
    fun ordinaryNamesAreUnchanged() {
        assertEquals("Pixel 7", displayName("Pixel 7"))
        assertEquals("Ana's 📱", displayName("Ana's 📱"))
    }

    @Test
    fun controlAndBidiCharactersAreReplaced() {
        assertEquals("a�b�c�d�e", displayName("a\nb‮c⁦d\u0000e"))
    }

    @Test
    fun longNamesAreCutTo64CodePointsWithAnEllipsis() {
        val cut = displayName("😀".repeat(100))
        assertEquals(64, cut.codePointCount(0, cut.length))
        assertEquals("😀".repeat(63) + "…", cut)
        assertEquals("a".repeat(64), displayName("a".repeat(64)))
    }

    @Test
    fun loneSurrogatesAreReplaced() {
        assertFalse(displayName("x\uD83Dy").contains('\uD83D'))
    }

    @Test
    fun blankShowsAsUnknown() {
        assertEquals("Unknown device", displayName("  "))
    }

    // --- displayText ---

    @Test
    fun displayTextRemovesOverridesIsolatesAndControls() {
        assertEquals("abcdefg", displayText("a‪b‮c⁦d⁩e\u0000f\u0007g"))
        assertEquals("xy", displayText("x\uD83Dy")) // a lone surrogate
    }

    @Test
    fun displayTextKeepsDirectionMarks() {
        val hebrew = "שלום‏ 123‎ ا؜"
        assertEquals(hebrew, displayText(hebrew))
    }

    @Test
    fun displayTextLineBreaks() {
        assertEquals("one\ntwo\tthree\nfour\nfive", displayText("one\r\ntwo\tthree four five", keepLines = true))
        assertEquals("one  two three four", displayText("one\r\ntwo\tthree four"))
    }

    // --- displayHost ---

    @Test
    fun anIdnHostShowsItsXnForm() {
        assertTrue(displayHost("bаnk.example").startsWith("xn--")) // a Cyrillic `а`
    }

    @Test
    fun aHostIdnaMapsToPlainAsciiIsShownAsItCameWithNonAsciiReplaced() {
        assertEquals("stra�e.example", displayHost("straße.example")) // never `strasse.example`
        assertEquals("�example.com", displayHost("­example.com")) // a soft hyphen IDNA drops
    }

    @Test
    fun aLongHostIsCutAtALabelBoundary() {
        val host = "login." + "b".repeat(40) + ".secure.attacker.net" // 66 chars: the last 63 start inside `login`
        assertEquals("…" + "b".repeat(40) + ".secure.attacker.net", displayHost(host))
        assertEquals("…" + "c".repeat(63), displayHost("c".repeat(70))) // no boundary: cut inside the label
    }
}
