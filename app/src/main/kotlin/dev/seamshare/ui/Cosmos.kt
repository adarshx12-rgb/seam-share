package dev.seamshare.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlin.random.Random

/**
 * Drifting particles: [count] of them packed in one array, three floats each (x and y as
 * fractions of the screen, 0 until 1, and depth, 0 far until 1 near). Near ones are bigger,
 * brighter and faster. The same [seed] always gives the same field.
 */
internal fun seedParticles(count: Int, seed: Long): FloatArray {
    val random = Random(seed)
    return FloatArray(count * PARTICLE_STRIDE) { random.nextFloat() }
}

/**
 * Moves every particle by [elapsedMs] of drift, up and slightly left, wrapping round the edges.
 * The distance depends only on the time passed, not on the frame rate; a gap longer than
 * [MAX_STEP_MS] (the screen came back) counts as that long. Nothing moves unless [moving].
 */
internal fun stepParticles(particles: FloatArray, elapsedMs: Float, moving: Boolean) {
    if (!moving || !(elapsedMs > 0f)) return
    val seconds = elapsedMs.coerceAtMost(MAX_STEP_MS) / 1000f
    var i = 0
    while (i + 2 < particles.size) {
        val speed = Holo.DRIFT_PER_S * (0.3f + 0.7f * particles[i + 2])
        particles[i] = wrap(particles[i] - speed * DRIFT_X * seconds)
        particles[i + 1] = wrap(particles[i + 1] - speed * seconds)
        i += PARTICLE_STRIDE
    }
}

/** [v] brought back into 0 until 1. */
internal fun wrap(v: Float): Float {
    val r = v - kotlin.math.floor(v)
    return if (r >= 1f) 0f else r
}

internal const val PARTICLE_STRIDE = 3

/** Longest step taken at once: after a pause the field resumes where it was, without a jump. */
internal const val MAX_STEP_MS = 100f

/** Sideways drift for each unit of upward drift. */
private const val DRIFT_X = 0.25f

/**
 * The night sky behind the onboarding screen, and faintly behind the Stage: one canvas of
 * slowly drifting cyan particles, near ones bigger and brighter. It moves only while the screen
 * is started (visible) and animations are on; with animations off it is a still field, and it
 * holds still while [LocalMotionPaused] (a send or a tool under way). [count] particles, at most
 * [maxAlpha] bright. Drawn in its own layer, so its frames redraw nothing else.
 */
@Composable
fun CosmosBackground(modifier: Modifier = Modifier, count: Int = Holo.COSMOS_PARTICLES, maxAlpha: Float = 0.55f) {
    val particles = remember(count) { seedParticles(count, Holo.COSMOS_SEED) }
    val moving = rememberMotion() && !LocalMotionPaused.current
    // Bumped every frame while drifting; read only when drawing, so no recomposition.
    var frame by remember { mutableLongStateOf(0L) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    if (moving) {
        LaunchedEffect(particles, lifecycle) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                var last = withFrameNanos { it }
                while (true) {
                    withFrameNanos { now ->
                        stepParticles(particles, (now - last) / 1_000_000f, moving = true)
                        last = now
                        frame = now
                    }
                }
            }
        }
    }
    Canvas(modifier.fillMaxSize().graphicsLayer()) {
        if (frame < 0) return@Canvas // never: reading the frame redraws the field on every step
        val near = 2.dp.toPx()
        val far = 0.6.dp.toPx()
        var i = 0
        while (i + 2 < particles.size) {
            val depth = particles[i + 2]
            drawCircle(
                color = Holo.Cyan,
                radius = far + (near - far) * depth,
                center = Offset(particles[i] * size.width, particles[i + 1] * size.height),
                alpha = maxAlpha * (0.25f + 0.75f * depth),
            )
            i += PARTICLE_STRIDE
        }
    }
}
