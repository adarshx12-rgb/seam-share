package dev.seamshare.stage

import android.os.Handler
import android.os.Looper
import android.util.Log
import dev.seamshare.core.PairResult
import dev.seamshare.net.NearbyDevice
import dev.seamshare.ui.displayName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Pairing with a new phone from the branch view, for [StageViewModel] (which exposes it as its
 * own members). [card] is the card now; [mayStart] says whether an attempt may start (no send,
 * no tool, no card being prepared); [stagePresent] whether the Stage is on screen; [send] sends a
 * card with a pairing's secret. Call every method on the main thread.
 */
internal class PairingController(
    private val deps: StageDeps,
    private val card: () -> Card,
    private val mayStart: () -> Boolean,
    private val stagePresent: () -> Boolean,
    private val send: (ready: Card.Ready, device: NearbyDevice, secret: ByteArray, once: Boolean) -> Unit,
) {
    private val _branchOpen = MutableStateFlow(false)
    val branchOpen: StateFlow<Boolean> = _branchOpen.asStateFlow()

    private val _pairing = MutableStateFlow<Pairing>(Pairing.Idle)
    val pairing: StateFlow<Pairing> = _pairing.asStateFlow()
    private var pairJob: Job? = null

    /** True while an attempt waits for its answer. */
    val waiting: Boolean get() = _pairing.value is Pairing.Waiting

    private val _notice = MutableStateFlow<String?>(null)
    val notice: StateFlow<String?> = _notice.asStateFlow()

    /** The outcome of an attempt that ended while the Stage was away: shown when it comes back. */
    private var heldNotice: String? = null

    private val main = Handler(Looper.getMainLooper())

    fun noticeShown() {
        _notice.value = null
    }

    /** Shows [message] once on the Stage, as a pairing outcome is. */
    fun say(message: String) {
        _notice.value = message
    }

    /** Shows [message] once on the Stage now if it is [present], else when it comes back. */
    fun sayOrHold(message: String, present: Boolean) {
        if (present) _notice.value = message else heldNotice = message
    }

    /** The Stage came back to the screen: an outcome held meanwhile is shown. */
    fun stageBack() {
        heldNotice?.let { _notice.value = it; heldNotice = null }
    }

    /** See [StageViewModel.showBranch]. */
    fun showBranch(open: Boolean) {
        if (!open && _pairing.value is Pairing.Waiting) return
        _branchOpen.value = open
        if (_pairing.value is Pairing.Said) _pairing.value = Pairing.Idle
    }

    /** See [StageViewModel.shareWithNew]. */
    fun shareWithNew(device: NearbyDevice, onDone: (PairResult) -> Unit) {
        if (pairJob?.isActive == true || !mayStart()) return
        val confirmed = card() as? Card.Ready
        _pairing.value = Pairing.Waiting(device)
        pairJob = deps.scope.launch {
            var result: PairResult = PairResult.Unreachable
            var stored = true
            try {
                // The id check first: an answer for someone else is never stored.
                result = checkedPairResult(pairOrUnreachable(device), device.id)
                val allowed = result as? PairResult.Allowed
                if (allowed != null && allowed.always) stored = storeTrusted(allowed)
            } finally {
                val r = result
                val ok = stored
                main.post { finishPairing(device, r, ok, confirmed, onDone) }
            }
        }
    }

    /**
     * Main thread: the attempt with [device], confirmed for [confirmed], ended with [result];
     * [stored] is false if `Always trust` could not be saved.
     */
    private fun finishPairing(device: NearbyDevice, result: PairResult, stored: Boolean, confirmed: Card.Ready?, onDone: (PairResult) -> Unit) {
        if (_pairing.value == Pairing.Waiting(device)) _pairing.value = Pairing.Idle
        val allowed = (result as? PairResult.Allowed)?.takeIf { stored }
        val present = stagePresent()
        val current = card() as? Card.Ready
        // Only the very card the user said `Share` for, and only while the Stage is on screen.
        val toSend = current?.takeIf { allowed != null && present && it === confirmed }
        val name = displayName(device.name)
        val message = when {
            !stored -> "Couldn't save $name"
            allowed != null && toSend == null -> if (allowed.always) "Paired with $name" else "Allowed once"
            else -> pairMessage(result, device.name, cardReady = current != null)
        }
        if (!present) {
            _branchOpen.value = false // the Stage comes back to its portals, and says what happened once
            heldNotice = message
        } else {
            if (allowed?.always == true) _branchOpen.value = false // the new portal shows (the send)
            message?.let {
                _pairing.value = Pairing.Said(it)
                if (!_branchOpen.value) _notice.value = it // no branch view to say it in
            }
        }
        if (toSend != null && allowed != null) send(toSend, device, allowed.secret, !allowed.always)
        onDone(result)
    }

    private suspend fun pairOrUnreachable(device: NearbyDevice): PairResult =
        try {
            deps.pair(device.endpoint)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) { // no client could be had
            Log.w(TAG, "cannot pair: ${e.javaClass.simpleName}")
            PairResult.Unreachable
        }

    /**
     * Stores an `Always trust` answer, whole or not at all: it cannot be cancelled half-way. False
     * if storing failed.
     */
    private suspend fun storeTrusted(allowed: PairResult.Allowed): Boolean =
        withContext(NonCancellable + deps.io) {
            try {
                deps.trust(allowed.peer.id, allowed.peer.name, allowed.secret)
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "cannot store a trusted phone: ${e.javaClass.simpleName}")
                false
            }
        }

    private companion object {
        const val TAG = "SeamStage"
    }
}
