package dev.seamshare.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ResolveQueueTest {
    private val q = ResolveQueue<String>(maxAttempts = 3)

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
            val retry = q.failed(attempt, alreadyActive = true)
            assertNotNull(retry)
            assertTrue(retry!!.delayMs in 1..ResolveQueue.MAX_BACKOFF_MS)
            assertNull(q.next()) // nothing waiting until the retry is due
            q.retry(retry)
            attempt = q.next()!!
        }
    }

    @Test
    fun otherFailuresAreRetriedAFewTimesThenDropped() {
        q.found("a", "A")
        q.found("b", "B")
        var attempt = q.next()!!
        val delays = ArrayList<Long>()
        while (true) {
            val retry = q.failed(attempt, alreadyActive = false) ?: break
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
        q.failed(a, alreadyActive = false)
        assertEquals("b", q.next()!!.name)
    }

    @Test
    fun aTimeoutFreesTheSlotAndALateCallbackIsIgnored() {
        q.found("a", "A")
        val a = q.next()!!
        val retry = q.failed(a, alreadyActive = false) // the timeout
        assertNotNull(retry)
        assertFalse(q.succeeded(a)) // the late answer of the timed-out attempt
        assertNull(q.failed(a, alreadyActive = false))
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
        val retry = q.failed(q.next()!!, alreadyActive = true)!!
        q.lost("a")
        q.retry(retry)
        assertNull(q.next())
    }

    @Test
    fun aServiceLostDuringAFailedResolveIsNotRetried() {
        q.found("a", "A")
        val a = q.next()!!
        q.lost("a")
        assertNull(q.failed(a, alreadyActive = true))
        assertNull(q.next())
    }

    @Test
    fun lostRemovesAWaitingService() {
        q.found("a", "A")
        q.found("b", "B")
        q.lost("a")
        assertEquals("b", q.next()!!.name)
    }
}
