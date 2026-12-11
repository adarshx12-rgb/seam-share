package dev.seamshare.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class FlingTargetingTest {
    @Test
    fun noPortalsIsNull() {
        assertNull(pickPortal(emptyList(), 180f, 500f, 0f, -1000f))
    }

    @Test
    fun slowOrDownwardIsNull() {
        assertNull(pickPortal(ROW, 180f, 500f, 0f, -599f))
        assertNull(pickPortal(ROW, 180f, 500f, 0f, 900f))
    }

    @Test
    fun singlePortalTakesAnyUpwardFling() {
        val only = listOf(PortalSpot("only", 300f, 80f))
        assertEquals("only", pickPortal(only, 180f, 500f, 0f, -1000f))
        assertEquals("only", pickPortal(only, 180f, 500f, -5000f, -700f))
        assertEquals("only", pickPortal(only, 180f, 500f, 5000f, -700f))
    }

    @Test
    fun straightUpPicksPortalAbove() {
        assertEquals("mid", pickPortal(ROW, 180f, 500f, 0f, -1000f))
        assertEquals("left", pickPortal(ROW, 70f, 500f, 0f, -1000f))
    }

    @Test
    fun leftwardFlingPicksLeftPortal() {
        assertEquals("left", pickPortal(ROW, 180f, 500f, -300f, -1000f))
    }

    @Test
    fun rightwardFlingPicksRightPortal() {
        assertEquals("right", pickPortal(ROW, 180f, 500f, 300f, -1000f))
    }

    @Test
    fun exactlyMinFlingUpIsASend() {
        assertEquals("mid", pickPortal(ROW, 180f, 500f, 0f, -MIN_FLING_UP))
    }

    @Test
    fun nonFiniteVelocityOrCoordinatesAreNull() {
        for (bad in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
            assertNull(pickPortal(ROW, bad, 500f, 0f, -1000f))
            assertNull(pickPortal(ROW, 180f, bad, 0f, -1000f))
            assertNull(pickPortal(ROW, 180f, 500f, bad, -1000f))
            assertNull(pickPortal(ROW, 180f, 500f, 0f, bad))
            assertNull(pickPortal(listOf(PortalSpot("a", 60f, 80f), PortalSpot("b", bad, 80f)), 180f, 500f, 0f, -1000f))
            assertNull(pickPortal(listOf(PortalSpot("a", 60f, 80f), PortalSpot("b", 180f, bad)), 180f, 500f, 0f, -1000f))
            assertNull(pickPortal(listOf(PortalSpot("only", bad, bad)), 180f, 500f, 0f, -1000f))
        }
    }

    @Test
    fun tieGoesToFirstPortalInListOrder() {
        val pair = listOf(PortalSpot("a", 120f, 80f), PortalSpot("b", 240f, 80f))
        assertEquals("a", pickPortal(pair, 180f, 500f, 0f, -1000f))
        assertEquals("b", pickPortal(pair.reversed(), 180f, 500f, 0f, -1000f))
    }

    @Test
    fun portalsAtOrBelowCardAreIgnoredWhenSeveral() {
        val portals = listOf(
            PortalSpot("below", 180f, 600f),
            PortalSpot("level", 180f, 500f),
            PortalSpot("above", 300f, 80f),
        )
        assertEquals("above", pickPortal(portals, 180f, 500f, 0f, -1000f))
    }

    @Test
    fun severalPortalsAllAtOrBelowCardIsNull() {
        val portals = listOf(PortalSpot("below", 180f, 600f), PortalSpot("level", 60f, 500f))
        assertNull(pickPortal(portals, 180f, 500f, 0f, -1000f))
    }

    @Test
    fun singlePortalBelowCardStillTakesUpwardFling() {
        assertEquals("only", pickPortal(listOf(PortalSpot("only", 180f, 600f)), 180f, 500f, 0f, -1000f))
    }

    @Test
    fun veryFastSidewaysFlingPicksOuterPortal() {
        assertEquals("right", pickPortal(ROW, 180f, 500f, 50_000f, -MIN_FLING_UP))
        assertEquals("left", pickPortal(ROW, 180f, 500f, -50_000f, -MIN_FLING_UP))
    }

    private companion object {
        val ROW = listOf(
            PortalSpot("left", 60f, 80f),
            PortalSpot("mid", 180f, 80f),
            PortalSpot("right", 300f, 80f),
        )
    }
}
