package dev.seamshare.stage

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.seamshare.data.ShelfItem
import dev.seamshare.inbox.openIntentFor
import dev.seamshare.overlay.COPIED
import dev.seamshare.overlay.NO_APP
import dev.seamshare.ui.Holo
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.ZoneId
import java.util.Locale

/** How often the relative times are brought up to date while the sheet is open. */
private const val TICK_MS = 30_000L

private const val CLIP_LABEL = "SeamShare"

/** Said when the clipboard refused a copy, or the text is gone. */
internal const val COULDNT_COPY = "Couldn't copy"
private const val TAG = "SeamStage"

/**
 * The Shelf: the last items sent and received ([items], newest first) in a sheet over the Stage.
 * A tap copies a text or link (its whole text, from [fullText]: the list has only its start; a
 * web link can then be opened) or opens a file; a long press (or an accessibility action) offers
 * `Send again` ([onResend]) and `Delete` ([onDelete], the row only). [event] is the outcome of a
 * `Send again`: `Resent` slides the sheet away, anything else is said here; [onEventShown] takes
 * it. Times are relative to [nowMs]. Nothing from a row is logged.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ShelfSheet(
    items: List<ShelfItem>,
    loaded: Boolean,
    event: ShelfEvent?,
    onEventShown: () -> Unit,
    nowMs: () -> Long,
    onResend: (ShelfItem) -> Unit,
    onDelete: (Long) -> Unit,
    onDismiss: () -> Unit,
    fullText: suspend (Long) -> String?,
) {
    val context = LocalContext.current
    val sheetState = rememberBottomSheetState(SheetValue.Hidden)
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val now by produceState(nowMs()) {
        while (true) {
            delay(TICK_MS)
            value = nowMs()
        }
    }
    val locale = LocalConfiguration.current.locales[0]
    val zone = ZoneId.systemDefault()

    /** Shows [message] in place of any shown before; [onAction] runs if its [action] is pressed. */
    fun say(message: String, action: String? = null, onAction: () -> Unit = {}) {
        scope.launch {
            snackbar.currentSnackbarData?.dismiss()
            val duration = if (action != null) SnackbarDuration.Long else SnackbarDuration.Short
            if (snackbar.showSnackbar(message, action, duration = duration) == SnackbarResult.ActionPerformed) onAction()
        }
    }

    fun open(item: ShelfItem) {
        val intent = openIntentFor(item) ?: return say(NO_APP)
        try {
            context.startActivity(Intent(intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: ActivityNotFoundException) {
            say(NO_APP)
        } catch (e: RuntimeException) { // SecurityException: the read grant is gone or cannot be given
            Log.w(TAG, "cannot open a Shelf item: ${e.javaClass.simpleName}")
            say(NO_APP)
        }
    }

    fun tap(item: ShelfItem, tap: ShelfTap) {
        when (tap) {
            ShelfTap.Nothing -> Unit
            ShelfTap.Open -> open(item)
            is ShelfTap.Copy -> scope.launch {
                val whole = fullText(item.rowId)
                if (whole == null || !copyToClipboard(context, whole)) return@launch say(COULDNT_COPY)
                val full = item.copy(text = whole)
                if (tap.offerOpen) say(COPIED, "Open") { open(full) } else say(COPIED)
            }
        }
    }

    LaunchedEffect(event) {
        if (event == ShelfEvent.Resent) {
            // Slides away, as a swipe would; the Stage takes the event once the sheet is closed
            // (taking it here would restart this effect and stop the slide half-way).
            sheetState.hide()
            onDismiss()
            return@LaunchedEffect
        }
        val message = event?.message ?: return@LaunchedEffect
        onEventShown()
        say(message)
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = SHEET_COLOR,
        contentColor = Holo.Cyan,
        dragHandle = { BottomSheetDefaults.DragHandle(color = Holo.Dim) },
    ) {
        // The sheet keeps clear of the bars above and below; this keeps it clear of side bars and cutouts.
        Box(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))) {
            Column(Modifier.fillMaxWidth()) {
                Text(
                    "Shelf", color = Holo.Cyan, fontSize = 20.sp, fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp).semantics { heading() },
                )
                when {
                    !loaded -> Box(Modifier.heightIn(min = 160.dp))
                    items.isEmpty() -> Text(
                        "Nothing shared yet", color = Holo.Caption, textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().padding(vertical = 48.dp, horizontal = 24.dp),
                    )
                    else -> LazyColumn(Modifier.fillMaxWidth()) {
                        items(items, key = { it.rowId }) { item ->
                            ShelfRowView(
                                item, now, zone, locale,
                                onTap = { tap(item, it) }, onResend = { onResend(item) }, onDelete = { onDelete(item.rowId) },
                            )
                        }
                    }
                }
            }
            SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter)) {
                Snackbar(it, containerColor = Holo.Cyan, contentColor = SHEET_COLOR, actionColor = SHEET_COLOR)
            }
        }
    }
}

