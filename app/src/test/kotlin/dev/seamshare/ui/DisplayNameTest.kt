package dev.seamshare.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
}
