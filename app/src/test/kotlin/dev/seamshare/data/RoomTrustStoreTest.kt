package dev.seamshare.data

import dev.seamshare.core.Peer
import dev.seamshare.core.PeerStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The Task 3 [dev.seamshare.core.TrustStore] contract, run against Room. */
@RunWith(RobolectricTestRunner::class)
class RoomTrustStoreTest {
    private val db = inMemoryDb()
    private val t = RoomTrustStore(db)
    private val s1 = ByteArray(32) { 2 }

    @After
    fun close() {
        db.close()
    }

    @Test
    fun trustThenGet() {
        t.trust("1", "Pixel", s1)
        val p = t.get("1")!!
        assertEquals("1", p.id)
        assertEquals("Pixel", p.name)
        assertEquals(PeerStatus.TRUSTED, p.status)
        assertArrayEquals(s1, p.secret)
        assertNull(t.get("2"))
    }

    @Test
    fun blockClearsSecret() {
        t.trust("1", "P", s1)
        t.block("1", "P")
        assertEquals(PeerStatus.BLOCKED, t.get("1")!!.status)
        assertNull(t.get("1")!!.secret)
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
    fun renameOfUnknownIdDoesNothing() {
        t.rename("9", "Ghost")
        assertNull(t.get("9"))
        assertEquals(0, t.all().size)
    }

    @Test
    fun forgetRemoves() {
        t.trust("1", "P", s1)
        t.block("2", "Q")
        t.forget("1")
        t.forget("2")
        assertNull(t.get("1"))
        assertNull(t.get("2"))
        assertEquals(0, t.all().size)
    }

    @Test
    fun sameNameDifferentIdsAreDistinct() {
        t.trust("1", "Pixel", s1)
        t.block("2", "Pixel")
        assertEquals(PeerStatus.TRUSTED, t.get("1")!!.status)
        assertEquals(PeerStatus.BLOCKED, t.get("2")!!.status)
        assertEquals(setOf("1", "2"), t.all().map { it.id }.toSet())
    }

    @Test
    fun observeSeesChanges() = runBlocking {
        t.trust("1", "P", s1)
        val seen = Channel<List<Peer>>(Channel.UNLIMITED)
        val watcher = launch(Dispatchers.IO) { t.observe().collect { seen.send(it) } }
        assertEquals(listOf("1" to PeerStatus.TRUSTED), withTimeout(5_000) { seen.receive() }.map { it.id to it.status })
        // A change made after collecting started is emitted again.
        withContext(Dispatchers.IO) { t.block("2", "Q") }
        val next = withTimeout(5_000) {
            var list = seen.receive()
            while (list.size < 2) list = seen.receive()
            list
        }
        assertEquals(setOf("1" to PeerStatus.TRUSTED, "2" to PeerStatus.BLOCKED), next.map { it.id to it.status }.toSet())
        watcher.cancel()
    }
}
