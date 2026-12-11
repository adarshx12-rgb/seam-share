package dev.seamshare.core

import kotlin.math.abs

/** A portal's centre on screen, in dp, y growing downward. */
data class PortalSpot(val id: String, val x: Float, val y: Float)

/** Slowest upward fling, in dp per second, that counts as a send. */
const val MIN_FLING_UP = 600f

/**
 * Coordinates in dp, y grows downward. Returns the id to send to, or null if this is not a send.
 *
 * Null when there are no portals, the fling is slower than [MIN_FLING_UP] upward, or any
 * input is NaN or infinite. One portal takes any upward fling. With several, portals at or
 * below the card are ignored; the card's path is projected to each remaining portal's y and
 * the portal nearest that point wins, ties going to the first in list order.
 */
fun pickPortal(portals: List<PortalSpot>, cardX: Float, cardY: Float, vx: Float, vy: Float): String? {
    if (portals.isEmpty()) return null
    if (!cardX.isFinite() || !cardY.isFinite() || !vx.isFinite() || !vy.isFinite()) return null
    if (portals.any { !it.x.isFinite() || !it.y.isFinite() }) return null
    if (vy > -MIN_FLING_UP) return null
    if (portals.size == 1) return portals[0].id

    // Double arithmetic so a very fast sideways fling cannot overflow to infinity.
    return portals
        .filter { it.y < cardY }
        .minByOrNull { portal ->
            val xAt = cardX + vx.toDouble() * (portal.y - cardY) / vy
            abs(xAt - portal.x)
        }
        ?.id
}
