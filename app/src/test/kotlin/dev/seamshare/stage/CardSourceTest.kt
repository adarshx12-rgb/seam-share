package dev.seamshare.stage

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.test.core.app.ApplicationProvider
import dev.seamshare.core.ItemBody
import dev.seamshare.core.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.io.FileNotFoundException

@RunWith(RobolectricTestRunner::class)
class CardSourceTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Before
    fun provider() {
        Robolectric.setupContentProvider(FakeDocs::class.java, FakeDocs.AUTHORITY)
    }

    private fun doc(path: String): Uri = Uri.parse("content://${FakeDocs.AUTHORITY}/$path")

    private fun send(uri: Any?) = Intent(Intent.ACTION_SEND).apply {
        type = "*/*"
        when (uri) {
            is Uri -> putExtra(Intent.EXTRA_STREAM, uri)
            is String -> putExtra(Intent.EXTRA_STREAM, uri) // the wrong type
        }
    }

    private fun sendMultiple(uris: List<Uri>) = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
        type = "*/*"
        putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
    }

    private fun bytesOf(item: OutItem) = (item.body as ItemBody.Stream).open().use { it.readBytes() }

    @Test
    fun aSharedPhotoIsAnImageCard() {
        val card = CardSource.fromShareIntent(context, send(doc("photo"))) as Card.Ready
        val item = card.items.single()
        assertEquals(Kind.IMAGE, item.meta.kind)
        assertEquals("photo.jpg", item.meta.name)
        assertEquals(5L, item.meta.size)
        assertEquals("image/jpeg", item.meta.mime)
        assertEquals(doc("photo").toString(), item.uri)
        assertEquals(null, item.text)
        assertEquals("photo.jpg", card.label)
        assertEquals(doc("photo"), card.thumbnail)
        assertEquals("hello", String(bytesOf(item)))
    }

    @Test
    fun theRawNameIsSentAndOnlyTheLabelIsSanitised() {
        val card = CardSource.fromUris(context, listOf(doc("hostile"))) as Card.Ready
        assertEquals("../../evil name.pdf", card.items.single().meta.name)
        assertEquals("evil name.pdf", card.label)
        assertEquals(Kind.FILE, card.items.single().meta.kind)
    }

    @Test
    fun anUnknownSizeIsMeasuredByCopyingIntoTheCache() {
        val card = CardSource.fromUris(context, listOf(doc("nosize"))) as Card.Ready
        val item = card.items.single()
        assertEquals(11L, item.meta.size)
        assertEquals(Kind.VIDEO, item.meta.kind)
        val copy = ((item.body as ItemBody.Stream).open as CachedFile).file
        assertEquals(File(context.cacheDir, "outgoing"), copy.parentFile)
        assertEquals("hello video", String(bytesOf(item)))
        releaseItems(card.items)
        assertFalse(copy.exists())
    }

    @Test
    fun sweepKeepsLiveCopiesAndDeletesOthers() {
        val card = CardSource.fromUris(context, listOf(doc("nosize"))) as Card.Ready
        val live = ((card.items.single().body as ItemBody.Stream).open as CachedFile).file
        val stale = File(live.parentFile, "left-by-a-dead-process").apply { writeText("x") }
        OutgoingCache.sweep(context)
        assertTrue(live.exists())
        assertFalse(stale.exists())
        releaseItems(card.items)
    }

    @Test
    fun fileAndOtherSchemesAreRefused() {
        assertSame(Card.None, CardSource.fromShareIntent(context, send(Uri.parse("file:///data/data/dev.seamshare/databases/seamshare.db"))))
        assertSame(Card.None, CardSource.fromShareIntent(context, send(Uri.parse("https://example.com/a.jpg"))))
    }

    @Test
    fun aStreamExtraOfTheWrongTypeGivesNoCard() {
        assertSame(Card.None, CardSource.fromShareIntent(context, send("content://${FakeDocs.AUTHORITY}/photo")))
    }

    @Test
    fun documentsThatCannotBeQueriedOrOpenedAreSkipped() {
        val card = CardSource.fromShareIntent(context, sendMultiple(listOf(doc("broken"), doc("unopenable"), doc("photo")))) as Card.Ready
        assertEquals(listOf("photo.jpg"), card.items.map { it.meta.name })
    }

    @Test
    fun aMultiShareStopsAt100() {
        val card = CardSource.fromShareIntent(context, sendMultiple((0 until 150).map { doc("photo?n=$it") })) as Card.Ready
        assertEquals(100, card.items.size)
        assertEquals("100 items", card.label)
        assertEquals(null, card.thumbnail)
    }

    @Test
    fun sharedAndSelectedTextAreClassified() {
        val link = CardSource.fromShareIntent(context, Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, "https://example.com/x")) as Card.Ready
        assertEquals(Kind.LINK, link.items.single().meta.kind)
        assertEquals("example.com", link.items.single().meta.name)
        val selected = CardSource.fromShareIntent(
            context, Intent(Intent.ACTION_PROCESS_TEXT).setType("text/plain").putExtra(Intent.EXTRA_PROCESS_TEXT, "gate 2"),
        ) as Card.Ready
        assertEquals(Kind.TEXT, selected.items.single().meta.kind)
        assertEquals("gate 2", selected.items.single().text)
    }

    @Test
    fun otherIntentsGiveNoCard() {
        assertSame(Card.None, CardSource.fromShareIntent(context, Intent(Intent.ACTION_VIEW, doc("photo"))))
        assertSame(Card.None, CardSource.fromShareIntent(context, Intent(Intent.ACTION_SEND)))
        assertSame(Card.None, CardSource.fromShareIntent(context, Intent(Intent.ACTION_PROCESS_TEXT)))
    }

    @Test
    fun aPreparedDocumentIsReadFromTheDescriptorOpenedBeforehand() {
        val card = CardSource.fromUris(context, listOf(doc("photo"))) as Card.Ready
        val source = (card.items.single().body as ItemBody.Stream).open as UriSource
        source.prepare()
        FakeDocs.closed = true // the grant is gone: opening now would fail
        try {
            assertEquals("hello", String(bytesOf(card.items.single())))
        } finally {
            FakeDocs.closed = false
        }
    }
}

