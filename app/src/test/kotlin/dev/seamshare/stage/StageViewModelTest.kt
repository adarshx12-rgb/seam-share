package dev.seamshare.stage

import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.seamshare.core.Endpoint
import dev.seamshare.core.ItemBody
import dev.seamshare.core.ItemMeta
import dev.seamshare.core.Kind
import dev.seamshare.core.PairResult
import dev.seamshare.core.Peer
import dev.seamshare.core.PeerInfo
import dev.seamshare.core.PeerStatus
import dev.seamshare.core.SendResult
import dev.seamshare.data.Direction
import dev.seamshare.data.ShelfItem
import dev.seamshare.data.ShelfState
import dev.seamshare.net.NearbyDevice
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.util.Collections
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingDeque
import kotlin.coroutines.CoroutineContext
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** The send path and card loading, with fake app parts ([StageDeps]). */
@RunWith(RobolectricTestRunner::class)
class StageViewModelTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val bee = NearbyDevice("b", "Bee", Endpoint("10.0.0.9", 4000), visible = true)

    private val deps = FakeStageDeps()

    /** Lets a deliberately slow card builder finish (also when an assertion failed first). */
    private val slowGo = AtomicBoolean(false)

    @Before
    fun plentyOfRoom() {
        OutgoingCache.freeSpace = { Long.MAX_VALUE / 4 } // whatever this machine's disk holds
    }

    @After
    fun stop() {
        slowGo.set(true)
        deps.scope.cancel()
        deps.threads.shutdownNow()
        deps.threads.awaitTermination(5, TimeUnit.SECONDS)
        OutgoingCache.freeSpace = File::getUsableSpace
    }

    private fun idleUntil(done: () -> Boolean) {
        val until = System.currentTimeMillis() + 5_000
        while (!done()) {
            check(System.currentTimeMillis() < until) { "timed out" }
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
    }

    private fun text(s: String) = OutItem(ItemMeta(Kind.TEXT, "Text", s.length.toLong(), "text/plain"), ItemBody.Text(s), s, null)
    private fun file(name: String, size: Long) = OutItem(
        ItemMeta(Kind.FILE, name, size, "application/pdf"), ItemBody.Stream { ByteArrayInputStream(ByteArray(size.toInt())) },
        null, "content://docs/$name",
    )

    /** A view model with [bee] trusted and nearby, its portal on the Stage, and [items] as the card. */
    private fun ready(vararg items: OutItem): StageViewModel {
        deps.nearbyFlow.value = listOf(bee)
        deps.knownFlow.value = listOf(Peer("b", "Bee", PeerStatus.TRUSTED, ByteArray(32) { 7 }))
        val vm = StageViewModel(deps)
        vm.setCard(cardOf(items.toList()))
        idleUntil { vm.portals.value.isNotEmpty() }
        return vm
    }

    private fun StageViewModel.done(): SendPhase.Done {
        idleUntil { phase.value is SendPhase.Done }
        return phase.value as SendPhase.Done
    }

    @Test
    fun aPeerNoLongerTrustedAtTheFlingGetsAFailedRowPerItemAndNothingSent() {
        val vm = ready(text("one"), text("two"))
        deps.knownFlow.value = emptyList() // untrusted on the other screen just before the fling
        vm.sendTo("b")
        assertTrue(vm.done().anyFailed)
        assertEquals(listOf(ShelfState.FAILED, ShelfState.FAILED), deps.rows.map { it.state })
        assertTrue(deps.sent.isEmpty())
    }

    @Test
    fun aPeerGoneFromDiscoveryAtTheFlingGetsAFailedRowPerItemAndNothingSent() {
        val vm = ready(text("one"), text("two"))
        deps.nearbyFlow.value = emptyList() // dropped by discovery just before the fling
        idleUntil { vm.portals.value.isEmpty() }
        vm.sendTo("b")
        assertTrue(vm.done().anyFailed)
        assertEquals(listOf(ShelfState.FAILED, ShelfState.FAILED), deps.rows.map { it.state })
        assertTrue(deps.sent.isEmpty())
    }

    @Test
    fun aNewerLoadClosesTheStreamAnOlderCopyIsBlockedOn() {
        val vm = StageViewModel(deps)
        val blocked = BlockingStream()
        vm.load { OutgoingCache.copyFrom(context, { blocked })?.let { cardOf(emptyList()) } ?: Card.Unreadable("x") }
        assertTrue(blocked.reading.await(5, TimeUnit.SECONDS))
        val fresh = cardOf(listOf(text("new")))
        vm.load { fresh } // cancels the first load
        idleUntil { blocked.closed && vm.card.value === fresh }
        assertFalse(vm.preparing.value)
    }

    @Test
    fun aLoadCancelledBeforeItsWatcherRanStillWakesTheBlockedRead() {
        val vm = StageViewModel(deps)
        val blocked = BlockingStream()
        deps.io.held = true
        vm.load { OutgoingCache.copyFrom(context, { blocked })?.let { cardOf(emptyList()) } ?: Card.Unreadable("x") }
        deps.io.runLast() // the build only: it blocks reading, while nothing else of the load has run
        assertTrue(blocked.reading.await(5, TimeUnit.SECONDS))
        val fresh = cardOf(listOf(text("new")))
        vm.load { fresh } // cancels the first load before anything else of it was dispatched
        deps.io.release()
        idleUntil { blocked.closed && vm.card.value === fresh }
    }

    @Test
    fun aRejectedItemIsAFailedRowAndTheOthersStillGo() {
        val vm = ready(text("one"), text("two"))
        deps.results += { SendResult.REJECTED }
        vm.sendTo("b")
        assertEquals(SendPhase.Done("b", anyFailed = true, rejected = true), vm.done())
        assertEquals(listOf(ShelfState.FAILED, ShelfState.OK), deps.rows.map { it.state })
        assertEquals(2, deps.sent.size)
    }

    @Test
    fun aTrustedPhoneThatRefusesTheSendIsSaidToNoLongerTrustThisOne() {
        val vm = ready(text("one"))
        deps.results += { SendResult.REJECTED }
        vm.sendTo("b")
        assertTrue(vm.done().rejected)
        assertEquals("Bee no longer trusts this phone — pair again", vm.notice.value)
        assertEquals(listOf(ShelfState.FAILED), deps.rows.map { it.state }) // the Shelf row still says Failed
    }

    @Test
    fun theNoLongerTrustsNoticeShowsTheNameSafely() {
        assertEquals("Unknown device no longer trusts this phone — pair again", noLongerTrusts(" "))
        assertEquals("a\uFFFDb no longer trusts this phone — pair again", noLongerTrusts("a\u202Eb"))
    }

    @Test
    fun aFailureOtherThanARefusalSaysNothingAboutTrust() {
        val vm = ready(text("one"))
        deps.results += { SendResult.FAILED }
        vm.sendTo("b")
        val done = vm.done()
        assertTrue(done.anyFailed)
        assertFalse(done.rejected)
        assertNull(vm.notice.value)
    }

    @Test
    fun aRefusalWhileTheStageIsAwayIsSaidWhenItComesBack() {
        val vm = ready(text("one"))
        deps.results += { SendResult.REJECTED }
        vm.setStagePresent(false)
        vm.sendTo("b")
        idleUntil { deps.rows.size == 1 }
        idleUntil { vm.phase.value == SendPhase.Idle && vm.card.value == Card.None }
        assertNull(vm.notice.value)
        vm.setStagePresent(true)
        assertEquals("Bee no longer trusts this phone — pair again", vm.notice.value)
    }

    // --- a send that ends while the Stage is away ---

    @Test
    fun aSendEndingWhileTheStageIsAwayGoesStraightBackToIdle() {
        val vm = ready(text("one"))
        val gate = CompletableDeferred<Unit>()
        deps.gate = gate
        vm.sendTo("b")
        idleUntil { vm.phase.value is SendPhase.Sending }
        vm.setStagePresent(false) // Home during the send
        gate.complete(Unit)
        idleUntil { deps.rows.size == 1 }
        idleUntil { vm.phase.value == SendPhase.Idle }
        assertEquals(Card.None, vm.card.value)
        assertEquals(listOf(ShelfState.OK), deps.rows.map { it.state }) // the Shelf row stays
        assertTrue(vm.acceptsLaunch()) // a later share is taken
    }

    @Test
    fun leavingAStageWhoseSendHasEndedMakesItIdle() {
        val vm = ready(text("one"))
        vm.sendTo("b")
        vm.done()
        vm.setStagePresent(false)
        assertEquals(SendPhase.Idle, vm.phase.value)
        assertEquals(Card.None, vm.card.value)
        assertEquals(1, deps.rows.size)
    }

    @Test
    fun rowsCarryTheItemsAndThePeer() {
        val vm = ready(text("meet at 6"), file("../report.pdf", 10))
        vm.sendTo("b")
        assertFalse(vm.done().anyFailed)
        val (t, f) = deps.rows.toList()
        assertEquals(
            ShelfItem(
                rowId = 0, direction = Direction.SENT, peerId = "b", peerName = "Bee", kind = Kind.TEXT, name = "Text",
                size = 9, mime = "text/plain", text = "meet at 6", uri = null, state = ShelfState.OK, atMs = 1_234,
            ),
            t,
        )
        assertEquals(
            ShelfItem(
                rowId = 0, direction = Direction.SENT, peerId = "b", peerName = "Bee", kind = Kind.FILE, name = "report.pdf",
                size = 10, mime = "application/pdf", text = null, uri = "content://docs/../report.pdf", state = ShelfState.OK, atMs = 1_234,
            ),
            f,
        )
    }

    @Test
    fun aSendThatThrowsStillWritesOneRowPerItem() {
        val vm = ready(text("one"), text("two"), text("three"))
        deps.results += { SendResult.OK }
        deps.results += { throw IOException("no client") }
        vm.sendTo("b")
        assertTrue(vm.done().anyFailed)
        assertEquals(listOf(ShelfState.OK, ShelfState.FAILED, ShelfState.FAILED), deps.rows.map { it.state })
    }

    @Test
    fun aLaunchWhileSendingIsIgnoredAndItsCardReleased() {
        val vm = ready(text("one"))
        val gate = CompletableDeferred<Unit>().also { deps.gate = it }
        vm.sendTo("b")
        assertFalse(vm.acceptsLaunch())
        val late = OutgoingCache.copyFrom(context, { ByteArrayInputStream(ByteArray(3)) })!!
        val lateCard = cardOf(listOf(OutItem(ItemMeta(Kind.FILE, "x", 3, "application/pdf"), ItemBody.Stream(CachedFile(late)), null, "u")))
        val before = vm.card.value
        vm.load { lateCard }
        idleUntil { !vm.preparing.value && !late.exists() }
        assertSame(before, vm.card.value)
        gate.complete(Unit)
        vm.done()
    }

    /** Waits until the fake deps signal a release that [match]es (each signalled release is looked at once). */
    private fun awaitRelease(match: (List<OutItem>) -> Boolean) {
        idleUntil { generateSequence { deps.releases.tryReceive().getOrNull() }.any(match) }
    }

    @Test
    fun theNewestLoadWinsAndAStaleCardIsReleased() {
        val vm = StageViewModel(deps)
        val stale = OutgoingCache.copyFrom(context, { ByteArrayInputStream(ByteArray(3)) })!!
        val staleItem = OutItem(ItemMeta(Kind.FILE, "old", 3, "application/pdf"), ItemBody.Stream(CachedFile(stale)), null, "u")
        val building = java.util.concurrent.CountDownLatch(1)
        vm.load {
            building.countDown()
            while (!slowGo.get()) Thread.onSpinWait() // ignores the interrupt: finishes late anyway
            cardOf(listOf(staleItem))
        }
        // A load cancelled before its build started never builds a card: wait until this one is building.
        assertTrue(building.await(5, TimeUnit.SECONDS))
        assertTrue(vm.preparing.value)
        val fresh = cardOf(listOf(text("new")))
        vm.load { fresh }
        idleUntil { vm.card.value === fresh }
        slowGo.set(true)
        awaitRelease { staleItem in it } // the late card is released, not shown
        assertFalse(stale.exists())
        assertSame(fresh, vm.card.value)
        assertFalse(vm.preparing.value)
    }

    @Test
    fun alwaysTrustStoresThePeerAndSendsWithTheNewSecret() {
        val stranger = NearbyDevice("n", "Newcomer", Endpoint("10.0.0.5", 4000), visible = true)
        deps.nearbyFlow.value = listOf(stranger)
        val vm = StageViewModel(deps)
        vm.setCard(cardOf(listOf(text("hi"))))
        idleUntil { vm.strangers.value.isNotEmpty() }
        vm.showBranch(true)
        val secret = ByteArray(32) { 3 }
        deps.pairResult = PairResult.Allowed(PeerInfo("n", "Newcomer"), secret, always = true)
        vm.shareWithNew(stranger)
        assertEquals(SendPhase.Done("n", anyFailed = false), vm.done())
        assertEquals(PeerStatus.TRUSTED, deps.peer("n")?.status)
        assertTrue(deps.secrets.single().contentEquals(secret))
        assertFalse(vm.branchOpen.value)
    }

    /** Pairs with a stranger answering [always] and sends [items]; returns what went on the wire. */
    private fun shareWithNewAnswering(always: Boolean, vararg items: OutItem): List<ItemMeta> {
        val stranger = NearbyDevice("n", "Newcomer", Endpoint("10.0.0.5", 4000), visible = true)
        deps.nearbyFlow.value = listOf(stranger)
        val vm = StageViewModel(deps)
        vm.setCard(cardOf(items.toList()))
        deps.pairResult = PairResult.Allowed(PeerInfo("n", "Newcomer"), ByteArray(32) { 3 }, always)
        vm.shareWithNew(stranger)
        vm.done()
        return deps.sent.toList()
    }

    @Test
    fun justThisOnceMarksEveryItemButTheLastAsHavingMore() {
        val sent = shareWithNewAnswering(always = false, text("one"), file("two.pdf", 4), text("three"))
        assertEquals(listOf(true, true, false), sent.map { it.more })
        assertEquals(listOf("Text", "two.pdf", "Text"), sent.map { it.name })
    }

    @Test
    fun justThisOnceWithAnUnopenableLastItemEndsTheCardOnTheLastItemSent() {
        val gone = OutItem(
            ItemMeta(Kind.FILE, "gone.pdf", 4, "application/pdf"),
            ItemBody.Stream(UriSource(context.contentResolver, Uri.parse("content://nobody.test/gone"))), null, "content://nobody.test/gone",
        )
        val sent = shareWithNewAnswering(always = false, text("one"), text("two"), gone)
        assertEquals(listOf(true, false), sent.map { it.more }) // "two" settles the grant
        assertEquals(listOf(ShelfState.OK, ShelfState.OK, ShelfState.FAILED), deps.rows.map { it.state })
    }

    @Test
    fun justThisOnceWithOneItemSaysNoMore() {
        val sent = shareWithNewAnswering(always = false, text("only"))
        assertEquals(listOf(false), sent.map { it.more })
    }

    @Test
    fun alwaysTrustAndTrustedSendsNeverSayMore() {
        assertEquals(listOf(false, false), shareWithNewAnswering(always = true, text("one"), text("two")).map { it.more })
        deps.sent.clear()
        val vm = ready(text("a"), text("b"), text("c"))
        vm.sendTo("b")
        vm.done()
        assertEquals(listOf(false, false, false), deps.sent.map { it.more })
    }

    private val newcomer = NearbyDevice("n", "Newcomer", Endpoint("10.0.0.5", 4000), visible = true)

    /** A Stage with a card, the branch open and an attempt with [newcomer] waiting at [FakeStageDeps.pairGate]. */
    private fun waitingForNewcomer(answer: PairResult): Pair<StageViewModel, CompletableDeferred<Unit>> {
        deps.nearbyFlow.value = listOf(newcomer)
        val vm = StageViewModel(deps)
        vm.setCard(cardOf(listOf(text("hi"))))
        idleUntil { vm.strangers.value.isNotEmpty() }
        vm.showBranch(true)
        deps.pairResult = answer
        val gate = CompletableDeferred<Unit>().also { deps.pairGate = it }
        vm.shareWithNew(newcomer)
        assertEquals(Pairing.Waiting(newcomer), vm.pairing.value)
        return vm to gate
    }

    /**
     * Lets the answer through and waits until the view model has handled it on the main thread. A
     * send would have left [SendPhase.Idle] right there, so `phase == Idle` afterwards means none started.
     */
    private fun answer(vm: StageViewModel, gate: CompletableDeferred<Unit>) {
        gate.complete(Unit)
        idleUntil { vm.pairing.value !is Pairing.Waiting }
    }

    @Test
    fun alwaysTrustArrivingAfterTheStageWasLeftIsStoredButSendsNothing() {
        val (vm, gate) = waitingForNewcomer(PairResult.Allowed(PeerInfo("n", "Newcomer"), ByteArray(32) { 3 }, always = true))
        vm.setStagePresent(false)
        answer(vm, gate)
        assertEquals(PeerStatus.TRUSTED, deps.peer("n")?.status)
        assertTrue(deps.sent.isEmpty())
        assertSame(SendPhase.Idle, vm.phase.value)
    }

    @Test
    fun justThisOnceArrivingAfterTheStageWasLeftStoresAndSendsNothing() {
        val (vm, gate) = waitingForNewcomer(PairResult.Allowed(PeerInfo("n", "Newcomer"), ByteArray(32) { 3 }, always = false))
        vm.setStagePresent(false)
        answer(vm, gate)
        assertTrue(deps.trustCalls.isEmpty())
        assertTrue(deps.sent.isEmpty())
        assertSame(SendPhase.Idle, vm.phase.value)
    }

    @Test
    fun justThisOnceStoresNothing() {
        val (vm, gate) = waitingForNewcomer(PairResult.Allowed(PeerInfo("n", "Newcomer"), ByteArray(32) { 3 }, always = false))
        answer(vm, gate)
        vm.done()
        assertTrue(deps.trustCalls.isEmpty())
        assertEquals(1, deps.sent.size)
    }

    @Test
    fun theIdCheckComesBeforeAnyStore() {
        val (vm, gate) = waitingForNewcomer(PairResult.Allowed(PeerInfo("someone-else", "Newcomer"), ByteArray(32), always = true))
        answer(vm, gate)
        assertTrue(deps.trustCalls.isEmpty())
        assertEquals(Pairing.Said("Newcomer declined"), vm.pairing.value)
    }

    @Test
    fun aStoreThatFailsSaysSoAndSendsNothing() {
        deps.trustFails = true
        val (vm, gate) = waitingForNewcomer(PairResult.Allowed(PeerInfo("n", "Newcomer"), ByteArray(32) { 3 }, always = true))
        answer(vm, gate)
        assertEquals(Pairing.Said("Couldn't save Newcomer"), vm.pairing.value)
        assertEquals(listOf("n"), deps.trustCalls.toList())
        assertTrue(deps.sent.isEmpty())
        assertSame(SendPhase.Idle, vm.phase.value)
    }

    @Test
    fun anAllowedAnswerNeverSendsACardOtherThanTheOneConfirmed() {
        val (vm, gate) = waitingForNewcomer(PairResult.Allowed(PeerInfo("n", "Newcomer"), ByteArray(32) { 3 }, always = true))
        vm.setCard(cardOf(listOf(text("something else")))) // e.g. a build that finished meanwhile
        answer(vm, gate)
        assertTrue(deps.sent.isEmpty())
        assertSame(SendPhase.Idle, vm.phase.value)
        assertEquals(PeerStatus.TRUSTED, deps.peer("n")?.status) // `Always trust` is still stored
        assertFalse(vm.branchOpen.value) // the new portal is on the Stage
        assertEquals("Paired with Newcomer", vm.notice.value)
    }

    @Test
    fun aJustThisOnceAnswerForAnotherCardSaysAllowedOnceAndDropsTheSecret() {
        val (vm, gate) = waitingForNewcomer(PairResult.Allowed(PeerInfo("n", "Newcomer"), ByteArray(32) { 3 }, always = false))
        vm.setCard(cardOf(listOf(text("something else"))))
        answer(vm, gate)
        assertTrue(deps.sent.isEmpty())
        assertTrue(deps.trustCalls.isEmpty())
        assertEquals(Pairing.Said("Allowed once"), vm.pairing.value)
    }

    @Test
    fun whileAnAttemptWaitsNoLaunchReplacesTheConfirmedCard() {
        val (vm, gate) = waitingForNewcomer(PairResult.Allowed(PeerInfo("n", "Newcomer"), ByteArray(32) { 3 }, always = true))
        assertFalse(vm.acceptsLaunch())
        val late = OutgoingCache.copyFrom(context, { ByteArrayInputStream(ByteArray(3)) })!!
        val shared = cardOf(listOf(OutItem(ItemMeta(Kind.FILE, "x", 3, "application/pdf"), ItemBody.Stream(CachedFile(late)), null, "u")))
        val confirmed = vm.card.value
        vm.load { shared } // a share arriving meanwhile
        idleUntil { !vm.preparing.value && !late.exists() } // released, not shown
        assertSame(confirmed, vm.card.value)
        answer(vm, gate)
        vm.done()
        assertEquals(listOf("hi"), deps.rows.map { it.text })
    }

    @Test
    fun anOutcomeReachedWhileAwayIsShownOnceOnReturnWithTheBranchClosed() {
        val (vm, gate) = waitingForNewcomer(PairResult.Refused)
        vm.setStagePresent(false)
        answer(vm, gate)
        assertNull(vm.notice.value) // nobody is looking yet
        assertFalse(vm.branchOpen.value)
        vm.setStagePresent(true)
        assertEquals("Newcomer declined", vm.notice.value)
        vm.noticeShown()
        vm.setStagePresent(false)
        vm.setStagePresent(true)
        assertNull(vm.notice.value) // once
    }

    @Test
    fun alwaysTrustWhileAwaySaysPairedOnReturn() {
        val (vm, gate) = waitingForNewcomer(PairResult.Allowed(PeerInfo("n", "Newcomer"), ByteArray(32) { 3 }, always = true))
        vm.setStagePresent(false)
        answer(vm, gate)
        vm.setStagePresent(true)
        assertEquals("Paired with Newcomer", vm.notice.value)
        assertTrue(deps.sent.isEmpty())
    }

    @Test
    fun closingTheBranchViewWhileWaitingKeepsTheAttempt() {
        val (vm, gate) = waitingForNewcomer(PairResult.Allowed(PeerInfo("n", "Newcomer"), ByteArray(32) { 3 }, always = true))
        vm.showBranch(false)
        assertTrue(vm.branchOpen.value)
        assertEquals(Pairing.Waiting(newcomer), vm.pairing.value)
        answer(vm, gate)
        vm.done()
        assertEquals(PeerStatus.TRUSTED, deps.peer("n")?.status)
        assertEquals(1, deps.sent.size)
    }

    // --- the Shelf ---

    private fun row(rowId: Long, kind: Kind, text: String? = null, uri: String? = null, direction: Direction = Direction.RECEIVED) =
        ShelfItem(
            rowId = rowId, direction = direction, peerId = "b", peerName = "Bee", kind = kind, name = if (text != null) "Text" else "photo.jpg",
            size = 3, mime = if (text != null) "text/plain" else "image/jpeg", text = text, uri = uri, state = ShelfState.OK, atMs = 1,
        )

    /** Collects [StageViewModel.shelf] as the open sheet does, until the returned job is cancelled. */
    private fun StageViewModel.watchShelf() = CoroutineScope(Dispatchers.Main.immediate).launch { shelf.collect {} }

    @Test
    fun theShelfFollowsTheRepository() {
        val vm = StageViewModel(deps)
        val sheet = vm.watchShelf()
        val rows = listOf(row(2, Kind.TEXT, text = "b"), row(1, Kind.TEXT, text = "a"))
        deps.shelfFlow.value = rows
        idleUntil { vm.shelf.value == rows }
        assertTrue(vm.shelfLoaded.value)
        sheet.cancel()
    }

    @Test
    fun theShelfIsReadOnlyWhileTheSheetIsOpen() {
        val vm = StageViewModel(deps)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0, deps.shelfFlow.subscriptionCount.value) // the Stage alone never reads it
        val sheet = vm.watchShelf()
        deps.shelfFlow.value = listOf(row(1, Kind.TEXT, text = "a"))
        idleUntil { vm.shelf.value.size == 1 }
        assertEquals(1, deps.shelfFlow.subscriptionCount.value)
        sheet.cancel()
        // Still read for 5 s after the sheet closes (a rotation re-subscribes), then no longer. The
        // main looper's clock drives that timer; the upstream then stops on an IO thread, so that is awaited.
        val looper = shadowOf(Looper.getMainLooper())
        looper.idle() // the collector stops now, and the 5 s start from now
        looper.idleFor(4_900, TimeUnit.MILLISECONDS)
        assertEquals(1, deps.shelfFlow.subscriptionCount.value)
        looper.idleFor(200, TimeUnit.MILLISECONDS)
        idleUntil { deps.shelfFlow.subscriptionCount.value == 0 }
    }

    @Test
    fun copyingAndSendingAgainUseTheWholeTextNotTheListsStart() {
        val whole = "x".repeat(5_000) + " the end"
        val listed = row(7, Kind.TEXT, text = whole.take(4_096))
        deps.fullTexts[7] = whole
        val vm = StageViewModel(deps)
        assertEquals(whole, runBlocking { vm.shelfText(7) })
        vm.resend(listed)
        idleUntil { vm.shelfEvent.value != null }
        assertEquals(whole, (vm.card.value as Card.Ready).items.single().text)
    }

    @Test
    fun aTextRowThatIsGoneSaysSoAndSendsNothing() {
        val vm = StageViewModel(deps)
        assertNull(runBlocking { vm.shelfText(99) })
        vm.resend(row(99, Kind.TEXT, text = null))
        idleUntil { vm.shelfEvent.value != null } // the resend's end: nothing is loaded after it
        assertEquals(ShelfEvent.RowGone, vm.shelfEvent.value)
        assertEquals("No longer in the Shelf", ShelfEvent.RowGone.message)
        assertSame(Card.None, vm.card.value)
        assertFalse(vm.preparing.value)
    }

    @Test
    fun twoQuickResendsApplyInTapOrder() {
        val vm = StageViewModel(deps)
        deps.fullTexts[1] = "first"
        deps.fullTexts[2] = "second"
        val slow = CompletableDeferred<Unit>().also { deps.textGates[1L] = it } // the first tap's lookup is slower
        vm.resend(row(1, Kind.TEXT, text = "first"))
        idleUntil { 1L in deps.startedLookups } // held at its gate
        vm.resend(row(2, Kind.TEXT, text = "second"))
        idleUntil { vm.shelfEvent.value == ShelfEvent.Resent && 1L in deps.cancelledLookups }
        assertEquals("second", (vm.card.value as Card.Ready).label)
        slow.complete(Unit) // too late: the first tap stopped when the second came
        assertFalse(vm.preparing.value)
        assertEquals("second", (vm.card.value as Card.Ready).label)
    }

    @Test
    fun aShelfAskedForWhileBusyIsForgottenWhenTheStageIsLeftOrALaterLaunchIsAccepted() {
        val (vm, gate) = waitingForNewcomer(PairResult.Refused)
        vm.launchRefused(openShelf = true)
        assertTrue(vm.shelfWanted.value)
        vm.setStagePresent(false)
        assertFalse(vm.shelfWanted.value)
        vm.setStagePresent(true)
        vm.launchRefused(openShelf = true)
        assertTrue(vm.shelfWanted.value)
        answer(vm, gate)
        assertTrue(vm.acceptsLaunch())
        vm.launchAccepted()
        assertFalse(vm.shelfWanted.value)
    }

    @Test
    fun aRefusedShareIsSaidOnTheEmptyStage() {
        val vm = StageViewModel(deps)
        vm.load { Card.Unreadable(REFUSED_SHARE) }
        idleUntil { !vm.preparing.value }
        assertEquals(Card.Unreadable("Can't take that file from another app — use + Files"), vm.card.value)
        assertTrue(vm.tools.value.isEmpty())
    }

    @Test
    fun aRefusedShareDoesNotReplaceTheCardOnTheStage() {
        val vm = ready(text("kept"))
        val card = vm.card.value
        vm.loadShare { Card.Unreadable(REFUSED_SHARE) }
        idleUntil { !vm.preparing.value }
        assertSame(card, vm.card.value)
        assertEquals(REFUSED_SHARE, vm.notice.value)
        // On an empty Stage it is said where the card would be, as before.
        val empty = StageViewModel(deps)
        empty.loadShare { Card.Unreadable(REFUSED_SHARE) }
        idleUntil { !empty.preparing.value }
        assertEquals(Card.Unreadable(REFUSED_SHARE), empty.card.value)
    }

    @Test
    fun aShareThatIsReadableStillReplacesTheCard() {
        val vm = ready(text("old"))
        val fresh = cardOf(listOf(text("new")))
        vm.loadShare { fresh }
        idleUntil { vm.card.value === fresh }
    }

    // --- failures nothing else handles ---

    @Test
    fun aRuntimeExceptionFromBuildingACardSaysSomethingWentWrong() {
        val vm = StageViewModel(deps)
        vm.load { throw IllegalStateException("boom") }
        idleUntil { vm.notice.value != null }
        assertEquals("Something went wrong", vm.notice.value)
        assertFalse(vm.preparing.value)
        assertEquals(Card.None, vm.card.value)
    }

    @Test
    fun anErrorFromBuildingACardSaysSomethingWentWrong() {
        val vm = ready(text("kept"))
        val card = vm.card.value
        vm.load { throw StackOverflowError() }
        idleUntil { vm.notice.value != null }
        assertEquals("Something went wrong", vm.notice.value)
        assertSame(card, vm.card.value)
    }

    @Test
    fun anErrorFromSendAgainSaysSomethingWentWrong() {
        val vm = StageViewModel(deps)
        deps.cardsFor["content://docs/x.pdf"] = { throw NoClassDefFoundError("x") }
        vm.resend(
            ShelfItem(
                rowId = 9, direction = Direction.RECEIVED, peerId = "b", peerName = "Bee", kind = Kind.FILE, name = "x.pdf",
                size = 3, mime = "application/pdf", text = null, uri = "content://docs/x.pdf", state = ShelfState.OK, atMs = 0,
            ),
        )
        idleUntil { vm.notice.value != null }
        assertEquals("Something went wrong", vm.notice.value)
    }

    @Test
    fun aGoneFileLeavesALoadUnderWayAlone() {
        val vm = StageViewModel(deps)
        val coming = cardOf(listOf(text("picked")))
        vm.load {
            while (!slowGo.get()) Thread.onSpinWait()
            coming
        }
        assertTrue(vm.preparing.value)
        vm.resend(row(1, Kind.FILE, uri = "content://gone/1", direction = Direction.SENT))
        idleUntil { vm.shelfEvent.value != null }
        assertEquals(ShelfEvent.FileGone, vm.shelfEvent.value)
        assertTrue(vm.preparing.value) // not cancelled
        slowGo.set(true)
        idleUntil { vm.card.value === coming }
        assertFalse(vm.preparing.value)
    }

    @Test
    fun sendAgainOfATextMakesItTheCardAndClosesTheSheet() {
        val vm = StageViewModel(deps)
        vm.setCard(cardOf(listOf(text("old"))))
        deps.fullTexts[1] = "meet at 6"
        vm.resend(row(1, Kind.TEXT, text = "meet at 6"))
        idleUntil { vm.shelfEvent.value != null }
        assertEquals(ShelfEvent.Resent, vm.shelfEvent.value)
        val card = vm.card.value as Card.Ready
        assertEquals("meet at 6", card.label)
        assertEquals(Kind.TEXT, card.items.single().meta.kind)
        assertFalse(vm.clipboardWanted) // the clipboard read that follows must not replace it
        vm.shelfEventHandled()
        assertNull(vm.shelfEvent.value)
    }

    @Test
    fun sendAgainOfALinkIsClassifiedLikeAClipboardRead() {
        val vm = StageViewModel(deps)
        deps.fullTexts[1] = "https://example.com/a"
        vm.resend(row(1, Kind.LINK, text = "https://example.com/a"))
        idleUntil { vm.shelfEvent.value != null }
        assertEquals(Kind.LINK, (vm.card.value as Card.Ready).items.single().meta.kind)
    }

    @Test
    fun sendAgainOfAFileBuildsTheCardFromItsUri() {
        val vm = StageViewModel(deps)
        val fresh = cardOf(listOf(file("photo.jpg", 3)))
        deps.cardsFor["content://media/1"] = { fresh }
        vm.resend(row(1, Kind.IMAGE, uri = "content://media/1"))
        idleUntil { vm.shelfEvent.value != null }
        assertEquals(ShelfEvent.Resent, vm.shelfEvent.value)
        assertSame(fresh, vm.card.value)
    }

    @Test
    fun sendAgainOfAFileThatNoLongerOpensLeavesTheCardAndSaysSo() {
        val vm = StageViewModel(deps)
        val kept = cardOf(listOf(text("keep me")))
        vm.setCard(kept)
        vm.clipboardWanted = true
        vm.resend(row(1, Kind.FILE, uri = "content://gone/1", direction = Direction.SENT))
        idleUntil { vm.shelfEvent.value != null }
        assertEquals(ShelfEvent.FileGone, vm.shelfEvent.value)
        assertEquals("File no longer available", ShelfEvent.FileGone.message)
        assertSame(kept, vm.card.value)
        assertFalse(vm.preparing.value)
        assertTrue(vm.clipboardWanted) // nothing was chosen: the clipboard may still supply the card
    }

    @Test
    fun sendAgainOfAFileWithoutAUriSaysSo() {
        val vm = StageViewModel(deps)
        vm.resend(row(1, Kind.FILE, uri = null, direction = Direction.SENT))
        idleUntil { vm.shelfEvent.value != null }
        assertEquals(ShelfEvent.FileGone, vm.shelfEvent.value)
        assertSame(Card.None, vm.card.value)
    }

    @Test
    fun sendAgainWhileSendingDoesNothing() {
        val vm = ready(text("one"))
        val gate = CompletableDeferred<Unit>().also { deps.gate = it }
        vm.sendTo("b")
        val before = vm.card.value
        vm.resend(row(1, Kind.TEXT, text = "other"))
        assertFalse(vm.preparing.value)
        assertSame(before, vm.card.value)
        gate.complete(Unit)
        vm.done()
        assertNull(vm.shelfEvent.value)
    }

    @Test
    fun deleteAsksForTheRowOnlyAndLeavesTheFile() { // the repository's own delete: ShelfRepositoryTest
        val saved = File.createTempFile("shelf", ".jpg").apply { writeBytes(byteArrayOf(1, 2, 3)); deleteOnExit() }
        val photo = row(5, Kind.IMAGE, uri = Uri.fromFile(saved).toString())
        val other = row(4, Kind.TEXT, text = "x")
        deps.shelfFlow.value = listOf(photo, other)
        val vm = StageViewModel(deps)
        val sheet = vm.watchShelf()
        idleUntil { vm.shelf.value.size == 2 }
        vm.deleteFromShelf(5)
        idleUntil { vm.shelf.value == listOf(other) }
        sheet.cancel()
        assertEquals(listOf(5L), deps.deleted.toList())
        assertTrue(saved.exists())
        assertEquals(3L, saved.length())
    }

    @Test
    fun anAnswerForAnotherIdIsDeclinedAndStoresNothing() {
        val stranger = NearbyDevice("n", "Newcomer", Endpoint("10.0.0.5", 4000), visible = true)
        deps.nearbyFlow.value = listOf(stranger)
        val vm = StageViewModel(deps)
        vm.setCard(cardOf(listOf(text("hi"))))
        deps.pairResult = PairResult.Allowed(PeerInfo("someone-else", "Newcomer"), ByteArray(32), always = true)
        vm.shareWithNew(stranger)
        idleUntil { vm.pairing.value is Pairing.Said }
        assertEquals(Pairing.Said("Newcomer declined"), vm.pairing.value)
        assertNull(deps.peer("someone-else"))
        assertNull(deps.peer("n"))
        assertTrue(deps.sent.isEmpty())
        assertSame(SendPhase.Idle, vm.phase.value)
    }

    // --- busy: a pairing wait or a tool ---

    @Test
    fun aLaunchRefusedWhilePairingWaitsSaysBusyAndKeepsTheShelfRequestForLater() {
        val (vm, gate) = waitingForNewcomer(PairResult.Refused)
        assertFalse(vm.acceptsLaunch())
        vm.launchRefused(openShelf = true)
        assertEquals(BUSY, vm.notice.value)
        assertEquals("Busy — try again in a moment", BUSY)
        assertTrue(vm.shelfWanted.value)
        answer(vm, gate)
        vm.shelfRequestHandled()
        assertFalse(vm.shelfWanted.value)
    }

    @Test
    fun aLaunchRefusedDuringASendSaysNothing() {
        val vm = ready(text("one"))
        val gate = CompletableDeferred<Unit>().also { deps.gate = it }
        vm.sendTo("b")
        vm.launchRefused(openShelf = true)
        assertNull(vm.notice.value)
        assertFalse(vm.shelfWanted.value)
        gate.complete(Unit)
        vm.done()
    }

    @Test
    fun noPairingStartsWhileACardIsBeingPrepared() {
        deps.nearbyFlow.value = listOf(newcomer)
        val vm = StageViewModel(deps)
        vm.load {
            while (!slowGo.get()) Thread.onSpinWait()
            Card.None
        }
        assertTrue(vm.preparing.value)
        vm.shareWithNew(newcomer)
        assertSame(Pairing.Idle, vm.pairing.value)
        slowGo.set(true)
        idleUntil { !vm.preparing.value }
    }
}
