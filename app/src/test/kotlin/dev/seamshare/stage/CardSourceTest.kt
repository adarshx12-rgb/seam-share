package dev.seamshare.stage

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.test.core.app.ApplicationProvider
import dev.seamshare.core.ItemBody
import dev.seamshare.core.Kind
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class CardSourceTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    private val realFreeSpace = OutgoingCache.freeSpace

    @Before
    fun provider() {
        Robolectric.setupContentProvider(FakeDocs::class.java, FakeDocs.AUTHORITY)
        // Plenty of room, whatever this machine's disk holds; tests of the reserve pass their own.
        OutgoingCache.freeSpace = { Long.MAX_VALUE / 4 }
    }

    @After
    fun restoreFreeSpace() {
        OutgoingCache.freeSpace = realFreeSpace
    }

    /** Registers [authority] as one of SeamShare's own providers (serving [FakeDocs]). */
    private fun ownProvider(authority: String = "dev.seamshare.test.own"): String {
        Robolectric.setupContentProvider(FakeDocs::class.java, authority)
        shadowOf(context.packageManager).addOrUpdateProvider(
            ProviderInfo().apply {
                this.authority = authority
                packageName = context.packageName
                name = FakeDocs::class.java.name
            },
        )
        return authority
    }

    private fun clipboardUri(uri: Uri) =
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newRawUri("x", uri))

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
        assertEquals("Only the first 100 were added", card.note)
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
    fun aCardSaysWhichDocumentsCouldNotBeRead() {
        val one = CardSource.fromUris(context, listOf(doc("unopenable"), doc("photo"))) as Card.Ready
        assertEquals("Couldn't read locked.bin", one.note)
        val two = CardSource.fromUris(context, listOf(doc("unopenable"), doc("broken"), doc("photo"))) as Card.Ready
        assertEquals("Couldn't read 2 files", two.note)
        assertEquals(null, (CardSource.fromUris(context, listOf(doc("photo"))) as Card.Ready).note)
    }

    @Test
    fun nothingReadableIsSaidInsteadOfTheEmptyHint() {
        assertEquals(Card.Unreadable("Couldn't read locked.bin"), CardSource.fromUris(context, listOf(doc("unopenable"))))
        assertEquals(Card.Unreadable("Couldn't read that file"), CardSource.fromUris(context, listOf(doc("broken"))))
    }

    @Test
    fun aSendWithANonContentStreamFallsBackToItsText() {
        val share = Intent(Intent.ACTION_SEND)
            .putExtra(Intent.EXTRA_STREAM, Uri.parse("file:///sdcard/a.txt"))
            .putExtra(Intent.EXTRA_TEXT, "meet at 6")
        val card = CardSource.fromShareIntent(context, share) as Card.Ready
        assertEquals("meet at 6", card.items.single().text)
    }

    @Test
    fun theServingAuthorityDropsAUserIdPrefix() {
        assertEquals("a.b", servingAuthority("a.b"))
        assertEquals("a.b", servingAuthority("0@a.b"))
        assertEquals("a.b", servingAuthority("10@x@a.b"))
        assertNull(servingAuthority(null))
        assertNull(servingAuthority("0@"))
    }

    @Test
    fun aUserIdPrefixDoesNotGetPastTheOwnDocumentCheck() {
        val own = ownProvider()
        val prefixed = Uri.parse("content://0@$own/photo")
        assertEquals(Card.Unreadable(REFUSED_SHARE), CardSource.fromShareIntent(context, send(prefixed)))
        assertEquals(Card.Unreadable(REFUSED_SHARE), CardSource.fromShareIntent(context, sendMultiple(listOf(prefixed))))
    }

    @Test
    fun ownDocumentsOnTheClipboardAreRefused() {
        val own = ownProvider()
        clipboardUri(Uri.parse("content://$own/photo"))
        assertSame(Card.None, CardSource.fromClipboard(context))
        clipboardUri(Uri.parse("content://0@$own/photo"))
        assertSame(Card.None, CardSource.fromClipboard(context))
        clipboardUri(doc("photo")) // control: another app's image still makes a card
        assertEquals("photo.jpg", (CardSource.fromClipboard(context) as Card.Ready).items.single().meta.name)
    }

    @Test
    fun aClipboardImageThatCannotBeReadShowsTheEmptyHint() {
        clipboardUri(doc("gonephoto"))
        assertSame(Card.None, CardSource.fromClipboard(context))
        // A pick of the same document still says it could not be read.
        assertEquals(Card.Unreadable("Couldn't read gone.jpg"), CardSource.fromUris(context, listOf(doc("gonephoto"))))
    }

    @Test
    fun aSendOfARefusedStreamFallsBackToItsTextAndSaysTheFileWasNotTaken() {
        val own = ownProvider()
        val share = send(Uri.parse("content://$own/photo")).putExtra(Intent.EXTRA_TEXT, "meet at 6")
        val card = CardSource.fromShareIntent(context, share) as Card.Ready
        assertEquals("meet at 6", card.items.single().text)
        assertEquals(REFUSED_SHARE, card.note)
    }

    @Test
    fun cancellingWakesACopyBlockedInARead() {
        val before = outgoing()
        val blocked = BlockingStream()
        val closer = StreamCloser()
        var result: File? = File("not run")
        val worker = Thread { result = closer.use { OutgoingCache.copyFrom(context, { blocked }) } }
        worker.start()
        assertTrue(blocked.reading.await(5, TimeUnit.SECONDS))
        closer.cancel() // the load was cancelled: an interrupt alone would not wake the read
        worker.join(5_000)
        assertFalse(worker.isAlive)
        assertNull(result)
        assertTrue(blocked.closed)
        assertEquals(before, outgoing())
    }

    @Test
    fun aStreamRegisteredAfterCancelIsClosedAtOnce() {
        val closer = StreamCloser().apply { cancel() }
        val blocked = BlockingStream()
        assertNull(closer.use { OutgoingCache.copyFrom(context, { blocked }) })
        assertTrue(blocked.closed)
    }

    @Test
    fun aShareOfSeamSharesOwnDocumentsIsRefusedAndSaysSoButAPickIsNot() {
        val own = ownProvider()
        val mine = Uri.parse("content://$own/photo")
        assertEquals(Card.Unreadable("Can't take that file from another app — use + Files"), CardSource.fromShareIntent(context, send(mine)))
        assertEquals(Card.Unreadable(REFUSED_SHARE), CardSource.fromShareIntent(context, sendMultiple(listOf(mine))))
        assertEquals("photo.jpg", (CardSource.fromUris(context, listOf(mine)) as Card.Ready).items.single().meta.name)
    }

    @Test
    fun aShareWithSomeFilesRefusedKeepsTheRestAndSaysSo() {
        val mine = Uri.parse("content://${ownProvider()}/photo")
        val card = CardSource.fromShareIntent(context, sendMultiple(listOf(mine, doc("photo")))) as Card.Ready
        assertEquals(listOf("photo.jpg"), card.items.map { it.meta.name })
        assertEquals("Some files couldn't be added — use + Files", card.note)
        // Beside another reason, each on its own line.
        val both = CardSource.fromShareIntent(context, sendMultiple(listOf(mine, doc("unopenable"), doc("photo")))) as Card.Ready
        assertEquals("Couldn't read locked.bin\n$SOME_REFUSED", both.note)
        // Refused and unreadable, with nothing left: the refusal is what is said.
        assertEquals(Card.Unreadable(REFUSED_SHARE), CardSource.fromShareIntent(context, sendMultiple(listOf(mine, doc("unopenable")))))
    }

    // --- media files handed over by a share or the clipboard (a confused deputy) ---

    /** [FakeDocs] standing in for MediaStore (`photo` is another app's; `saved` is SeamShare's own). */
    private fun media(path: String): Uri {
        Robolectric.setupContentProvider(FakeDocs::class.java, MediaStore.AUTHORITY)
        return Uri.parse("content://${MediaStore.AUTHORITY}/$path")
    }

    @Test
    fun onlyMediaStoreUrisAreCheckedForTheSendersAccess() {
        assertTrue(isMediaStoreUri("media"))
        assertTrue(isMediaStoreUri("0@media")) // as ContentResolver reads it
        assertFalse(isMediaStoreUri("com.android.providers.downloads.documents"))
        assertFalse(isMediaStoreUri("media.example"))
        assertFalse(isMediaStoreUri(null))
    }

    @Test
    fun aNoFromAndroidAlwaysRefuses() {
        val ownerNeverAsked = { error("the owner is not looked up") }
        assertFalse(mediaUriAllowed(callerCanRead = false, conclusive = true, ownerNeverAsked, "dev.seamshare"))
        assertFalse(mediaUriAllowed(callerCanRead = false, conclusive = false, ownerNeverAsked, "dev.seamshare"))
    }

    @Test
    fun aYesFromTheFullCheckDecides() {
        assertTrue(mediaUriAllowed(callerCanRead = true, conclusive = true, { error("the owner is not looked up") }, "dev.seamshare"))
    }

    @Test
    fun aYesFromTheShallowCheckStillRefusesMediaFilesSeamShareSaved() {
        assertFalse(mediaUriAllowed(callerCanRead = true, conclusive = false, { "dev.seamshare" }, "dev.seamshare"))
        assertTrue(mediaUriAllowed(callerCanRead = true, conclusive = false, { "com.google.android.GoogleCamera" }, "dev.seamshare"))
    }

    @Test
    fun otherwiseMediaFilesSeamShareSavedAreRefused() {
        assertFalse(mediaUriAllowed(callerCanRead = null, conclusive = false, { "dev.seamshare" }, "dev.seamshare"))
        assertTrue(mediaUriAllowed(callerCanRead = null, conclusive = false, { "com.google.android.GoogleCamera" }, "dev.seamshare"))
        assertTrue(mediaUriAllowed(callerCanRead = null, conclusive = false, { null }, "dev.seamshare")) // no owner recorded
    }

    @Test
    fun aSharedMediaFileFollowsTheSendersAccess() {
        val saved = media("saved")
        val theirs = media("photo")
        val shallowYes = CallerAccess(conclusive = false) { true }
        val fullYes = CallerAccess(conclusive = true) { true }
        val no = CallerAccess(conclusive = true) { false }
        assertEquals(Card.Unreadable(REFUSED_SHARE), CardSource.fromShareIntent(context, send(saved), shallowYes))
        assertEquals(Card.Unreadable(REFUSED_SHARE), CardSource.fromShareIntent(context, send(saved), caller = null))
        assertEquals("received.jpg", (CardSource.fromShareIntent(context, send(saved), fullYes) as Card.Ready).label)
        assertEquals("photo.jpg", (CardSource.fromShareIntent(context, send(theirs), shallowYes) as Card.Ready).label)
        assertEquals(Card.Unreadable(REFUSED_SHARE), CardSource.fromShareIntent(context, send(theirs), no))
    }

    @Test
    fun aMediaFileSeamShareSavedOnTheClipboardShowsTheEmptyHint() {
        clipboardUri(media("saved"))
        assertSame(Card.None, CardSource.fromClipboard(context)) // only a share says it was refused
    }

    private fun outgoing(): Set<String> = File(context.cacheDir, "outgoing").list().orEmpty().toSet()

    @Test
    fun aCopyStopsAtItsSizeCapAndLeavesNothing() {
        val before = outgoing()
        assertNull(OutgoingCache.copyFrom(context, { ByteArrayInputStream(ByteArray(1000)) }, maxBytes = 999))
        assertEquals(before, outgoing())
        val ok = OutgoingCache.copyFrom(context, { ByteArrayInputStream(ByteArray(1000)) }, maxBytes = 1000)!!
        assertEquals(1000L, ok.length())
        OutgoingCache.release(ok)
    }

    @Test
    fun aCopyStopsBeforeItWouldLeaveTooLittleFreeSpace() {
        val before = outgoing()
        val room = { _: File -> 1_500L } // 500 bytes above a 1000-byte reserve
        assertNull(OutgoingCache.copyFrom(context, { ByteArrayInputStream(ByteArray(600)) }, minFreeBytes = 1_000, usableSpace = room))
        assertEquals(before, outgoing())
        val ok = OutgoingCache.copyFrom(context, { ByteArrayInputStream(ByteArray(400)) }, minFreeBytes = 1_000, usableSpace = room)!!
        OutgoingCache.release(ok)
    }

    @Test
    fun anEndlessCopyStopsWhenCancelledAndDeletesItsPartialFile() {
        val before = outgoing()
        var result: File? = File("not run")
        var reads = 0
        val endless = object : InputStream() {
            override fun read() = 0
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (++reads == 50) Thread.currentThread().interrupt() // the load was cancelled
                return len
            }
        }
        val worker = Thread { result = OutgoingCache.copyFrom(context, { endless }) }
        worker.start()
        worker.join(10_000)
        assertFalse(worker.isAlive)
        assertNull(result)
        assertTrue(reads in 50..51)
        assertEquals(before, outgoing())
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

