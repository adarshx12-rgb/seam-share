package dev.seamshare.ui

import android.graphics.drawable.GradientDrawable
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/** SeamShare's holographic palette: cyan light on dark glass. */
object Holo {
    val Cyan = Color(0xFF39E6FF)
    val Glass = Color(0xCC050B12)
    val Dim = Color(0x6639E6FF)

    /** Failure: a send that did not arrive. */
    val Alert = Color(0xFFFF4D5E)

    /** How long a portal ring takes to open. */
    const val PORTAL_OPEN_MS = 300L
}

/** [HoloCard]'s glass and frame for views outside Compose (overlay windows); [density] in px per dp. */
fun holoCardBackground(density: Float): GradientDrawable = GradientDrawable().apply {
    setColor(Holo.Glass.toArgb())
    setStroke((1 * density).roundToInt().coerceAtLeast(1), Holo.Cyan.toArgb())
    cornerRadius = 16 * density
}

/**
 * A portal: a ring with an optional progress arc ([progress] 0f..1f, clockwise from the top).
 * [failed] draws it in [Holo.Alert]; [dim] for an inert node. [content] sits in the middle.
 */
@Composable
fun PortalRing(
    progress: Float?,
    modifier: Modifier = Modifier,
    size: Dp = 64.dp,
    failed: Boolean = false,
    dim: Boolean = false,
    content: @Composable BoxScope.() -> Unit = {},
) {
    val lit = if (failed) Holo.Alert else Holo.Cyan
    Box(modifier.size(size), contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(size)) {
            val stroke = 3.dp.toPx()
            val inset = stroke / 2
            val arcSize = Size(this.size.width - stroke, this.size.height - stroke)
            drawCircle(if (dim) Holo.Dim else lit.copy(alpha = 0.45f), radius = this.size.minDimension / 2 - inset, style = Stroke(stroke))
            if (progress != null || failed) {
                drawArc(
                    color = lit, startAngle = -90f, sweepAngle = 360f * (if (failed) 1f else progress!!.coerceIn(0f, 1f)),
                    useCenter = false, topLeft = Offset(inset, inset), size = arcSize, style = Stroke(stroke, cap = StrokeCap.Round),
                )
            }
        }
        content()
    }
}

/** A framed glass card. */
@Composable
fun HoloCard(modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit) {
    val shape = RoundedCornerShape(16.dp)
    Box(
        modifier
            .background(Holo.Glass, shape)
            .border(1.dp, Holo.Cyan, shape)
            .padding(16.dp),
        content = content,
    )
}
