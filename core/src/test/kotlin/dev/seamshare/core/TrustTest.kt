package dev.seamshare.core

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TrustTest {
    private val clock = FakeClock(1_000_000)
    private val g = OnceGrants(clock)
    private val l = PromptLimiter(clock)
    private val t = InMemoryTrustStore()
    private val s = ByteArray(32) { 1 }
    private val s1 = ByteArray(32) { 2 }

    @Test
    fun onceGrantWorksOnceThenGone() {
        g.grant("a", s)
        assertNotNull(g.peek("a"))
        g.consume("a")
        assertNull(g.peek("a"))
    }

    @Test
    fun onceGrantExpiresAfter120s() {
        g.grant("a", s)
        clock.now += 120_001
        assertNull(g.peek("a"))
    }

    @Test
    fun onceGrantStillValidAt120s() {
        g.grant("a", s)
        clock.now += 120_000
        assertArrayEquals(s, g.peek("a"))
    }

    @Test
    fun takeRemovesAndReturnsTheGrant() {
        g.grant("a", s)
        assertArrayEquals(s, g.take("a"))
        assertNull(g.peek("a"))
        assertNull(g.take("a"))
    }

    @Test
    fun takeOfExpiredGrantIsNull() {
        g.grant("a", s)
        clock.now += 120_001
        assertNull(g.take("a"))
    }

    @Test
    fun restorePutsGrantBackWithItsOriginalExpiry() {
        g.grant("a", s)
        clock.now += 100_000
        val taken = g.take("a")!!
        g.restore("a", taken)
        assertArrayEquals(s, g.peek("a"))
        clock.now += 20_000
        assertArrayEquals(s, g.peek("a"))
        clock.now += 1
        assertNull(g.peek("a"))
    }

    @Test
    fun restoreNeverReplacesANewerGrant() {
        g.grant("a", s)
        val taken = g.take("a")!!
        g.grant("a", s1)
        g.restore("a", taken)
        assertArrayEquals(s1, g.peek("a"))
    }

    @Test
    fun restoreAfterANewerGrantWasTakenDoesNothing() {
        g.grant("a", s)
        val old = g.take("a")!!
        g.grant("a", s1)
        g.take("a")
        g.restore("a", old)
        assertNull(g.peek("a"))
    }

    @Test
    fun restoreOfAnExpiredGrantDoesNothing() {
        g.grant("a", s)
        val taken = g.take("a")!!
        clock.now += 120_001
        g.restore("a", taken)
        assertNull(g.peek("a"))
    }

    @Test
    fun restoreWithoutTakeDoesNothing() {
        g.restore("a", s)
        assertNull(g.peek("a"))
    }

    @Test
    fun restoreWorksOnlyOncePerTake() {
        g.grant("a", s)
        val taken = g.take("a")!!
        g.restore("a", taken)
        g.consume("a")
        g.restore("a", taken)
        assertNull(g.peek("a"))
    }

    @Test
    fun settleForgetsTheTakenGrant() {
        g.grant("a", s)
        val taken = g.take("a")!!
        g.settle("a", taken)
        g.restore("a", taken)
        assertNull(g.peek("a"))
    }

    @Test
    fun settleWithAnotherSecretKeepsTheTakenGrant() {
        g.grant("a", s)
        val taken = g.take("a")!!
        g.settle("a", s1)
        g.restore("a", taken)
        assertArrayEquals(s, g.peek("a"))
    }

    @Test
    fun settleNeverTouchesALiveGrant() {
        g.grant("a", s)
        g.take("a")
        g.grant("a", s1)
        g.settle("a", s1)
        assertArrayEquals(s1, g.peek("a"))
    }

    @Test
    fun consumeAlsoDiscardsATakenGrant() {
        g.grant("a", s)
        val taken = g.take("a")!!
        g.consume("a")
        g.restore("a", taken)
        assertNull(g.peek("a"))
    }

    @Test
    fun limiterAllowsOnePerMinutePerDevice() {
        assertTrue(l.tryAcquire("a"))
        l.release()
        assertFalse(l.tryAcquire("a"))
        clock.now += 60_000
        assertTrue(l.tryAcquire("a"))
    }

    @Test
    fun limiterAllowsOnlyOneOpenPrompt() {
        assertTrue(l.tryAcquire("a"))
        assertFalse(l.tryAcquire("b"))
        l.release()
        assertTrue(l.tryAcquire("b"))
    }

    @Test
    fun deniedAcquireDoesNotResetWindow() {
        assertTrue(l.tryAcquire("a"))
        l.release()
        clock.now += 30_000
        assertFalse(l.tryAcquire("a"))
        clock.now += 30_000
        assertTrue(l.tryAcquire("a"))
    }

    @Test
    fun sameNameDifferentIdsAreDistinct() {
        t.trust("1", "Pixel", s1)
        t.block("2", "Pixel")
        assertEquals(PeerStatus.TRUSTED, t.get("1")!!.status)
        assertEquals(PeerStatus.BLOCKED, t.get("2")!!.status)
    }

    @Test
    fun renameKeepsTrustAndSecret() {
        t.trust("1", "Old", s1)
        t.rename("1", "New")
        assertEquals("New", t.get("1")!!.name)
        assertEquals(PeerStatus.TRUSTED, t.get("1")!!.status)
        assertArrayEquals(s1, t.get("1")!!.secret)
    }

    @Test
    fun blockClearsSecret() {
        t.trust("1", "P", s1)
        t.block("1", "P")
        assertNull(t.get("1")!!.secret)
    }
}
