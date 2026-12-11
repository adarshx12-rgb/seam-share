package dev.seamshare.stage

import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.seamshare.core.ItemBody
import dev.seamshare.core.Kind
import dev.seamshare.core.PairResult
import dev.seamshare.core.Peer
import dev.seamshare.core.PeerStatus
import dev.seamshare.core.SendResult
import dev.seamshare.core.sanitizeFileName
import dev.seamshare.data.Direction
import dev.seamshare.data.ShelfItem
import dev.seamshare.data.ShelfState
import dev.seamshare.net.NearbyDevice
import dev.seamshare.service.AppGraph
import dev.seamshare.ui.displayName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A trusted, nearby phone on the Stage. [progress] is null when idle, 0f..1f while sending to it. */
data class Portal(val device: NearbyDevice, val progress: Float?)

/** Where a send is: none yet, under way to [deviceId], or finished. */
sealed interface SendPhase {
    object Idle : SendPhase
    data class Sending(val deviceId: String, val progress: Float) : SendPhase
    data class Done(val deviceId: String, val anyFailed: Boolean) : SendPhase
}

/** Pairing with a new phone from the branch view: none, waiting for [device]'s answer, or the outcome. */
sealed interface Pairing {
    object Idle : Pairing
    data class Waiting(val device: NearbyDevice) : Pairing
    data class Said(val message: String) : Pairing
}

