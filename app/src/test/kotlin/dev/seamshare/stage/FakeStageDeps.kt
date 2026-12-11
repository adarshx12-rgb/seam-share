package dev.seamshare.stage

import dev.seamshare.core.Endpoint
import dev.seamshare.core.ItemBody
import dev.seamshare.core.ItemMeta
import dev.seamshare.core.PairResult
import dev.seamshare.core.Peer
import dev.seamshare.core.PeerStatus
import dev.seamshare.core.SendResult
import dev.seamshare.core.Tool
import dev.seamshare.data.ShelfItem
import dev.seamshare.net.NearbyDevice
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import java.util.Collections
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingDeque
import kotlin.coroutines.CoroutineContext

/** Fake app parts for the Stage's view model ([StageDeps]). */
class FakeStageDeps : StageDeps {
    val nearbyFlow = MutableStateFlow<List<NearbyDevice>>(emptyList())
    val knownFlow = MutableStateFlow<List<Peer>>(emptyList())
    val rows: MutableList<ShelfItem> = Collections.synchronizedList(ArrayList())
    val sent: MutableList<ItemMeta> = Collections.synchronizedList(ArrayList())
    val secrets: MutableList<ByteArray> = Collections.synchronizedList(ArrayList())
    val results = ArrayDeque<() -> SendResult>()
    var gate: CompletableDeferred<Unit>? = null
    var pairResult: PairResult = PairResult.Refused

    /** Holds [pair] until completed. */
    var pairGate: CompletableDeferred<Unit>? = null
    @Volatile var trustFails = false
    val trustCalls: MutableList<String> = Collections.synchronizedList(ArrayList())

    override val nearby get() = nearbyFlow
    override fun nearbyNow() = nearbyFlow.value
    override val known get() = knownFlow
    override fun peer(id: String) = knownFlow.value.firstOrNull { it.id == id }
    override fun trust(id: String, name: String, secret: ByteArray) {
        trustCalls += id
        if (trustFails) throw IllegalStateException("database is full")
        knownFlow.value = knownFlow.value + Peer(id, name, PeerStatus.TRUSTED, secret)
    }
    override suspend fun pair(target: Endpoint): PairResult {
        pairGate?.await()
        return pairResult
    }
    override suspend fun send(target: Endpoint, secret: ByteArray, meta: ItemMeta, body: ItemBody, onProgress: (Long, Long) -> Unit): SendResult {
        gate?.await()
        sent += meta
        secrets += secret
        return synchronized(results) { results.removeFirstOrNull() }?.invoke() ?: SendResult.OK
    }
    override suspend fun record(item: ShelfItem) {
        rows += item
    }
    override fun nowMs() = 1_234L

    val shelfFlow = MutableStateFlow<List<ShelfItem>>(emptyList())
    val deleted: MutableList<Long> = Collections.synchronizedList(ArrayList())
    val cardsFor: MutableMap<String, () -> Card> = Collections.synchronizedMap(HashMap())
    override val shelf get() = shelfFlow
    override suspend fun deleteShelfRow(rowId: Long) {
        deleted += rowId
        shelfFlow.value = shelfFlow.value.filter { it.rowId != rowId }
    }
    override fun cardFromUri(uri: String): Card = cardsFor[uri]?.invoke() ?: Card.Unreadable("Couldn't read that file")

    /** Whole texts by row id; a row not here has the text the list shows. */
    val fullTexts: MutableMap<Long, String> = Collections.synchronizedMap(HashMap())

    /** Holds the lookup of a row's text until completed. */
    val textGates: MutableMap<Long, CompletableDeferred<Unit>> = Collections.synchronizedMap(HashMap())

    /** Rows whose text lookup started, and those whose lookup was cancelled while held at its gate. */
    val startedLookups: MutableList<Long> = Collections.synchronizedList(ArrayList())
    val cancelledLookups: MutableList<Long> = Collections.synchronizedList(ArrayList())
    override suspend fun shelfText(rowId: Long): String? {
        startedLookups += rowId
        try {
            textGates[rowId]?.await()
        } catch (e: kotlinx.coroutines.CancellationException) {
            cancelledLookups += rowId
            throw e
        }
        return fullTexts[rowId] ?: shelfFlow.value.firstOrNull { it.rowId == rowId }?.text
    }

    /** URIs that still open; by default those with a card in [cardsFor]. */
    val opening: MutableSet<String> = Collections.synchronizedSet(HashSet())
    override fun uriOpens(uri: String): Boolean = uri in opening || uri in cardsFor

    // --- tools ---

    /** What [runTool] does: by default it hands back the items unchanged. */
    @Volatile var tool: suspend (Tool, List<OutItem>, (Float) -> Unit) -> List<OutItem> = { _, items, _ -> items }
    val toolRuns: MutableList<Tool> = Collections.synchronizedList(ArrayList())
    override suspend fun runTool(tool: Tool, items: List<OutItem>, onProgress: (Float) -> Unit): List<OutItem> {
        toolRuns += tool
        // As the real runner hands its result over: what it made is released, never lost, when a
        // cancellation lands as it returns (withContext then throws instead of returning).
        var made: List<OutItem>? = null
        var handedOver = false
        try {
            // Off the main thread, as the real runner is: a test's blocking tool must not block the main looper.
            val out = withContext(io) { this@FakeStageDeps.tool(tool, items, onProgress).also { made = it } }
            handedOver = true
            return out
        } finally {
            val lost = if (handedOver) emptyList() else made.orEmpty().filter { o -> items.none { it === o } }
            if (lost.isNotEmpty()) withContext(NonCancellable + io) { release(lost) }
        }
    }

    val saved: MutableList<OutItem> = Collections.synchronizedList(ArrayList())
    @Volatile var saveFails = false

    /** Saving this item fails (once set, every time until cleared). */
    @Volatile var saveFailsOn: OutItem? = null
    var saveGate: java.util.concurrent.CountDownLatch? = null
    override fun saveToDevice(item: OutItem) {
        saveGate?.await()
        if (saveFails || item === saveFailsOn) throw java.io.IOException("MediaStore refused the file")
        saved += item
    }

    /** Every [release], in order: the real release runs first, then the items are signalled here. */
    val releases = Channel<List<OutItem>>(Channel.UNLIMITED)
    override fun release(items: List<OutItem>) {
        releaseItems(items)
        releases.trySend(items)
    }

    /** The test's own threads: shut down after each test, so none can outlive a failure. */
    val threads: ExecutorService = Executors.newCachedThreadPool { r -> Thread(r, "stage-test").apply { isDaemon = true } }
    override val io = ManualDispatcher(threads)
    override val scope = CoroutineScope(SupervisorJob() + io)
}

/** Runs blocks on [pool]; while [held], queues them instead, for the test to run in the order it picks. */
class ManualDispatcher(private val pool: ExecutorService) : CoroutineDispatcher() {
    private val queue = LinkedBlockingDeque<Runnable>()
    @Volatile var held = false

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        if (held) queue.addLast(block) else pool.execute(block)
    }

    /** Runs the block queued last. */
    fun runLast() = pool.execute(queue.pollLast() ?: error("nothing queued"))

    /** Stops holding and runs everything queued, oldest first. */
    fun release() {
        held = false
        while (true) pool.execute(queue.pollFirst() ?: return)
    }
}
