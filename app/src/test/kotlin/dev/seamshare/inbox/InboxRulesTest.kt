package dev.seamshare.inbox

import android.content.Intent
import android.net.Uri
import dev.seamshare.core.Kind
import dev.seamshare.data.Direction
import dev.seamshare.data.ShelfItem
import dev.seamshare.data.ShelfState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class InboxRulesTest {
    private val guess = mapOf("png" to "image/png", "mp4" to "video/mp4", "pdf" to "application/pdf")::get

    @Test
    fun mimeUsesDeclaredTypeWhenValid() {
        assertEquals("image/png", chooseMime("image/png", "a.bin", guess))
        assertEquals("application/vnd.ms-excel", chooseMime("Application/VND.ms-excel", "a", guess))
        assertEquals("text/plain", chooseMime("text/plain; charset=utf-8", "a.pdf", guess))
    }

    @Test
    fun mimeFallsBackToExtensionThenOctetStream() {
        assertEquals("video/mp4", chooseMime("", "clip.MP4", guess))
        assertEquals("application/pdf", chooseMime("not a type", "doc.pdf", guess))
        assertEquals("application/pdf", chooseMime("*/*", "doc.pdf", guess))
        assertEquals("application/pdf", chooseMime("image/", "doc.pdf", guess))
        assertEquals("application/pdf", chooseMime("image/png\nx", "doc.pdf", guess))
        assertEquals("application/octet-stream", chooseMime("", "evil name.bin", guess))
        assertEquals("application/octet-stream", chooseMime("bad", "noext", guess))
    }

    @Test
    fun folderFollowsMimePrefix() {
        assertEquals("Pictures/SeamShare/", folderFor("image/png").relativePath)
        assertEquals("Movies/SeamShare/", folderFor("video/mp4").relativePath)
        assertEquals("Download/SeamShare/", folderFor("application/octet-stream").relativePath)
        assertEquals("Download/SeamShare/", folderFor("audio/mpeg").relativePath)
        assertEquals("Download/SeamShare/", folderFor("text/plain").relativePath)
    }

    private fun item(kind: Kind, text: String? = null, uri: String? = null, mime: String = "text/plain", name: String = "n") = ShelfItem(
        rowId = 1, direction = Direction.RECEIVED, peerId = "p", peerName = "Pixel", kind = kind, name = name,
        size = 1, mime = mime, text = text, uri = uri, state = ShelfState.OK, atMs = 0,
    )

    @Test
    fun plainTextOpensNothing() {
        assertNull(openIntentFor(item(Kind.TEXT, text = "https://example.com")))
    }

    @Test
    fun httpAndHttpsLinksOpenInABrowser() {
        for (link in listOf("https://example.com", "http://example.com/a?b=c", "HTTPS://Example.com")) {
            val intent = openIntentFor(item(Kind.LINK, text = link))!!
            assertEquals(Intent.ACTION_VIEW, intent.action)
            assertEquals(Uri.parse(link), intent.data)
            assertTrue(intent.hasCategory(Intent.CATEGORY_BROWSABLE))
            assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        }
    }

    @Test
    fun otherLinksOpenNothing() {
        for (link in listOf("javascript:alert(1)", "file:///sdcard/x", "content://evil/x", "intent://x#Intent;end", "https://", "")) {
            assertNull(link, openIntentFor(item(Kind.LINK, text = link)))
        }
        assertNull(openIntentFor(item(Kind.LINK, text = null)))
    }

    @Test
    fun filesOpenTheirContentUriWithAReadGrant() {
        val uri = "content://media/external_primary/downloads/42"
        for (kind in listOf(Kind.FILE, Kind.IMAGE, Kind.VIDEO)) {
            val intent = openIntentFor(item(kind, uri = uri, mime = "application/pdf", name = "report.pdf"))!!
            assertEquals(Intent.ACTION_VIEW, intent.action)
            assertEquals(Uri.parse(uri), intent.data)
            assertEquals("application/pdf", intent.type)
            assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
            assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        }
    }

    @Test
    fun filesWithoutAContentUriOpenNothing() {
        assertNull(openIntentFor(item(Kind.FILE, uri = null)))
        assertNull(openIntentFor(item(Kind.FILE, uri = "file:///sdcard/x")))
        assertNull(openIntentFor(item(Kind.FILE, uri = "content://media/1").copy(state = ShelfState.FAILED)))
    }

    @Test
    fun aReceivedFileOpensAsItsSavedNameSaysNotAsTheSenderLabelledIt() {
        val uri = "content://media/external_primary/downloads/42"
        // The sender called an installer package a JPEG: it opens as what its saved name says.
        val sneaky = item(Kind.IMAGE, uri = uri, mime = "image/jpeg", name = "photo.jpg.apk")
        assertEquals("application/vnd.android.package-archive", openType(sneaky, mapOf("apk" to "application/vnd.android.package-archive")::get))
        assertEquals("application/pdf", openType(item(Kind.FILE, uri = uri, mime = "image/png", name = "a.PDF"), guess))
        assertEquals("application/octet-stream", openType(item(Kind.FILE, uri = uri, mime = "image/png", name = "noext"), guess))
        assertEquals("application/octet-stream", openType(item(Kind.FILE, uri = uri, mime = "image/png", name = "a.weird"), guess))
        // A sent file keeps the type its own provider gave.
        assertEquals("image/png", openType(item(Kind.FILE, uri = uri, mime = "image/png", name = "noext").copy(direction = Direction.SENT), guess))
    }
}
