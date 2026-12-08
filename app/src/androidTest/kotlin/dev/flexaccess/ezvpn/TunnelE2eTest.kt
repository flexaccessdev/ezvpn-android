package dev.flexaccess.ezvpn

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.flexaccess.ezvpn.E2e.ALT_IP
import dev.flexaccess.ezvpn.E2e.DNS_ZONE
import dev.flexaccess.ezvpn.E2e.HOME_TEXT
import dev.flexaccess.ezvpn.E2e.LOCKED
import dev.flexaccess.ezvpn.E2e.PAGE_TWO_TEXT
import dev.flexaccess.ezvpn.E2e.SITE
import dev.flexaccess.ezvpn.E2e.SITE_IP
import dev.flexaccess.ezvpn.E2e.SITE_IP6
import dev.flexaccess.ezvpn.E2e.SITE_SUBNET
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.UnknownHostException

/**
 * The tunnel itself: what it carries, the addresses and DNS it sets up, a
 * refused key, and a server that cannot prove the key the profile pins.
 */
@RunWith(AndroidJUnit4::class)
class TunnelE2eTest {
    @Before
    fun setUp() = E2e.assumeServers()

    @After
    fun tearDown() = E2e.disconnectAndWait()

    @Test
    fun carriesBothFamiliesToTheServer() {
        val key = E2e.reset()
        val profile = E2e.addProfile(SITE, key)
        val state = E2e.connectAndWait(profile.id)

        val info = state.runtimeInfo!!
        assertTrue("assigned ${info.assignedIp}", info.assignedIp!!.startsWith(SITE_SUBNET))
        assertTrue("assigned ${info.assignedIp6}", info.assignedIp6!!.startsWith("fd7a:e2e:1:"))
        // The server's own addresses are routed into the tunnel, and nothing else.
        assertEquals(listOf("$SITE_IP/32"), info.includedRoutes)
        assertEquals(listOf("$SITE_IP6/128"), info.includedRoutes6)

        assertTrue(HOME_TEXT in E2e.getSite(SITE_IP))
        assertTrue(PAGE_TWO_TEXT in E2e.getSite(SITE_IP, "/page2.html", PAGE_TWO_TEXT))
        assertTrue(HOME_TEXT in E2e.getSite(SITE_IP6))
        // The server handed out the address the interface got.
        assertTrue(E2e.serverLog(SITE).contains("assigned IP: ${info.assignedIp}"))
    }

    @Test
    fun routesOnlyTheServer() {
        val key = E2e.reset()
        val profile = E2e.addProfile(SITE, key)
        E2e.connectAndWait(profile.id)
        // The alt network is the same machine, but nothing routes it into
        // this tunnel: it is not reachable from here.
        val reached = runCatching { E2e.http(ALT_IP, E2e.sitePort, timeoutMs = 5_000) }
        assertTrue("reached $ALT_IP outside the tunnel routes", reached.exceptionOrNull() is IOException)
    }

    @Test
    fun splitDnsResolvesTheZoneThroughTheTunnel() {
        val key = E2e.reset()
        val profile = E2e.addProfile(SITE, key, dnsServers = listOf(SITE_IP), dnsMatchDomains = listOf(DNS_ZONE))
        val state = E2e.connectAndWait(profile.id)
        assertEquals(listOf(DNS_ZONE), state.runtimeInfo!!.dnsMatchDomains)

        // A name in the zone resolves through the in-tunnel forwarder to the
        // responder on the server's tunnel address, and the site answers there.
        val name = "www.$DNS_ZONE"
        val addresses = E2e.retry(30_000) { InetAddress.getAllByName(name).toList() }
        assertTrue("$name -> $addresses", addresses.any { it is Inet4Address && it.hostAddress == SITE_IP })
        assertTrue("$name -> $addresses", addresses.any { it is Inet6Address && it.hostAddress == SITE_IP6 })
        assertTrue(HOME_TEXT in E2e.getSite(SITE_IP))
        assertTrue("the responder saw $name", "query $name" in E2e.dnsLog())

        // A name outside the zone goes to the network's own resolvers: it
        // resolves, and the responder never hears of it.
        val outside = "dns.google"
        val resolved = E2e.retry(30_000) { InetAddress.getAllByName(outside).toList() }
        assertTrue("$outside -> $resolved", resolved.isNotEmpty())
        assertFalse("the responder saw $outside", "query $outside" in E2e.dnsLog())
    }

    @Test
    fun allDnsThroughTheServerWithoutMatchDomains() {
        val key = E2e.reset()
        val profile = E2e.addProfile(SITE, key, dnsServers = listOf(SITE_IP))
        val state = E2e.connectAndWait(profile.id)
        assertEquals(listOf(SITE_IP), state.runtimeInfo!!.dnsServers)
        assertTrue(state.runtimeInfo!!.dnsProxyAddresses.isEmpty())

        // The OS asks the responder for every name: the zone resolves, and
        // what it refuses does not.
        val name = "all.$DNS_ZONE"
        val addresses = E2e.retry(30_000) { InetAddress.getAllByName(name).toList() }
        assertTrue("$name -> $addresses", addresses.any { it.hostAddress == SITE_IP })
        val outside = "refused.example"
        assertTrue(runCatching { InetAddress.getByName(outside) }.exceptionOrNull() is UnknownHostException)
        E2e.waitFor(10_000, "the responder to see $outside") { E2e.dnsLog().takeIf { "query $outside" in it } }
    }

    @Test
    fun aRefusedKeyEndsTheConnect() {
        val key = E2e.reset()
        val profile = E2e.addProfile(LOCKED, key)
        val error = E2e.connectExpectingFailure(profile.id)
        assertTrue("error: $error", error.contains("auth", ignoreCase = true))
        assertFalse("error: $error", error.contains("server key not proven"))

        // The locked server names the refused key by the authorized-keys entry
        // the app shows for it. Its log is read through the site's tunnel.
        assertTrue(key.authorizedKey, key.authorizedKey.startsWith("mldsa87-sha384:"))
        E2e.connectAndWait(E2e.addProfile(SITE, key).id)
        val log = E2e.serverLog(LOCKED)
        assertTrue("locked log: ${log.takeLast(500)}", "not on the authorized-keys file: ${key.authorizedKey}" in log)
    }

    @Test
    fun aServerThatCannotProveThePinnedKeyEndsTheConnect() {
        val key = E2e.reset()
        // The site server, pinned to the locked server's key: it proves its
        // own, which is not the one pinned, so the client stops there.
        val profile = E2e.addProfile(SITE, key, serverFingerprint = E2e.lockedFingerprint)
        val error = E2e.connectExpectingFailure(profile.id)
        assertTrue("error: $error", error.contains("server key not proven"))
        assertTrue("error: $error", error.contains(E2e.lockedFingerprint))

        // The client said why it left, and the site's operator is told. Its
        // log is read through a tunnel pinned to the right key.
        E2e.connectAndWait(E2e.addProfile(SITE, key, name = "$SITE pinned right").id)
        val log = E2e.serverLog(SITE)
        assertTrue("site log: ${log.takeLast(800)}", "rejected this server's proof" in log)
    }
}
