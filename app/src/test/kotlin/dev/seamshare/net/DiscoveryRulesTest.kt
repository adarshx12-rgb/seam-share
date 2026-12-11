package dev.seamshare.net

import dev.seamshare.core.Endpoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Inet4Address
import java.net.InetAddress

class DiscoveryRulesTest {
    private val wifi = listOf(Ipv4Prefix(v4("192.168.1.10"), 24))
    private val other = v4("10.0.0.5")
    private val onWifi = v4("192.168.1.20")
    private val v6 = InetAddress.getByName("fd00::1")

    private fun v4(s: String) = InetAddress.getByName(s) as Inet4Address

    private fun txt(vararg kv: Pair<String, String?>) = kv.associate { (k, v) -> k to v?.toByteArray() }

    private fun device(attrs: Map<String, ByteArray?>, addrs: List<InetAddress> = listOf(onWifi), port: Int = 4000) =
        nearbyDeviceOf(attrs, addrs, port, selfId = "me", wifiPrefixes = wifi)

    @Test
    fun readsIdNameVersionAndVisibility() {
        val d = device(txt("id" to "a", "name" to "Pixel", "v" to "1", "vis" to "1"))
        assertEquals(NearbyDevice("a", "Pixel", Endpoint("192.168.1.20", 4000), visible = true), d)
        assertFalse(device(txt("id" to "a", "name" to "Pixel", "v" to "1", "vis" to "0"))!!.visible)
    }

    @Test
    fun ignoresOtherVersionsMissingIdAndSelf() {
        assertNull(device(txt("id" to "a", "name" to "P", "v" to "2", "vis" to "1")))
        assertNull(device(txt("id" to "a", "name" to "P", "vis" to "1")))
        assertNull(device(txt("name" to "P", "v" to "1", "vis" to "1")))
        assertNull(device(txt("id" to "", "name" to "P", "v" to "1")))
        assertNull(device(txt("id" to "me", "name" to "P", "v" to "1", "vis" to "1")))
        assertNull(device(txt("id" to "a", "name" to "P", "v" to "1"), port = 0))
    }

    @Test
    fun ignoresMissingOrMalformedNames() {
        assertNull(device(txt("id" to "a", "name" to "x\ny", "v" to "1")))
        assertNull(device(txt("id" to "a", "name" to "n".repeat(65), "v" to "1")))
        assertNull(device(txt("id" to "a", "name" to " ", "v" to "1")))
        assertNull(device(txt("id" to "a", "v" to "1")))
    }

    @Test
    fun prefersIpv4OnTheWifiNetwork() {
        assertEquals(onWifi, pickAddress(listOf(v6, other, onWifi), wifi))
        assertEquals(other, pickAddress(listOf(v6, other), wifi))
        assertNull(pickAddress(listOf(v6), wifi))
        assertNull(device(txt("id" to "a", "name" to "P", "v" to "1"), addrs = listOf(v6)))
    }

    @Test
    fun prefixMatching() {
        assertTrue(onWifi in wifi[0])
        assertFalse(other in wifi[0])
        assertTrue(other in Ipv4Prefix(v4("10.1.2.3"), 8))
    }

    @Test
    fun latestResolutionWinsPerId() {
        val old = NearbyDevice("a", "P", Endpoint("192.168.1.2", 1), true)
        val new = old.copy(endpoint = Endpoint("192.168.1.3", 2))
        val b = NearbyDevice("b", "A", Endpoint("192.168.1.4", 3), false)
        assertEquals(listOf(b, new), latestPerId(listOf(2L to new, 1L to old, 3L to b)))
    }

    @Test
    fun txtNameFitsOneEntry() {
        assertEquals("Pixel", txtName("Pixel"))
        val emoji = "😀".repeat(64) // 256 bytes
        val cut = txtName(emoji)
        assertTrue(("name=$cut").toByteArray().size <= 255)
        assertEquals("😀".repeat(62), cut)
    }
}
