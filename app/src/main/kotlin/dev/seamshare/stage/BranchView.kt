package dev.seamshare.stage

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.seamshare.core.PairResult
import dev.seamshare.core.Peer
import dev.seamshare.core.PeerStatus
import dev.seamshare.net.NearbyDevice
import dev.seamshare.ui.Holo
import dev.seamshare.ui.PortalRing
import dev.seamshare.ui.displayName
import dev.seamshare.ui.rememberGrowIn

/** Ends shown side by side before the fan scrolls. */
internal const val MAX_FIXED_BRANCHES = 6

/** Narrowest slot an end gets: wider than the 48 dp touch minimum, with room for a short name. */
private const val MIN_SLOT_DP = 56f

/** Where the lines end, measured down from the top of the fan; each end's ring is centred there. */
private const val END_Y_DP = 56f
private const val END_RING_DP = 40f

/**
 * The branch view that replaces the portal row after a tap on `New device`: a line from the node
 * to one labelled end per [strangers] phone. A tap on an end asks to share with it ([onTapEnd]);
 * a tap on the node closes the view ([onClose]). Ends are disabled while a pairing waits or a
 * send runs. [said] is the last attempt's outcome, shown under the fan.
 */
@Composable
internal fun BranchView(
    strangers: List<NearbyDevice>,
    pairing: Pairing,
    phase: SendPhase,
    onTapEnd: (NearbyDevice) -> Unit,
    onClose: () -> Unit,
    /** A card is being prepared: no attempt may start until it is ready. */
    preparing: Boolean = false,
) {
    val waitingOn = (pairing as? Pairing.Waiting)?.device?.id
    val enabled = waitingOn == null && phase == SendPhase.Idle && !preparing
    // Taps between the ends are not scrim taps: they must not close the Stage. Swallowed without
    // making the fan a (nameless) button for accessibility services.
    Column(Modifier.fillMaxWidth().pointerInput(Unit) { detectTapGestures { } }) {
        Row(Modifier.fillMaxWidth()) {
            Spacer(Modifier.weight(1f))
            // While an attempt waits, the view stays open until its answer.
            NewDeviceNode(lit = true, enabled = waitingOn == null, onClick = onClose)
        }
        if (strangers.isEmpty()) {
            Box(Modifier.fillMaxWidth().heightIn(min = 96.dp), contentAlignment = Alignment.Center) {
                Text("No new phones found", color = Holo.Cyan, textAlign = TextAlign.Center)
            }
        } else {
            Fan(strangers, waitingOn, phase, enabled, onTapEnd)
        }
        (pairing as? Pairing.Said)?.let {
            Text(
                it.message, color = Holo.Cyan, textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            )
        }
    }
}

@Composable
private fun Fan(
    strangers: List<NearbyDevice>,
    waitingOn: String?,
    phase: SendPhase,
    enabled: Boolean,
    onTapEnd: (NearbyDevice) -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val fan = branchFan(strangers.size, maxWidth.value, MIN_SLOT_DP)
        val slot = (fan.contentWidthDp / strangers.size).dp
        val scroll = rememberScrollState()
        val grow by rememberGrowIn(Holo.BRANCH_GROW_MS)
        Canvas(Modifier.matchParentSize().clipToBounds()) {
            // From the node (the 84 dp column at the right end of the row above) down to each end.
            val origin = Offset(size.width - 42.dp.toPx(), 0f)
            val endY = END_Y_DP.dp.toPx() - END_RING_DP.dp.toPx() / 2
            fan.centresDp.forEachIndexed { i, c ->
                val lit = strangers[i].id == waitingOn || targetOf(phase) == strangers[i].id
                drawLine(
                    color = if (lit) Holo.Cyan else Holo.Dim,
                    start = origin, end = lerp(origin, Offset(c.dp.toPx() - scroll.value, endY), grow),
                    strokeWidth = (if (lit) 3 else 2).dp.toPx(),
                )
            }
        }
        Row(Modifier.horizontalScroll(scroll, enabled = fan.scrolls)) {
            strangers.forEach { d -> BranchEnd(d, slot, d.id == waitingOn, phase, enabled) { onTapEnd(d) } }
        }
    }
}

