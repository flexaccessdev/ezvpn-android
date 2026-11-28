package dev.flexaccess.ezvpn

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.flexaccess.ezvpn.E2e.ALT_IP
import dev.flexaccess.ezvpn.E2e.ALT_IP6
import dev.flexaccess.ezvpn.E2e.ALT_SUBNET
import dev.flexaccess.ezvpn.E2e.DNS_ZONE
import dev.flexaccess.ezvpn.E2e.HOME_TEXT
import dev.flexaccess.ezvpn.E2e.RECONNECT_TIMEOUT
import dev.flexaccess.ezvpn.E2e.SITE
import dev.flexaccess.ezvpn.E2e.SITE_IP
import dev.flexaccess.ezvpn.E2e.SITE_SUBNET
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress

/**
 * A lost session: the core reconnects it in place on the same interface, and
 * a server that comes back with other addresses makes the service connect
 * afresh on a new one.
 */
@RunWith(AndroidJUnit4::class)
class ReconnectE2eTest {
    @Before
    fun setUp() = E2e.assumeServers()

    @After
    fun tearDown() = E2e.disconnectAndWait()

    @Test
    fun aRestartedServerIsReconnectedInPlace() {
        val key = E2e.reset()
        val profile = E2e.addProfile(SITE, key)
        val before = E2e.connectAndWait(profile.id)
        E2e.getSite(SITE_IP)

        E2e.control("POST", "/$SITE/restart")
        E2e.waitFor(30_000, "the session to be lost") {
            E2e.manager.state.value.takeIf { it.status == TunnelStatus.RECONNECTING }
        }
        // The interface and its routes stay while the core reconnects.
        assertEquals(before.runtimeInfo, E2e.manager.state.value.runtimeInfo)

        val after = E2e.waitForConnected(profile.id, RECONNECT_TIMEOUT)
        assertEquals(before.runtimeInfo!!.assignedIp, after.runtimeInfo!!.assignedIp)
        assertEquals("a reconnect keeps the session's start", before.connectedAtMillis, after.connectedAtMillis)
        assertTrue(HOME_TEXT in E2e.getSite(SITE_IP))
    }

    @Test
    fun splitDnsWorksAfterAReconnect() {
        val key = E2e.reset()
        val profile = E2e.addProfile(SITE, key, dnsServers = listOf(SITE_IP), dnsMatchDomains = listOf(DNS_ZONE))
        E2e.connectAndWait(profile.id)
        E2e.retry(30_000) { InetAddress.getByName("before.$DNS_ZONE") }

        E2e.control("POST", "/$SITE/restart")
        E2e.waitFor(30_000, "the session to be lost") {
            E2e.manager.state.value.takeIf { it.status == TunnelStatus.RECONNECTING }
        }
        E2e.waitForConnected(profile.id, RECONNECT_TIMEOUT)

        // The forwarder restarted with the new session, on the same protected sockets.
        val name = "after.$DNS_ZONE"
        val address = E2e.retry(30_000) { InetAddress.getByName(name) }
        assertEquals(SITE_IP, address.hostAddress)
        assertTrue("query $name" in E2e.dnsLog())
    }

