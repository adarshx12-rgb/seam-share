package dev.seamshare.stage

import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
import android.util.Size
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitTouchSlopOrCancellation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import dev.seamshare.core.Kind
import dev.seamshare.core.PortalSpot
import dev.seamshare.core.pickPortal
import dev.seamshare.net.NearbyDevice
import dev.seamshare.ui.CosmosBackground
import dev.seamshare.ui.Holo
import dev.seamshare.ui.HoloCard
import dev.seamshare.ui.LocalMotionPaused
import dev.seamshare.ui.PortalRing
import dev.seamshare.ui.displayName
import dev.seamshare.ui.rememberGrowIn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/** Portals shown side by side before the row scrolls. */
private const val MAX_FIXED_PORTALS = 4

/**
 * A flung card fades to this as it goes into the portal; the send then takes it off the Stage.
 * Not quite gone, so a card whose send did not start is still seen.
 */
private const val FLOWN_ALPHA = 0.25f

/** How long a failed send flashes before the Stage closes. */
private const val FAILURE_FLASH_MS = 600L

/** How long a pairing outcome shows on the Stage. */
private const val NOTICE_MS = 4_000L

/** What is left of a notice's [showMs] shown since [sinceMs] (both elapsed-realtime), within 0..[showMs]. */
internal fun noticeTimeLeft(sinceMs: Long, nowMs: Long, showMs: Long): Long =
    if (nowMs < sinceMs) showMs else (showMs - (nowMs - sinceMs)).coerceIn(0, showMs)

/** A portal's centre in root pixels, and whether that centre is on screen (not scrolled away). */
private data class Spot(val centre: Offset, val visible: Boolean)

/**
 * The Stage: portals for trusted nearby phones along the top, the card in the middle, `+ Files`
 * and `Shelf` at the bottom, over a see-through scrim. Fling the card up into a portal to send it.
 */