/** A stream whose first read blocks until it is closed, then fails as a closed pipe does. */
class BlockingStream : InputStream() {
    val reading = CountDownLatch(1)
    private val closedLatch = CountDownLatch(1)
    val closed: Boolean get() = closedLatch.count == 0L

    override fun read(): Int = throw UnsupportedOperationException()

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        reading.countDown()
        // Ignores interrupts, like a read blocked in the kernel; gives up after 10 s so a broken test cannot hang.
        var interrupted = false
        try {
            val end = System.nanoTime() + 10_000_000_000L
            while (closedLatch.count > 0) {
                if (System.nanoTime() > end) return -1
                try {
                    closedLatch.await(100, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
            throw IOException("stream closed")
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    override fun close() {
        closedLatch.countDown()
    }
}

/**
 * Documents: `photo` (5 bytes), `hostile` (a path in its name), `nosize` (no SIZE), `broken`
 * (query throws), `unopenable`, `gonephoto` (an image that cannot be opened), `saved` (an image
 * whose MediaStore owner is SeamShare itself).
 */
class FakeDocs : ContentProvider() {
    private data class Doc(val name: String?, val size: Long?, val mime: String, val bytes: ByteArray, val owner: String? = null, val mine: Boolean = false)

    private val docs = mapOf(
        "photo" to Doc("photo.jpg", 5, "image/jpeg", "hello".toByteArray(), owner = "com.example.camera"),
        "hostile" to Doc("../../evil name.pdf", 3, "application/pdf", "pdf".toByteArray()),
        "nosize" to Doc("clip.mp4", null, "video/mp4", "hello video".toByteArray()),
        "unopenable" to Doc("locked.bin", 3, "application/octet-stream", ByteArray(3)),
        "gonephoto" to Doc("gone.jpg", 3, "image/jpeg", ByteArray(3)),
        "saved" to Doc("received.jpg", 5, "image/jpeg", "hello".toByteArray(), mine = true),
    )

    private fun docOf(uri: Uri): Doc? = docs[uri.lastPathSegment]

    override fun onCreate() = true

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor? {
        if (uri.lastPathSegment == "broken") throw SecurityException("no grant")
        val d = docOf(uri) ?: return null
        if (projection?.contentEquals(arrayOf(MediaStore.MediaColumns.OWNER_PACKAGE_NAME)) == true) {
            val owner = if (d.mine) context!!.packageName else d.owner // the app's package (Robolectric's, under test)
            return MatrixCursor(arrayOf(MediaStore.MediaColumns.OWNER_PACKAGE_NAME)).apply { addRow(arrayOf<Any?>(owner)) }
        }
        return MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).apply { addRow(arrayOf<Any?>(d.name, d.size)) }
    }

    override fun getType(uri: Uri): String? = docOf(uri)?.mime

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (closed || uri.lastPathSegment == "unopenable" || uri.lastPathSegment == "gonephoto") throw FileNotFoundException("no grant")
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
