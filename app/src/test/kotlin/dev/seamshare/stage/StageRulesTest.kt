package dev.seamshare.stage

import android.net.Uri
import dev.seamshare.core.Endpoint
import dev.seamshare.core.ItemBody
import dev.seamshare.core.Kind
import dev.seamshare.core.MAX_TEXT_BYTES
import dev.seamshare.core.Peer
import dev.seamshare.core.PeerStatus
import dev.seamshare.core.PortalSpot
import dev.seamshare.net.NearbyDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Robolectric only for android.net.Uri. */
@RunWith(RobolectricTestRunner::class)
class StageRulesTest {
    private fun ready(card: Card) = card as Card.Ready

    @Test
    fun theScreenStaysOnWhileASendOrAToolRuns() {
        assertEquals(false, keepsScreenOn(sending = false, toolRunning = false))
        assertEquals(true, keepsScreenOn(sending = true, toolRunning = false))
        assertEquals(true, keepsScreenOn(sending = false, toolRunning = true))
    }

    @Test
    fun textIsATextNamedText() {
        val item = ready(cardForText("meet at 6, gate 2")).items.single()
        assertEquals(Kind.TEXT, item.meta.kind)
        assertEquals("Text", item.meta.name)
        assertEquals("text/plain", item.meta.mime)
        assertEquals(17L, item.meta.size)
        assertEquals("meet at 6, gate 2", (item.body as ItemBody.Text).text)
        assertEquals("meet at 6, gate 2", item.text)
        assertNull(item.uri)
    }

    @Test
    fun textSizeIsInUtf8Bytes() {
        assertEquals(6L, ready(cardForText("café!")).items.single().meta.size)
    }

    @Test
    fun aLinkIsNamedAfterItsHost() {
        val card = ready(cardForText("  https://www.example.com/a?b=c  "))
        val item = card.items.single()
        assertEquals(Kind.LINK, item.meta.kind)
        assertEquals("www.example.com", item.meta.name)
        assertEquals("https://www.example.com/a?b=c", item.text)
        assertEquals("https://www.example.com/a?b=c", card.label)
    }

    @Test
    fun tooMuchTextBecomesClipboardTxt() {
        val big = "x".repeat(MAX_TEXT_BYTES + 1)
        val item = ready(cardForText(big)).items.single()
        assertEquals(Kind.FILE, item.meta.kind)
        assertEquals("clipboard.txt", item.meta.name)
        assertEquals("text/plain", item.meta.mime)
        assertEquals(MAX_TEXT_BYTES + 1L, item.meta.size)
        assertNull(item.text)
        val read = (item.body as ItemBody.Stream).open().use { it.readBytes() }
        assertEquals(MAX_TEXT_BYTES + 1, read.size)
    }

    @Test
    fun emptyOrBlankTextIsNoCard() {
        assertSame(Card.None, cardForText(null))
        assertSame(Card.None, cardForText(""))
        assertSame(Card.None, cardForText(" \n\t"))
    }

    @Test
    fun kindFollowsMime() {
        assertEquals(Kind.IMAGE, kindForMime("image/heic"))
        assertEquals(Kind.VIDEO, kindForMime("video/mp4"))
        assertEquals(Kind.FILE, kindForMime("application/pdf"))
        assertEquals(Kind.FILE, kindForMime("audio/mpeg"))
    }

    @Test
    fun mimeFromProviderElseExtensionElseOctetStream() {
        val guess = mapOf("pdf" to "application/pdf")::get
        assertEquals("image/png", mimeFor("Image/PNG", "x.pdf", guess))
        assertEquals("application/pdf", mimeFor(null, "Report.PDF", guess))
        assertEquals("application/pdf", mimeFor("*/*", "a.pdf", guess))
        assertEquals("application/octet-stream", mimeFor(null, "noext", guess))
        assertEquals("application/octet-stream", mimeFor("", "a.xyz", guess))
    }

    @Test
    fun onlyContentUrisAreAccepted() {
        assertTrue(isContentUri(Uri.parse("content://media/external/images/1")))
        assertTrue(isContentUri(Uri.parse("CONTENT://media/1")))
        for (bad in listOf("file:///sdcard/a.jpg", "https://example.com/a.jpg", "/sdcard/a.jpg", "android.resource://x/1")) {
            assertTrue(bad, !isContentUri(Uri.parse(bad)))
        }
        assertTrue(!isContentUri(null))
    }

    @Test
    fun acceptedUrisDropOtherSchemesAndDuplicatesAndStopAt100() {
        val good = (0 until 150).map { Uri.parse("content://docs/$it") }
        val mixed = listOf(Uri.parse("file:///etc/hosts"), null, good[0], good[0]) + good
        val accepted = acceptedUris(mixed)
        assertEquals(MAX_SHARE_ITEMS, accepted.size)
        assertEquals(good.take(100), accepted)
    }

    @Test
    fun progressIsBytesOverTheWholeCardPast2Gb() {
        val gb = 1L shl 30
        val total = 5 * gb // two items: 3 GiB and 2 GiB
        assertEquals(0f, sendProgress(0, 0, 3 * gb, total), 0f)
        assertEquals(0.3f, sendProgress(0, (1.5 * gb).toLong(), 3 * gb, total), 1e-6f)
        assertEquals(0.6f, sendProgress(3 * gb, 0, 2 * gb, total), 1e-6f)
        assertEquals(0.8f, sendProgress(3 * gb, gb, 2 * gb, total), 1e-6f)
        assertEquals(1f, sendProgress(3 * gb, 2 * gb, 2 * gb, total), 0f)
    }

