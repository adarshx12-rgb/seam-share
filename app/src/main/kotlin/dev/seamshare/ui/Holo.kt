package dev.seamshare.ui

import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.Drawable
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CutCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlin.math.roundToInt

/** SeamShare's holographic look: cyan light on dark glass. Every colour, size and timing of it is here. */
object Holo {
    val Cyan = Color(0xFF39E6FF)
    val Glass = Color(0xCC050B12)

    /** Inert things: disabled controls, idle lines. Not for text that must be read (see [Caption]). */
    val Dim = Color(0x6639E6FF)

    /** Secondary text (sizes, captions, notes): softer than [Cyan], still WCAG AA on [Glass] over any app. */
    val Caption = Color(0xFF8FCBD6)

    /** Failure: a send that did not arrive. */
    val Alert = Color(0xFFFF4D5E)

    /** The night behind the onboarding screen (the reference's near-black blue). */
    val Space = Color(0xFF070B10)

    /** Body text in the onboarding sky. */
    val Light = Color(0xFFE3F6FA)

    /** Captions are monospace: sizes and states line up like instrument read-outs. */
    val Mono = FontFamily.Monospace

    /** Outline width, and how far its soft glow reaches outside it. */
    val OUTLINE = 1.dp
    val GLOW = 4.dp

    /** Brightest step of the glow (the one nearest the outline); the outer steps fade from it. */
    const val GLOW_ALPHA = 0.22f
    const val GLOW_STEPS = 3

    /** The card frame's clipped corners. */
    val CORNER_CUT = 12.dp

    /** A portal ring's segments, and the gap between two, in degrees. */
    const val RING_SEGMENTS = 12
    const val RING_GAP_DEG = 8f

    /** One full turn of a lit portal ring. */
    const val RING_TURN_MS = 12_000

    /** The Stage fades in. */
    const val STAGE_FADE_MS = 150

    /** A flung card shrinks and fades into its portal. */
    const val CARD_INTO_PORTAL_MS = 250

    /** A branch's lines grow from the node to the ends. */
    const val BRANCH_GROW_MS = 400

    /** A portal ring opens: the arrival ring. */
    const val PORTAL_OPEN_MS = 300L

    /** Particles in the onboarding sky, and the sparse few behind the Stage. */
    const val COSMOS_PARTICLES = 72
    const val STAGE_PARTICLES = 24

    /** The sky is the same on every start. */
    const val COSMOS_SEED = 0x5EA45L

    /** Upward drift of the nearest particles, in screen heights per second. */
    const val DRIFT_PER_S = 0.012f
}

/** The WCAG contrast ratio of [a] and [b] (opaque colours): 1 to 21. */
internal fun contrastRatio(a: Color, b: Color): Float {
    val la = a.luminance()
    val lb = b.luminance()
    return (maxOf(la, lb) + 0.05f) / (minOf(la, lb) + 0.05f)
}

/** [Holo.Glass] as seen over [under]: the Stage's scrim lies over whatever app was open. */
internal fun glassOver(under: Color): Color = Holo.Glass.compositeOver(under)

/**
 * Whether looping and decorative animations may run: off when the user turned animations off
 * (developer options or the accessibility "Remove animations"). Read again each time the screen
 * resumes, so a change made in settings meanwhile takes effect on return.
 */
@Composable
fun rememberMotion(): Boolean {
    var enabled by remember { mutableStateOf(ValueAnimator.areAnimatorsEnabled()) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) enabled = ValueAnimator.areAnimatorsEnabled()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    return enabled
}

/**
 * True where decorative motion (particle drift, ring turns) pauses because real work is under
 * way (a send or a tool): the Stage provides it. Paused things keep their place.
 */
val LocalMotionPaused = compositionLocalOf { false }

/**
 * A slow turn, 0 until 360 degrees, while the screen is started and [enabled]; 0 otherwise.
 * Read it while drawing (not in composition), so a turn only redraws.
 */
@Composable
private fun rememberTurn(enabled: Boolean, periodMs: Int): State<Float> {
    val angle = remember { mutableFloatStateOf(0f) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    if (enabled) {
        LaunchedEffect(lifecycle, periodMs) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                val start = withFrameNanos { it } - (angle.floatValue / 360f * periodMs * 1_000_000f).toLong()
                while (true) {
                    withFrameNanos { now -> angle.floatValue = ((now - start) / 1_000_000f % periodMs) / periodMs * 360f }
                }
            }
        }
    }
    return angle
}

/**
 * 0 to 1 once over [durationMs] after first shown (at once with animations off). For things that
 * grow in: read it while drawing.
 */
@Composable
fun rememberGrowIn(durationMs: Int): State<Float> {
    val motion = rememberMotion()
    val grow = remember { Animatable(if (motion) 0f else 1f) }
    LaunchedEffect(Unit) { grow.animateTo(1f, tween(durationMs)) }
    return grow.asState()
}

/**
 * A 1 dp [Holo.Cyan] outline around [shape] with a soft outer glow, over a [fill]. Drawn with
 * plain strokes (no blur), so it looks the same on every Android version. The glow reaches
 * [Holo.GLOW] outside the bounds; leave that much room around it.
 */
fun Modifier.holoFrame(shape: Shape, fill: Color = Holo.Glass, line: Color = Holo.Cyan): Modifier = drawBehind {
    val outline = shape.createOutline(size, layoutDirection, this)
    val width = Holo.OUTLINE.toPx()
    for (step in Holo.GLOW_STEPS downTo 1) {
        drawOutline(
            outline, line, alpha = Holo.GLOW_ALPHA / step,
            style = Stroke(width + 2 * Holo.GLOW.toPx() * step / Holo.GLOW_STEPS),
        )
    }
    drawOutline(outline, fill)
    drawOutline(outline, line, style = Stroke(width))
}