/** One row: arrow, title (and a link's host), `to`/`from` with the time and a file's size, `Failed`. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ShelfRowView(
    item: ShelfItem,
    nowMs: Long,
    zone: ZoneId,
    locale: Locale,
    onTap: (ShelfTap) -> Unit,
    onResend: () -> Unit,
    onDelete: () -> Unit,
) {
    val row = remember(item) { shelfRow(item) }
    var menu by remember { mutableStateOf(false) }
    val actions = buildList {
        if (row.canResend) add(CustomAccessibilityAction("Send again") { onResend(); true })
        add(CustomAccessibilityAction("Delete") { onDelete(); true })
    }
    val tapLabel = when (row.tap) {
        is ShelfTap.Copy -> "Copy"
        ShelfTap.Open -> "Open"
        ShelfTap.Nothing -> null
    }
    // A row a tap does nothing for (a failed arrival) is not offered as clickable: only its long press and actions.
    val press = if (tapLabel != null) {
        Modifier.combinedClickable(
            onClickLabel = tapLabel, onLongClickLabel = "More options",
            onLongClick = { menu = true }, onClick = { onTap(row.tap) },
        )
    } else {
        Modifier.pointerInput(Unit) { detectTapGestures(onLongPress = { menu = true }) }
    }
    Box {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .then(press)
                .semantics { customActions = actions }
                .padding(horizontal = 24.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                row.arrow, color = Holo.Cyan, fontSize = 20.sp,
                modifier = Modifier.width(20.dp).clearAndSetSemantics { contentDescription = row.arrowLabel },
            )
            Column(Modifier.weight(1f)) {
                Text(row.title, color = Holo.Cyan, maxLines = 1, overflow = TextOverflow.Ellipsis)
                row.host?.let { Text(it, color = Holo.Cyan, fontWeight = FontWeight.Bold, fontSize = 13.sp, maxLines = 1) }
                val details = listOfNotNull(row.subtitle, relativeTime(item.atMs, nowMs, zone, locale), row.size)
                Text(details.joinToString(" · "), color = Holo.Caption, fontFamily = Holo.Mono, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (row.failed) Text("Failed", color = Holo.Alert, fontSize = 13.sp)
            }
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, containerColor = SHEET_COLOR) {
            if (row.canResend) {
                DropdownMenuItem(text = { Text("Send again", color = Holo.Cyan) }, onClick = { menu = false; onResend() })
            }
            DropdownMenuItem(text = { Text("Delete", color = Holo.Cyan) }, onClick = { menu = false; onDelete() })
        }
    }
}

/** Puts [text] (the original, as sent or received) on the clipboard; false if the clipboard refused it. */
private fun copyToClipboard(context: Context, text: String): Boolean =
    try {
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        clipboard?.setPrimaryClip(ClipData.newPlainText(CLIP_LABEL, text))
        clipboard != null
    } catch (e: Exception) { // a text too big for a binder call, a clipboard service that is gone, …
        Log.w(TAG, "the clipboard refused a Shelf item: ${e.javaClass.simpleName}")
        false
    }

/** [Holo.Glass] without its see-through: the sheet sits over the card. */
private val SHEET_COLOR = Holo.Glass.copy(alpha = 1f)
