package dev.seamshare.stage

import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.seamshare.core.ItemBody
import dev.seamshare.core.ItemMeta
import dev.seamshare.core.Kind
import dev.seamshare.core.PairResult
import dev.seamshare.core.Peer
import dev.seamshare.core.PeerStatus
import dev.seamshare.core.SendResult
import dev.seamshare.core.Tool
import dev.seamshare.core.sanitizeFileName
import dev.seamshare.data.Direction
import dev.seamshare.data.ShelfItem
import dev.seamshare.data.ShelfState
import dev.seamshare.net.NearbyDevice
import dev.seamshare.ui.displayName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

/** A trusted, nearby phone on the Stage. [progress] is null when idle, 0f..1f while sending to it. */
data class Portal(val device: NearbyDevice, val progress: Float?)

/**
 * Where a send is: none yet, under way to [deviceId], or finished ([Done.rejected]: the trusted
 * phone refused it as not paired, see [noLongerTrusts]).
 */
sealed interface SendPhase {
    object Idle : SendPhase
    data class Sending(val deviceId: String, val progress: Float) : SendPhase
    data class Done(val deviceId: String, val anyFailed: Boolean, val rejected: Boolean = false) : SendPhase
}

/** What became of a Shelf `Send again`: the sheet closes ([Resent]), or it says [message]. */
enum class ShelfEvent(val message: String?) {
    Resent(null),
    FileGone("File no longer available"),

    /** A text's row is gone (deleted meanwhile, or it cannot be read). */
    RowGone("No longer in the Shelf"),
}

/** Pairing with a new phone from the branch view: none, waiting for [device]'s answer, or the outcome. */
sealed interface Pairing {
    object Idle : Pairing
    data class Waiting(val device: NearbyDevice) : Pairing
    data class Said(val message: String) : Pairing
}

/**
 * The Stage's state. Survives rotation; a send runs in [StageDeps.scope], so a send that has
 * started finishes even if the Stage is closed. Call every method on the main thread.
 */
class StageViewModel(private val deps: StageDeps) : ViewModel() {
    private val _card = MutableStateFlow<Card>(Card.None)
    val card: StateFlow<Card> = _card.asStateFlow()

    private val _phase = MutableStateFlow<SendPhase>(SendPhase.Idle)
    val phase: StateFlow<SendPhase> = _phase.asStateFlow()

    private val _preparing = MutableStateFlow(false)

    /** True while a card is being built (documents queried or copied). */
    val preparing: StateFlow<Boolean> = _preparing.asStateFlow()

    /** True until the clipboard was read for this launch, unless a share supplied the card. */
    var clipboardWanted = true

    /** The phone the send under way (or done) goes to, as it was when the send started. */
    private val target = MutableStateFlow<NearbyDevice?>(null)

    /** Trusted ∩ nearby, sorted by shown name then id; the send's target stays while it runs. */
    val portals: StateFlow<List<Portal>> =
        combine(deps.nearby, deps.known, _phase, target, ::portalsOf)
            .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Nearby phones that may be asked to pair; see [strangersOf]. */
    val strangers: StateFlow<List<NearbyDevice>> =
        combine(deps.nearby, deps.known, ::strangersOf)
            .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private val pairingCtl = PairingController(
        deps,
        card = { _card.value },
        mayStart = { _phase.value == SendPhase.Idle && !toolsCtl.running && !_preparing.value },
        stagePresent = { stagePresent },
        send = { ready, device, secret, once -> send(ready, device.id, device, secret, once) },
    )

    /** True while the branch view replaces the portal row. */
    val branchOpen: StateFlow<Boolean> get() = pairingCtl.branchOpen

    val pairing: StateFlow<Pairing> get() = pairingCtl.pairing

    private val toolsCtl = ToolsController(viewModelScope, deps, { _card.value }, ::idleForTools, ::takeToolResult)

    /** What the `Tools` node offers for the card ([availableTools][dev.seamshare.core.availableTools]); none unless the Stage is idle. */
    val tools: StateFlow<List<Tool>> =
        combine(_card, _phase, pairingCtl.pairing, _preparing, toolsCtl.progress) { card, phase, pairing, preparing, running ->
            toolsFor(card, phase == SendPhase.Idle && pairing !is Pairing.Waiting && !preparing && running == null)
        }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** 0f..1f while a tool runs; null when idle. */
    val toolProgress: StateFlow<Float?> get() = toolsCtl.progress

