package dev.seamshare.inbox

import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.seamshare.core.Clock
import dev.seamshare.core.ItemMeta
import dev.seamshare.core.Kind
import dev.seamshare.core.PeerInfo
import dev.seamshare.data.Direction
import dev.seamshare.data.ShelfItem
import dev.seamshare.data.ShelfRepository
import dev.seamshare.data.ShelfState
import dev.seamshare.data.inMemoryDb
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class MediaStoreInboxTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val db = inMemoryDb()
    private val clock = Clock { 5_000L }
    private val shelf = ShelfRepository(db, clock)
    private val inbox = MediaStoreInbox(context, shelf, clock)
    private val peer = PeerInfo("peer-1", "Pixel")

    @After
    fun close() {
        db.close()
    }

    private suspend fun rows(count: Int): List<ShelfItem> =
        withTimeout(5_000) { shelf.observe().first { it.size >= count } }

    private fun clip() = context.getSystemService(ClipboardManager::class.java).primaryClip!!

    @Test
    fun textAddsAShelfRowEmitsAndCopies() = runBlocking {
        val arrival = async(start = CoroutineStart.UNDISPATCHED) { inbox.arrivals.first() }
        inbox.text(peer, ItemMeta(Kind.TEXT, "clip", 17, "text/plain"), "meet at 6, gate 2")

        val row = rows(1).single()
        assertEquals(Direction.RECEIVED, row.direction)
        assertEquals(ShelfState.OK, row.state)
        assertEquals(Kind.TEXT, row.kind)
        assertEquals("meet at 6, gate 2", row.text)
        assertEquals(17L, row.size)
        assertEquals("peer-1", row.peerId)
        assertEquals("Pixel", row.peerName)
        assertEquals(5_000L, row.atMs)
        assertEquals(row, withTimeout(5_000) { arrival.await() })

        val clip = clip()
        assertEquals("SeamShare", clip.description.label)
        assertTrue(clip.description.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN))
        assertEquals("meet at 6, gate 2", clip.getItemAt(0).text.toString())
    }

    @Test
    fun linkIsCopiedAsAUrl() = runBlocking {
        inbox.text(peer, ItemMeta(Kind.LINK, "link", 19, "text/plain"), "https://example.com")
        assertEquals(Kind.LINK, rows(1).single().kind)
        val clip = clip()
        assertEquals("SeamShare", clip.description.label)
        assertTrue(clip.description.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN))
        assertTrue(clip.description.hasMimeType(ClipDescription.MIMETYPE_TEXT_URILIST))
        assertEquals("https://example.com", clip.getItemAt(0).text.toString())
    }

    @Test
    fun failedAddsAFailedRowAndDoesNotEmit() = runBlocking {
        val emitted = mutableListOf<ShelfItem>()
        val watcher = async(start = CoroutineStart.UNDISPATCHED) { inbox.arrivals.collect { emitted += it } }
        inbox.failed(peer, ItemMeta(Kind.FILE, "../../evil name.bin", 2_097_152, "application/octet-stream"))

        val row = rows(1).single()
        assertEquals(Direction.RECEIVED, row.direction)
        assertEquals(ShelfState.FAILED, row.state)
        assertEquals(Kind.FILE, row.kind)
        assertEquals("evil name.bin", row.name)
        assertEquals("application/octet-stream", row.mime)
        assertEquals(null, row.uri)
        assertEquals(null, row.text)
        watcher.cancel()
        assertTrue(emitted.isEmpty())
    }

    @Test
    fun rowsKeepArrivalOrder() = runBlocking {
        inbox.failed(peer, ItemMeta(Kind.FILE, "one.bin", 1, "application/octet-stream"))
        inbox.failed(peer, ItemMeta(Kind.FILE, "two.bin", 1, "application/octet-stream"))
        inbox.text(peer, ItemMeta(Kind.TEXT, "clip", 5, "text/plain"), "three")
        inbox.failed(peer, ItemMeta(Kind.FILE, "four.bin", 1, "application/octet-stream"))
        // Same clock reading for all, so newest-first order is by row id, which is insertion order.
        val names = rows(4).map { it.text ?: it.name }
        assertEquals(listOf("four.bin", "three", "two.bin", "one.bin"), names)
    }
}
