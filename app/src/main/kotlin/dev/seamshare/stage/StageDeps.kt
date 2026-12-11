package dev.seamshare.stage

import dev.seamshare.core.Endpoint
import dev.seamshare.core.ItemBody
import dev.seamshare.core.ItemMeta
import dev.seamshare.core.PairResult
import dev.seamshare.core.Peer
import dev.seamshare.core.SendResult
import dev.seamshare.data.ShelfItem
import dev.seamshare.net.NearbyDevice
import dev.seamshare.service.AppGraph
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

    fun nowMs(): Long

    /** Outlives the Stage: a send that has started finishes in it. */
    val scope: CoroutineScope

    /** Where blocking work runs (building cards, storing a trusted phone). */
    val io: CoroutineDispatcher get() = Dispatchers.IO
}

/** [StageDeps] from the app's [AppGraph]. */
@OptIn(ExperimentalCoroutinesApi::class)
class GraphStageDeps(private val graph: AppGraph) : StageDeps {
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

    override fun nowMs(): Long = graph.clock.nowMs()

    override val scope: CoroutineScope get() = graph.scope
}
