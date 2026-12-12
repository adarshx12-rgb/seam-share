package dev.seamshare.inbox

import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ContentProvider
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.nio.file.Files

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
        assertEquals(Arrival(row, copied = true), withTimeout(5_000) { arrival.await() })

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
    fun aLinkThatIsNotAWebAddressIsCopiedAsPlainTextWithoutAUri() = runBlocking {
        val hostile = listOf(
            "file:///data/data/dev.seamshare/databases/seamshare.db",
            "content://dev.seamshare.provider/secret",
            "javascript:alert(1)",
            "https:///no-host",
        )
        hostile.forEachIndexed { i, link ->
            inbox.text(peer, ItemMeta(Kind.LINK, "link", link.length.toLong(), "text/plain"), link)
            assertEquals(Kind.LINK, rows(i + 1).first().kind)
            val clip = clip()
            assertNull(link, clip.getItemAt(0).uri)
            assertEquals(link, clip.getItemAt(0).text.toString())
            assertFalse(link, clip.description.hasMimeType(ClipDescription.MIMETYPE_TEXT_URILIST))
        }
    }

    @Test
    fun aWebLinkIsAttachedAsAUri() = runBlocking {
        inbox.text(peer, ItemMeta(Kind.LINK, "link", 19, "text/plain"), "https://example.com")
        rows(1)
        assertEquals(Uri.parse("https://example.com"), clip().getItemAt(0).uri)
    }

    @Test
    fun theShelfRowUsesTheNameAndSizeMediaStoreStored() = runBlocking {
        Robolectric.setupContentProvider(FakeMediaStore::class.java, MediaStore.AUTHORITY)
        val meta = ItemMeta(Kind.IMAGE, "../photo.jpg", 3, "image/jpeg")
        for (i in 0 until 2) {
            val sink = inbox.openFile(peer, meta)
            sink.out.write(byteArrayOf(1, 2, 3))
            sink.commit()
        }
        val names = rows(2).map { it.name }
        assertEquals(listOf("photo (1).jpg", "photo.jpg"), names) // newest first
        assertTrue(rows(2).all { it.size == 3L })
    }

    @Test
    fun aZeroSizeFromMediaStoreForAFileWithBytesUsesTheCountedSize() = runBlocking {
        Robolectric.setupContentProvider(FakeMediaStore::class.java, MediaStore.AUTHORITY)
        FakeMediaStore.reportZeroSize = true
        try {
            val sink = inbox.openFile(peer, ItemMeta(Kind.IMAGE, "photo.jpg", 3, "image/jpeg"))
            sink.out.write(byteArrayOf(1, 2, 3))
            sink.commit()
            assertEquals(3L, rows(1).single().size)
        } finally {
            FakeMediaStore.reportZeroSize = false
        }
    }

    @Test
    fun aToolResultIsSavedThroughTheSameInsertAndNumberedLikeAReceivedFile() {
        Robolectric.setupContentProvider(FakeMediaStore::class.java, MediaStore.AUTHORITY)
        val first = saveToMediaStore(context.contentResolver, "a-small.jpg", "image/jpeg", byteArrayOf(1, 2, 3).inputStream())
        val second = saveToMediaStore(context.contentResolver, "a-small.jpg", "image/jpeg", byteArrayOf(4).inputStream())
        val names = listOf(first, second).map { uri ->
            context.contentResolver.query(uri, null, null, null, null)!!.use { c -> c.moveToFirst(); c.getString(0) }
        }
        assertEquals(listOf("a-small.jpg", "a-small (1).jpg"), names)
        // (The fake opens every file truncated, so the bytes are checked through its size column.)
        assertEquals(3L, context.contentResolver.query(first, null, null, null, null)!!.use { c -> c.moveToFirst(); c.getLong(1) })
    }

    @Test
    fun aSaveThatCannotReadItsSourceLeavesNothingBehind() {
        Robolectric.setupContentProvider(FakeMediaStore::class.java, MediaStore.AUTHORITY)
        val failing = object : java.io.InputStream() {
            override fun read(): Int = throw java.io.IOException("gone")
        }
        org.junit.Assert.assertThrows(java.io.IOException::class.java) {
            saveToMediaStore(context.contentResolver, "x.pdf", "application/pdf", failing)
        }
        // The pending row was deleted: the next save takes the plain name.
        val uri = saveToMediaStore(context.contentResolver, "x.pdf", "application/pdf", byteArrayOf(1).inputStream())
        assertEquals("x.pdf", context.contentResolver.query(uri, null, null, null, null)!!.use { c -> c.moveToFirst(); c.getString(0) })
    }

    @Test
    fun failedAddsAFailedRowAndDoesNotEmit() = runBlocking {
        val emitted = mutableListOf<Arrival>()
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
    fun aFileThatWouldLeaveLessThan200MbFreeIsRefusedBeforeAnythingIsWritten() {
        Robolectric.setupContentProvider(FakeMediaStore::class.java, MediaStore.AUTHORITY)
        val free = 1_000L shl 20
        val tight = MediaStoreInbox(context, shelf, clock, freeBytes = { free })
        org.junit.Assert.assertThrows(java.io.IOException::class.java) {
            tight.openFile(peer, ItemMeta(Kind.VIDEO, "big.mp4", free - (200L shl 20) + 1, "video/mp4"))
        }
        // Just within the reserve: the file is taken (and given back here).
        tight.openFile(peer, ItemMeta(Kind.VIDEO, "fits.mp4", free - (200L shl 20), "video/mp4")).abort()
    }

    @Test
    fun theReserveRule() {
        assertTrue(roomFor(0, RECEIVE_RESERVE_BYTES))
        assertFalse(roomFor(1, RECEIVE_RESERVE_BYTES))
        assertTrue(roomFor(100, RECEIVE_RESERVE_BYTES + 100))
        assertFalse(roomFor(0, 0))
        assertEquals(200L * 1024 * 1024, RECEIVE_RESERVE_BYTES)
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

/**
 * Just enough of MediaStore for [MediaStoreInbox.openFile]: rows in memory, files in a temp
 * directory, and a second file of the same name stored as `name (1).ext`, as MediaStore does.
 */
class FakeMediaStore : ContentProvider() {
    private class Row(val name: String, val file: File)

    private val rows = HashMap<Long, Row>()
    private var nextId = 1L
    private val dir by lazy { Files.createTempDirectory("media").toFile() }

    override fun onCreate() = true

    override fun insert(uri: Uri, values: ContentValues?): Uri {
        val wanted = values!!.getAsString(MediaStore.MediaColumns.DISPLAY_NAME)
        var name = wanted
        var n = 1
        while (rows.values.any { it.name == name }) {
            name = wanted.substringBeforeLast('.') + " (${n++})." + wanted.substringAfterLast('.')
        }
        val id = nextId++
        rows[id] = Row(name, File(dir, "$id"))
        return ContentUris.withAppendedId(uri, id)
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
        ParcelFileDescriptor.open(
            rows.getValue(ContentUris.parseId(uri)).file,
            ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE,
        )

    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) =
        if (ContentUris.parseId(uri) in rows) 1 else 0

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor {
        val row = rows.getValue(ContentUris.parseId(uri))
        val cols = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE)
        return MatrixCursor(cols).apply { addRow(arrayOf<Any>(row.name, if (reportZeroSize) 0L else row.file.length())) }
    }

    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) =
        if (rows.remove(ContentUris.parseId(uri)) != null) 1 else 0

    override fun getType(uri: Uri): String? = null

    companion object {
        /** Report SIZE 0, as MediaStore may before it has measured a new file. */
        @Volatile
        var reportZeroSize = false
    }
}
