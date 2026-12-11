package dev.seamshare.stage

import dev.seamshare.core.Kind
import dev.seamshare.data.Direction
import dev.seamshare.data.ShelfItem
import dev.seamshare.data.ShelfState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.Instant
import java.time.ZoneOffset
import java.util.Locale

/** The Shelf's pure rules: what a row shows, what a tap does, relative times, the launch extra. */
@RunWith(RobolectricTestRunner::class)
class ShelfRulesTest {
    private fun item(
        kind: Kind,
        direction: Direction = Direction.SENT,
        text: String? = null,
        name: String = "Text",
        size: Long = 0,
        uri: String? = null,
        state: ShelfState = ShelfState.OK,
        peerName: String = "Bee",
    ) = ShelfItem(
        rowId = 7, direction = direction, peerId = "b", peerName = peerName, kind = kind, name = name, size = size,
        mime = "text/plain", text = text, uri = uri, state = state, atMs = 0,
    )

    // --- the row ---

    @Test
    fun aSentTextShowsItsFirstLineToThePeer() {
        val row = shelfRow(item(Kind.TEXT, text = "meet at 6\nby the gate"))
        assertEquals("↑", row.arrow)
        assertEquals("Sent", row.arrowLabel)
        assertEquals("meet at 6", row.title)
        assertEquals("to Bee", row.subtitle)
        assertNull(row.host)
        assertNull(row.size)
        assertFalse(row.failed)
    }

    @Test
    fun aReceivedTextIsSanitisedAndComesFromThePeer() {
        val row = shelfRow(item(Kind.TEXT, Direction.RECEIVED, text = "‮evil\u0007\nsecond", peerName = "Ma‮lory"))
        assertEquals("↓", row.arrow)
        assertEquals("Received", row.arrowLabel)
        assertEquals("evil", row.title)
        assertEquals("from Ma�lory", row.subtitle)
    }

    @Test
    fun aBlankPeerNameShowsAsUnknownDevice() {
        assertEquals("from Unknown device", shelfRow(item(Kind.TEXT, Direction.RECEIVED, text = "x", peerName = " ")).subtitle)
    }

    @Test
    fun aLongFirstLineIsCappedAtEightyChars() {
        val title = shelfRow(item(Kind.TEXT, text = "a".repeat(200) + "\nb")).title
        assertEquals(80, title.length)
        assertTrue(title.endsWith("…"))
        assertEquals("a".repeat(79) + "…", title)
    }

    @Test
    fun theCapNeverSplitsASurrogatePair() {
        val title = shelfRow(item(Kind.TEXT, text = "a".repeat(78) + "😀😀")).title
        assertEquals("a".repeat(78) + "…", title)
    }

    @Test
    fun leadingBlankLinesAreSkipped() {
        assertEquals("hello", shelfRow(item(Kind.TEXT, text = "\n  \r\nhello\nworld")).title)
    }

    @Test
    fun aLinkShowsItsAddressAndItsRealHost() {
        val row = shelfRow(item(Kind.LINK, text = "https://good.example@evil.example/login", name = "evil.example"))
        assertEquals("https://good.example@evil.example/login", row.title)
        assertEquals("evil.example", row.host)
        assertNull(row.size)
    }

    @Test
    fun aLinkThatIsNotAWebAddressHasNoHost() {
        assertNull(shelfRow(item(Kind.LINK, text = "ftp://files.example/x")).host)
    }

    @Test
    fun aFileShowsItsNameAndHumanSize() {
        val row = shelfRow(item(Kind.FILE, Direction.RECEIVED, name = "report.pdf", size = 2L * 1024 * 1024, uri = "content://media/1"))
        assertEquals("report.pdf", row.title)
        assertEquals("2.0 MB", row.size)
        assertEquals("from Bee", row.subtitle)
        assertNull(row.host)
    }

