package dev.flexaccess.ezvpn

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.flexaccess.ezvpn.E2e.DNS_ZONE
import dev.flexaccess.ezvpn.E2e.HOME_TEXT
import dev.flexaccess.ezvpn.E2e.SITE
import dev.flexaccess.ezvpn.E2e.SITE_IP
import dev.flexaccess.ezvpn.E2e.SITE_IP6
import dev.flexaccess.ezvpn.E2e.SITE_SUBNET
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.net.InetAddress

/**
 * Network changes while connected: a split-tunnel route that overlaps the
 * network the device is on puts the session on standby (no routes) instead of
 * refusing, and it resumes on the same session once the device leaves that
 * network. The emulator's Wi-Fi is the overlapping network ([E2e.wifiAddress]);
 * turning it off leaves cellular.
 */
@RunWith(AndroidJUnit4::class)
class StandbyE2eTest {
    @Before
    fun setUp() {
        E2e.assumeServers()
        E2e.setWifi(true)
    }

    @After
    fun tearDown() {
        E2e.setWifi(true)
        E2e.disconnectAndWait()
    }

    @Test
    fun anOverlapStandsByAndResumesOnTheSameSession() {
        val key = E2e.reset()
        val wifi = E2e.wifiAddress()
        val profile = E2e.addProfile(SITE, key, routes = listOf("$wifi/32"))

        // Starts on standby: up, with its addresses, but nothing routed.
        val standby = E2e.connectAndWait(profile.id)
        val reason = standby.standbyReason
        assertTrue("standby reason $reason", reason != null && "$wifi/32" in reason && "wlan0" in reason)
        val info = standby.runtimeInfo!!
        assertTrue("assigned ${info.assignedIp}", info.assignedIp!!.startsWith(SITE_SUBNET))
        assertTrue(info.includedRoutes.isEmpty() && info.includedRoutes6.isEmpty())
        val reached = runCatching { E2e.http(SITE_IP, E2e.sitePort, timeoutMs = 3_000) }
        assertTrue("reached $SITE_IP on standby", reached.exceptionOrNull() is IOException)

        // Off Wi-Fi: the routes come back on the same session.
        E2e.setWifi(false)
        val resumed = waitForStandby(null)
        assertEquals(info.assignedIp, resumed.runtimeInfo!!.assignedIp)
        assertEquals(standby.connectedAtMillis, resumed.connectedAtMillis)
        assertEquals(listOf("$SITE_IP/32", "$wifi/32").sorted(), resumed.runtimeInfo.includedRoutes.sorted())
        assertTrue(HOME_TEXT in E2e.getSite(SITE_IP))
        assertTrue(HOME_TEXT in E2e.getSite(SITE_IP6))
        val handshakes = handshakes()

        // Back on Wi-Fi: standby again, and off it the routes return without
        // a new handshake.
        E2e.setWifi(true)
        waitForStandby(reason)
        E2e.setWifi(false)
        waitForStandby(null)
        assertTrue(HOME_TEXT in E2e.getSite(SITE_IP))
        assertEquals("standby and resume made a new session", handshakes, handshakes())
    }

    @Test
    fun splitDnsFollowsTheNewNetworksResolvers() {
        val key = E2e.reset()
        val profile = E2e.addProfile(SITE, key, dnsServers = listOf(SITE_IP), dnsMatchDomains = listOf(DNS_ZONE))
        E2e.connectAndWait(profile.id)
        E2e.retry(30_000) { InetAddress.getByName("before-change.$DNS_ZONE") }
        val handshakes = handshakes()

        // The forwarder's fallback resolvers were Wi-Fi's: off Wi-Fi the
        // service connects afresh with cellular's (the server sees a new
        // handshake), and both kinds of name resolve again. The emulator's
        // two networks share a resolver (10.0.2.3), so no lookup tells their
        // resolvers apart: the new handshake is the evidence.
        E2e.setWifi(false)
        E2e.waitFor(E2e.RECONNECT_TIMEOUT, "a fresh connect for the new resolvers") {
            runCatching { handshakes() }.getOrNull()?.takeIf { it > handshakes }
        }
        E2e.waitForConnected(profile.id, E2e.RECONNECT_TIMEOUT)
        val name = "after-change.$DNS_ZONE"
        assertEquals(SITE_IP, E2e.retry(60_000) { InetAddress.getByName(name) }.hostAddress)
        val outside = "dns.google"
        assertTrue(E2e.retry(60_000) { InetAddress.getAllByName(outside).toList() }.isNotEmpty())
    }

