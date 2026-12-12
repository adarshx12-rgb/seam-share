package dev.seamshare.overlay

import dev.seamshare.core.Endpoint
import dev.seamshare.core.Peer
import dev.seamshare.core.PeerStatus
import dev.seamshare.net.NearbyDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OrbRulesTest {
    private val size = 168 // the orb's 56 dp window at density 3, px

    // A 1080 x 2400 phone: status bar 120 px on top, navigation bar 60 px at the bottom.
    private val portrait = OrbArea(width = 1080, height = 2400, left = 0, top = 120, right = 0, bottom = 60)

    // The same phone turned: status bar 80 px on top, 3-button navigation bar 130 px on the right.
    private val landscape = OrbArea(width = 2400, height = 1080, left = 0, top = 80, right = 130, bottom = 0)

    @Test
    fun edgeXKeepsTheWindowInsideTheSideInsets() {
        assertEquals(0, orbX(onRight = false, portrait, size))
        assertEquals(1080 - size, orbX(onRight = true, portrait, size))
        assertEquals(2400 - 130 - size, orbX(onRight = true, landscape, size))
        val cutoutLeft = landscape.copy(left = 90)
        assertEquals(90, orbX(onRight = false, cutoutLeft, size))
    }

    @Test
    fun snapsToTheNearerEdge() {
        assertFalse(nearerEdgeIsRight(x = 0, portrait, size))
        assertFalse(nearerEdgeIsRight(x = 300, portrait, size)) // centre 384 < 540
        assertTrue(nearerEdgeIsRight(x = 500, portrait, size)) // centre 584 > 540
        assertTrue(nearerEdgeIsRight(x = 456, portrait, size)) // centre exactly in the middle: right
        assertFalse(nearerEdgeIsRight(x = 455, portrait, size))
        // The usable middle moves with the navigation bar on the right: (0 + 2270) / 2 = 1135.
        assertFalse(nearerEdgeIsRight(x = 1135 - size / 2 - 1, landscape, size))
        assertTrue(nearerEdgeIsRight(x = 1135 - size / 2 + 1, landscape, size))
        // Dragged past either side of the screen.
        assertFalse(nearerEdgeIsRight(x = -500, portrait, size))
        assertTrue(nearerEdgeIsRight(x = 5000, portrait, size))
    }

    @Test
    fun yFractionSpansTheSpaceBetweenTheBars() {
        assertEquals(120, orbY(0f, portrait, size))
        assertEquals(2400 - 60 - size, orbY(1f, portrait, size))
        assertEquals(120 + (2400 - 60 - size - 120) / 2, orbY(0.5f, portrait, size))
        // Out-of-range fractions are clamped onto the screen.
        assertEquals(120, orbY(-1f, portrait, size))
        assertEquals(2400 - 60 - size, orbY(7f, portrait, size))
    }

    @Test
    fun pixelsToFractionAndBack() {
        for (y in listOf(120, 500, 1234, 2400 - 60 - size)) {
            val f = orbYFraction(y, portrait, size)
            assertTrue(f in 0f..1f)
            assertEquals(y, orbY(f, portrait, size))
        }
        assertEquals(0f, orbYFraction(120, portrait, size), 0f)
        assertEquals(1f, orbYFraction(2400 - 60 - size, portrait, size), 0f)
        // Above the status bar or below the navigation bar counts as the end of the range.
        assertEquals(0f, orbYFraction(0, portrait, size), 0f)
        assertEquals(1f, orbYFraction(2400, portrait, size), 0f)
    }

    @Test
    fun rotationKeepsTheRelativePositionAndStaysOnScreen() {
        val y = 1500
        val f = orbYFraction(y, portrait, size)
        val turned = orbY(f, landscape, size)
        assertTrue(turned >= landscape.top)
        assertTrue(turned + size <= landscape.height - landscape.bottom)
        assertEquals(f, orbYFraction(turned, landscape, size), 0.01f)
        // Turned back, it returns to (within a pixel of) where it was.
        assertEquals(y.toFloat(), orbY(orbYFraction(turned, landscape, size), portrait, size).toFloat(), 2f)
        // The bottom-most position stays above the navigation bar in either orientation.
        assertEquals(1080 - size, orbY(1f, landscape, size))
        assertEquals(2400 - 60 - size, orbY(1f, portrait, size))
    }

    @Test
    fun dragIsClampedOnScreenAndClearOfTheBars() {
        assertEquals(120, clampOrbY(-40, portrait, size))
        assertEquals(2400 - 60 - size, clampOrbY(3000, portrait, size))
        assertEquals(700, clampOrbY(700, portrait, size))
        assertEquals(0, clampOrbX(-40, portrait, size))
        assertEquals(1080 - size, clampOrbX(3000, portrait, size))
        assertEquals(2400 - 130 - size, clampOrbX(3000, landscape, size))
    }

    @Test
    fun aScreenTooShortForTheOrbPinsItBelowTheStatusBar() {
        val tiny = OrbArea(width = 300, height = 250, left = 0, top = 100, right = 0, bottom = 50)
        assertEquals(100, orbY(0f, tiny, size))
        assertEquals(100, orbY(1f, tiny, size))
        assertEquals(100, clampOrbY(400, tiny, size))
        assertEquals(0.5f, orbYFraction(100, tiny, size), 0f)
    }

    private fun near(id: String, visible: Boolean) = NearbyDevice(id, id, Endpoint("192.168.1.2", 4000), visible)

    private fun peer(id: String, status: PeerStatus) = Peer(id, id, status, if (status == PeerStatus.TRUSTED) ByteArray(32) else null)

    @Test
    fun dimmedWithNobodyAround() {
        assertTrue(orbDimmed(emptyList(), emptyList()))
        assertTrue(orbDimmed(emptyList(), listOf(peer("a", PeerStatus.TRUSTED))))
    }

    @Test
    fun aTrustedDeviceNearbyLightsItEvenWhenHiddenFromNewDevices() {
        val known = listOf(peer("a", PeerStatus.TRUSTED))
        assertFalse(orbDimmed(listOf(near("a", visible = false)), known))
        assertFalse(orbDimmed(listOf(near("a", visible = true)), known))
    }

    @Test
    fun aVisibleUnknownDeviceLightsItAHiddenOneDoesNot() {
        assertFalse(orbDimmed(listOf(near("b", visible = true)), emptyList()))
        assertTrue(orbDimmed(listOf(near("b", visible = false)), emptyList()))
    }

    @Test
    fun aBlockedDeviceNeverLightsIt() {
        val known = listOf(peer("c", PeerStatus.BLOCKED))
        assertTrue(orbDimmed(listOf(near("c", visible = true)), known))
        assertTrue(orbDimmed(listOf(near("c", visible = false)), known))
        // ...but another device next to it still does.
        assertFalse(orbDimmed(listOf(near("c", visible = true), near("d", visible = true)), known))
    }

    @Test
    fun thePulseRunsThreeWholeCyclesEachTimeTheOrbLightsUp() {
        assertEquals(3, ORB_PULSE_CYCLES)
        assertEquals(5, pulseRepeatCount(3)) // six halves: bright → faint → bright, three times
        assertEquals(1, pulseRepeatCount(1))
        assertTrue(orbPulses(lit = true, onScreen = true, animationsOn = true, spent = false))
        assertFalse(orbPulses(lit = true, onScreen = true, animationsOn = true, spent = true)) // done until lit again
        assertFalse(orbPulses(lit = false, onScreen = true, animationsOn = true, spent = false))
        assertFalse(orbPulses(lit = true, onScreen = false, animationsOn = true, spent = false))
        assertFalse(orbPulses(lit = true, onScreen = true, animationsOn = false, spent = false))
    }
}