@Composable
fun StageScreen(
    vm: StageViewModel,
    showShelf: Boolean,
    onShowShelf: (Boolean) -> Unit,
    onAddFiles: () -> Unit,
    onClose: () -> Unit,
) {
    val card by vm.card.collectAsState()
    val portals by vm.portals.collectAsState()
    val phase by vm.phase.collectAsState()
    val sending = phase != SendPhase.Idle
    val failedOn = (phase as? SendPhase.Done)?.takeIf { it.anyFailed }?.deviceId
    val branchOpen by vm.branchOpen.collectAsState()
    val strangers by vm.strangers.collectAsState()
    val pairing by vm.pairing.collectAsState()
    var confirmId by rememberSaveable { mutableStateOf<String?>(null) }
    val waiting = pairing is Pairing.Waiting
    val preparing by vm.preparing.collectAsState()
    val tools by vm.tools.collectAsState()
    val toolProgress by vm.toolProgress.collectAsState()
    val toolMessage by vm.toolMessage.collectAsState()
    val toolRunning = toolProgress != null
    val toolActive by vm.toolActive.collectAsState()
    val toolStopping by vm.toolStopping.collectAsState()
    val canSave by vm.canSave.collectAsState()
    var toolsOpen by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(tools) { if (tools.isEmpty()) toolsOpen = false }

    // A pairing outcome with no branch view to say it in, or `Busy`: shown once, for a few
    // seconds, and still shown after a rotation for what is left of them.
    val notice by vm.notice.collectAsState()
    var shownNotice by rememberSaveable { mutableStateOf<String?>(null) }
    var noticeSince by rememberSaveable { mutableStateOf(0L) }
    LaunchedEffect(notice) {
        shownNotice = notice ?: return@LaunchedEffect
        noticeSince = SystemClock.elapsedRealtime()
        vm.noticeShown()
    }
    LaunchedEffect(shownNotice, noticeSince) {
        if (shownNotice == null) return@LaunchedEffect
        delay(noticeTimeLeft(noticeSince, SystemClock.elapsedRealtime(), NOTICE_MS))
        shownNotice = null
    }

    /** A portal tapped with a card ready: the card flies into it as if flung. */
    var tapped by remember { mutableStateOf<String?>(null) }

    val view = LocalView.current
    // A screen that times out stops the Stage, which would cancel a send's wait or a tool's work.
    val screenOn = keepsScreenOn(sending, toolRunning)
    DisposableEffect(screenOn) {
        view.keepScreenOn = screenOn
        onDispose { view.keepScreenOn = false }
    }
    LaunchedEffect(phase) {
        val done = phase as? SendPhase.Done ?: return@LaunchedEffect
        // A trusted phone that refused the send as not paired: its notice is read before the Stage closes.
        if (done.rejected) delay(NOTICE_MS) else if (done.anyFailed) delay(FAILURE_FLASH_MS)
        onClose()
    }

    val spots = remember { mutableStateMapOf<String, Spot>() }
    val scrimTaps = remember { MutableInteractionSource() }
    val fadeIn = rememberGrowIn(Holo.STAGE_FADE_MS)
    // Decorative motion (particle drift, ring turns) holds still while a send or a tool works.
    CompositionLocalProvider(LocalMotionPaused provides (sending || toolRunning)) {
        Box(
            Modifier
                .fillMaxSize()
                .graphicsLayer { alpha = fadeIn.value }
                .background(Holo.Glass) // edge to edge: under the system bars too
                // While a tool runs a stray tap must not throw its work away (Back stops the tool).
                .clickable(scrimTaps, indication = null, enabled = !sending && !toolRunning, onClick = onClose),
        ) {
            CosmosBackground(count = Holo.STAGE_PARTICLES, maxAlpha = 0.25f) // a few faint particles behind the glass
            Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(16.dp)) {
                if (toolsOpen && !branchOpen) {
                    BackHandler { toolsOpen = false }
                    ToolsBranch(tools, onPick = { toolsOpen = false; vm.applyTool(it) }, onClose = { toolsOpen = false })
                } else if (branchOpen) {
                    // While an attempt waits the branch view stays; Back then leaves the Stage.
                    BackHandler(enabled = !waiting) { vm.showBranch(false) }
                    BranchView(strangers, pairing, phase, onTapEnd = { confirmId = it.id }, onClose = { vm.showBranch(false) }, preparing = preparing)
                } else {
                    val canSend = card is Card.Ready && !sending && !toolRunning
                    PortalRow(
                        portals, failedOn, spots, canSend = canSend,
                        onTapPortal = { id -> if (canSend) tapped = id }, // no card: nothing
                        onNewDevice = { if (!sending && !toolRunning) vm.showBranch(true) },
                        newDeviceEnabled = !toolRunning,
                        tools = { ToolsNode(enabled = tools.isNotEmpty(), progress = toolProgress) { toolsOpen = true } },
                    )
                }
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    val ready = card as? Card.Ready
                    if (ready == null) {
                        val hint = when {
                            preparing -> "Preparing…"
                            card is Card.Unreadable -> (card as Card.Unreadable).message
                            else -> "Copy something or add files"
                        }
                        if (!sending) Text(hint, color = Holo.Cyan, textAlign = TextAlign.Center, modifier = Modifier.swallowTaps())
                    } else {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            // In the branch view no portal is on screen, so nothing can be flung into one.
                            FlingCard(
                                ready, sending, if (branchOpen || toolsOpen || toolRunning) emptyList() else portals, spots,
                                tapped = tapped, onTapHandled = { tapped = null }, onFling = vm::sendTo,
                            )
                            ready.note?.takeIf { !sending }?.let {
                                Text(
                                    it, color = Holo.Caption, fontFamily = Holo.Mono, textAlign = TextAlign.Center,
                                    modifier = Modifier.padding(top = 8.dp).swallowTaps(),
                                )
                            }
                        }
                    }
                }
                // A pairing outcome is said in the branch view itself; `Busy` is said everywhere.
                shownNotice?.takeIf { !branchOpen || it == BUSY }?.let {
                    Text(
                        it, color = Holo.Cyan, textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
                if (toolStopping) {
                    Text(STOPPING, color = Holo.Cyan, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
                } else if (!sending) {
                    toolMessage?.let { Text(it, color = Holo.Cyan, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth()) }
                }
                Row(Modifier.fillMaxWidth().swallowTaps(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    val filesOn = !sending && !waiting && !toolRunning
                    TextButton(onClick = onAddFiles, enabled = filesOn) {
                        Text("+ Files", color = if (filesOn) Holo.Cyan else Holo.Dim)
                    }
                    // Only for a card a tool made; each item once (the save says what is left to save).
                    if ((card as? Card.Ready)?.result != null) {
                        val saveOn = !sending && !waiting && !toolRunning && canSave
                        TextButton(onClick = { vm.saveCard() }, enabled = saveOn) {
                            Text("Save", color = if (saveOn) Holo.Cyan else Holo.Dim)
                        }
                    }
                    val shelfOn = !sending && !toolRunning && !waiting
                    TextButton(onClick = { onShowShelf(true) }, enabled = shelfOn) {
                        Text("Shelf", color = if (shelfOn) Holo.Cyan else Holo.Dim)
                    }
                }
            }
        }
    }

    // The Shelf is for an idle Stage: `Send again` closes it, and so does a send that starts.
    val shelfEvent by vm.shelfEvent.collectAsState()
    LaunchedEffect(shelfEvent, showShelf, sending) {
        if (sending && showShelf) onShowShelf(false)
        // An open sheet takes `Resent` itself, and slides away; with no sheet there is nothing to say.
        if (shelfEvent != null && !showShelf) vm.shelfEventHandled()
    }
    LaunchedEffect(toolRunning, showShelf) { if (toolRunning && showShelf) onShowShelf(false) }
    // A launch turned down while busy asked for the Shelf: it opens once the Stage is idle.
    val shelfWanted by vm.shelfWanted.collectAsState()
    LaunchedEffect(shelfWanted, sending, waiting, toolRunning) {
        if (shelfWanted && !sending && !waiting && !toolRunning) {
            vm.shelfRequestHandled()
            onShowShelf(true)
        }
    }
    if (showShelf && !sending) {
        val shelf by vm.shelf.collectAsState()
        val loaded by vm.shelfLoaded.collectAsState()
        ShelfSheet(
            shelf, loaded, shelfEvent, onEventShown = vm::shelfEventHandled, nowMs = vm::nowMs,
            onResend = vm::resend, onDelete = vm::deleteFromShelf, onDismiss = { onShowShelf(false) },
            fullText = vm::shelfText,
        )
    }

    // A phone that left the list takes its question with it: it must not come back by itself later.
    LaunchedEffect(strangers, confirmId) {
        if (confirmId != null && strangers.none { it.id == confirmId }) confirmId = null
    }
    val confirming = confirmId?.let { id -> strangers.firstOrNull { it.id == id } }
    if (confirming != null && branchOpen) {
        ShareDialog(confirming, onShare = { confirmId = null; vm.shareWithNew(confirming) }, onCancel = { confirmId = null })
    }

    // Back while a tool runs stops the tool and stays on the Stage with the card as it was (Home
    // still leaves, which stops it too). Ahead of the activity's own Back (which finishes); the
    // tools and branch views, which have their own, are closed while a tool runs. Enabled by the
    // tool's job itself, and only until it was asked to stop: a second Back while it winds down
    // (`Stopping…`) leaves the Stage instead of being swallowed.
    BackHandler(enabled = backStopsTool(toolActive, toolStopping)) { vm.cancelTool() }
}

/** Said while a tool winds down after Back. */
internal const val STOPPING = "Stopping…"

/** Whether Back stops the tool: while its job is [active], until it was asked to stop ([stopping]). */
internal fun backStopsTool(active: Boolean, stopping: Boolean): Boolean = active && !stopping

/** The screen stays on while a send or a tool runs: a timeout would stop the Stage, and the tool with it. */
internal fun keepsScreenOn(sending: Boolean, toolRunning: Boolean): Boolean = sending || toolRunning

@Composable
private fun ShareDialog(device: NearbyDevice, onShare: () -> Unit, onCancel: () -> Unit) {
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text("Share with ${displayName(device.name)}?") },
        confirmButton = { TextButton(onClick = onShare) { Text("Share") } },
        dismissButton = { TextButton(onClick = onCancel) { Text("Cancel") } },
    )
}

