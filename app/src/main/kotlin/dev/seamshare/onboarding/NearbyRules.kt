package dev.seamshare.onboarding

import dev.seamshare.core.Peer
import dev.seamshare.core.PeerStatus
import dev.seamshare.net.NearbyDevice
import dev.seamshare.ui.displayName

/** Shown under `Nearby` while discovery has found no other phone. */
internal const val NO_PHONES_YET = "No phones found yet"

/** One row of the read-only `Nearby` list: the phone's shown name and what it is to this phone. */
internal data class NearbyRow(val id: String, val name: String, val status: String)

/**
 * The `Nearby` rows for the phones discovery sees now, in its order: each named through
 * [displayName] and marked `trusted` or `blocked` (as stored here), else `hidden` when it is not
 * visible to new devices, else `new`.
 */
internal fun nearbyRows(devices: List<NearbyDevice>, known: List<Peer>): List<NearbyRow> {
    val status = known.associate { it.id to it.status }
    return devices.map { d ->
        val label = when (status[d.id]) {
            PeerStatus.TRUSTED -> "trusted"
            PeerStatus.BLOCKED -> "blocked"
            null -> if (d.visible) "new" else "hidden"
        }
        NearbyRow(d.id, displayName(d.name), label)
    }
}