    /** The last tool's or `Save`'s one-line outcome, or null. */
    val toolMessage: StateFlow<String?> get() = toolsCtl.message

    /** Runs [tool] on the card; on success the result replaces the card (see [ToolsController.apply]). */
    fun applyTool(tool: Tool) = toolsCtl.apply(tool)

    /** Stops the tool under way (Back while it runs): the Stage stays, with the card as it was. */
    fun cancelTool() = toolsCtl.cancel()

    /** True from a tool's start until it has wholly ended (wind-down after [cancelTool] included). */
    val toolActive: StateFlow<Boolean> get() = toolsCtl.active

    /** True after [cancelTool] until the tool has wound down: the Stage says `Stopping…`. */
    val toolStopping: StateFlow<Boolean> get() = toolsCtl.stopping

    /** `Save`: only for a tool-result card, each item once; returns whether a save started (see [ToolsController.save]). */
    fun saveCard(): Boolean = toolsCtl.save()

    /** Whether `Save` is offered as enabled: from the save's own state, not from the message shown. */
    val canSave: StateFlow<Boolean> get() = toolsCtl.canSave

    private fun idleForTools(): Boolean = _phase.value == SendPhase.Idle && !pairingCtl.waiting && !_preparing.value

    /** A tool's result becomes the card; what the old card held is released, except the items the result kept. */
    private fun takeToolResult(result: Card.Ready) {
        val old = _card.value as? Card.Ready
        _card.value = result
        val gone = old?.items.orEmpty().filter { o -> result.items.none { it === o } }
        if (gone.isNotEmpty()) releaseLater(gone)
    }

    /**
     * Releases [items] off the main thread, in [StageDeps.scope] (it outlives the Stage); any that
     * a save is still copying are released once it is done ([ToolsController.releasable]).
     */
    private fun releaseLater(items: List<OutItem>) {
        deps.scope.launch { deps.release(toolsCtl.releasable(items)) }
    }

    private val _shelfLoaded = MutableStateFlow(false)

    /** False until the Shelf was first read: the sheet says `Nothing shared yet` only after that. */
    val shelfLoaded: StateFlow<Boolean> = _shelfLoaded.asStateFlow()

