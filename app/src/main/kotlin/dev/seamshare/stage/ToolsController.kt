package dev.seamshare.stage

import android.net.Uri
import android.util.Log
import dev.seamshare.core.Kind
import dev.seamshare.core.Tool
import dev.seamshare.core.availableTools
import dev.seamshare.core.sanitizeFileName
import dev.seamshare.overlay.humanSize
import dev.seamshare.tools.ALREADY_SMALL
import dev.seamshare.tools.failureText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicInteger

/** `Saved`: a tool result was saved to the phone's storage. */
const val SAVED = "Saved"

/** `Couldn't save`. */
const val COULDNT_SAVE = "Couldn't save"

/**
 * The Stage's tools, owned by [StageViewModel]: runs a tool on the card, says how it went, saves
 * a result. Call every method on the main thread (except [releasable]); [scope] is the view
 * model's (a tool stops when the Stage is gone; it runs on Main.immediate), and [StageDeps.io]
 * runs the saves.
 *
 * [card] is the card now; [idle] says the Stage takes a tool (nothing sending, no pairing
 * attempt waiting, no card being prepared); [take] puts a result card on the Stage and releases
 * what the old card held, except the items the result kept.
 */
internal class ToolsController(
    private val scope: CoroutineScope,
    private val deps: StageDeps,
    private val card: () -> Card,
    private val idle: () -> Boolean,
    private val take: (result: Card.Ready) -> Unit,
) {
    private val _progress = MutableStateFlow<Float?>(null)

    /** 0f..1f while a tool runs, never going down; null when none does. */
    val progress: StateFlow<Float?> = _progress.asStateFlow()

    private val _message = MutableStateFlow<String?>(null)

    /** The last tool's or save's one-line outcome, until the card changes or another tool starts. */
    val message: StateFlow<String?> = _message.asStateFlow()

    private var job: Job? = null

    /** Counts runs: a late progress report from an earlier run is dropped. */
    private val runs = AtomicInteger()

    /** True while a tool runs: the Stage then takes nothing else. */
    val running: Boolean get() = job?.isActive == true

    private val _active = MutableStateFlow(false)

    /**
     * True from a tool's start until its job has completely ended, winding down after [cancel]
     * included: Back stops it while this is true (a second Back during the wind-down is not
     * swallowed by anything else).
     */
    val active: StateFlow<Boolean> = _active.asStateFlow()

    private val _stopping = MutableStateFlow(false)

    /** True after [cancel] until the tool has wound down: the Stage says `Stopping…`. */
    val stopping: StateFlow<Boolean> = _stopping.asStateFlow()

    /** An error no tool path turned into its failure text: said, never a crash. */
    private val unexpected = CoroutineExceptionHandler { _, e ->
        Log.w(TAG, "a tool ended unexpectedly: ${e.javaClass.simpleName}")
        _message.value = SOMETHING_WRONG
    }

    /**
     * Runs [tool] on the card, if the Stage is idle, no tool runs and [tool] applies. On success the
     * result becomes the card ([take]); if nothing changed the card stays and it says `Already
     * small`; on failure the card stays and it says why ([failureText]). Cancelled by [cancel].
     */
    fun apply(tool: Tool) {
        val ready = card() as? Card.Ready ?: return
        if (running || !idle() || tool !in availableTools(ready.items.map { it.meta })) return
        _message.value = null
        _progress.value = 0f
        val run = runs.incrementAndGet()
        _active.value = true
        _stopping.value = false
        val started = scope.launch(unexpected) {
            var out: List<OutItem>? = null
            var taken = false
            try {
                // The runner hands its result over cancellation-safely (it deletes what it made if
                // the cancellation lands as it returns); from here to `take` nothing suspends.
                out = deps.runTool(tool, ready.items) { p -> report(run, p) }
                if (card() !== ready) return@launch // cannot happen while it runs; released below
                when (val outcome = toolOutcome(tool, ready.items, out)) {
                    ToolOutcome.Unchanged -> _message.value = ALREADY_SMALL
                    is ToolOutcome.Replaced -> {
                        take(Card.Ready(out, outcome.label, outcome.thumbnail, result = ToolResult(outcome.caption)))
                        taken = true
                        refreshSave()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "a tool failed: ${e.javaClass.simpleName}")
                _message.value = failureText(tool, e)
            } catch (e: StackOverflowError) { // from any tool path, not only PdfBox's
                Log.w(TAG, "a tool failed: ${e.javaClass.simpleName}")
                _message.value = failureText(tool, e)
            } catch (e: OutOfMemoryError) {
                Log.w(TAG, "a tool failed: ${e.javaClass.simpleName}")
                _message.value = failureText(tool, e)
            } finally {
                if (run == runs.get()) _progress.value = null
                // Results nobody took: their files go, here and now (this scope may be cancelled already).
                val orphans = if (taken) emptyList() else out?.filter { o -> ready.items.none { it === o } }.orEmpty()
                if (orphans.isNotEmpty()) withContext(NonCancellable + deps.io) { deps.release(orphans) }
            }
        }
        job = started
        // Registered after `job` is set: a run that already ended clears its state at once.
        started.invokeOnCompletion {
            if (job === started) {
                _active.value = false
                _stopping.value = false
            }
        }
    }

    private fun report(run: Int, p: Float) {
        if (p.isNaN()) return
        val v = p.coerceIn(0f, 1f)
        // From any thread: never down, and never once this run has ended (null).
        _progress.update { now -> if (now == null || run != runs.get()) now else maxOf(now, v) }
    }

    /** Stops a tool under way; the card stays as it was. */
    fun cancel() {
        val j = job ?: return
        if (j.isActive) _stopping.value = true
        j.cancel()
    }

    /** The card was replaced: the last message was about another card. */
    fun cardReplaced() {
        _message.value = null
        refreshSave()
    }

    // --- Save ---

    private val _canSave = MutableStateFlow(false)

    /** Whether `Save` would save something: a tool-result card with items not yet saved, and no save under way. */
    val canSave: StateFlow<Boolean> = _canSave.asStateFlow()

    /** The result card [saved] is about; main thread. */
    private var savedFor: Card.Ready? = null

    /** Items of [savedFor] already saved (by identity); main thread. */
    private val saved: MutableSet<OutItem> = Collections.newSetFromMap(IdentityHashMap())

    private var saving = false

    /** Items a save is copying: releasing them waits until the copy is done. */
    private val hold = SaveHold()

    private fun refreshSave() {
        val ready = card() as? Card.Ready
        _canSave.value = ready?.result != null && !saving && !(savedFor === ready && saved.containsAll(ready.items))
    }

    /**
     * Copies each item of a tool-result card not yet saved into its SeamShare folder (off the main
     * thread); then says `Saved` or `Couldn't save`, and after a failure a retry saves only the
     * items not yet saved. Returns whether a save started: never for any other card, nor while a
     * save, a tool or a send is under way or starting (the Stage must be idle). While it copies,
     * the items are not released ([releasable]), whatever becomes of the card.
     */
    fun save(): Boolean {
        val ready = card() as? Card.Ready ?: return false
        if (ready.result == null || saving || running || !idle()) return false
        if (savedFor !== ready) {
            savedFor = ready
            saved.clear()
        }
        val todo = ready.items.filter { it !in saved }
        if (todo.isEmpty()) return false
        saving = true
        refreshSave()
        // The scope runs on the main thread at once (Main.immediate): the hold starts before this returns.
        scope.launch {
            hold.start(todo)
            val done: MutableList<OutItem> = Collections.synchronizedList(ArrayList())
            var ok = false
            try {
                ok = withContext(deps.io) {
                    try {
                        for (item in todo) {
                            deps.saveToDevice(item)
                            done += item
                        }
                        true
                    } catch (e: Exception) { // only the type: a message may name the file
                        Log.w(TAG, "cannot save a result: ${e.javaClass.simpleName}")
                        false
                    }
                }
            } finally {
                // The copy is over (withContext waits for it even when cancelled): what waited is released.
                val waited = hold.end()
                if (waited.isNotEmpty()) withContext(NonCancellable + deps.io) { deps.release(waited) }
                saving = false
                if (savedFor === ready) synchronized(done) { saved += done }
                refreshSave()
            }
            if (card() === ready) _message.value = if (ok) SAVED else COULDNT_SAVE
        }
        return true
    }

    /**
     * Of [items] to be released, those that may go now; any a save is copying are released when
     * it is done. Thread-safe.
     */
    fun releasable(items: List<OutItem>): List<OutItem> = hold.releasable(items)

    private companion object {
        const val TAG = "SeamTools"
    }
}

/**
 * The items a save is copying ([start] to [end]): a release asked for meanwhile waits for the
 * copy to be done. One save at a time. Thread-safe.
 */
internal class SaveHold {
    private val copying: MutableSet<OutItem> = Collections.newSetFromMap(IdentityHashMap())
    private val waiting = ArrayList<OutItem>()

    @Synchronized
    fun start(items: List<OutItem>) {
        copying += items
    }

    /** Of [items], those that may be released now; the others are handed back by [end]. */
    @Synchronized
    fun releasable(items: List<OutItem>): List<OutItem> {
        val (held, free) = items.partition { it in copying }
        waiting += held
        return free
    }

    /** The copy is done: the items whose release waited for it. */
    @Synchronized
    fun end(): List<OutItem> {
        copying.clear()
        return waiting.toList().also { waiting.clear() }
    }
}

/** What a tool's run comes to for the card. */
internal sealed interface ToolOutcome {
    /** Nothing changed (no output was smaller): the card stays, `Already small`. */
    object Unchanged : ToolOutcome

    /** The card becomes the result, labelled [label], with [caption] under it. */
    data class Replaced(val label: String, val caption: String, val thumbnail: Uri?) : ToolOutcome
}

/**
 * [tool] turned [inputs] into [outputs] (an input kept as it is appears itself among them). The
 * label is the one result's name or `N files`; the caption `<before> → <after>` in
 * human-readable units, plus ` · pages are now images` after `Shrink PDF`.
 */
internal fun toolOutcome(tool: Tool, inputs: List<OutItem>, outputs: List<OutItem>): ToolOutcome {
    if (outputs.size == inputs.size && outputs.indices.all { outputs[it] === inputs[it] }) return ToolOutcome.Unchanged
    val before = inputs.sumOf { it.meta.size }
    val after = outputs.sumOf { it.meta.size }
    val tail = if (tool == Tool.SHRINK_PDF) " · pages are now images" else ""
    val one = outputs.singleOrNull()
    val label = one?.let { sanitizeFileName(it.meta.name) } ?: "${outputs.size} files"
    val thumbnail = one?.takeIf { it.meta.kind == Kind.IMAGE }?.uri?.let(Uri::parse)
    return ToolOutcome.Replaced(label, "${humanSize(before)} → ${humanSize(after)}$tail", thumbnail)
}

/** The tools the `Tools` node offers for [card]: none unless the Stage is [idle] and the card is ready. */
internal fun toolsFor(card: Card, idle: Boolean): List<Tool> =
    if (idle && card is Card.Ready) availableTools(card.items.map { it.meta }) else emptyList()
