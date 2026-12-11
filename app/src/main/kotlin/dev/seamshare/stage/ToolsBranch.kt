package dev.seamshare.stage

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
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
import dev.seamshare.core.Tool
import dev.seamshare.tools.toolLabel
import dev.seamshare.ui.Holo
import dev.seamshare.ui.PortalRing
import dev.seamshare.ui.rememberGrowIn

/** Narrowest slot an end gets (as in [BranchView]). */
private const val TOOL_MIN_SLOT_DP = 56f
private const val TOOL_END_Y_DP = 56f
private const val TOOL_END_RING_DP = 40f

/** The node's column width: the same as `New device`, whose slot sits to its right. */
private const val NODE_DP = 84f

/**
 * `Tools` on the portal row, left of `New device`. Dimmed and inert unless [enabled]; [progress]
 * draws a ring while a tool runs. [lit] in the tools branch, where a tap closes it.
 */
@Composable
internal fun ToolsNode(enabled: Boolean, progress: Float?, lit: Boolean = false, onClick: () -> Unit) {
    val bright = lit || enabled || progress != null
    val color = if (bright) Holo.Cyan else Holo.Dim
    Column(
        Modifier
            .width(NODE_DP.dp)
            .heightIn(min = 48.dp)
            // Disabled: announced as such by accessibility services.
            .clickable(enabled = enabled, role = Role.Button, onClickLabel = if (lit) "Close" else "Open", onClick = onClick)
            .semantics(mergeDescendants = true) { contentDescription = if (progress != null) "Tools, working" else "Tools" },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        PortalRing(progress, dim = !bright) { Text("⋯", color = color) }
        Spacer(Modifier.height(6.dp))
        Text("Tools", color = color, maxLines = 1)
    }
}

/**
 * The tools branch that replaces the portal row after a tap on `Tools`: drawn as [BranchView]
 * is, a line from the node to one labelled end per tool in [tools]. A tap on an end runs that
 * tool ([onPick]); a tap on the node closes the branch ([onClose]).
 */
@Composable
internal fun ToolsBranch(tools: List<Tool>, onPick: (Tool) -> Unit, onClose: () -> Unit) {
    // Taps between the ends are not scrim taps (which close the Stage).
    Column(Modifier.fillMaxWidth().pointerInput(Unit) { detectTapGestures { } }) {
        Row(Modifier.fillMaxWidth()) {
            Spacer(Modifier.weight(1f))
            ToolsNode(enabled = true, progress = null, lit = true, onClick = onClose)
            Spacer(Modifier.width(NODE_DP.dp)) // where `New device` stands on the portal row
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val fan = branchFan(tools.size, maxWidth.value, TOOL_MIN_SLOT_DP)
            val slot = (fan.contentWidthDp / tools.size.coerceAtLeast(1)).dp
            val scroll = rememberScrollState()
            val grow by rememberGrowIn(Holo.BRANCH_GROW_MS)
            Canvas(Modifier.matchParentSize().clipToBounds()) {
                // From the node (the column left of the `New device` slot) down to each end.
                val origin = Offset(size.width - (NODE_DP + NODE_DP / 2).dp.toPx(), 0f)
                val endY = TOOL_END_Y_DP.dp.toPx() - TOOL_END_RING_DP.dp.toPx() / 2
                fan.centresDp.forEach { c ->
                    drawLine(Holo.Dim, start = origin, end = lerp(origin, Offset(c.dp.toPx() - scroll.value, endY), grow), strokeWidth = 2.dp.toPx())
                }
            }
            Row(Modifier.horizontalScroll(scroll, enabled = fan.scrolls)) {
                tools.forEach { tool -> ToolEnd(toolLabel(tool), slot) { onPick(tool) } }
            }
        }
    }
}

@Composable
private fun ToolEnd(label: String, slot: Dp, onTap: () -> Unit) {
    Column(
        Modifier
            .width(slot)
            .heightIn(min = 48.dp)
            .clickable(role = Role.Button, onClick = onTap)
            .semantics(mergeDescendants = true) { contentDescription = label },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(Modifier.height((TOOL_END_Y_DP - TOOL_END_RING_DP / 2).dp))
        PortalRing(null, size = TOOL_END_RING_DP.dp)
        Spacer(Modifier.height(4.dp))
        Text(
            label, color = Holo.Cyan, style = MaterialTheme.typography.bodySmall,
            textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 2.dp),
        )
    }
}
