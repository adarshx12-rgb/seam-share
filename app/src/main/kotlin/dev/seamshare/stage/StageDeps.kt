package dev.seamshare.stage

import android.content.Context
import android.net.Uri
import dev.seamshare.core.Endpoint
import dev.seamshare.core.ItemBody
import dev.seamshare.core.ItemMeta
import dev.seamshare.core.PairResult
import dev.seamshare.core.Peer
import dev.seamshare.core.SendResult
import dev.seamshare.core.Tool
import dev.seamshare.data.ShelfItem
import dev.seamshare.inbox.saveToMediaStore
import dev.seamshare.net.NearbyDevice
import dev.seamshare.service.AppGraph
import dev.seamshare.service.graph
import dev.seamshare.tools.ToolRunner
import dev.seamshare.tools.openItem
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn

/**
 * What the Stage uses from the rest of the app: [GraphStageDeps] in the app, a fake in tests.
 * The plain (non-suspend) functions may block: call them off the main thread.
 */
interface StageDeps {
    /** Nearby phones, kept current. */
    val nearby: Flow<List<NearbyDevice>>

    /** Nearby phones now. */
    fun nearbyNow(): List<NearbyDevice>

    /** Trusted and blocked phones, re-emitted on each change. */
    val known: Flow<List<Peer>>

    fun peer(id: String): Peer?

    fun trust(id: String, name: String, secret: ByteArray)

    /** Never throws for network errors; may throw if no client can be had. */
    suspend fun pair(target: Endpoint): PairResult

    /** As [dev.seamshare.core.SeamClient.send]; may throw if no client can be had. */
    suspend fun send(target: Endpoint, secret: ByteArray, meta: ItemMeta, body: ItemBody, onProgress: (Long, Long) -> Unit): SendResult

    /** Adds a Shelf row. */
    suspend fun record(item: ShelfItem)

    /** The Shelf, newest first, re-emitted on each change; each text only its start. */
    val shelf: Flow<List<ShelfItem>>

    /** Shelf row [rowId]'s whole text, or null. */
    suspend fun shelfText(rowId: Long): String?

    /** Whether the stored document [uri] still opens. Blocking I/O. */
    fun uriOpens(uri: String): Boolean

    /** Removes a Shelf row only: never the file it names. */
    suspend fun deleteShelfRow(rowId: Long)

    /** The card for a stored document [uri], built as for a picked one ([CardSource.fromUris]). Blocking I/O. */
    fun cardFromUri(uri: String): Card

    fun nowMs(): Long

    /**
     * Runs [tool] over [items] ([dev.seamshare.tools.ToolRunner.run]): cancellable, throws on
     * failure. A result is either returned or deleted, never lost: a cancellation that lands as
     * it comes back deletes it.
     */
    suspend fun runTool(tool: Tool, items: List<OutItem>, onProgress: (Float) -> Unit): List<OutItem>

    /** Saves [item] into its SeamShare folder in shared storage, as a received file is. Blocking I/O; throws on failure. */
    fun saveToDevice(item: OutItem)

    /** Lets go of what [items] hold ([releaseItems]): descriptors closed, cache files and tool results deleted. Blocking I/O. */
    fun release(items: List<OutItem>) = releaseItems(items)

    /** Outlives the Stage: a send that has started finishes in it. */
    val scope: CoroutineScope

    /** Where blocking work runs (building cards, storing a trusted phone). */
    val io: CoroutineDispatcher get() = Dispatchers.IO
}

/** [StageDeps] from the app's [AppGraph]. */
@OptIn(ExperimentalCoroutinesApi::class)
class GraphStageDeps(context: Context) : StageDeps {
    private val app = context.applicationContext
    private val graph: AppGraph = app.graph

    // Discovery reads the device id from disk on first use, so it is fetched off the main thread.
    override val nearby: Flow<List<NearbyDevice>> = flow { emit(graph.discovery) }.flowOn(Dispatchers.IO).flatMapLatest { it.devices }

    override fun nearbyNow(): List<NearbyDevice> = graph.discovery.devices.value

    override val known: Flow<List<Peer>> = graph.trust.observe()

    override fun peer(id: String): Peer? = graph.trust.get(id)

    override fun trust(id: String, name: String, secret: ByteArray) = graph.trust.trust(id, name, secret)

    override suspend fun pair(target: Endpoint): PairResult = graph.withClient { it.pair(target) }

    override suspend fun send(target: Endpoint, secret: ByteArray, meta: ItemMeta, body: ItemBody, onProgress: (Long, Long) -> Unit) =
        graph.withClient { it.send(target, secret, meta, body, onProgress) }

    override suspend fun record(item: ShelfItem) {
        graph.shelf.add(item)
    }

    override val shelf: Flow<List<ShelfItem>> = graph.shelf.observe()

    override suspend fun deleteShelfRow(rowId: Long) = graph.shelf.delete(rowId)

    override suspend fun shelfText(rowId: Long): String? = graph.shelf.fullText(rowId)

    override fun uriOpens(uri: String): Boolean =
        try {
            app.contentResolver.openAssetFileDescriptor(Uri.parse(uri), "r")?.use { true } ?: false
        } catch (e: Exception) { // FileNotFoundException, SecurityException (the grant is gone), …
            false
        }

    override fun cardFromUri(uri: String): Card = CardSource.fromUris(app, listOf(Uri.parse(uri)))

    override fun nowMs(): Long = graph.clock.nowMs()

    private val tools by lazy { ToolRunner(app) }

    override suspend fun runTool(tool: Tool, items: List<OutItem>, onProgress: (Float) -> Unit): List<OutItem> =
        tools.run(tool, items, onProgress)

    override fun saveToDevice(item: OutItem) {
        saveToMediaStore(app.contentResolver, item.meta.name, item.meta.mime, openItem(item))
    }

    override val scope: CoroutineScope get() = graph.scope
}