/**
 * The Stage's state. Survives rotation; [sendTo] runs in the graph's process-wide scope, so a send
 * that has started finishes even if the Stage is closed. Call every method on the main thread.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class StageViewModel(private val graph: AppGraph) : ViewModel() {
    private val _card = MutableStateFlow<Card>(Card.None)
    val card: StateFlow<Card> = _card.asStateFlow()

    private val _phase = MutableStateFlow<SendPhase>(SendPhase.Idle)
    val phase: StateFlow<SendPhase> = _phase.asStateFlow()

    /** True until the clipboard was read for this launch, unless a share supplied the card. */
    var clipboardWanted = true

    // Discovery reads the device id from disk on first use, so it is fetched off the main thread.
    private val nearby = flow { emit(graph.discovery) }.flowOn(Dispatchers.IO).flatMapLatest { it.devices }

    /** Trusted ∩ nearby, sorted by shown name then id. */
    val portals: StateFlow<List<Portal>> =
        combine(nearby, graph.trust.observe(), _phase) { n, known, phase -> portalsOf(n, known, phase) }
            .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Nearby phones that may be asked to pair; see [strangersOf]. */
    val strangers: StateFlow<List<NearbyDevice>> =
        combine(nearby, graph.trust.observe(), ::strangersOf)
            .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private val _branchOpen = MutableStateFlow(false)

    /** True while the branch view replaces the portal row. */
    val branchOpen: StateFlow<Boolean> = _branchOpen.asStateFlow()

    private val _pairing = MutableStateFlow<Pairing>(Pairing.Idle)
    val pairing: StateFlow<Pairing> = _pairing.asStateFlow()
    private var pairJob: Job? = null

    private val main = Handler(Looper.getMainLooper())

    /**
     * Opens or closes the branch view; the last outcome is forgotten either way, and closing it
     * stops an attempt still waiting for an answer.
     */
    fun showBranch(open: Boolean) {
        if (!open) cancelPairing()
        _branchOpen.value = open
        if (_pairing.value is Pairing.Said) _pairing.value = Pairing.Idle
    }

    /**
     * Asks [device] to pair, then on `Allowed` sends the current card with the returned secret
     * (storing the peer first when the answer is `Always trust`). One attempt at a time; none
     * while a send runs. Runs in the view model's scope: leaving the Stage cancels it. [pairing]
     * follows it; [onDone] gets the result (an answer for another id counts as `Refused`).
     */
    fun shareWithNew(device: NearbyDevice, onDone: (PairResult) -> Unit = {}) {
        if (pairJob?.isActive == true || _phase.value != SendPhase.Idle) return
        _pairing.value = Pairing.Waiting(device)
        pairJob = viewModelScope.launch {
            val result = try {
                checkedPairResult(graph.withClient { it.pair(device.endpoint) }, device.id)
            } finally {
                if (_pairing.value == Pairing.Waiting(device)) _pairing.value = Pairing.Idle // also when cancelled
            }
            if (result is PairResult.Allowed && result.always) storeTrusted(result)
            val ready = _card.value as? Card.Ready
            pairMessage(result, device.name, cardReady = ready != null)?.let { _pairing.value = Pairing.Said(it) }
            if (result is PairResult.Allowed) {
                if (result.always) _branchOpen.value = false // the new portal shows the send
                if (ready != null) send(ready, device.id, Pinned(device, result.secret))
            }
            onDone(result)
        }
    }

    /** Stops a pairing attempt that is waiting for an answer. */
    fun cancelPairing() {
        pairJob?.cancel()
    }

    /** Stores an `Always trust` answer; a failure is logged and the card is still sent this once. */
    private suspend fun storeTrusted(allowed: PairResult.Allowed) {
        try {
            withContext(Dispatchers.IO) { graph.trust.trust(allowed.peer.id, allowed.peer.name, allowed.secret) }
        } catch (e: Exception) {
            Log.w(TAG, "cannot store a trusted phone: ${e.javaClass.simpleName}")
        }
    }

    /** Replaces the card; ignored once a send has started. Releases what the old card held. */
    fun setCard(card: Card) {
        if (_phase.value != SendPhase.Idle) {
            release(card)
            return
        }
        (_card.value as? Card.Ready)?.takeIf { it !== card }?.let(::release)
        _card.value = card
    }

    /** Builds a card off the main thread and shows it; a card that arrives too late is released. */
    fun load(build: () -> Card) {
        viewModelScope.launch(Dispatchers.IO) {
            val built = build()
            var taken = false
            try {
                withContext(Dispatchers.Main) {
                    if (_phase.value == SendPhase.Idle) {
                        setCard(built)
                        taken = true
                    }
                }
            } finally {
                if (!taken) (built as? Card.Ready)?.let { releaseItems(it.items) }
            }
        }
    }

    /**
     * Sends the card's items to [deviceId] one after another and adds one SENT Shelf row per item
     * (OK or FAILED). [phase] follows it: progress while sending, then [SendPhase.Done]. Does
     * nothing without a card or when a send already started.
     */
    fun sendTo(deviceId: String) {
        val ready = _card.value as? Card.Ready ?: return
        send(ready, deviceId, pinned = null)
    }

    /** A phone just paired with and its secret: sent to without looking either up again. */
    private class Pinned(val device: NearbyDevice, val secret: ByteArray)

    private fun send(ready: Card.Ready, deviceId: String, pinned: Pinned?) {
        if (_phase.value != SendPhase.Idle) return
        _phase.value = SendPhase.Sending(deviceId, 0f)
        graph.scope.launch {
            var anyFailed = true
            try {
                anyFailed = deliver(deviceId, ready.items, pinned)
            } catch (e: Exception) {
                Log.w(TAG, "the send failed: ${e.javaClass.simpleName}")
            } finally {
                releaseItems(ready.items)
                main.post { _phase.value = SendPhase.Done(deviceId, anyFailed) }
            }
        }
    }

    /** Runs on the graph's IO scope. True if any item failed. */
    private suspend fun deliver(deviceId: String, items: List<OutItem>, pinned: Pinned?): Boolean {
        val device = pinned?.device ?: graph.discovery.devices.value.firstOrNull { it.id == deviceId }
        val peer = if (pinned == null) graph.trust.get(deviceId) else null
        val secret = pinned?.secret ?: peer?.takeIf { it.status == PeerStatus.TRUSTED }?.secret
        val peerName = device?.name ?: peer?.name ?: ""
        if (device == null || secret == null) { // gone or no longer trusted since the fling
            items.forEach { record(deviceId, peerName, it, ok = false) }
            return true
        }
        // Open every shared document now, while the Stage's read grants still hold.
        val openable = items.map { item ->
            val source = (item.body as? ItemBody.Stream)?.open as? UriSource
            try {
                source?.prepare()
                true
            } catch (e: Exception) { // the message may name the document: only the type is logged
                Log.w(TAG, "cannot open a document to send: ${e.javaClass.simpleName}")
                false
            }
        }
        val total = items.sumOf { it.meta.size }
        var done = 0L
        var shown = -1
        var anyFailed = false
        graph.withClient { client ->
            items.forEachIndexed { i, item ->
                val result = if (!openable[i]) SendResult.FAILED else {
                    client.send(device.endpoint, secret, item.meta, item.body) { sent, _ ->
                        // On Ktor's writer coroutine: post to the main thread, at most once per 0.1 %.
                        val p = sendProgress(done, sent, item.meta.size, total)
                        val step = (p * 1000).toInt()
                        if (step != shown) {
                            shown = step
                            main.post { if (_phase.value is SendPhase.Sending) _phase.value = SendPhase.Sending(deviceId, p) }
                        }
                    }
                }
                done += item.meta.size
                val ok = result == SendResult.OK
                if (!ok) anyFailed = true
                record(deviceId, peerName, item, ok)
            }
        }
        return anyFailed
    }

    private suspend fun record(peerId: String, peerName: String, item: OutItem, ok: Boolean) {
        val text = item.meta.kind == Kind.TEXT || item.meta.kind == Kind.LINK
        try {
            graph.shelf.add(
                ShelfItem(
                    rowId = 0, direction = Direction.SENT, peerId = peerId, peerName = peerName, kind = item.meta.kind,
                    name = sanitizeFileName(item.meta.name), size = item.meta.size, mime = item.meta.mime,
                    text = item.text.takeIf { text }, uri = item.uri.takeIf { !text },
                    state = if (ok) ShelfState.OK else ShelfState.FAILED, atMs = graph.clock.nowMs(),
                ),
            )
        } catch (e: Exception) {
            Log.w(TAG, "cannot record a sent item", e)
        }
    }

    /** The Stage is gone for good: a card that was never sent lets go of what it holds. */
    override fun onCleared() {
        if (_phase.value == SendPhase.Idle) release(_card.value)
    }

    /** Closing descriptors and deleting cache files is I/O: done off the main thread. */
    private fun release(card: Card) {
        val ready = card as? Card.Ready ?: return
        graph.scope.launch { releaseItems(ready.items) }
    }

    private companion object {
        const val TAG = "SeamStage"
    }
}

