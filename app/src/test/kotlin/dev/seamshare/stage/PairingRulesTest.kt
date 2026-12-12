package dev.seamshare.stage

import dev.seamshare.core.Endpoint
import dev.seamshare.core.PairResult
import dev.seamshare.core.Peer
import dev.seamshare.core.PeerInfo
import dev.seamshare.core.PeerStatus
import dev.seamshare.net.NearbyDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingRulesTest {
    private fun device(id: String, name: String, visible: Boolean = true) =
        NearbyDevice(id, name, Endpoint("10.0.0.2", 4000), visible)

    private fun trusted(id: String, name: String = id) = Peer(id, name, PeerStatus.TRUSTED, ByteArray(32))
    private fun blocked(id: String, name: String = id) = Peer(id, name, PeerStatus.BLOCKED, null)

    // --- strangers ---

    @Test
    fun strangersAreVisibleDevicesThatAreNeitherTrustedNorBlocked() {
        val nearby = listOf(
            device("a", "Alpha"),
            device("h", "Hidden", visible = false),
            device("t", "Trusted"),
            device("b", "Blocked"),
        )
        val known = listOf(trusted("t"), blocked("b"), trusted("gone"))
        assertEquals(listOf("a"), strangersOf(nearby, known).map { it.id })
    }

    @Test
    fun strangersAreSortedByShownNameThenId() {
        val nearby = listOf(
            device("z", "Pixel"),
            device("y", "Galaxy"),
            device("b", "Pixel"),
            device("c", ""), // shows as "Unknown device"
            device("d", "Moto‮"), // shows as "Moto�"
        )
        assertEquals(listOf("y", "d", "b", "z", "c"), strangersOf(nearby, emptyList()).map { it.id })
    }

    @Test
    fun strangersSortIgnoringCase() {
        val nearby = listOf(device("w", "Beta"), device("x", "alpha"), device("v", "ALPHA"))
        assertEquals(listOf("v", "x", "w"), strangersOf(nearby, emptyList()).map { it.id })
    }

    @Test
    fun noStrangersWhenNothingIsNearby() {
        assertTrue(strangersOf(emptyList(), listOf(trusted("t"))).isEmpty())
    }

    // --- the answer's id must be the tapped device's ---

    @Test
    fun anAllowedAnswerFromTheTappedDeviceIsKept() {
        val allowed = PairResult.Allowed(PeerInfo("b", "Bee"), ByteArray(32), always = true)
        assertSame(allowed, checkedPairResult(allowed, tappedId = "b"))
    }

    @Test
    fun anAllowedAnswerForAnotherIdIsRefused() {
        val allowed = PairResult.Allowed(PeerInfo("someone-else", "Bee"), ByteArray(32), always = true)
        assertSame(PairResult.Refused, checkedPairResult(allowed, tappedId = "b"))
    }

    @Test
    fun otherResultsPassThrough() {
        listOf(PairResult.Blocked, PairResult.Refused, PairResult.NoAnswer, PairResult.Unreachable).forEach {
            assertSame(it, checkedPairResult(it, tappedId = "b"))
        }
    }

    // --- result → message ---

    @Test
    fun declinedForBlockedAndRefused() {
        assertEquals("Bee declined", pairMessage(PairResult.Blocked, "Bee", cardReady = true))
        assertEquals("Bee declined", pairMessage(PairResult.Refused, "Bee", cardReady = false))
    }

    @Test
    fun noAnswerAndUnreachable() {
        assertEquals("No answer", pairMessage(PairResult.NoAnswer, "Bee", cardReady = true))
        assertEquals("Couldn't reach Bee", pairMessage(PairResult.Unreachable, "Bee", cardReady = true))
    }

    @Test
    fun busySaysTryAgainInAMinuteNotDeclined() {
        assertEquals("Try again in a minute", pairMessage(PairResult.Busy, "Bee", cardReady = true))
        assertEquals("Try again in a minute", pairMessage(PairResult.Busy, "Bee", cardReady = false))
    }

    @Test
    fun namesInMessagesAreShownSafely() {
        assertEquals("Unknown device declined", pairMessage(PairResult.Refused, " ", cardReady = true))
        assertEquals("Couldn't reach a�b", pairMessage(PairResult.Unreachable, "a\nb", cardReady = true))
    }

    @Test
    fun allowedOnceWithoutACardSaysSo() {
        val once = PairResult.Allowed(PeerInfo("b", "Bee"), ByteArray(32), always = false)
        assertEquals("Allowed once", pairMessage(once, "Bee", cardReady = false))
    }

    @Test
    fun allowedWithACardOrAlwaysShowsNoMessage() {
        val once = PairResult.Allowed(PeerInfo("b", "Bee"), ByteArray(32), always = false)
        val always = once.copy(always = true)
        assertNull(pairMessage(once, "Bee", cardReady = true))
        assertNull(pairMessage(always, "Bee", cardReady = true))
        assertNull(pairMessage(always, "Bee", cardReady = false))
    }

    // --- branch fan geometry ---

    @Test
    fun upToSixEndsShareTheWidthEvenly() {
        val fan = branchFan(count = 4, widthDp = 400f, minSlotDp = 56f)
        assertFalse(fan.scrolls)
        assertEquals(400f, fan.contentWidthDp, 0.001f)
        assertEquals(listOf(50f, 150f, 250f, 350f), fan.centresDp)
    }

    @Test
    fun oneEndSitsInTheMiddle() {
        assertEquals(listOf(180f), branchFan(1, 360f, 56f).centresDp)
    }

    @Test
    fun sixEndsStillFitWithoutScrolling() {
        val fan = branchFan(6, 360f, 56f)
        assertFalse(fan.scrolls)
        assertEquals(360f, fan.contentWidthDp, 0.001f)
        val gaps = fan.centresDp.zipWithNext { a, b -> b - a }
        gaps.forEach { assertEquals(60f, it, 0.001f) }
    }

    @Test
    fun aSeventhEndMakesTheFanScrollWithTheSameSpacing() {
        val fan = branchFan(7, 360f, 56f)
        assertTrue(fan.scrolls)
        assertEquals(420f, fan.contentWidthDp, 0.001f)
        assertEquals(30f, fan.centresDp.first(), 0.001f)
        assertEquals(390f, fan.centresDp.last(), 0.001f)
        fan.centresDp.zipWithNext { a, b -> b - a }.forEach { assertEquals(60f, it, 0.001f) }
    }

    @Test
    fun endsNeverGetNarrowerThanTheirMinimumSlot() {
        val fan = branchFan(6, 240f, 56f) // 40 dp each would be too small to tap
        assertTrue(fan.scrolls)
        assertEquals(6 * 56f, fan.contentWidthDp, 0.001f)
        assertEquals(28f, fan.centresDp.first(), 0.001f)
    }

    @Test
    fun noEndsNoFan() {
        val fan = branchFan(0, 360f, 56f)
        assertTrue(fan.centresDp.isEmpty())
        assertFalse(fan.scrolls)
    }
}