    @Test
    fun newAddressesReconnectAfreshOnANewInterface() {
        val key = E2e.reset()
        val profile = E2e.addProfile(SITE, key)
        val before = E2e.connectAndWait(profile.id)
        assertTrue(before.runtimeInfo!!.assignedIp!!.startsWith(SITE_SUBNET))
        try {
            E2e.control("POST", "/$SITE/renumber")
            val after = E2e.waitFor(RECONNECT_TIMEOUT, "a session on the new network") {
                E2e.manager.state.value.takeIf {
                    it.status == TunnelStatus.CONNECTED && it.runtimeInfo?.assignedIp?.startsWith(ALT_SUBNET) == true
                }
            }
            assertEquals(listOf("$ALT_IP/32"), after.runtimeInfo!!.includedRoutes)
            assertEquals(listOf("$ALT_IP6/128"), after.runtimeInfo!!.includedRoutes6)
            assertTrue(HOME_TEXT in E2e.getSite(ALT_IP))
            assertTrue(HOME_TEXT in E2e.getSite(ALT_IP6))
        } finally {
            // Back to the main network for the tests after this one, asked
            // through whichever network the session is on now.
            val host = if (E2e.manager.state.value.runtimeInfo?.assignedIp?.startsWith(ALT_SUBNET) == true) ALT_IP else SITE_IP
            runCatching { E2e.control("POST", "/$SITE/reset", host) }
        }
        E2e.waitFor(RECONNECT_TIMEOUT, "a session on the main network again") {
            E2e.manager.state.value.takeIf {
                it.status == TunnelStatus.CONNECTED && it.runtimeInfo?.assignedIp?.startsWith(SITE_SUBNET) == true
            }
        }
        assertTrue(HOME_TEXT in E2e.getSite(SITE_IP))
    }

    /**
     * Connecting afresh with split DNS on: the stale interface's resolver is
     * the stopped session's forwarder, so the service holds the routes on an
     * interface with the underlying network's resolvers while the new session
     * finds the server, there and back again.
     */
    @Test
    fun splitDnsWorksAfterReconnectingAfresh() {
        val key = E2e.reset()
        val profile = E2e.addProfile(SITE, key, dnsServers = listOf(SITE_IP), dnsMatchDomains = listOf(DNS_ZONE))
        E2e.connectAndWait(profile.id)
        E2e.retry(30_000) { InetAddress.getByName("first.$DNS_ZONE") }
        try {
            E2e.control("POST", "/$SITE/renumber")
            E2e.waitFor(RECONNECT_TIMEOUT, "a session on the new network") {
                E2e.manager.state.value.takeIf {
                    it.status == TunnelStatus.CONNECTED && it.runtimeInfo?.assignedIp?.startsWith(ALT_SUBNET) == true
                }
            }
            E2e.getSite(ALT_IP)
        } finally {
            val host = if (E2e.manager.state.value.runtimeInfo?.assignedIp?.startsWith(ALT_SUBNET) == true) ALT_IP else SITE_IP
            runCatching { E2e.control("POST", "/$SITE/reset", host) }
        }
        E2e.waitFor(RECONNECT_TIMEOUT, "a session on the main network again") {
            E2e.manager.state.value.takeIf {
                it.status == TunnelStatus.CONNECTED && it.runtimeInfo?.assignedIp?.startsWith(SITE_SUBNET) == true
            }
        }
        val name = "back.$DNS_ZONE"
        val address = E2e.retry(30_000) { InetAddress.getByName(name) }
        assertEquals(SITE_IP, address.hostAddress)
        assertTrue("query $name" in E2e.dnsLog())
    }

    @Test
    fun disconnectWhileReconnecting() {
        val key = E2e.reset()
        val profile = E2e.addProfile(SITE, key)
        E2e.connectAndWait(profile.id)
        // Down for long enough to disconnect meanwhile; it comes back by itself,
        // since nothing reaches the control endpoint without it.
        E2e.control("POST", "/$SITE/pause/$PAUSE_SECONDS")
        val pausedAt = System.currentTimeMillis()
        E2e.waitFor(30_000, "the session to be lost") {
            E2e.manager.state.value.takeIf { it.status == TunnelStatus.RECONNECTING }
        }
        E2e.disconnectAndWait()
        assertEquals(null, E2e.manager.state.value.lastError)

        // Back once the pause is over: a fresh connect works again.
        Thread.sleep((pausedAt + PAUSE_SECONDS * 1_000 + 2_000 - System.currentTimeMillis()).coerceAtLeast(0))
        E2e.retry(RECONNECT_TIMEOUT) { E2e.connectAndWait(profile.id) }
        assertTrue(HOME_TEXT in E2e.getSite(SITE_IP))
    }

    private companion object {
        const val PAUSE_SECONDS = 20L
    }
}