@Composable
private fun PortalRow(
    portals: List<Portal>,
    failedOn: String?,
    spots: MutableMap<String, Spot>,
    canSend: Boolean,
    onTapPortal: (String) -> Unit,
    onNewDevice: () -> Unit,
    newDeviceEnabled: Boolean,
    tools: @Composable () -> Unit,
) {
    LaunchedEffect(portals) { spots.keys.retainAll(portals.map { it.device.id }.toSet()) }
    // A tap between the portals is not a scrim tap.
    Row(Modifier.fillMaxWidth().swallowTaps(), verticalAlignment = Alignment.Top) {
        val items: @Composable RowScope.() -> Unit = {
            portals.forEach { p -> PortalNode(p, failed = p.device.id == failedOn, spots, canSend) { onTapPortal(p.device.id) } }
        }
        when {
            portals.isEmpty() -> Box(Modifier.weight(1f).heightIn(min = 64.dp), contentAlignment = Alignment.Center) {
                Text("No trusted phones nearby", color = Holo.Cyan, textAlign = TextAlign.Center)
            }
            // The rings' glow reaches Holo.GLOW outside them: room for it inside the scrolling
            // row, which clips its content (and the same height for the fixed row, so nothing jumps).
            portals.size > MAX_FIXED_PORTALS -> Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()).padding(Holo.GLOW), content = items)
            else -> Row(Modifier.weight(1f).padding(vertical = Holo.GLOW), horizontalArrangement = Arrangement.SpaceEvenly, content = items)
        }
        tools()
        NewDeviceNode(lit = false, enabled = newDeviceEnabled, onClick = onNewDevice)
    }
}

