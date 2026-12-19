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
    private fun handshakes(): Int = E2e.serverLog(SITE).lines().count { "assigned IP:" in it }

    /** Waits for the session to be connected with `reason` as its standby reason (null: not standing by). */
    private fun waitForStandby(reason: String?): TunnelState =
        E2e.waitFor(60_000, if (reason == null) "the routes to come back" else "standby") {
            E2e.manager.state.value.takeIf { it.status == TunnelStatus.CONNECTED && it.standbyReason == reason }
        }
}
