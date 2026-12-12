package dev.seamshare.overlay

import android.os.Handler
import android.os.Looper
import dev.seamshare.core.Kind
import dev.seamshare.data.Direction
import dev.seamshare.data.ShelfItem
import dev.seamshare.data.ShelfState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.time.Duration

/** The arrival card's pure parts; Robolectric for `Uri` and the main looper's fake clock. */
@RunWith(RobolectricTestRunner::class)
class ArrivalRulesTest {
    private fun item(kind: Kind, text: String? = null, name: String = "Text", size: Long = 0, peer: String = "Pixel") = ShelfItem(
        rowId = 1, direction = Direction.RECEIVED, peerId = "p", peerName = peer, kind = kind, name = name, size = size,
        mime = "x/y", text = text, uri = "content://media/1".takeIf { text == null }, state = ShelfState.OK, atMs = 0,
    )

    // ---- sizes ---------------------------------------------------------------------------------

    @Test
    fun sizesUseBinaryUnitsWithOneDecimal() {
        assertEquals("0 B", humanSize(0))
        assertEquals("1023 B", humanSize(1023))
        assertEquals("1.0 KB", humanSize(1024))
        assertEquals("1.5 KB", humanSize(1536))
        assertEquals("2.0 MB", humanSize(2L * 1024 * 1024))
        assertEquals("1.0 MB", humanSize(1024L * 1024 - 1)) // never `1024.0 KB`
        assertEquals("4.7 GB", humanSize(5_000_000_000))
        assertEquals("0 B", humanSize(-5))
    }

    // ---- the card per kind ---------------------------------------------------------------------

    @Test
    fun aTextOrLinkTheClipboardDidNotTakeSaysItIsInTheShelf() {
        assertEquals("Saved to Shelf — too large to copy", arrivalCard(item(Kind.TEXT, "big"), copied = false).caption)
        assertEquals("Saved to Shelf — too large to copy", arrivalCard(item(Kind.LINK, "https://a.example/"), copied = false).caption)
        assertEquals("Copied", arrivalCaption(true))
        assertEquals("Saved to Shelf — too large to copy", arrivalCaption(false))
        assertNull(arrivalCard(item(Kind.FILE, name = "a.pdf", size = 3), copied = false).caption)
    }

    @Test
    fun textShowsItsFirstFourLinesAndCopied() {
        val card = arrivalCard(item(Kind.TEXT, "one\ntwo\r\nthree\nfour\nfive"))
        assertEquals("From Pixel", card.header)
        assertEquals("one\ntwo\nthree\nfour", card.body)
        assertEquals("Copied", card.caption)
        assertNull(card.detail)
        assertFalse(card.linkButtons || card.thumbnail || card.opensOnTap)
        assertEquals("From Pixel: one\ntwo\nthree\nfour", card.announcement)
    }

    @Test
    fun textIsCutAt500CharsWithoutSplittingASurrogatePair() {
        assertEquals("a".repeat(500), previewText("a".repeat(500)))
        assertEquals("a".repeat(500) + "…", previewText("a".repeat(501)))
        assertEquals("a".repeat(500) + "…", previewText("a".repeat(1_000_000)))
        val emoji = "a".repeat(499) + "😀" + "b"
        assertEquals("a".repeat(499) + "…", previewText(emoji))
    }

    @Test
    fun linkShowsItsRealHostTheAddressOpenCopyAndCopied() {
        val card = arrivalCard(item(Kind.LINK, " https://bank.example@evil.example/login?x=1 "))
        assertEquals("evil.example", card.body)
        assertEquals("https://bank.example@evil.example/login?x=1", card.detail)
        assertEquals("Copied", card.caption)
        assertTrue(card.linkButtons)
        assertFalse(card.opensOnTap)
        assertEquals("From Pixel: https://bank.example@evil.example/login?x=1", card.announcement)
    }

    @Test
    fun aLinkCopiesTheTrimmedAddressItShowsAndSaysWhatItIs() {
        val card = arrivalCard(item(Kind.LINK, " https://a.example/x \n"))
        assertEquals("https://a.example/x", card.copyText)
        assertEquals(card.detail, card.copyText)
        assertEquals(ArrivalBody.HOST, card.bodyStyle)
        assertNull(arrivalCard(item(Kind.TEXT, "x")).copyText)
    }

    @Test
    fun aLongHostKeepsItsEnd() {
        assertEquals("bank.example.com.secure-login.attacker.net", linkHost("https://bank.example.com.secure-login.attacker.net/"))
        val long = "bank.example.com." + "a".repeat(60) + ".secure-login.attacker.net"
        val shown = linkHost("https://$long/login")!!
        assertEquals("…secure-login.attacker.net", shown) // cut at a label boundary within 64 chars
    }

    @Test
    fun anIdnHostIsShownInItsAsciiForm() {
        val shown = linkHost("https://bаnk.example/login")!! // a Cyrillic `а`
        assertTrue(shown, shown.startsWith("xn--"))
        assertTrue(shown.endsWith(".example"))
        assertEquals("example.com", linkHost("https://example.com"))
    }

    @Test
    fun receivedTextIsShownWithoutBidiOrControlCharactersButKeepsItsLines() {
        val card = arrivalCard(item(Kind.TEXT, "pay‮to\u0007\n\tnow"))
        assertEquals("payto\n\tnow", card.body)
        val link = arrivalCard(item(Kind.LINK, "https://a.example/‮gpj.exe"))
        assertEquals("https://a.example/gpj.exe", link.detail)
        assertEquals("https://a.example/‮gpj.exe", link.copyText) // the clipboard keeps the original
    }

