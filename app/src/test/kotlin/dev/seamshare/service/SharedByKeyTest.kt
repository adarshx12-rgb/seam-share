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
}