@Composable
private fun PortalNode(portal: Portal, failed: Boolean, spots: MutableMap<String, Spot>, canSend: Boolean, onTap: () -> Unit) {
    // Only a card ready to go makes the portal a `Send` button; otherwise its taps are swallowed
    // (not scrim taps) without announcing an action.
    val tap = if (canSend) Modifier.clickable(role = Role.Button, onClickLabel = "Send", onClick = onTap) else Modifier.swallowTaps()
    Column(
        Modifier.width(84.dp).then(tap),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        PortalRing(
            portal.progress, failed = failed,
            modifier = Modifier.onGloballyPositioned { c ->
                val centre = c.positionInRoot() + Offset(c.size.width / 2f, c.size.height / 2f)
                spots[portal.device.id] = Spot(centre, c.boundsInRoot().contains(centre))
            },
        )
        Spacer(Modifier.height(6.dp))
        Text(displayName(portal.device.name), color = Holo.Cyan, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** `New device`: opens the branch view from the portal row, and closes it again ([lit]) from there. */
@Composable
internal fun NewDeviceNode(lit: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    val color = if (lit) Holo.Cyan else Holo.Dim
    Column(
        Modifier.width(84.dp).clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        PortalRing(null, dim = !lit) { Text("+", color = color) }
        Spacer(Modifier.height(6.dp))
        Text("New device", color = color, maxLines = 1)
    }
}

/**
 * The card: follows the finger; an upward fling sends it into a portal, anything else springs
 * back. A portal [tapped] with the card ready sends it the same way ([onTapHandled] clears it).
 */
@Composable
private fun FlingCard(
    card: Card.Ready,
    sending: Boolean,
    portals: List<Portal>,
    spots: Map<String, Spot>,
    tapped: String?,
    onTapHandled: () -> Unit,
    onFling: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current.density
    val offset = remember(card) { Animatable(Offset.Zero, Offset.VectorConverter) }
    val shrink = remember(card) { Animatable(1f) }
    val fade = remember(card) { Animatable(1f) }
    var restCentre by remember { mutableStateOf(Offset.Zero) }
    var flying by remember(card) { mutableStateOf(false) }
    val current by rememberUpdatedState(portals) // the gesture outlives recompositions

    /** Sends to [target] and flies the card into its portal; false if the portal is not on screen. */
    fun flyInto(target: String): Boolean {
        val into = spots[target]?.takeIf { it.visible }?.centre ?: return false
        flying = true
        onFling(target)
        val glide = tween<Float>(Holo.CARD_INTO_PORTAL_MS)
        scope.launch {
            launch { shrink.animateTo(0.1f, glide) }
            launch { fade.animateTo(FLOWN_ALPHA, glide) }
            offset.animateTo(into - restCentre, tween(Holo.CARD_INTO_PORTAL_MS))
        }.invokeOnCompletion { flying = false }
        return true
    }

    LaunchedEffect(tapped) {
        val target = tapped ?: return@LaunchedEffect
        onTapHandled()
        if (!sending && current.any { it.device.id == target }) flyInto(target)
    }
    if (sending && !flying) return // sent: the card has gone into the portal

    Box(
        Modifier
            .onGloballyPositioned { c -> restCentre = c.positionInRoot() + Offset(c.size.width / 2f, c.size.height / 2f) }
            // Before the offset: positions stay in the card's resting frame, a shift of root coordinates.
            .pointerInput(card, sending) {
                if (sending) return@pointerInput
                val tracker = VelocityTracker()
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    tracker.resetTracking()
                    tracker.addPosition(down.uptimeMillis, down.position)
                    // Where the finger has put the card: a plain value, as the animated one lags behind.
                    var dragged = offset.value
                    fun moveBy(change: PointerInputChange, amount: Offset) {
                        change.consume()
                        tracker.addPosition(change.uptimeMillis, change.position)
                        dragged += amount
                        val to = dragged
                        scope.launch { offset.snapTo(to) }
                    }
                    val start = awaitTouchSlopOrCancellation(down.id) { change, over -> moveBy(change, over) }
                        ?: return@awaitEachGesture // a tap, or another gesture took it
                    val ended = drag(start.id) { change -> moveBy(change, change.positionChange()) }
                    val v = tracker.calculateVelocity()
                    val visible = current.mapNotNull { p ->
                        spots[p.device.id]?.takeIf { it.visible }?.let { PortalSpot(p.device.id, it.centre.x, it.centre.y) }
                    }
                    val at = restCentre + dragged
                    val target = if (ended) flingTarget(visible, at.x, at.y, v.x, v.y, density) else null
                    if (target == null || !flyInto(target)) scope.launch { offset.animateTo(Offset.Zero, spring()) }
                }
            }
            .offset { IntOffset(offset.value.x.roundToInt(), offset.value.y.roundToInt()) }
            .scale(shrink.value)
            .graphicsLayer { alpha = fade.value }
            .clickable(remember { MutableInteractionSource() }, indication = null) {}, // a tap on the card is not a scrim tap
    ) {
        HoloCard(Modifier.widthIn(max = 320.dp)) { CardFace(card) }
    }
}

/** Takes taps so they do not reach the scrim (which closes the Stage), without announcing a button. */
private fun Modifier.swallowTaps(): Modifier = pointerInput(Unit) { detectTapGestures { } }

@Composable
private fun CardFace(card: Card.Ready) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        card.thumbnail?.let { Thumbnail(it) }
        val one = card.items.singleOrNull()
        val big = one?.meta?.kind == Kind.TEXT
        Text(card.label, color = Holo.Cyan, maxLines = if (big) 8 else 2, overflow = TextOverflow.Ellipsis)
        val result = card.result
        if (result != null) {
            Text(result.caption, color = Holo.Caption, fontFamily = Holo.Mono, textAlign = TextAlign.Center)
        } else if (one == null || one.text == null) {
            Text(formatSize(card.items.sumOf { it.meta.size }), color = Holo.Caption, fontFamily = Holo.Mono)
        }
    }
}