    @Test
    fun theAnnouncedSummaryIsCutAt120Chars() {
        val card = arrivalCard(item(Kind.TEXT, "a".repeat(400)))
        assertEquals("From Pixel: " + "a".repeat(119) + "…", card.announcement)
        val emoji = arrivalCard(item(Kind.TEXT, "a".repeat(118) + "😀" + "b".repeat(10)))
        assertEquals("From Pixel: " + "a".repeat(118) + "…", emoji.announcement)
    }

    @Test
    fun theCardLingersForTheAccessibilityTimeoutWhenLonger() {
        assertEquals(ARRIVAL_LINGER_MS, lingerMs(ARRIVAL_LINGER_MS.toInt()))
        assertEquals(ARRIVAL_LINGER_MS, lingerMs(1_000))
        assertEquals(30_000L, lingerMs(30_000))
    }

    @Test
    fun anArrivalGoesToTheOverlayOnlyInUseWithThePermissionAndNoPairingQuestion() {
        assertEquals(ArrivalRoute.OVERLAY, arrivalRoute(away = false, canOverlay = true, promptOnScreen = false))
        assertEquals(ArrivalRoute.NOTIFICATION, arrivalRoute(away = true, canOverlay = true, promptOnScreen = false))
        assertEquals(ArrivalRoute.NOTIFICATION, arrivalRoute(away = false, canOverlay = false, promptOnScreen = false))
        assertEquals(ArrivalRoute.NOTIFICATION, arrivalRoute(away = false, canOverlay = true, promptOnScreen = true))
    }

    @Test
    fun aLinkThatIsNotAWebAddressShowsJustTheText() {
        assertNull(linkHost("javascript:alert(1)"))
        assertNull(linkHost("file:///sdcard/x"))
        val card = arrivalCard(item(Kind.LINK, "intent://x"))
        assertEquals("intent://x", card.body)
        assertNull(card.detail)
    }

    @Test
    fun imagesAndVideosLoadAThumbnailAndOpenOnTap() {
        for (kind in listOf(Kind.IMAGE, Kind.VIDEO)) {
            val card = arrivalCard(item(kind, name = "IMG_1.jpg", size = 3_000_000))
            assertEquals("IMG_1.jpg", card.body)
            assertTrue(card.thumbnail)
            assertTrue(card.opensOnTap)
            assertNull(card.caption)
            assertEquals("From Pixel: IMG_1.jpg", card.announcement)
        }
    }

    @Test
    fun filesShowNameAndSizeAndOpenOnTap() {
        val card = arrivalCard(item(Kind.FILE, name = "report.pdf", size = 2L * 1024 * 1024))
        assertEquals("report.pdf", card.body)
        assertEquals("2.0 MB", card.detail)
        assertTrue(card.opensOnTap)
        assertFalse(card.thumbnail)
    }

    @Test
    fun theSenderNameIsMadeSafe() {
        assertEquals("From �evil", arrivalCard(item(Kind.TEXT, "x", peer = "‮evil")).header)
        assertEquals("From Unknown device", arrivalCard(item(Kind.TEXT, "x", peer = " ")).header)
    }

    // ---- stacking ------------------------------------------------------------------------------

    @Test
    fun aStackShowsItsCountFromTwoItemsAndResets() {
        val stack = ArrivalStack()
        assertNull(stackBadge(stack.push()))
        assertEquals("2 items", stackBadge(stack.push()))
        assertEquals("3 items", stackBadge(stack.push()))
        stack.clear()
        assertNull(stackBadge(stack.push()))
    }

    // ---- the 6 s rule --------------------------------------------------------------------------

    @Test
    fun theCardLeaves6sAfterTheMostRecentArrival() {
        val looper = shadowOf(Looper.getMainLooper())
        var expired = 0
        val timer = RestartingTimer(Handler(Looper.getMainLooper()), ARRIVAL_LINGER_MS) { expired++ }

        timer.restart()
        looper.idleFor(Duration.ofMillis(4_000))
        timer.restart() // a new arrival
        looper.idleFor(Duration.ofMillis(5_999))
        assertEquals(0, expired)
        looper.idleFor(Duration.ofMillis(1))
        assertEquals(1, expired)
        looper.idleFor(Duration.ofMillis(10_000))
        assertEquals(1, expired)
    }

    @Test
    fun aCancelledTimerNeverFires() {
        val looper = shadowOf(Looper.getMainLooper())
        var expired = 0
        val timer = RestartingTimer(Handler(Looper.getMainLooper()), ARRIVAL_LINGER_MS) { expired++ }
        timer.restart()
        timer.cancel()
        looper.idleFor(Duration.ofMillis(10_000))
        assertEquals(0, expired)
    }

    // ---- overlay or notification ---------------------------------------------------------------

    private fun route(away: Boolean, overlayShows: Boolean): Pair<Int, Int> {
        var overlay = 0
        var notified = 0
        runBlocking { deliverArrival({ away }, { overlay++; overlayShows }, { notified++ }) }
        return overlay to notified
    }

    @Test
    fun anAwayPhoneGetsANotificationAndNoOverlay() {
        assertEquals(0 to 1, route(away = true, overlayShows = true))
    }

    @Test
    fun anUnlockedPhoneGetsTheOverlayOnly() {
        assertEquals(1 to 0, route(away = false, overlayShows = true))
    }

    @Test
    fun anOverlayThatCannotShowFallsBackToTheNotification() {
        assertEquals(1 to 1, route(away = false, overlayShows = false))
    }
}