    @Test
    fun progressCapsATextRequestAtItsSizeAndHandlesAnEmptyCard() {
        assertEquals(0.5f, sendProgress(0, 80, 50, 100), 0f) // the JSON request is bigger than the text
        assertEquals(1f, sendProgress(0, 0, 0, 0), 0f)
    }

    private fun device(id: String, name: String) = NearbyDevice(id, name, Endpoint("10.0.0.2", 4000), visible = true)

    @Test
    fun portalsAreTrustedNearbyByNameThenId() {
        val nearby = listOf(device("c", "Pixel"), device("a", "Pixel"), device("b", "Alpha"), device("x", "Stranger"), device("z", "Blocked"))
        val known = listOf(
            Peer("a", "Pixel", PeerStatus.TRUSTED, ByteArray(32)),
            Peer("b", "Alpha", PeerStatus.TRUSTED, ByteArray(32)),
            Peer("c", "Pixel", PeerStatus.TRUSTED, ByteArray(32)),
            Peer("z", "Blocked", PeerStatus.BLOCKED, null),
            Peer("gone", "Away", PeerStatus.TRUSTED, ByteArray(32)),
        )
        val portals = portalsOf(nearby, known, SendPhase.Idle, null)
        assertEquals(listOf("b", "a", "c"), portals.map { it.device.id })
        assertTrue(portals.all { it.progress == null })
    }

    @Test
    fun onlyTheTargetPortalShowsProgress() {
        val nearby = listOf(device("a", "A"), device("b", "B"))
        val known = nearby.map { Peer(it.id, it.name, PeerStatus.TRUSTED, ByteArray(32)) }
        assertEquals(listOf(null, 0.25f), portalsOf(nearby, known, SendPhase.Sending("b", 0.25f), null).map { it.progress })
        assertEquals(listOf(1f, null), portalsOf(nearby, known, SendPhase.Done("a", anyFailed = true), null).map { it.progress })
    }

    @Test
    fun theTargetPortalStaysWhileItsSendRunsEvenIfDiscoveryDropsIt() {
        val a = device("a", "A")
        val b = device("b", "B")
        val known = listOf(a, b).map { Peer(it.id, it.name, PeerStatus.TRUSTED, ByteArray(32)) }
        // b dropped out of discovery mid-send: its ring stays; a, not the target, goes as before.
        assertEquals(listOf("b" to 0.5f), portalsOf(emptyList(), known, SendPhase.Sending("b", 0.5f), b).map { it.device.id to it.progress })
        assertEquals(listOf("b" to 1f), portalsOf(emptyList(), known, SendPhase.Done("b", anyFailed = true), b).map { it.device.id to it.progress })
        // Once idle again it is gone, and a target is never shown twice.
        assertEquals(emptyList<String>(), portalsOf(emptyList(), known, SendPhase.Idle, b).map { it.device.id })
        assertEquals(listOf("a", "b"), portalsOf(listOf(b, a), known, SendPhase.Sending("b", 0.5f), b).map { it.device.id })
        // A target that is not the phase's device is not pinned.
        assertEquals(emptyList<String>(), portalsOf(emptyList(), known, SendPhase.Sending("a", 0.5f), b).map { it.device.id })
    }

    @Test
    fun portalsSortIgnoringCase() {
        val nearby = listOf(device("w", "Beta"), device("x", "alpha"), device("v", "ALPHA"))
        val known = nearby.map { Peer(it.id, it.name, PeerStatus.TRUSTED, ByteArray(32)) }
        assertEquals(listOf("v", "x", "w"), portalsOf(nearby, known, SendPhase.Idle, null).map { it.device.id })
    }

    @Test
    fun flingTargetConvertsPixelsToDp() {
        val density = 3f
        val spots = listOf(PortalSpot("left", 150f, 300f), PortalSpot("right", 900f, 300f)) // px
        // 1500 px/s up is 500 dp/s: slower than the 600 dp/s a send needs.
        assertNull(flingTarget(spots, 525f, 1800f, 0f, -1500f, density))
        // 2100 px/s up is 700 dp/s: a send, straight up from the middle-left.
        assertEquals("left", flingTarget(spots, 300f, 1800f, 0f, -2100f, density))
        // Up and to the right: the path reaches the right portal's x at its y.
        assertEquals("right", flingTarget(spots, 300f, 1800f, 1200f, -3000f, density))
        assertNull(flingTarget(spots, 300f, 1800f, 0f, -2100f, 0f))
    }

    @Test
    fun aNoticeKeepsWhatIsLeftOfItsTimeAcrossARotation() {
        assertEquals(4_000L, noticeTimeLeft(sinceMs = 10_000, nowMs = 10_000, showMs = 4_000))
        assertEquals(1_500L, noticeTimeLeft(sinceMs = 10_000, nowMs = 12_500, showMs = 4_000))
        assertEquals(0L, noticeTimeLeft(sinceMs = 10_000, nowMs = 20_000, showMs = 4_000))
        assertEquals(4_000L, noticeTimeLeft(sinceMs = 10_000, nowMs = 5_000, showMs = 4_000)) // after a reboot
    }
}