@Composable
private fun BranchEnd(
    device: NearbyDevice,
    slot: Dp,
    waiting: Boolean,
    phase: SendPhase,
    enabled: Boolean,
    onTap: () -> Unit,
) {
    val name = displayName(device.name)
    val label = if (waiting) "Waiting for $name…" else name
    val progress = when {
        phase is SendPhase.Sending && phase.deviceId == device.id -> phase.progress
        phase is SendPhase.Done && phase.deviceId == device.id -> 1f
        else -> null
    }
    val failed = (phase as? SendPhase.Done)?.let { it.anyFailed && it.deviceId == device.id } == true
    Column(
        Modifier
            .width(slot)
            .heightIn(min = 48.dp)
            .clickable(enabled = enabled, role = Role.Button, onClickLabel = "Share", onClick = onTap)
            .semantics(mergeDescendants = true) { contentDescription = label },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(Modifier.height((END_Y_DP - END_RING_DP / 2).dp))
        PortalRing(progress, size = END_RING_DP.dp, failed = failed, dim = !enabled && !waiting && progress == null)
        Spacer(Modifier.height(4.dp))
        Text(
            label, color = if (enabled || waiting) Holo.Cyan else Holo.Dim, style = MaterialTheme.typography.bodySmall,
            textAlign = TextAlign.Center, maxLines = 3, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 2.dp),
        )
    }
}

private fun targetOf(phase: SendPhase): String? = when (phase) {
    is SendPhase.Sending -> phase.deviceId
    is SendPhase.Done -> phase.deviceId
    SendPhase.Idle -> null
}

/** The fan's ends: their centres and the content width, in dp, and whether it is wider than the view. */
internal data class BranchFan(val centresDp: List<Float>, val contentWidthDp: Float, val scrolls: Boolean)

/**
 * Spreads [count] ends evenly over [widthDp]: up to [MAX_FIXED_BRANCHES] share the width; beyond
 * that each keeps a sixth of it and the fan scrolls. No slot is narrower than [minSlotDp].
 */
internal fun branchFan(count: Int, widthDp: Float, minSlotDp: Float): BranchFan {
    if (count <= 0) return BranchFan(emptyList(), 0f, scrolls = false)
    val slot = maxOf(widthDp / minOf(count, MAX_FIXED_BRANCHES), minSlotDp)
    val content = slot * count
    return BranchFan(List(count) { slot * (it + 0.5f) }, content, scrolls = content > widthDp + 0.01f)
}

/**
 * Phones that may be asked to pair: nearby, visible to new devices, and neither trusted nor
 * blocked here. Sorted by shown name (ignoring case), then id.
 */
internal fun strangersOf(nearby: List<NearbyDevice>, known: List<Peer>): List<NearbyDevice> {
    val decided = known.filter { it.status == PeerStatus.TRUSTED || it.status == PeerStatus.BLOCKED }.mapTo(HashSet()) { it.id }
    return nearby.filter { it.visible && it.id !in decided }
        .sortedWith(compareBy<NearbyDevice, String>(String.CASE_INSENSITIVE_ORDER) { displayName(it.name) }.thenBy { it.id })
}

/**
 * The pairing [result] from the phone tapped as [tappedId]. An answer that names another id is
 * [PairResult.Refused]: a device answering for someone else is not trusted.
 */
internal fun checkedPairResult(result: PairResult, tappedId: String): PairResult =
    if (result is PairResult.Allowed && result.peer.id != tappedId) PairResult.Refused else result

/**
 * What the branch view says after an attempt with the phone called [name]; null when it says
 * nothing (an allowed attempt that sends a card, or that made a new portal).
 */
/** Said when the other phone answered `busy` (429): asked too recently, or asking about another phone. */
internal const val TRY_AGAIN_LATER = "Try again in a minute"

internal fun pairMessage(result: PairResult, name: String, cardReady: Boolean): String? = when (result) {
    is PairResult.Allowed -> "Allowed once".takeIf { !result.always && !cardReady }
    PairResult.Blocked, PairResult.Refused -> "${displayName(name)} declined"
    PairResult.NoAnswer -> "No answer"
    PairResult.Busy -> TRY_AGAIN_LATER
    PairResult.Unreachable -> "Couldn't reach ${displayName(name)}"
}
