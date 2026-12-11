package dev.seamshare.core

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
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

    // ---- renew: one grant covers every item of a card -------------------------------------------

    @Test
    fun renewPutsTheTakenGrantBackWithAFreshExpiry() {
        g.grant("a", s)
        clock.now += 100_000
        val taken = g.take("a")!!
        assertTrue(g.renew("a", taken))
        clock.now += 120_000
        assertArrayEquals(s, g.peek("a"))
        clock.now += 1
        assertNull(g.peek("a"))
    }

    @Test
    fun aLongItemIsRenewedWhateverOtherTrafficCameMeanwhile() {
        g.grant("a", s)
        g.grant("b", s1)
        val taken = g.take("a")!!
        clock.now += 300_000 // a 5-minute item ...
        assertNull(g.take("b")) // ... while another sender's (expired) grant was tried
        assertTrue(g.renew("a", taken))
        assertArrayEquals(s, g.peek("a"))
    }

    @Test
    fun aLongSendStillFindsItsTakenGrantToSettleOrRestore() {
        g.grant("a", s)
        g.grant("b", s1)
        val taken = g.take("a")!!
        clock.now += 300_000
        g.take("b")
        g.restore("a", taken) // expired: not put back, but the entry is found and cleared
        assertNull(g.peek("a"))
        assertFalse(g.renew("a", taken)) // gone after the restore
    }

    private val names = OnceNames(clock)

    @Test
    fun aOnceNameIsRenewedOnlyWhileItIsStillTheSameEntry() {
        names.put("a", "Ann")
        val dropped = names.get("a")!!
        names.drop("a") // e.g. a block at /pair
        names.renew("a", dropped)
        assertNull(names.get("a"))

        names.put("a", "Ann")
        val old = names.get("a")!!
        names.put("a", "Newer")
        names.renew("a", old)
        assertEquals("Newer", names.get("a")!!.name)
    }

    @Test
    fun aHeldOnceNameOutlivesItsTtlUntilReleased() {
        names.put("a", "Ann")
        val held = names.hold("a")!!
        clock.now += 300_000 // a 5-minute item, while other senders paired
        names.put("b", "Bob")
        assertSame(held, names.get("a"))
        names.renew("a", held)
        names.release(held)
        assertEquals("Ann", names.get("a")!!.name)
        clock.now += OnceGrants.TTL_MS + 1
        assertNull(names.get("a")) // released and not renewed again: it ages out
    }

    @Test
    fun renewWithAnotherSecretDoesNothing() {
        g.grant("a", s)
        val taken = g.take("a")!!
        assertFalse(g.renew("a", s1))
        assertNull(g.peek("a"))
        g.restore("a", taken) // still the taken grant: it can be given back
        assertArrayEquals(s, g.peek("a"))
    }

    @Test
    fun renewWithoutTakeOrAfterSettleDoesNothing() {
        assertFalse(g.renew("a", s))
        g.grant("a", s)
        val taken = g.take("a")!!
        g.settle("a", taken)
        assertFalse(g.renew("a", taken))
        assertNull(g.peek("a"))
    }

    @Test
    fun renewNeverTouchesALiveGrant() {
        g.grant("a", s)
        g.take("a")
        g.grant("a", s1)
        assertFalse(g.renew("a", s1))
        assertFalse(g.renew("a", s))
        assertArrayEquals(s1, g.peek("a"))
    }

    @Test
    fun renewAfterConsumeDoesNothing() {
        g.grant("a", s)
        val taken = g.take("a")!!
        g.consume("a")
        assertFalse(g.renew("a", taken))
        assertNull(g.peek("a"))
    }

    @Test
    fun restoreAfterARenewKeepsTheRenewedExpiry() {
        g.grant("a", s)
        clock.now += 100_000
        assertTrue(g.renew("a", g.take("a")!!))
        clock.now += 50_000
        g.restore("a", g.take("a")!!) // a failed item: not a fresh expiry
        clock.now += 70_000
        assertArrayEquals(s, g.peek("a"))
        clock.now += 1
        assertNull(g.peek("a"))
    }

    @Test
    fun aGrantCoversAtMostOneHundredItems() {
        g.grant("a", s)
        repeat(OnceGrants.MAX_ITEMS - 1) { i ->
            assertTrue(g.renew("a", g.take("a")!!), "renewal ${i + 1}")
        }
        val last = g.take("a")!!
        assertFalse(g.renew("a", last)) // the 100th item settles it
        assertNull(g.peek("a"))
        g.restore("a", last)
        assertNull(g.peek("a"))
    }

    @Test
    fun aFreshGrantStartsANewCount() {
        g.grant("a", s)
        repeat(OnceGrants.MAX_ITEMS - 1) { assertTrue(g.renew("a", g.take("a")!!)) }
        g.grant("a", s1)
        repeat(OnceGrants.MAX_ITEMS - 1) { assertTrue(g.renew("a", g.take("a")!!)) }
        assertFalse(g.renew("a", g.take("a")!!))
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