/** The card frame: glass with clipped corners. */
val HoloCardShape = CutCornerShape(Holo.CORNER_CUT)

/** A framed glass card, its corners clipped. */
@Composable
fun HoloCard(modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit) {
    Box(modifier.holoFrame(HoloCardShape).padding(16.dp), content = content)
}

/**
 * [HoloCard]'s glass and frame for views outside Compose (overlay windows); [density] in px per
 * dp. The frame sits [Holo.GLOW] inside the bounds, so the glow fits in them.
 */
fun holoCardBackground(density: Float): Drawable = HoloFrameDrawable(density)

private class HoloFrameDrawable(density: Float) : Drawable() {
    private val glow = Holo.GLOW.value * density
    private val cut = Holo.CORNER_CUT.value * density
    private val width = (Holo.OUTLINE.value * density).roundToInt().coerceAtLeast(1).toFloat()
    private val path = Path()
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Holo.Glass.toArgb() }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = width
        color = Holo.Cyan.toArgb()
    }
    private val halo = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Holo.Cyan.toArgb()
    }
    private var alpha = 255

    override fun onBoundsChange(bounds: Rect) {
        val l = bounds.left + glow
        val t = bounds.top + glow
        val r = bounds.right - glow
        val b = bounds.bottom - glow
        val c = cut.coerceAtMost(minOf(r - l, b - t) / 2).coerceAtLeast(0f)
        path.rewind()
        path.moveTo(l + c, t)
        path.lineTo(r - c, t)
        path.lineTo(r, t + c)
        path.lineTo(r, b - c)
        path.lineTo(r - c, b)
        path.lineTo(l + c, b)
        path.lineTo(l, b - c)
        path.lineTo(l, t + c)
        path.close()
    }

    override fun draw(canvas: Canvas) {
        for (step in Holo.GLOW_STEPS downTo 1) {
            halo.strokeWidth = width + 2 * glow * step / Holo.GLOW_STEPS
            halo.alpha = (255 * Holo.GLOW_ALPHA / step * alpha / 255).roundToInt()
            canvas.drawPath(path, halo)
        }
        fill.alpha = (Holo.Glass.alpha * alpha).roundToInt()
        canvas.drawPath(path, fill)
        line.alpha = alpha
        canvas.drawPath(path, line)
    }

    override fun setAlpha(alpha: Int) {
        this.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        fill.colorFilter = colorFilter
        line.colorFilter = colorFilter
        halo.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/**
 * A portal: a segmented ring with an optional progress arc ([progress] 0f..1f, clockwise from
 * the top). A lit ring turns slowly (not with animations off, and only while the screen is
 * shown). [failed] draws it in [Holo.Alert]; [dim] for an inert node. [content] sits in the middle.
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
    val turn = rememberTurn(enabled = !dim && !failed && rememberMotion() && !LocalMotionPaused.current, periodMs = Holo.RING_TURN_MS)
    // Made once per density, not on every frame.
    val density = LocalDensity.current
    val strokes = remember(density) { RingStrokes(with(density) { RING_STROKE.toPx() }, with(density) { Holo.GLOW.toPx() }) }
    Box(modifier.size(size), contentAlignment = Alignment.Center) {
        // Glow and progress: redrawn only when they change.
        Canvas(Modifier.size(size).graphicsLayer()) {
            val inset = strokes.width / 2
            val arcSize = Size(this.size.width - strokes.width, this.size.height - strokes.width)
            if (!dim) {
                // The glow: a wide, faint circle under the segments.
                drawCircle(lit.copy(alpha = 0.12f), radius = this.size.minDimension / 2 - inset, style = strokes.glow)
            }
            if (progress != null || failed) {
                drawArc(
                    color = lit, startAngle = -90f, sweepAngle = 360f * (if (failed) 1f else progress!!.coerceIn(0f, 1f)),
                    useCenter = false, topLeft = Offset(inset, inset), size = arcSize, style = strokes.round,
                )
            }
        }
        // The segments, in their own layer: a turn only rotates the layer (read in its block), nothing is redrawn.
        Canvas(Modifier.size(size).graphicsLayer { rotationZ = turn.value }) {
            val inset = strokes.width / 2
            val arcSize = Size(this.size.width - strokes.width, this.size.height - strokes.width)
            val ring = if (dim) Holo.Dim else lit.copy(alpha = 0.45f)
            val sweep = 360f / Holo.RING_SEGMENTS - Holo.RING_GAP_DEG
            for (i in 0 until Holo.RING_SEGMENTS) {
                drawArc(
                    ring, startAngle = -90f + i * 360f / Holo.RING_SEGMENTS + Holo.RING_GAP_DEG / 2, sweepAngle = sweep,
                    useCenter = false, topLeft = Offset(inset, inset), size = arcSize, style = strokes.plain,
                )
            }
        }
        content()
    }
}

/** A ring's line width. Its glow reaches [Holo.GLOW] outside the ring's bounds: leave that much room. */
private val RING_STROKE = 3.dp

/** The ring's strokes for one density, [width] and [glowPx] in px. */
private class RingStrokes(val width: Float, glowPx: Float) {
    val plain = Stroke(width)
    val round = Stroke(width, cap = StrokeCap.Round)
    val glow = Stroke(width + 2 * glowPx)
}
