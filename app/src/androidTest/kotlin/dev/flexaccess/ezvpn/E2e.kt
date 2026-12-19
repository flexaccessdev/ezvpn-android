package dev.flexaccess.ezvpn

import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import dev.flexaccess.ezvpn.tunnelcore.SecretKeyCheck
import dev.flexaccess.ezvpn.tunnelcore.TunnelProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID

/**
 * What scripts/e2e.sh hands the end-to-end tests, and what they share.
 *
 * The script runs two ezvpn servers on its machine and passes their ids and
 * the fingerprints of their auth keys in:
 *  - [SITE] is dual-stack, at [SITE_IP] / [SITE_IP6] on its own tunnel. Those
 *    addresses carry the fixture site at [sitePort], a control endpoint at
 *    [controlPort] that restarts and renumbers the server, and a DNS
 *    responder for [DNS_ZONE]. Renumbered, the server is at [ALT_IP] /
 *    [ALT_IP6] instead, with the same site and control endpoint there;
 *  - [LOCKED] authorizes another key, so it refuses this client.
 * The device cannot see that machine, so whatever answers at those addresses
 * came through the tunnel.
 *
 * Everything goes through the app as a user's would: a saved profile, the
 * service's session, and plain sockets from this process, which the VPN
 * routes like any app's. Without the script's arguments every test is
 * skipped, so a plain `connectedAndroidTest` passes vacuously.
 */
object E2e {
    const val SITE = "site"
    const val LOCKED = "locked"
    const val SITE_IP = "10.231.1.1"
    const val SITE_IP6 = "fd7a:e2e:1::1"
    const val ALT_IP = "10.231.2.1"
    const val ALT_IP6 = "fd7a:e2e:2::1"
    const val SITE_SUBNET = "10.231.1."
    const val ALT_SUBNET = "10.231.2."
    const val DNS_ZONE = "e2e.ezvpn.test"

    /** The fixture pages' texts (scripts/e2e/fixtures). */
    const val HOME_TEXT = "ezvpn e2e home"
    const val PAGE_TWO_TEXT = "ezvpn e2e page two"

    /** A first connect finds the server through iroh discovery. */
    const val CONNECT_TIMEOUT = 90_000L

    /** A restarted server is found again by discovery, after the core's backoff. */
    const val RECONNECT_TIMEOUT = 120_000L

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val args get() = InstrumentationRegistry.getArguments()

    val siteNodeId: String get() = args.getString("siteNodeId")!!
    val lockedNodeId: String get() = args.getString("lockedNodeId")!!
    val siteFingerprint: String get() = args.getString("siteFingerprint")!!
    val lockedFingerprint: String get() = args.getString("lockedFingerprint")!!
    val authKey: String get() = args.getString("authKey")!!
    val sitePort: Int get() = args.getString("sitePort")!!.toInt()
    val controlPort: Int get() = args.getString("controlPort")!!.toInt()

    val manager: TunnelsManager get() = TunnelsManager.get(instrumentation.targetContext)

    fun assumeServers() = assumeTrue(
        "scripts/e2e.sh passes the servers",
        listOf("siteNodeId", "lockedNodeId", "siteFingerprint", "lockedFingerprint", "authKey", "sitePort", "controlPort").all { args.getString(it) != null },
    )

    /**
     * No session, the VPN consent granted, the test key in the key list, and
     * no profiles. Returns the test key.
     */
    fun reset(): AuthKeyStore.Key {
        grantVpnConsent()
        disconnectAndWait()
        val publicKeyId = (AuthKey.check(authKey) as SecretKeyCheck.Valid).publicKeyId
        // Each run's key is fresh, so a name of its own: no earlier run's key
        // (an interrupted run leaves the app installed) or the user's is in the way.
        val key = manager.authKeys.keys.value.firstOrNull { it.publicKeyId == publicKeyId }
            ?: manager.authKeys.add("e2e-${publicKeyId.takeLast(12)}", authKey).getOrThrow()
        manager.profiles.value.forEach { manager.remove(it.id) }
        return key
    }