    @Test
    fun imagesAndVideosShowTheirSizeToo() {
        assertEquals("512 B", shelfRow(item(Kind.IMAGE, name = "a.jpg", size = 512)).size)
        assertEquals("1.0 KB", shelfRow(item(Kind.VIDEO, name = "a.mp4", size = 1024)).size)
    }

    @Test
    fun aFailedRowIsMarked() {
        assertTrue(shelfRow(item(Kind.FILE, name = "a.pdf", state = ShelfState.FAILED)).failed)
        assertTrue(shelfRow(item(Kind.TEXT, text = "x", state = ShelfState.FAILED)).failed)
    }

    // --- what a tap does ---

    @Test
    fun aTextTapCopiesTheFullOriginalText() {
        val raw = "line one‮\nline two"
        assertEquals(ShelfTap.Copy(raw, offerOpen = false), shelfTap(item(Kind.TEXT, Direction.RECEIVED, text = raw)))
        assertEquals(ShelfTap.Copy(raw, offerOpen = false), shelfTap(item(Kind.TEXT, text = raw)))
    }

    @Test
    fun aWebLinkTapCopiesAndOffersOpen() {
        val link = "https://example.com/a"
        assertEquals(ShelfTap.Copy(link, offerOpen = true), shelfTap(item(Kind.LINK, Direction.RECEIVED, text = link)))
    }

    @Test
    fun aLinkThatIsNotAWebAddressIsOnlyCopied() {
        assertEquals(ShelfTap.Copy("ftp://x.example/a", offerOpen = false), shelfTap(item(Kind.LINK, text = "ftp://x.example/a")))
    }

    @Test
    fun aFailedSentTextOrLinkCanStillBeCopied() {
        assertEquals(ShelfTap.Copy("hi", offerOpen = false), shelfTap(item(Kind.TEXT, text = "hi", state = ShelfState.FAILED)))
        val link = "https://example.com/a"
        assertEquals(ShelfTap.Copy(link, offerOpen = false), shelfTap(item(Kind.LINK, text = link, state = ShelfState.FAILED)))
    }

    @Test
    fun aFailedReceivedTextDoesNothing() {
        assertSame(ShelfTap.Nothing, shelfTap(item(Kind.TEXT, Direction.RECEIVED, text = "hi", state = ShelfState.FAILED)))
    }

    @Test
    fun aFileTapOpensIt() {
        for (kind in listOf(Kind.FILE, Kind.IMAGE, Kind.VIDEO)) {
            assertSame(ShelfTap.Open, shelfTap(item(kind, Direction.RECEIVED, name = "x", uri = "content://media/1")))
            assertSame(ShelfTap.Open, shelfTap(item(kind, Direction.SENT, name = "x", uri = "content://docs/1")))
        }
    }

    @Test
    fun aFailedFileTapDoesNothing() {
        assertSame(ShelfTap.Nothing, shelfTap(item(Kind.FILE, name = "x", uri = "content://docs/1", state = ShelfState.FAILED)))
        assertSame(ShelfTap.Nothing, shelfTap(item(Kind.IMAGE, Direction.RECEIVED, name = "x", state = ShelfState.FAILED)))
    }

    @Test
    fun aTextRowWithoutTextDoesNothing() {
        assertSame(ShelfTap.Nothing, shelfTap(item(Kind.TEXT, text = null)))
    }

    // --- Send again ---

    @Test
    fun sendAgainIsOfferedForSentRowsEvenFailedOnes() {
        assertTrue(shelfRow(item(Kind.TEXT, text = "x", state = ShelfState.FAILED)).canResend)
        assertTrue(shelfRow(item(Kind.FILE, name = "a", uri = "content://docs/1", state = ShelfState.FAILED)).canResend)
        assertTrue(shelfRow(item(Kind.FILE, Direction.RECEIVED, name = "a", uri = "content://media/1")).canResend)
        assertTrue(shelfRow(item(Kind.LINK, Direction.RECEIVED, text = "https://a.example")).canResend)
    }

