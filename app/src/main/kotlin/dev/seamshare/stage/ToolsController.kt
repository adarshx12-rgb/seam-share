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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger

/** `Saved`: a tool result was saved to the phone's storage. */
const val SAVED = "Saved"

/** `Couldn't save`. */
const val COULDNT_SAVE = "Couldn't save"

/**
 * The Stage's tools, owned by [StageViewModel]: runs a tool on the card, says how it went, saves
 * a result. Call every method on the main thread; [scope] is the view model's (a tool stops when
 * the Stage is gone), and [StageDeps.io] runs the saves.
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

    /** The result card being saved or already saved: `Save` works once per result. */
    private var savedOrSaving: Card.Ready? = null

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
        job = scope.launch {
            var out: List<OutItem>? = null
            var taken = false
            try {
                out = deps.runTool(tool, ready.items) { p -> report(run, p) }
                if (card() !== ready) return@launch // cannot happen while it runs; released below
                when (val outcome = toolOutcome(tool, ready.items, out)) {
                    ToolOutcome.Unchanged -> _message.value = ALREADY_SMALL
                    is ToolOutcome.Replaced -> {
                        take(Card.Ready(out, outcome.label, outcome.thumbnail, result = ToolResult(outcome.caption)))
                        taken = true
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "a tool failed: ${e.javaClass.simpleName}")
                _message.value = failureText(tool, e)
            } finally {
                if (run == runs.get()) _progress.value = null
                // Results nobody took (cancelled at the last moment): their files go.
                if (!taken) out?.filter { o -> ready.items.none { it === o } }?.let { scope.launch(deps.io) { releaseItems(it) } }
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
        job?.cancel()
    }

    /** The card was replaced: the last message was about another card. */
    fun cardReplaced() {
        _message.value = null
    }

    /**
     * Copies each item of a tool-result card into its SeamShare folder (off the main thread), once
     * per result; then says `Saved` or `Couldn't save`. Nothing for any other card, nor while a
     * tool runs or the Stage is busy.
     */
    fun save() {
        val ready = card() as? Card.Ready ?: return
        if (ready.result == null || savedOrSaving === ready || running || !idle()) return
        savedOrSaving = ready
        scope.launch {
            val ok = withContext(deps.io) {
                try {
                    ready.items.forEach(deps::saveToDevice)
                    true
                } catch (e: Exception) { // only the type: a message may name the file
                    Log.w(TAG, "cannot save a result: ${e.javaClass.simpleName}")
                    false
                }
            }
            if (!ok && savedOrSaving === ready) savedOrSaving = null // it may be tried again
            if (card() === ready) _message.value = if (ok) SAVED else COULDNT_SAVE
        }
    }

    private companion object {
        const val TAG = "SeamTools"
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