@Composable
private fun Thumbnail(uri: Uri) {
    val context = LocalContext.current
    val bitmap by produceState<Bitmap?>(null, uri) {
        value = withContext(Dispatchers.IO) {
            try {
                context.contentResolver.loadThumbnail(uri, Size(512, 512), null)
            } catch (_: Exception) { // IOException, SecurityException: show the card without it
                null
            }
        }
    }
    bitmap?.let {
        Image(it.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.heightIn(max = 200.dp))
        Spacer(Modifier.height(8.dp))
    }
}

private fun formatSize(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "%.1f KB".format(bytes / 1024.0)
    bytes < 1024L * 1024 * 1024 -> "%.1f MB".format(bytes / (1024.0 * 1024))
    else -> "%.2f GB".format(bytes / (1024.0 * 1024 * 1024))
}

/**
 * The portal a release sends to: positions in root pixels and velocity in pixels per second are
 * turned into dp and dp/s (y grows downward) for [pickPortal]. Null when it is not a send.
 */
internal fun flingTarget(spotsPx: List<PortalSpot>, cardXPx: Float, cardYPx: Float, vxPx: Float, vyPx: Float, density: Float): String? {
    if (!(density > 0f) || !density.isFinite()) return null
    val spots = spotsPx.map { PortalSpot(it.id, it.x / density, it.y / density) }
    return pickPortal(spots, cardXPx / density, cardYPx / density, vxPx / density, vyPx / density)
}