/** Trusted ∩ [nearby], sorted by shown name then id, with the send's progress on its target. */
internal fun portalsOf(nearby: List<NearbyDevice>, known: List<Peer>, phase: SendPhase): List<Portal> {
    val trusted = known.filter { it.status == PeerStatus.TRUSTED }.mapTo(HashSet()) { it.id }
    return nearby.filter { it.id in trusted }
        .sortedWith(compareBy({ displayName(it.name) }, { it.id }))
        .map { d ->
            val progress = when (phase) {
                is SendPhase.Sending -> phase.progress.takeIf { phase.deviceId == d.id }
                is SendPhase.Done -> 1f.takeIf { phase.deviceId == d.id }
                SendPhase.Idle -> null
            }
            Portal(d, progress)
        }
}

/**
 * The whole card's progress: [doneBytes] of earlier items plus [sentInItem] of the current one
 * (capped at its [itemSize]; a text's request is a little bigger than its text) over [totalBytes].
 */
internal fun sendProgress(doneBytes: Long, sentInItem: Long, itemSize: Long, totalBytes: Long): Float {
    if (totalBytes <= 0) return 1f
    val now = doneBytes + sentInItem.coerceIn(0, itemSize.coerceAtLeast(0))
    return (now.toDouble() / totalBytes).coerceIn(0.0, 1.0).toFloat()
}