/** Documents: `photo` (5 bytes), `hostile` (a path in its name), `nosize` (no SIZE), `broken` (query throws), `unopenable`. */
class FakeDocs : ContentProvider() {
    private data class Doc(val name: String?, val size: Long?, val mime: String, val bytes: ByteArray)

    private val docs = mapOf(
        "photo" to Doc("photo.jpg", 5, "image/jpeg", "hello".toByteArray()),
        "hostile" to Doc("../../evil name.pdf", 3, "application/pdf", "pdf".toByteArray()),
        "nosize" to Doc("clip.mp4", null, "video/mp4", "hello video".toByteArray()),
        "unopenable" to Doc("locked.bin", 3, "application/octet-stream", ByteArray(3)),
    )

    private fun docOf(uri: Uri): Doc? = docs[uri.lastPathSegment]

    override fun onCreate() = true

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor? {
        if (uri.lastPathSegment == "broken") throw SecurityException("no grant")
        val d = docOf(uri) ?: return null
        return MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).apply { addRow(arrayOf<Any?>(d.name, d.size)) }
    }

    override fun getType(uri: Uri): String? = docOf(uri)?.mime

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (closed || uri.lastPathSegment == "unopenable") throw FileNotFoundException("no grant")
        val d = docOf(uri) ?: throw FileNotFoundException()
        val f = File.createTempFile("doc", null).apply { writeBytes(d.bytes); deleteOnExit() }
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0

    companion object {
        const val AUTHORITY = "dev.seamshare.test.docs"

        @Volatile
        var closed = false
    }
}
