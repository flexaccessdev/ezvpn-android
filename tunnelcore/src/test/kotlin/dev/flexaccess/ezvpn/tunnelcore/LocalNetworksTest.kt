package dev.flexaccess.ezvpn.tunnelcore

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalNetworksTest {
    private val wifi = LocalNetwork("wlan0", IpPrefix.parse("192.168.1.0/24")!!)
    private val wifi6 = LocalNetwork("wlan0", IpPrefix.parse("2001:db8:1::/64")!!)

    @Test
    fun refusesRouteCoveringTheLan() {
        val msg = LocalNetworks.splitTunnelConflict(listOf("10.0.0.0/8", "192.168.0.0/16"), emptyList(), listOf(wifi))
        assertEquals(
            "refusing to start: split-tunnel route 192.168.0.0/16 overlaps current network 192.168.1.0/24 on wlan0",
            msg,
        )
    }

    @Test
    fun refusesNarrowerRouteInsideTheLan() {
        val msg = LocalNetworks.splitTunnelConflict(listOf("192.168.1.128/25"), emptyList(), listOf(wifi))
        assertTrue(msg!!.contains("192.168.1.128/25"))
    }

    @Test
    fun fullTunnelRoutesAreExempt() {
        // The plan keeps the LAN off the tunnel instead of refusing.
        assertNull(LocalNetworks.splitTunnelConflict(listOf("0.0.0.0/0"), listOf("::/0"), listOf(wifi, wifi6)))
        assertNull(LocalNetworks.splitTunnelConflict(listOf("128.0.0.0/1"), listOf("::/1"), listOf(wifi, wifi6)))
    }

    @Test
    fun fullTunnelDoesNotHideASpecificConflict() {
        val msg = LocalNetworks.splitTunnelConflict(listOf("0.0.0.0/0", "192.0.0.0/2"), emptyList(), listOf(wifi))
        assertTrue(msg!!.contains("192.0.0.0/2"))
    }

    @Test
    fun ipv6ConflictAndClear() {
        assertTrue(LocalNetworks.splitTunnelConflict(emptyList(), listOf("2001:db8::/32"), listOf(wifi6)) != null)
        assertNull(LocalNetworks.splitTunnelConflict(listOf("10.0.0.0/8"), listOf("fd00::/8"), listOf(wifi, wifi6)))
    }

    @Test
    fun malformedRoutesAreSkipped() {
        assertNull(LocalNetworks.splitTunnelConflict(listOf("garbage", "192.168.1.0"), emptyList(), listOf(wifi)))
    }

    @Test
    fun linkLocalDetection() {
        assertTrue(LocalNetworks.isLinkLocalV6(IpLiteral.parse("fe80::1")!!))
        assertTrue(!LocalNetworks.isLinkLocalV6(IpLiteral.parse("fd00::1")!!))
        assertTrue(!LocalNetworks.isLinkLocalV6(IpLiteral.parse("10.0.0.1")!!))
    }
}