    /**
     * The Shelf, newest first, each text only its start ([dev.seamshare.data.ShelfRepository.observe]);
     * read off the main thread (empty if it cannot be read), and only while someone collects it
     * (the open sheet).
     */
    val shelf: StateFlow<List<ShelfItem>> = deps.shelf
        .catch { e -> Log.w(TAG, "cannot read the Shelf: ${e.javaClass.simpleName}"); emit(emptyList()) }
        .flowOn(deps.io)
        // After flowOn, so the sharing (and its stop timer) runs on the main thread, not fused into the IO context.
        .onEach { _shelfLoaded.value = true }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(SHELF_KEEP_MS), emptyList())

    /** Shelf row [rowId]'s whole text (the list has only its start); null if it is gone or cannot be read. */
    suspend fun shelfText(rowId: Long): String? =
        withContext(deps.io) {
            try {
                deps.shelfText(rowId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "cannot read a Shelf text: ${e.javaClass.simpleName}")
                null
            }
        }

    private val _shelfEvent = MutableStateFlow<ShelfEvent?>(null)

    /** The outcome of the last `Send again`, until [shelfEventHandled]. */
    val shelfEvent: StateFlow<ShelfEvent?> = _shelfEvent.asStateFlow()

    fun shelfEventHandled() {
        _shelfEvent.value = null
    }

    /** Counts `Send again` taps: only the latest one's lookup goes on to load a card. */
    private var resendTap = 0
    private var resendJob: Job? = null

    /**
     * `Send again`: [item]'s whole text (read again by row id, as the list has only its start;
     * classified as a clipboard read is) or its document (built as a picked one is) becomes the
     * card, and [shelfEvent] says [ShelfEvent.Resent]. A document is checked first: one that no
     * longer opens says [ShelfEvent.FileGone], and a text whose row is gone says
     * [ShelfEvent.RowGone]; either leaves the card, and any load under way, as they were. Taps
     * apply in order: a later tap wins over an earlier one still being looked up. Ignored while
     * the card is fixed (a send, a pairing wait, a tool).
     */
    fun resend(item: ShelfItem) {
        if (cardFixed()) return
        val tap = ++resendTap
        val textual = item.kind == Kind.TEXT || item.kind == Kind.LINK
        val rowId = item.rowId
        val uri = item.uri
        resendJob?.cancel() // an earlier tap still being looked up stops here
        resendJob = viewModelScope.launch(unexpected) {
            val text = if (textual) shelfText(rowId) else null
            if (tap != resendTap) return@launch // a later tap came: it wins
            if (textual && text == null) {
                _shelfEvent.value = ShelfEvent.RowGone
                return@launch
            }
            if (!textual && (uri == null || !opens(uri))) {
                if (tap == resendTap) _shelfEvent.value = ShelfEvent.FileGone
                return@launch
            }
            if (tap != resendTap || cardFixed()) return@launch
            load(
                accept = { card ->
                    val ready = card is Card.Ready
                    if (ready) clipboardWanted = false // chosen: the clipboard read on focus must not replace it
                    if (ready || !textual) _shelfEvent.value = if (ready) ShelfEvent.Resent else ShelfEvent.FileGone
                    ready
                },
            ) { if (textual) cardForText(text) else deps.cardFromUri(uri!!) }
        }
    }

    private suspend fun opens(uri: String): Boolean =
        withContext(deps.io) {
            try {
                deps.uriOpens(uri)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false
            }
        }

    /** Removes the Shelf row [rowId]; the file it names stays. */
    fun deleteFromShelf(rowId: Long) {
        deps.scope.launch(deps.io) {
            try {
                deps.deleteShelfRow(rowId)
            } catch (e: Exception) {
                Log.w(TAG, "cannot delete a Shelf row: ${e.javaClass.simpleName}")
            }
        }
    }

    /** Now, by the app's clock: the Shelf's relative times. */
    fun nowMs(): Long = deps.nowMs()

    /**
     * A load or `Send again` that failed in a way nothing else handles (a RuntimeException or an
     * Error from building a card): the Stage says [SOMETHING_WRONG] instead of crashing.
     */
    private val unexpected = CoroutineExceptionHandler { _, e ->
        Log.w(TAG, "a card could not be made: ${e.javaClass.simpleName}")
        onMain { pairingCtl.say(SOMETHING_WRONG) }
    }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    /** Counts [load] calls: only the newest one's card is shown. */
    private var generation = 0
    private var loadJob: Job? = null

    private val main = Handler(Looper.getMainLooper())

    /**
     * A launch (a share, the orb) may replace the card: not once a send has started, nor while a
     * pairing attempt waits for its answer (the card the user confirmed it for stays), nor while
     * a tool runs.
     */
    fun acceptsLaunch(): Boolean = !cardFixed()

    private fun cardFixed(): Boolean = _phase.value != SendPhase.Idle || pairingCtl.waiting || toolsCtl.running

    private val _shelfWanted = MutableStateFlow(false)

    /**
     * A refused launch asked for the Shelf: open it once the Stage is idle, then
     * [shelfRequestHandled]. Forgotten when the Stage is left and when a later launch is accepted.
     */
    val shelfWanted: StateFlow<Boolean> = _shelfWanted.asStateFlow()

    fun shelfRequestHandled() {
        _shelfWanted.value = false
    }

    /** A launch was accepted ([acceptsLaunch]): it says itself whether it wants the Shelf. */
    fun launchAccepted() {
        _shelfWanted.value = false
    }

    /**
     * A launch was turned down ([acceptsLaunch] false). While a pairing attempt waits or a tool
     * runs the Stage says [BUSY] and remembers a Shelf request ([openShelf]) for when it is idle;
     * a send under way says nothing (the Stage closes when it ends).
     */
    fun launchRefused(openShelf: Boolean) {
        if (_phase.value != SendPhase.Idle) return
        pairingCtl.say(BUSY)
        if (openShelf) _shelfWanted.value = true
    }

    /**
     * A one-line notice for the Stage itself: a pairing outcome (when the branch view is closed)
     * or [BUSY]; until [noticeShown].
     */
    val notice: StateFlow<String?> get() = pairingCtl.notice

    fun noticeShown() = pairingCtl.noticeShown()

    /** Nothing was asked of this view model yet: a Stage restored after process death starts over. */
    fun isUntouched(): Boolean =
        _card.value == Card.None && !_preparing.value && _phase.value == SendPhase.Idle && clipboardWanted

    /** False once the Stage was left (stopped for good, or this view model cleared). Main thread. */
    private var stagePresent = true

    /**
     * Opens or closes the branch view; the last outcome is forgotten either way. While an attempt
     * waits for an answer the view stays open (and its ends disabled) until the answer comes.
     */
    fun showBranch(open: Boolean) = pairingCtl.showBranch(open)

    /** The Stage came back to the screen ([present]) or was left: an answer arriving meanwhile sends nothing. */
    fun setStagePresent(present: Boolean) {
        stagePresent = present
        if (!present) {
            toolsCtl.cancel() // a tool stops when the Stage is left; the card stays
            _shelfWanted.value = false // a Shelf asked for while busy is not opened on a later return
            // A send that ended (its Stage left before it could close) leaves nothing to come back to.
            if (_phase.value is SendPhase.Done) sendSettled()
        }
        if (present) pairingCtl.stageBack()
    }

    /**
     * Asks [device] to pair, then on `Allowed` sends the card the user confirmed it for (the card
     * now) with the returned secret, storing the peer first when the answer is `Always trust`. One
     * attempt at a time; none while a send runs; while it waits, no launch replaces the card. Once
     * started it runs to its result in [StageDeps.scope], like a send: leaving the Stage does not
     * cancel it, so both phones agree. The card is sent only if it is still that card and the
     * Stage is on screen; otherwise nothing is sent (an `Always trust` answer is still stored, a
     * "just this once" secret is dropped) and it says `Paired with <name>` or `Allowed once`. An
     * outcome reached while the Stage was away is shown once when it returns, with the branch view
     * closed. A store that fails says `Couldn't save <name>` and sends nothing. [pairing] follows
     * it; [onDone] gets the result on the main thread (an answer for another id counts as `Refused`).
     * Not while a tool runs or a card is being prepared. See [PairingController].
     */
    fun shareWithNew(device: NearbyDevice, onDone: (PairResult) -> Unit = {}) = pairingCtl.shareWithNew(device, onDone)

    /** Replaces the card; ignored once a send has started or while a tool runs. Releases what the old card held. */
    fun setCard(card: Card) {
        if (_phase.value != SendPhase.Idle || toolsCtl.running) {
            release(card)
            return
        }
        (_card.value as? Card.Ready)?.takeIf { it !== card }?.let(::release)
        _card.value = card
        toolsCtl.cardReplaced()
    }

    /**
     * Builds a card off the main thread and shows it. A newer [load] cancels this one (a copy
     * under way stops), and a card that arrives after a newer load, after a send started, or
     * after the Stage is gone is released instead of shown. [accept] (main thread) may still turn
     * down the newest card, which is then released and the card left as it was.
     */
    fun load(accept: (Card) -> Boolean = { true }, build: () -> Card) {
        val gen = ++generation
        loadJob?.cancel()
        _preparing.value = true
        loadJob = viewModelScope.launch(unexpected) {
            var built: Card? = null
            var taken = false
            // A cancelled load interrupts the thread, which stops a copy between chunks, and closes
            // what the copy reads, which wakes a read blocked on a pipe or a stalled provider.
            val closer = StreamCloser()
            // Started atomically: a cancellation that comes before the watcher was dispatched still
            // runs its body, and so its `finally`, so a blocked read is always woken.
            @OptIn(DelicateCoroutinesApi::class)
            val watcher = launch(deps.io, start = CoroutineStart.ATOMIC) {
                try {
                    awaitCancellation()
                } finally {
                    closer.cancel()
                }
            }
            try {
                try {
                    runInterruptible(deps.io) { built = closer.use(build) }
                } finally {
                    watcher.cancel()
                }
                if (gen == generation && !cardFixed() && accept(built!!)) {
                    setCard(built!!)
                    taken = true
                }
            } finally {
                if (gen == generation) _preparing.value = false
                if (!taken) release(built ?: Card.None)
            }
        }
    }

    /**
     * Builds a card from a share ([load]). A share that is refused outright ([REFUSED_SHARE])
     * does not replace a card already on the Stage: that is kept and the refusal is said.
     */
    fun loadShare(build: () -> Card) = load(accept = ::acceptShare, build = build)

    private fun acceptShare(card: Card): Boolean {
        if (card == Card.Unreadable(REFUSED_SHARE) && _card.value is Card.Ready) {
            pairingCtl.say(REFUSED_SHARE)
            return false
        }
        return true
    }

    /**
     * Sends the card's items to [deviceId] one after another and adds one SENT Shelf row per item
     * (OK or FAILED). [phase] follows it: progress while sending, then [SendPhase.Done]. Does
     * nothing without a card or when a send already started.
     */
    fun sendTo(deviceId: String) {
        if (toolsCtl.running) return
        val ready = _card.value as? Card.Ready ?: return
        val device = portals.value.firstOrNull { it.device.id == deviceId }?.device
        send(ready, deviceId, device, secret = null, once = false)
    }

    /**
     * Sends [ready] to [deviceId]: to [device] as known now (null: looked up again) with [secret]
     * (null: the trusted secret, looked up again). [once]: [secret] is a "just this once" grant,
     * which covers the whole card only if every item but the last says more follows.
     */
    private fun send(ready: Card.Ready, deviceId: String, device: NearbyDevice?, secret: ByteArray?, once: Boolean) {
        if (_phase.value != SendPhase.Idle) return
        _phase.value = SendPhase.Sending(deviceId, 0f)
        target.value = device
        deps.scope.launch {
            // First, before anything that can wait: open every shared document while the Stage's
            // read grants still hold (they end with the Stage's task, e.g. after Back).
            val openable = ready.items.map(::prepare)
            val rows = Rows(deviceId, device?.name ?: "", ready.items)
            var outcome = Delivery(anyFailed = true, rejectedBy = null)
            try {
                outcome = deliver(deviceId, device, secret, once, ready.items, openable, rows)
            } catch (e: Exception) { // CancellationException included: the rows are still written
                Log.w(TAG, "the send failed: ${e.javaClass.simpleName}")
            } finally {
                withContext(NonCancellable) { rows.failTheRest() }
                deps.release(toolsCtl.releasable(ready.items)) // a save still copying a result keeps its files until done
                val ended = outcome
                main.post { sendEnded(SendPhase.Done(deviceId, ended.anyFailed, rejected = ended.rejectedBy != null), ended.rejectedBy) }
            }
        }
    }

    /**
     * Main thread: the send ended as [done]; [rejectedBy] names a trusted phone that refused it as
     * not paired, which is said (held for the Stage's return if it is away). With the Stage on
     * screen [phase] becomes [done] (the Stage closes); with the Stage away it goes straight back
     * to idle, as the Stage cannot close itself (the Shelf rows stay).
     */
    private fun sendEnded(done: SendPhase.Done, rejectedBy: String?) {
        rejectedBy?.let { pairingCtl.sayOrHold(noLongerTrusts(it), stagePresent) }
        if (stagePresent) _phase.value = done else sendSettled()
    }

    /** A finished send is forgotten: the Stage is idle with no card (the sent card's items were released). */
    private fun sendSettled() {
        _phase.value = SendPhase.Idle
        target.value = null
        _card.value = Card.None
        toolsCtl.cardReplaced()
    }

    private fun prepare(item: OutItem): Boolean {
        val source = (item.body as? ItemBody.Stream)?.open as? UriSource ?: return true
        return try {
            source.prepare()
            true
        } catch (e: Exception) { // the message may name the document: only the type is logged
            Log.w(TAG, "cannot open a document to send: ${e.javaClass.simpleName}")
            false
        }
    }

    /** One SENT Shelf row per item, in order; [failTheRest] writes FAILED rows for those not yet written. */
    private inner class Rows(val peerId: String, var peerName: String, val items: List<OutItem>) {
        private var written = 0

        suspend fun next(ok: Boolean) {
            record(peerId, peerName, items[written++], ok)
        }

        suspend fun failTheRest() {
            while (written < items.size) next(ok = false)
        }
    }

    /** What became of a send: any item failed; [rejectedBy]: the trusted phone (its name) that refused it as not paired. */
    private class Delivery(val anyFailed: Boolean, val rejectedBy: String?)

    /** Runs on [StageDeps.scope]. */
    private suspend fun deliver(
        deviceId: String,
        pinned: NearbyDevice?,
        given: ByteArray?,
        once: Boolean,
        items: List<OutItem>,
        openable: List<Boolean>,
        rows: Rows,
    ): Delivery {
        val device = pinned ?: deps.nearbyNow().firstOrNull { it.id == deviceId }
        val peer = if (given == null) deps.peer(deviceId) else null
        val secret = given ?: peer?.takeIf { it.status == PeerStatus.TRUSTED }?.secret
        rows.peerName = device?.name ?: peer?.name ?: ""
        if (device == null || secret == null) return Delivery(anyFailed = true, rejectedBy = null) // gone or no longer trusted: all FAILED
        var rejected = false
        val total = items.sumOf { it.meta.size }
        var done = 0L
        var shown = -1
        var anyFailed = false
        val lastSent = openable.lastIndexOf(true) // items that cannot be opened are never sent
        items.forEachIndexed { i, item ->
            val result = if (!openable[i]) SendResult.FAILED else {
                deps.send(device.endpoint, secret, wireMeta(item.meta, i, lastSent, once), item.body) { sent, _ ->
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
            if (result == SendResult.REJECTED) rejected = true
            rows.next(ok)
        }
        // Refused with the secret both phones stored: the other phone forgot (or blocked) this one.
        return Delivery(anyFailed, rejectedBy = rows.peerName.takeIf { rejected && given == null })
    }

    private suspend fun record(peerId: String, peerName: String, item: OutItem, ok: Boolean) {
        val text = item.meta.kind == Kind.TEXT || item.meta.kind == Kind.LINK
        try {
            deps.record(
                ShelfItem(
                    rowId = 0, direction = Direction.SENT, peerId = peerId, peerName = peerName, kind = item.meta.kind,
                    name = sanitizeFileName(item.meta.name), size = item.meta.size, mime = item.meta.mime,
                    text = item.text.takeIf { text }, uri = item.uri.takeIf { !text },
                    state = if (ok) ShelfState.OK else ShelfState.FAILED, atMs = deps.nowMs(),
                ),
            )
        } catch (e: Exception) {
            Log.w(TAG, "cannot record a sent item", e)
        }
    }

    /** The Stage is gone for good: a card that was never sent lets go of what it holds. */
    override fun onCleared() {
        stagePresent = false // a pairing attempt still running stores an `Always trust` answer, nothing more
        if (_phase.value == SendPhase.Idle) release(_card.value)
    }

    /** Closing descriptors and deleting cache files is I/O: done off the main thread. */
    private fun release(card: Card) {
        val ready = card as? Card.Ready ?: return
        releaseLater(ready.items)
    }

    private companion object {
        const val TAG = "SeamStage"

        /** How long the Shelf is still read after its sheet closed (a rotation re-subscribes). */
        const val SHELF_KEEP_MS = 5_000L
    }
}

/** Said when building a card or running a tool failed in a way nothing else explains. */
const val SOMETHING_WRONG = "Something went wrong"

/** Said when a trusted phone refused a send as not paired (it forgot or blocked this one). */
fun noLongerTrusts(name: String): String = "${displayName(name)} no longer trusts this phone — pair again"

/** Said when a launch is turned down while a pairing attempt waits or a tool runs. */
const val BUSY = "Busy — try again in a moment"

/**
 * Trusted ∩ [nearby], sorted by shown name (ignoring case) then id, with the send's progress on
 * its target. While a send runs or has just finished, its [target] stays even if discovery
 * dropped it, so its ring and red flash stay on screen.
 */
internal fun portalsOf(nearby: List<NearbyDevice>, known: List<Peer>, phase: SendPhase, target: NearbyDevice?): List<Portal> {
    val trusted = known.filter { it.status == PeerStatus.TRUSTED }.mapTo(HashSet()) { it.id }
    val sendingTo = when (phase) {
        is SendPhase.Sending -> phase.deviceId
        is SendPhase.Done -> phase.deviceId
        SendPhase.Idle -> null
    }
    val shown = nearby.filter { it.id in trusted }.toMutableList()
    if (target != null && target.id == sendingTo && shown.none { it.id == target.id }) shown += target
    return shown
        .sortedWith(compareBy<NearbyDevice, String>(String.CASE_INSENSITIVE_ORDER) { displayName(it.name) }.thenBy { it.id })
        .map { d -> Portal(d, if (d.id == sendingTo) (phase as? SendPhase.Sending)?.progress ?: 1f else null) }
}

/**
 * The meta sent for item [index] of a card whose last item to be sent is [lastSent]: under a
 * "just this once" grant ([once]) every item sent before that one says more follows, so the one
 * grant covers the whole card, and the last one sent settles it.
 */
internal fun wireMeta(meta: ItemMeta, index: Int, lastSent: Int, once: Boolean): ItemMeta =
    meta.copy(more = once && index < lastSent)

/**
 * The whole card's progress: [doneBytes] of earlier items plus [sentInItem] of the current one
 * (capped at its [itemSize]; a text's request is a little bigger than its text) over [totalBytes].
 */
internal fun sendProgress(doneBytes: Long, sentInItem: Long, itemSize: Long, totalBytes: Long): Float {
    if (totalBytes <= 0) return 1f
    val now = doneBytes + sentInItem.coerceIn(0, itemSize.coerceAtLeast(0))
    return (now.toDouble() / totalBytes).coerceIn(0.0, 1.0).toFloat()
}
