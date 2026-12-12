package dev.seamshare.stage

import android.content.Context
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
import dev.seamshare.core.Tool
import dev.seamshare.data.Direction
import dev.seamshare.data.ShelfItem
import dev.seamshare.data.ShelfState
import dev.seamshare.net.NearbyDevice
import dev.seamshare.tools.ToolFailed
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The Stage's tools with a fake runner: what happens to the card, the progress and the texts. */
@RunWith(RobolectricTestRunner::class)
class StageToolsTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val deps = FakeStageDeps()
    private val bee = NearbyDevice("b", "Bee", Endpoint("10.0.0.9", 4000), visible = true)
    private val unblock = CountDownLatch(1)

    @Before
    fun plentyOfRoom() {
        OutgoingCache.freeSpace = { Long.MAX_VALUE / 4 }
    }

    @After
    fun stop() {
        unblock.countDown()
        deps.saveGate?.countDown()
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

    /** An item backed by its own cache file of [size] bytes, as a picked document of unknown size is. */
    private fun cached(name: String, size: Int, mime: String = "image/png"): Pair<OutItem, File> {
        val file = OutgoingCache.copyFrom(context, { ByteArrayInputStream(ByteArray(size)) })!!
        return OutItem(ItemMeta(kindForMime(mime), name, size.toLong(), mime), ItemBody.Stream(CachedFile(file)), null, "content://docs/$name") to file
    }

    private fun made(name: String, size: Long, mime: String = "image/jpeg") =
        OutItem(ItemMeta(kindForMime(mime), name, size, mime), ItemBody.Stream { ByteArrayInputStream(ByteArray(0)) }, null, "content://dev.seamshare.files/tools/x/$name")

    private fun vmWith(vararg items: OutItem): StageViewModel {
        val vm = StageViewModel(deps)
        vm.setCard(cardOf(items.toList()))
        idleUntil { vm.tools.value.isNotEmpty() }
        return vm
    }

    private fun StageViewModel.finish(): StageViewModel {
        idleUntil { toolProgress.value == null && deps.toolRuns.isNotEmpty() }
        return this
    }

    @Test
    fun toolsFollowTheCard() {
        val vm = StageViewModel(deps)
        assertEquals(emptyList<Tool>(), vm.tools.value)
        vm.setCard(cardOf(listOf(cached("a.png", 3).first)))
        idleUntil { vm.tools.value.isNotEmpty() }
        assertEquals(listOf(Tool.COMPRESS_IMAGES, Tool.TO_JPEG, Tool.TO_PDF, Tool.ZIP), vm.tools.value)
        vm.setCard(cardForText("hello"))
        idleUntil { vm.tools.value.isEmpty() }
    }

    @Test
    fun successReplacesTheCardWithTheResultAndItsSizes() {
        val (photo, photoFile) = cached("a.png", 1_048_576)
        val vm = vmWith(photo)
        val out = made("a-small.jpg", 307_200)
        deps.tool = { _, _, _ -> listOf(out) }
        vm.applyTool(Tool.COMPRESS_IMAGES)
        vm.finish()
        val card = vm.card.value as Card.Ready
        assertEquals(listOf(out), card.items)
        assertEquals("a-small.jpg", card.label)
        assertEquals("1.0 MB → 300.0 KB", card.result?.caption)
        assertNull(vm.toolMessage.value)
        idleUntil { !photoFile.exists() } // the replaced card's own cache file is released
    }

    @Test
    fun severalResultsAreNFiles() {
        val vm = vmWith(cached("a.png", 10).first, cached("b.png", 10).first)
        deps.tool = { _, _, _ -> listOf(made("a.jpg", 5), made("b.jpg", 6)) }
        vm.applyTool(Tool.TO_JPEG)
        vm.finish()
        assertEquals("2 files", (vm.card.value as Card.Ready).label)
        assertEquals("20 B → 11 B", (vm.card.value as Card.Ready).result?.caption)
    }

    @Test
    fun anOriginalItemKeptInTheResultIsNotReleased() {
        val (a, aFile) = cached("a.png", 100)
        val (b, bFile) = cached("b.png", 100)
        val vm = vmWith(a, b)
        deps.tool = { _, items, _ -> listOf(made("a-small.jpg", 40), items[1]) } // b did not get smaller
        vm.applyTool(Tool.COMPRESS_IMAGES)
        vm.finish()
        assertSame(b, (vm.card.value as Card.Ready).items[1])
        idleUntil { !aFile.exists() }
        assertTrue(bFile.exists())
    }

    @Test
    fun shrinkSaysPagesAreNowImages() {
        val vm = vmWith(cached("r.pdf", 2048, "application/pdf").first)
        deps.tool = { _, _, _ -> listOf(made("r-small.pdf", 1024, "application/pdf")) }
        vm.applyTool(Tool.SHRINK_PDF)
        vm.finish()
        assertEquals("2.0 KB → 1.0 KB · pages are now images", (vm.card.value as Card.Ready).result?.caption)
    }

    @Test
    fun nothingSmallerLeavesTheCardAndSaysAlreadySmall() {
        val vm = vmWith(cached("a.png", 100).first)
        val before = vm.card.value
        deps.tool = { _, items, _ -> items }
        vm.applyTool(Tool.COMPRESS_IMAGES)
        vm.finish()
        assertSame(before, vm.card.value)
        assertEquals("Already small", vm.toolMessage.value)
        assertNull((vm.card.value as Card.Ready).result)
    }

    @Test
    fun aFailureLeavesTheCardAndSaysSo() {
        val (photo, file) = cached("a.png", 100)
        val vm = vmWith(photo)
        val before = vm.card.value
        deps.tool = { _, _, _ -> throw IOException("codec") }
        vm.applyTool(Tool.COMPRESS_IMAGES)
        vm.finish()
        assertSame(before, vm.card.value)
        assertEquals("Couldn't compress", vm.toolMessage.value)
        assertTrue(file.exists())
    }

    @Test
    fun aStackOverflowOrOutOfMemoryFromAToolIsItsFailureText() {
        val (photo, file) = cached("a.png", 100)
        val vm = vmWith(photo)
        val before = vm.card.value
        deps.tool = { _, _, _ -> throw StackOverflowError() }
        vm.applyTool(Tool.COMPRESS_IMAGES)
        vm.finish()
        assertEquals("Couldn't compress", vm.toolMessage.value)
        assertSame(before, vm.card.value)
        deps.toolRuns.clear()
        deps.tool = { _, _, _ -> throw OutOfMemoryError() }
        vm.applyTool(Tool.COMPRESS_IMAGES)
        vm.finish()
        assertEquals("Couldn't compress", vm.toolMessage.value)
        assertTrue(file.exists())
    }

    @Test
    fun anyOtherErrorFromAToolSaysSomethingWentWrongAndKeepsTheCard() {
        val vm = vmWith(cached("a.pdf", 10, "application/pdf").first, cached("b.pdf", 10, "application/pdf").first)
        val before = vm.card.value
        deps.tool = { _, _, _ -> throw NoClassDefFoundError("org/bouncycastle/x") }
        vm.applyTool(Tool.MERGE_PDF)
        idleUntil { vm.toolMessage.value != null }
        assertEquals("Something went wrong", vm.toolMessage.value)
        assertSame(before, vm.card.value)
        idleUntil { !vm.toolActive.value && vm.toolProgress.value == null }
        assertTrue(vm.acceptsLaunch())
    }

    @Test
    fun aLockedPdfSaysSo() {
        val vm = vmWith(cached("a.pdf", 10, "application/pdf").first, cached("b.pdf", 10, "application/pdf").first)
        deps.tool = { _, _, _ -> throw ToolFailed("PDF is locked") }
        vm.applyTool(Tool.MERGE_PDF)
        vm.finish()
        assertEquals("PDF is locked", vm.toolMessage.value)
    }

    @Test
    fun leavingTheStageCancelsTheToolAndKeepsTheCard() {
        val (photo, file) = cached("a.png", 100)
        val vm = vmWith(photo)
        val before = vm.card.value
        val started = CountDownLatch(1)
        val cancelled = CompletableDeferred<Unit>()
        deps.tool = { _, _, _ ->
            started.countDown()
            try {
                awaitCancellation()
            } finally {
                cancelled.complete(Unit)
            }
        }
        vm.applyTool(Tool.COMPRESS_IMAGES)
        assertTrue(started.await(5, TimeUnit.SECONDS))
        assertEquals(0f, vm.toolProgress.value)
        vm.setStagePresent(false)
        idleUntil { cancelled.isCompleted && vm.toolProgress.value == null }
        assertSame(before, vm.card.value)
        assertNull(vm.toolMessage.value)
        assertTrue(file.exists())
    }

    @Test
    fun progressOnlyGoesUpAndEndsIdle() {
        val vm = vmWith(cached("a.png", 100).first)
        val reported = CountDownLatch(1)
        deps.tool = { _, items, onProgress ->
            onProgress(0.5f)
            onProgress(0.3f)
            onProgress(Float.NaN)
            onProgress(7f)
            reported.countDown()
            unblock.await()
            items
        }
        vm.applyTool(Tool.COMPRESS_IMAGES)
        assertTrue(reported.await(5, TimeUnit.SECONDS))
        assertEquals(1f, vm.toolProgress.value)
        unblock.countDown()
        vm.finish()
        assertNull(vm.toolProgress.value)
    }

    @Test
    fun whileAToolRunsTheStageTakesNothingElse() {
        deps.nearbyFlow.value = listOf(bee)
        deps.knownFlow.value = listOf(Peer("b", "Bee", PeerStatus.TRUSTED, ByteArray(32) { 7 }))
        val vm = vmWith(cached("a.png", 100).first)
        idleUntil { vm.portals.value.isNotEmpty() }
        val started = CountDownLatch(1)
        deps.tool = { _, items, _ -> started.countDown(); unblock.await(); items }
        vm.applyTool(Tool.COMPRESS_IMAGES)
        assertTrue(started.await(5, TimeUnit.SECONDS))
        val before = vm.card.value
        assertEquals(emptyList<Tool>(), vm.tools.value)
        assertFalse(vm.acceptsLaunch())
        vm.sendTo("b")
        assertSame(SendPhase.Idle, vm.phase.value)
        vm.shareWithNew(bee)
        assertSame(Pairing.Idle, vm.pairing.value)
        vm.applyTool(Tool.ZIP)
        val (late, lateFile) = cached("late.png", 3)
        vm.load { cardOf(listOf(late)) }
        idleUntil { !vm.preparing.value && !lateFile.exists() }
        vm.resend(ShelfItem(1, Direction.RECEIVED, "b", "Bee", Kind.TEXT, "Text", 2, "text/plain", "hi", null, ShelfState.OK, 1))
        assertSame(before, vm.card.value)
        unblock.countDown()
        vm.finish()
        assertEquals(listOf(Tool.COMPRESS_IMAGES), deps.toolRuns.toList())
    }

    @Test
    fun noToolsWhileSendingPairingOrPreparing() {
        deps.nearbyFlow.value = listOf(bee)
        deps.knownFlow.value = listOf(Peer("b", "Bee", PeerStatus.TRUSTED, ByteArray(32) { 7 }))
        val sending = vmWith(cached("a.png", 10).first)
        idleUntil { sending.portals.value.isNotEmpty() }
        val gate = CompletableDeferred<Unit>().also { deps.gate = it }
        sending.sendTo("b")
        idleUntil { sending.tools.value.isEmpty() }
        sending.applyTool(Tool.ZIP)
        gate.complete(Unit)
        idleUntil { sending.phase.value is SendPhase.Done }

        val newcomer = NearbyDevice("n", "Newcomer", Endpoint("10.0.0.5", 4000), visible = true)
        deps.nearbyFlow.value = listOf(newcomer)
        val pairing = vmWith(cached("b.png", 10).first)
        deps.pairResult = PairResult.Allowed(PeerInfo("n", "Newcomer"), ByteArray(32), always = false)
        val pairGate = CompletableDeferred<Unit>().also { deps.pairGate = it }
        pairing.shareWithNew(newcomer)
        idleUntil { pairing.tools.value.isEmpty() }
        pairing.applyTool(Tool.ZIP)
        pairGate.complete(Unit)
        idleUntil { pairing.pairing.value !is Pairing.Waiting }

        val preparing = vmWith(cached("c.png", 10).first)
        val building = CountDownLatch(1)
        preparing.load { building.countDown(); unblock.await(); Card.None }
        assertTrue(building.await(5, TimeUnit.SECONDS))
        idleUntil { preparing.tools.value.isEmpty() }
        preparing.applyTool(Tool.ZIP)
        unblock.countDown()

        assertTrue(deps.toolRuns.isEmpty())
    }

    /** Waits until the fake deps signal a release that [match]es (each signalled release is looked at once). */
    private fun awaitRelease(match: (List<OutItem>) -> Boolean) {
        idleUntil { generateSequence { deps.releases.tryReceive().getOrNull() }.any(match) }
    }

    @Test
    fun saveIsOnlyForAToolResultAndOnlyOnce() {
        val vm = vmWith(cached("a.png", 100).first)
        assertFalse(vm.canSave.value)
        assertFalse(vm.saveCard()) // not a tool's result: nothing starts
        assertNull(vm.toolMessage.value)

        val out = made("a.jpg", 40)
        deps.tool = { _, _, _ -> listOf(out) }
        vm.applyTool(Tool.TO_JPEG)
        vm.finish()
        assertTrue(vm.canSave.value)
        deps.saveGate = CountDownLatch(1)
        assertTrue(vm.saveCard())
        assertFalse(vm.canSave.value) // disabled while it saves
        assertFalse(vm.saveCard()) // pressed twice while the first save runs
        deps.saveGate!!.countDown()
        idleUntil { vm.toolMessage.value == "Saved" }
        assertFalse(vm.canSave.value)
        assertFalse(vm.saveCard()) // and again after `Saved`
        assertEquals(listOf(out), deps.saved.toList())
    }

    @Test
    fun aRetryAfterAPartialFailureSavesOnlyWhatIsNotSavedYet() {
        val vm = vmWith(cached("a.png", 10).first, cached("b.png", 10).first)
        val a = made("a.jpg", 5)
        val b = made("b.jpg", 6)
        deps.tool = { _, _, _ -> listOf(a, b) }
        vm.applyTool(Tool.TO_JPEG)
        vm.finish()
        deps.saveFailsOn = b
        assertTrue(vm.saveCard())
        idleUntil { vm.toolMessage.value == "Couldn't save" }
        assertTrue(vm.canSave.value) // it may be tried again
        assertEquals(listOf(a), deps.saved.toList())
        deps.saveFailsOn = null
        assertTrue(vm.saveCard())
        idleUntil { vm.toolMessage.value == "Saved" }
        assertEquals(listOf(a, b), deps.saved.toList()) // `a` once
        assertFalse(vm.canSave.value)
    }

    @Test
    fun saveIsRefusedWhileAToolOrASendRuns() {
        deps.nearbyFlow.value = listOf(bee)
        deps.knownFlow.value = listOf(Peer("b", "Bee", PeerStatus.TRUSTED, ByteArray(32) { 7 }))
        val vm = vmWith(cached("a.png", 100).first)
        idleUntil { vm.portals.value.isNotEmpty() }
        deps.tool = { _, _, _ -> listOf(made("a.jpg", 400_000)) }
        vm.applyTool(Tool.TO_JPEG)
        vm.finish()
        val started = CountDownLatch(1)
        deps.tool = { _, items, _ -> started.countDown(); unblock.await(); items }
        vm.applyTool(Tool.COMPRESS_IMAGES) // on the result itself
        assertTrue(started.await(5, TimeUnit.SECONDS))
        assertFalse(vm.saveCard())
        unblock.countDown()
        vm.finish()
        val gate = CompletableDeferred<Unit>().also { deps.gate = it }
        vm.sendTo("b")
        assertFalse(vm.saveCard())
        gate.complete(Unit)
        idleUntil { vm.phase.value is SendPhase.Done }
        assertTrue(deps.saved.isEmpty())
    }

    @Test
    fun aResultsFilesWaitForASaveThatIsCopyingThem() {
        val vm = vmWith(cached("a.png", 10).first)
        val (out, outFile) = cached("a.jpg", 5, "image/jpeg")
        deps.tool = { _, _, _ -> listOf(out) }
        vm.applyTool(Tool.TO_JPEG)
        vm.finish()
        deps.saveGate = CountDownLatch(1)
        assertTrue(vm.saveCard())
        vm.setCard(cardForText("next")) // the result is let go of while it is being saved
        awaitRelease { it.isEmpty() } // that release was asked for, and held back
        assertTrue(outFile.exists())
        deps.saveGate!!.countDown()
        awaitRelease { out in it } // released once the copy is done
        assertFalse(outFile.exists())
        assertEquals(listOf(out), deps.saved.toList())
    }

    @Test
    fun backWhileAToolRunsStopsItAndKeepsTheCard() {
        val (photo, file) = cached("a.png", 100)
        val vm = vmWith(photo)
        val before = vm.card.value
        val started = CountDownLatch(1)
        deps.tool = { _, _, _ -> started.countDown(); awaitCancellation() }
        vm.applyTool(Tool.COMPRESS_IMAGES)
        assertTrue(started.await(5, TimeUnit.SECONDS))
        vm.cancelTool()
        idleUntil { vm.toolProgress.value == null && vm.tools.value.isNotEmpty() }
        assertSame(before, vm.card.value)
        assertTrue(vm.acceptsLaunch()) // the Stage is idle again, still present
        assertTrue(file.exists())
    }

    @Test
    fun backStopsAToolUntilItWasAskedToStopThenLeaves() {
        val (photo, _) = cached("a.png", 100)
        val vm = vmWith(photo)
        val started = CountDownLatch(1)
        val windDown = CountDownLatch(1)
        // A tool that takes a while to stop: it waits for the test after its cancellation.
        deps.tool = { _, _, _ ->
            started.countDown()
            try {
                awaitCancellation()
            } finally {
                windDown.await(5, TimeUnit.SECONDS)
            }
        }
        vm.applyTool(Tool.COMPRESS_IMAGES)
        assertTrue(started.await(5, TimeUnit.SECONDS))
        assertTrue(vm.toolActive.value)
        assertTrue(backStopsTool(vm.toolActive.value, vm.toolStopping.value))
        vm.cancelTool() // the first Back
        assertTrue(vm.toolStopping.value) // `Stopping…`
        assertTrue(vm.toolActive.value) // still winding down …
        assertFalse(backStopsTool(vm.toolActive.value, vm.toolStopping.value)) // … so a second Back leaves the Stage
        windDown.countDown()
        idleUntil { !vm.toolActive.value }
        assertFalse(vm.toolStopping.value)
        assertEquals("Stopping…", STOPPING)
    }

    @Test
    fun aResultCancelledJustAsItComesBackIsReleasedNotLost() {
        val vm = vmWith(cached("a.png", 100).first)
        val before = vm.card.value
        val (out, outFile) = cached("a-small.jpg", 40, "image/jpeg")
        val made = CountDownLatch(1)
        val giveBack = CountDownLatch(1)
        deps.tool = { _, _, _ -> made.countDown(); giveBack.await(); listOf(out) }
        vm.applyTool(Tool.COMPRESS_IMAGES)
        assertTrue(made.await(5, TimeUnit.SECONDS))
        vm.setStagePresent(false) // the cancellation lands while the runner is about to return
        giveBack.countDown()
        awaitRelease { out in it }
        idleUntil { vm.toolProgress.value == null }
        assertFalse(outFile.exists())
        assertSame(before, vm.card.value)
    }

    @Test
    fun aSaveThatFailsSaysSo() {
        val vm = vmWith(cached("a.png", 100).first)
        deps.tool = { _, _, _ -> listOf(made("a.jpg", 40)) }
        vm.applyTool(Tool.TO_JPEG)
        vm.finish()
        deps.saveFails = true
        vm.saveCard()
        idleUntil { vm.toolMessage.value == "Couldn't save" }
    }

    @Test
    fun aSecondToolOnAResultShowsThatStepsSizes() {
        val vm = vmWith(cached("a.png", 1000).first)
        val jpeg = made("a.jpg", 800)
        deps.tool = { _, _, _ -> listOf(jpeg) }
        vm.applyTool(Tool.TO_JPEG)
        vm.finish()
        deps.toolRuns.clear()
        deps.tool = { _, items, _ -> assertSame(jpeg, items.single()); listOf(made("a-small.jpg", 200)) }
        vm.applyTool(Tool.COMPRESS_IMAGES)
        vm.finish()
        assertEquals("800 B → 200 B", (vm.card.value as Card.Ready).result?.caption)
    }

    @Test
    fun aReplacedResultCardIsAnOrdinaryCardAgain() {
        val vm = vmWith(cached("a.png", 100).first)
        deps.tool = { _, _, _ -> throw IOException("x") }
        vm.applyTool(Tool.TO_JPEG)
        vm.finish()
        assertEquals("Couldn't to jpeg", vm.toolMessage.value)
        vm.setCard(cardForText("new"))
        assertNull(vm.toolMessage.value) // a message belongs to the card it was about
        assertNull((vm.card.value as Card.Ready).result)
        assertFalse(vm.canSave.value)
        assertFalse(vm.saveCard()) // nothing starts, so nothing can be saved later
        assertTrue(deps.saved.isEmpty())
    }
}