    @Test
    fun sendAgainIsNotOfferedForAFailedReceivedRowOrATextRowWithoutText() {
        assertFalse(shelfRow(item(Kind.FILE, Direction.RECEIVED, name = "a", state = ShelfState.FAILED)).canResend)
        assertFalse(shelfRow(item(Kind.TEXT, text = null)).canResend)
    }

    // --- relative time ---

    private val now = Instant.parse("2026-12-11T12:00:00Z").toEpochMilli()

    private fun ago(ms: Long, at: Long = now) = relativeTime(at - ms, at, ZoneOffset.UTC, Locale.US)

    private val s = 1_000L
    private val min = 60 * s
    private val h = 60 * min

    @Test
    fun underAMinuteIsJustNow() {
        assertEquals("just now", ago(0))
        assertEquals("just now", ago(59 * s))
        assertEquals("just now", ago(-59 * s)) // clocks differ a little
    }

    @Test
    fun moreThanAMinuteAheadShowsItsDate() {
        assertEquals("11 Dec", ago(-5 * min)) // a clock that moved back
        assertEquals("13 Dec", ago(-48 * h))
        assertEquals("11 Dec 2027", ago(-365 * 24 * h))
    }

    @Test
    fun minutesFromSixtySeconds() {
        assertEquals("1 min ago", ago(60 * s))
        assertEquals("59 min ago", ago(59 * min + 59 * s))
    }

    @Test
    fun hoursFromSixtyMinutes() {
        assertEquals("1 h ago", ago(60 * min))
        assertEquals("23 h ago", ago(23 * h + 59 * min))
    }

    @Test
    fun aDayOrMoreAgoOnTheDayBeforeIsYesterday() {
        assertEquals("yesterday", ago(24 * h))
        assertEquals("yesterday", ago(35 * h)) // 01:00 the day before
        val justAfterMidnight = Instant.parse("2026-12-11T00:30:00Z").toEpochMilli()
        assertEquals("1 h ago", ago(90 * min, justAfterMidnight)) // the day before, but under a day
        assertEquals("yesterday", ago(24 * h + 10 * min, justAfterMidnight))
    }

    @Test
    fun olderIsAShortDate() {
        assertEquals("9 Dec", ago(37 * h)) // 23:00 two days before
        assertEquals("1 Mar", relativeTime(Instant.parse("2026-03-01T10:00:00Z").toEpochMilli(), now, ZoneOffset.UTC, Locale.US))
        assertEquals("30 Dec 2025", relativeTime(Instant.parse("2025-12-30T10:00:00Z").toEpochMilli(), now, ZoneOffset.UTC, Locale.US))
    }

    @Test
    fun yesterdayFollowsTheLocalCalendar() {
        val tokyo = java.time.ZoneId.of("Asia/Tokyo") // 12:00Z is 21:00 there
        val at = Instant.parse("2026-12-10T14:30:00Z").toEpochMilli() // 23:30 on the 10th in Tokyo
        assertEquals("21 h ago", relativeTime(at, now, tokyo, Locale.US))
        val older = Instant.parse("2026-12-09T16:00:00Z").toEpochMilli() // 01:00 on the 10th in Tokyo, UTC says the 9th
        assertEquals("yesterday", relativeTime(older, now, tokyo, Locale.US))
    }

    // --- EXTRA_OPEN_SHELF ---

    @Test
    fun theLaunchExtraOpensTheShelfOnAFreshStart() {
        assertTrue(shelfOpenOnCreate(extra = true, saved = null))
        assertFalse(shelfOpenOnCreate(extra = false, saved = null))
    }

    @Test
    fun aRestoredStageKeepsWhatTheUserLeftNotTheExtra() {
        assertFalse(shelfOpenOnCreate(extra = true, saved = false)) // closed, then rotated: stays closed
        assertTrue(shelfOpenOnCreate(extra = false, saved = true))
        assertTrue(shelfOpenOnCreate(extra = true, saved = true))
    }
}
