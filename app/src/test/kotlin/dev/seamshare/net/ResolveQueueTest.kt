package dev.seamshare.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ResolveQueueTest {
    private val q = ResolveQueue<String>(maxErrors = 3)

    @Test
    fun resolvesOneAtATimeInOrder() {
        q.found("a", "A")
        q.found("b", "B")
        val a = q.next()!!
        assertEquals("a", a.name)
        assertNull(q.next()) // busy
        assertTrue(q.succeeded(a))
        assertEquals("b", q.next()!!.name)
    }

    @Test
    fun foundAgainReplacesTheWaitingEntry() {
        q.found("a", "old")
        q.found("a", "new")
        assertEquals("new", q.next()!!.payload)
        assertTrue(q.succeeded(q.active!!))
        assertNull(q.next())
    }

    @Test
    fun alreadyActiveIsAlwaysRetriedWithABoundedBackOff() {
        q.found("a", "A")
        var attempt = q.next()!!
        repeat(10) {
            val retry = q.failed(attempt, ResolveQueue.Failure.ALREADY_ACTIVE)
            assertNotNull(retry)
            assertTrue(retry!!.delayMs in 1..ResolveQueue.MAX_BACKOFF_MS)
            assertNull(q.next()) // nothing waiting until the retry is due
            q.retry(retry)
            attempt = q.next()!!
        }
    }

    @Test
    fun errorsAreRetriedAFewTimesThenDropped() {
        q.found("a", "A")
        q.found("b", "B")
        var attempt = q.next()!!
        val delays = ArrayList<Long>()
        while (true) {
            val retry = q.failed(attempt, ResolveQueue.Failure.ERROR) ?: break
            delays += retry.delayMs
            q.retry(retry)
            // The queue keeps draining: b is next while a waits behind it.
            val n = q.next()!!
            if (n.name == "b") {
                assertTrue(q.succeeded(n))
                attempt = q.next()!!
            } else {
                attempt = n
            }
        }
        assertEquals(2, delays.size) // 3 attempts in all
        assertTrue(delays[0] < delays[1])
        assertNull(q.next())
        // A later browse event queues it afresh.
        q.found("a", "A")
        assertEquals(0, q.next()!!.tries)
    }

    @Test
    fun aFailureFreesTheSlotForTheNextService() {
        q.found("a", "A")
        q.found("b", "B")
        val a = q.next()!!
        q.failed(a, ResolveQueue.Failure.ERROR)
        assertEquals("b", q.next()!!.name)
    }

    @Test
    fun aTimeoutFreesTheSlotAndALateCallbackIsIgnored() {
        q.found("a", "A")
        val a = q.next()!!
        val retry = q.failed(a, ResolveQueue.Failure.TIMEOUT) // the timeout
        assertNotNull(retry)
        assertFalse(q.succeeded(a)) // the late answer of the timed-out attempt
        assertNull(q.failed(a, ResolveQueue.Failure.TIMEOUT))
        q.retry(retry!!)
        assertEquals(1, q.next()!!.tries)
    }

    @Test
    fun aServiceLostDuringItsResolveIsNotAdded() {
        q.found("a", "A")
        val a = q.next()!!
        q.lost("a")
        assertFalse(q.succeeded(a))
        assertNull(q.next())
    }

    @Test
    fun aServiceLostAndFoundAgainDuringItsResolveIsResolvedAgain() {
        q.found("a", "A")
        val a = q.next()!!
        q.lost("a")
        q.found("a", "A2")
        assertFalse(q.succeeded(a))
        assertEquals("A2", q.next()!!.payload)
    }

    @Test
    fun aRetryForALostServiceIsDropped() {
        q.found("a", "A")
        val retry = q.failed(q.next()!!, ResolveQueue.Failure.ALREADY_ACTIVE)!!
        q.lost("a")
        q.retry(retry)
        assertNull(q.next())
    }

    @Test
    fun aServiceLostDuringAFailedResolveIsNotRetried() {
        q.found("a", "A")
        val a = q.next()!!
        q.lost("a")
        assertNull(q.failed(a, ResolveQueue.Failure.ALREADY_ACTIVE))
        assertNull(q.next())
    }

    @Test
    fun lostRemovesAWaitingService() {
        q.found("a", "A")
        q.found("b", "B")
        q.lost("a")
        assertEquals("b", q.next()!!.name)
    }

    @Test
    fun alreadyActiveNeverCountsTowardTheLimit() {
        q.found("a", "A")
        var attempt = q.next()!!
        repeat(5) {
            q.retry(q.failed(attempt, ResolveQueue.Failure.ALREADY_ACTIVE)!!)
            attempt = q.next()!!
        }
        // Still two errors to go before the third drops it.
        q.retry(q.failed(attempt, ResolveQueue.Failure.ERROR)!!)
        attempt = q.next()!!
        q.retry(q.failed(attempt, ResolveQueue.Failure.ERROR)!!)
        attempt = q.next()!!
        assertEquals(2, attempt.errors)
        assertNull(q.failed(attempt, ResolveQueue.Failure.ERROR))
    }

    @Test
    fun aTimeoutIsAlwaysRetriedWithABoundedBackOff() {
        q.found("a", "A")
        var attempt = q.next()!!
        val delays = ArrayList<Long>()
        repeat(10) {
            val retry = q.failed(attempt, ResolveQueue.Failure.TIMEOUT)
            assertNotNull("timeout ${it + 1} dropped the service", retry)
            delays += retry!!.delayMs
            q.retry(retry)
            attempt = q.next()!!
        }
        assertEquals(0, attempt.errors)
        assertEquals(10, attempt.tries)
        assertTrue(delays.zipWithNext().all { (a, b) -> a <= b })
        assertEquals(ResolveQueue.MAX_BACKOFF_MS, delays.last())
    }

    @Test
    fun timeoutsDoNotUseUpTheErrorLimit() {
        q.found("a", "A")
        var attempt = q.next()!!
        q.retry(q.failed(attempt, ResolveQueue.Failure.ERROR)!!)
        attempt = q.next()!!
        repeat(3) {
            q.retry(q.failed(attempt, ResolveQueue.Failure.TIMEOUT)!!)
            attempt = q.next()!!
        }
        q.retry(q.failed(attempt, ResolveQueue.Failure.ERROR)!!) // the second error: still retried
        attempt = q.next()!!
        assertNull(q.failed(attempt, ResolveQueue.Failure.ERROR)) // the third
    }
}
