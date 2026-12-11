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

    @Test
    fun aCutNeverLeavesOnlyTheTopLevelDomain() {
        val label = "x".repeat(50) + "-tail-of-label"
        val net = displayHost("$label.net") // 68 chars
        assertEquals("…" + "$label.net".takeLast(63), net)
        assertTrue(net.endsWith("-tail-of-label.net"))
        val uk = displayHost("$label.co.uk") // 70 chars
        assertEquals("…" + "$label.co.uk".takeLast(63), uk)
        assertTrue(uk.endsWith("-tail-of-label.co.uk"))
    }

    @Test
    fun aLongSubdomainChainIsStillCutAtALabelBoundary() {
        val host = "a1b2c3d4.e5f6g7h8.i9j0k1l2.m3n4o5p6.q7r8s9t0.u1v2w3x4.example.com" // 65 chars
        assertEquals("…e5f6g7h8.i9j0k1l2.m3n4o5p6.q7r8s9t0.u1v2w3x4.example.com", displayHost(host))
    }

    @Test
    fun displayTextRemovesInvisibleFormatCharactersButKeepsJoiners() {
        assertEquals("abcdef", displayText("a\u200Bb\u2060c\uFEFFd\u206Ae\u206Ff"))
        assertEquals("a\u200Db\u200Cc\u200Ed\u200Fe\u061Cf", displayText("a\u200Db\u200Cc\u200Ed\u200Fe\u061Cf"))
    }
}
