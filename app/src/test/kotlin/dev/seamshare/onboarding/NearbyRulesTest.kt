package dev.seamshare.onboarding

import dev.seamshare.core.Endpoint
import dev.seamshare.core.Peer
import dev.seamshare.core.PeerStatus
import dev.seamshare.net.NearbyDevice
import org.junit.Assert.assertEquals
import org.junit.Test

class NearbyRulesTest {
    private fun device(id: String, name: String = id, visible: Boolean = true) =
        NearbyDevice(id, name, Endpoint("192.168.1.2", 4000), visible)

    @Test
    fun eachPhoneIsMarkedTrustedBlockedNewOrHidden() {
        val devices = listOf(
            device("t", visible = false), device("b"), device("n"), device("h", visible = false), device("bh", visible = false),
        )
        val known = listOf(
            Peer("t", "T", PeerStatus.TRUSTED, ByteArray(32)),
            Peer("b", "B", PeerStatus.BLOCKED, null),
            Peer("bh", "BH", PeerStatus.BLOCKED, null),
        )
        assertEquals(
            listOf("trusted", "blocked", "new", "hidden", "blocked"),
            nearbyRows(devices, known).map { it.status },
        )
    }

    @Test
    fun namesAreShownSafelyAndTheOrderIsKept() {
        val rows = nearbyRows(listOf(device("a", "Ana‮x"), device("z", " ")), emptyList())
        assertEquals(listOf("a", "z"), rows.map { it.id })
        assertEquals(listOf("Ana�x", "Unknown device"), rows.map { it.name })
    }

    @Test
    fun noPhonesGivesNoRows() {
        assertEquals(emptyList<NearbyRow>(), nearbyRows(emptyList(), listOf(Peer("t", "T", PeerStatus.TRUSTED, ByteArray(32)))))
        assertEquals("No phones found yet", NO_PHONES_YET)
    }
}
