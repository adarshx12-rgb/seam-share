package dev.seamshare.overlay

import dev.seamshare.core.Peer
import dev.seamshare.core.PeerStatus
import dev.seamshare.net.NearbyDevice
import kotlin.math.max
import kotlin.math.roundToInt

/** The screen in pixels and the insets kept clear on each side (system bars and cutout). */
internal data class OrbArea(val width: Int, val height: Int, val left: Int, val top: Int, val right: Int, val bottom: Int)

/** The window's x resting on the left or right edge, inside the side insets. */
internal fun orbX(onRight: Boolean, area: OrbArea, size: Int): Int =
    if (onRight) max(area.left, area.width - area.right - size) else area.left

/** The window's x kept on screen and inside the side insets. */
internal fun clampOrbX(x: Int, area: OrbArea, size: Int): Int =
    x.coerceIn(area.left, max(area.left, area.width - area.right - size))

/** The window's y kept on screen and clear of the status and navigation bars; just below the status bar if it cannot fit. */
internal fun clampOrbY(y: Int, area: OrbArea, size: Int): Int =
    y.coerceIn(area.top, max(area.top, area.height - area.bottom - size))

/**
 * The window's top edge y for [yFraction], a fraction of the travel range: 0 puts the window's
 * top just below the status bar, 1 puts its bottom just above the navigation bar, in between
 * proportionally. The same fraction gives the same relative place after a rotation.
 */
internal fun orbY(yFraction: Float, area: OrbArea, size: Int): Int {
    val lo = area.top
    val hi = area.height - area.bottom - size
    if (hi <= lo) return lo
    return lo + (yFraction.coerceIn(0f, 1f) * (hi - lo)).roundToInt()
}

/**
 * The inverse of [orbY]: the window's top edge [y] as a fraction of the travel range (clamped to
 * 0..1); 0.5 when the orb cannot move vertically at all.
 */
internal fun orbYFraction(y: Int, area: OrbArea, size: Int): Float {
    val lo = area.top
    val hi = area.height - area.bottom - size
    if (hi <= lo) return 0.5f
    return ((y - lo).toFloat() / (hi - lo)).coerceIn(0f, 1f)
}

/** True if the window at [x] is nearer the right edge than the left (the middle counts as right). */
internal fun nearerEdgeIsRight(x: Int, area: OrbArea, size: Int): Boolean {
    val centre = x + size / 2
    return 2 * centre >= area.left + (area.width - area.right)
}

/**
 * Dimmed when no trusted device is nearby and no visible device that is neither trusted nor
 * blocked is nearby. A blocked device never lights the orb; a trusted one does even when hidden.
 */
internal fun orbDimmed(nearby: List<NearbyDevice>, known: List<Peer>): Boolean {
    val status = known.associate { it.id to it.status }
    return nearby.none { d ->
        when (status[d.id]) {
            PeerStatus.TRUSTED -> true
            PeerStatus.BLOCKED -> false
            null -> d.visible
        }
    }
}