    /** How many sessions the site server has handed an address. */
    /**
     * A connect afresh holds an interface while it waits for a server that is
     * down, and a network change meanwhile starts it again: the held routes
     * are planned anew for the networks the device is on then (standby on
     * Wi-Fi, the full routes off it), from the last session's addresses.
     */
    @Test
    fun aNetworkChangeDuringAConnectAfreshReplansTheHeldInterface() {
        val key = E2e.reset()
        val wifi = E2e.wifiAddress()
        val profile = E2e.addProfile(
            SITE,
            key,
            routes = listOf("$wifi/32"),
            dnsServers = listOf(SITE_IP),
            dnsMatchDomains = listOf(DNS_ZONE),
        )
        // Off Wi-Fi the site is routed, so the control endpoint can pause it.
        E2e.setWifi(false)
        E2e.connectAndWait(profile.id)
        E2e.control("POST", "/$SITE/pause/$PAUSE_SECONDS")
        E2e.waitFor(30_000, "the session to be lost") {
            E2e.manager.state.value.takeIf { it.status == TunnelStatus.RECONNECTING }
        }

        // On Wi-Fi its resolvers differ: a connect afresh holds the interface
        // on standby and waits for the server.
        E2e.setWifi(true)
        waitForPendingConnect()
        waitForHeldRoute(wifi, routed = false)

        // Off Wi-Fi during that wait: held again, with the full routes.
        var begun = EzvpnVpnService.connectsBegun.get()
        E2e.setWifi(false)
        waitForConnectBegun(begun)
        waitForPendingConnect()
        waitForHeldRoute(wifi, routed = true)

        // And back on Wi-Fi, on standby again.
        begun = EzvpnVpnService.connectsBegun.get()
        E2e.setWifi(true)
        waitForConnectBegun(begun)
        waitForPendingConnect()
        waitForHeldRoute(wifi, routed = false)

        // The server back: the session comes up on standby, on Wi-Fi.
        E2e.waitFor(PAUSE_SECONDS * 1_000 + E2e.RECONNECT_TIMEOUT, "the session on standby") {
            E2e.manager.state.value.takeIf { it.status == TunnelStatus.CONNECTED && it.standbyReason != null }
        }
    }

    private fun waitForConnectBegun(before: Int) =
        E2e.waitFor(30_000, "the connect to begin again") {
            true.takeIf { EzvpnVpnService.connectsBegun.get() > before }
        }

    private fun waitForPendingConnect() =
        E2e.waitFor(30_000, "a connect waiting for the server") {
            true.takeIf {
                EzvpnVpnService.connectsInFlight.get() == 1 &&
                    E2e.manager.state.value.status == TunnelStatus.RECONNECTING
            }
        }

    /**
     * Waits for the held VPN interface, up with the session's address, to
     * route, or not route, a host route to [address]: no interface at all is
     * not a route kept off it.
     */
    private fun waitForHeldRoute(address: String, routed: Boolean) =
        E2e.waitFor(15_000, "$address ${if (routed) "routed into" else "kept off"} the held interface") {
            val assigned = E2e.manager.state.value.runtimeInfo?.assignedIp ?: return@waitFor null
            val held = E2e.shell("ip -o -4 addr show").lines().any { " tun" in it && "inet $assigned/" in it }
            val tunRoutes = E2e.shell("ip route show table all").lines().filter { " dev tun" in it }
            true.takeIf { held && tunRoutes.any { it.startsWith("$address ") } == routed }
        }

    private fun handshakes(): Int = E2e.serverLog(SITE).lines().count { "assigned IP:" in it }

    /** Waits for the session to be connected with `reason` as its standby reason (null: not standing by). */
    private fun waitForStandby(reason: String?): TunnelState =
        E2e.waitFor(60_000, if (reason == null) "the routes to come back" else "standby") {
            E2e.manager.state.value.takeIf { it.status == TunnelStatus.CONNECTED && it.standbyReason == reason }
        }

    private companion object {
        /** Long enough for three Wi-Fi changes while the connect waits. */
        const val PAUSE_SECONDS = 120L
    }
}
