package dev.seamshare.ui

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertTrue
import org.junit.Test

class HoloTest {
    /** The Stage's glass lies over any app: from a black one to a white one. */
    private val under = listOf(Color.Black, Color.White, Color(0xFF808080), Color(0xFF39E6FF))

    @Test
    fun textOnTheGlassMeetsWcagAaOverAnyApp() {
        for (u in under) {
            val glass = glassOver(u)
            for ((name, text) in listOf("Cyan" to Holo.Cyan, "Caption" to Holo.Caption)) {
                val ratio = contrastRatio(text, glass)
                assertTrue("$name over glass on $u: $ratio", ratio >= 4.5f)
            }
        }
    }

    @Test
    fun textInTheOnboardingSkyMeetsWcagAa() {
        assertTrue(contrastRatio(Holo.Light, Holo.Space) >= 4.5f)
        assertTrue(contrastRatio(Holo.Cyan, Holo.Space) >= 4.5f)
        assertTrue(contrastRatio(Holo.Caption, Holo.Space) >= 4.5f)
        assertTrue(contrastRatio(Holo.Alert, Holo.Space) >= 4.5f)
    }
}