    /**
     * What the consent dialog grants, granted up front so no system dialog
     * stands in the way: `VpnService.prepare` then returns null.
     */
    private fun grantVpnConsent() {
        val pkg = instrumentation.targetContext.packageName
        shell("appops set $pkg ACTIVATE_VPN allow")
        check(manager.consentIntent() == null) { "the VPN consent was not granted" }
    }

    fun shell(command: String): String {
        val pfd = instrumentation.uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.readBytes().decodeToString() }
    }

    /**
     * A saved profile for one of the script's servers, pinning that server's
     * key unless [serverFingerprint] says otherwise.
     */
    fun addProfile(
        server: String,
        key: AuthKeyStore.Key,
        dnsServers: List<String> = emptyList(),
        dnsMatchDomains: List<String> = emptyList(),
        routes: List<String> = emptyList(),
        name: String = server,
        serverFingerprint: String = if (server == SITE) siteFingerprint else lockedFingerprint,
    ): TunnelProfile {
        val profile = TunnelProfile(
            name = name,
            serverNodeId = if (server == SITE) siteNodeId else lockedNodeId,
            serverFingerprint = serverFingerprint,
            authKeyId = key.id,
            dnsServers = dnsServers,
            dnsMatchDomains = dnsMatchDomains,
            routes = routes,
        )
        return manager.add(profile, key.secret, null)
    }

    // --- The device's networks --------------------------------------------

    /**
     * The emulator's Wi-Fi IPv4 address. Its cellular network is on the same
     * /24 (`10.0.2.15` on eth0), so a host route to this address overlaps the
     * Wi-Fi network only: what the standby tests route.
     */
    fun wifiAddress(): String =
        Regex("inet (\\d+\\.\\d+\\.\\d+\\.\\d+)/").find(shell("ip -o -4 addr show wlan0"))?.groupValues?.get(1)
            ?: error("wlan0 has no IPv4 address: is Wi-Fi on?")

    /**
     * Turn Wi-Fi on or off and wait until the device has, or no longer has, a
     * Wi-Fi IPv4 address. Cellular stays up throughout.
     */
    fun setWifi(on: Boolean) {
        shell("cmd wifi set-wifi-enabled ${if (on) "enabled" else "disabled"}")
        waitFor(60_000, "Wi-Fi to turn ${if (on) "on" else "off"}") {
            val up = "inet " in shell("ip -o -4 addr show wlan0")
            true.takeIf { up == on }
        }
    }

    // --- The session ------------------------------------------------------

    fun runOnMain(block: () -> Unit) = instrumentation.runOnMainSync(block)

    /**
     * Connect [id] and wait for it, connecting again after a failure that
     * says nothing about the app: the device's iroh endpoint not reaching a
     * relay in time, or a server's address not found yet.
     */
    fun connectAndWait(id: UUID): TunnelState {
        repeat(CONNECT_ATTEMPTS - 1) {
            runOnMain { manager.connect(id) }
            val state = waitForSettled(id, CONNECT_TIMEOUT)
            if (state.status == TunnelStatus.CONNECTED || !isTransient(state.lastError)) {
                assertEquals("the tunnel didn't connect: ${state.lastError}", TunnelStatus.CONNECTED, state.status)
                return state
            }
        }
        runOnMain { manager.connect(id) }
        return waitForConnected(id, CONNECT_TIMEOUT)
    }

    /**
     * Connect [id], expecting it to fail for a reason that is the app's
     * (retrying the transient ones as [connectAndWait] does); its error.
     */
    fun connectExpectingFailure(id: UUID): String {
        repeat(CONNECT_ATTEMPTS) {
            runOnMain { manager.connect(id) }
            val state = waitForSettled(id, CONNECT_TIMEOUT)
            assertEquals("connected where it should not", TunnelStatus.DISCONNECTED, state.status)
            if (!isTransient(state.lastError)) return state.lastError!!
        }
        error("only transient failures in $CONNECT_ATTEMPTS attempts: ${manager.state.value.lastError}")
    }

    private const val CONNECT_ATTEMPTS = 3

    private fun isTransient(error: String?): Boolean =
        error != null && ("failed to come online" in error || "No addressing information" in error)

    /** Waits for [id] to be connected or to have failed. */
    private fun waitForSettled(id: UUID, timeoutMs: Long): TunnelState =
        waitFor(timeoutMs, "the tunnel to connect or fail") {
            manager.state.value.takeIf {
                it.profileId == id && it.pendingProfileId == null &&
                    (it.status == TunnelStatus.CONNECTED || it.status == TunnelStatus.DISCONNECTED)
            }
        }

    /** Waits for [id] to be connected, failing on a session that ended instead. */
    fun waitForConnected(id: UUID, timeoutMs: Long): TunnelState {
        val state = waitForSettled(id, timeoutMs)
        assertEquals("the tunnel didn't connect: ${state.lastError}", TunnelStatus.CONNECTED, state.status)
        return state
    }

    fun disconnectAndWait() {
        runOnMain { manager.disconnect() }
        waitFor(30_000, "the tunnel to disconnect") {
            manager.state.value.takeIf { it.status == TunnelStatus.DISCONNECTED && it.pendingProfileId == null }
        }
    }

    fun <T : Any> waitFor(timeoutMs: Long, what: String, probe: () -> T?): T {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            probe()?.let { return it }
            check(System.currentTimeMillis() < deadline) {
                "timed out after ${timeoutMs}ms waiting for $what (state ${manager.state.value})"
            }
            Thread.sleep(250)
        }
    }

    /** [attempt] until it returns, for up to [timeoutMs]; then its last failure, a failed assertion included. */
    fun <T> retry(timeoutMs: Long, attempt: () -> T): T {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            try {
                return attempt()
            } catch (e: Exception) {
                if (System.currentTimeMillis() > deadline) throw e
            } catch (e: AssertionError) {
                if (System.currentTimeMillis() > deadline) throw e
            }
            Thread.sleep(1_000)
        }
    }

    // --- HTTP -------------------------------------------------------------

    data class Response(val status: Int, val body: String)

    /** One HTTP/1.0 request to [host]:[port] (an address literal), and the whole response. */
    fun http(host: String, port: Int, path: String = "/", method: String = "GET", timeoutMs: Int = 15_000): Response =
        Socket().use { s ->
            s.connect(InetSocketAddress(host, port), timeoutMs)
            s.soTimeout = timeoutMs
            val authority = if (':' in host) "[$host]:$port" else "$host:$port"
            s.getOutputStream().write("$method $path HTTP/1.0\r\nHost: $authority\r\nContent-Length: 0\r\n\r\n".toByteArray())
            val raw = s.getInputStream().readBytes().decodeToString()
            val status = raw.substringBefore("\r\n").split(' ').getOrNull(1)?.toIntOrNull()
                ?: throw IOException("not an HTTP response: ${raw.take(200)}")
            Response(status, raw.substringAfter("\r\n\r\n", ""))
        }

    /** GET a fixture page from the site at [host], retrying until it answers with [text]. */
    fun getSite(host: String, path: String = "/", text: String = HOME_TEXT, timeoutMs: Long = 30_000): String =
        retry(timeoutMs) {
            val response = http(host, sitePort, path)
            check(response.status == 200 && text in response.body) { "$host$path answered ${response.status}: ${response.body.take(200)}" }
            response.body
        }

    /** Sends [method] [path] to the control endpoint at [host]; the body of its 200. */
    fun control(method: String, path: String, host: String = SITE_IP): String = retry(30_000) {
        val response = http(host, controlPort, path, method)
        check(response.status == 200) { "control $method $path: ${response.status} ${response.body}" }
        response.body
    }

    fun serverLog(server: String): String = control("GET", "/$server/log")

    fun dnsLog(): String = control("GET", "/dns/log")

    fun assertAnswered(expected: String, response: Response) {
        assertEquals("status of ${response.body.take(200)}", 200, response.status)
        assertTrue("expected \"$expected\" in: ${response.body.take(200)}", expected in response.body)
    }
}
