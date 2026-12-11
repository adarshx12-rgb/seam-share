package dev.seamshare.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SharedByKeyTest {
    private class Res(val key: String) {
        var closed = false
    }

    private val made = ArrayList<Res>()
    private val shared = SharedByKey<String, Res>(create = { Res(it).also(made::add) }, close = { it.closed = true })

    @Test
    fun theSameKeyReusesOneResource() = runBlocking {
        val a = shared.use({ "a" }) { it }
        val b = shared.use({ "a" }) { it }
        assertSame(a, b)
        assertEquals(1, made.size)
        assertTrue(!a.closed)
    }

    @Test
    fun aNewKeyClosesAnIdleOldResource() = runBlocking {
        val a = shared.use({ "a" }) { it }
        val b = shared.use({ "b" }) { it }
        assertEquals("b", b.key)
        assertTrue(a.closed)
        assertTrue(!b.closed)
    }

    @Test
    fun aResourceInUseIsClosedOnlyWhenItsLastUserReturns() = runBlocking {
        val inside = CompletableDeferred<Res>()
        val leave = CompletableDeferred<Unit>()
        val sending = async(start = CoroutineStart.UNDISPATCHED) {
            shared.use({ "a" }) { r ->
                inside.complete(r)
                leave.await()
            }
        }
        val a = inside.await()
        val b = shared.use({ "b" }) { it } // a rename while a send is under way
        assertTrue("closed under a running send", !a.closed)
        assertTrue(!b.closed)
        leave.complete(Unit)
        sending.await()
        assertTrue(a.closed)
        assertTrue(!b.closed)
    }

    @Test
    fun closeRunsOutsideTheLock() = runBlocking {
        var heldLock: Boolean? = null
        lateinit var watched: SharedByKey<String, Res>
        watched = SharedByKey(create = { Res(it) }, close = { heldLock = Thread.holdsLock(watched) })
        watched.use({ "a" }) { }
        watched.use({ "b" }) { } // replaces the idle "a"
        assertEquals(false, heldLock)
        heldLock = null
        val inside = CompletableDeferred<Unit>()
        val leave = CompletableDeferred<Unit>()
        val busy = async(start = CoroutineStart.UNDISPATCHED) { watched.use({ "b" }) { inside.complete(Unit); leave.await() } }
        inside.await()
        watched.use({ "c" }) { } // "b" is retired while in use
        leave.complete(Unit)
        busy.await() // its last user closes it
        assertEquals(false, heldLock)
    }

    @Test
    fun aFailingCloseNeitherReplacesTheResultNorLeaksTheNewResource() = runBlocking {
        val failures = ArrayList<Exception>()
        val created = ArrayList<Res>()
        val flaky = SharedByKey<String, Res>(
            create = { Res(it).also(created::add) },
            close = { throw IllegalStateException("close failed") },
            onCloseFailure = { failures += it },
        )
        flaky.use({ "a" }) { }
        assertEquals("from b", flaky.use({ "b" }) { "from ${it.key}" })
        assertEquals(1, failures.size)
        // The new resource is the held one: using "b" again creates nothing more.
        assertSame(created.last(), flaky.use({ "b" }) { it })
        assertEquals(2, created.size)

        val inside = CompletableDeferred<Unit>()
        val leave = CompletableDeferred<Unit>()
        val busy = async(start = CoroutineStart.UNDISPATCHED) { flaky.use({ "b" }) { inside.complete(Unit); leave.await(); 42 } }
        inside.await()
        flaky.use({ "c" }) { }
        leave.complete(Unit)
        assertEquals(42, busy.await()) // the last user's close fails: its result stands
        assertEquals(2, failures.size)
    }
}
