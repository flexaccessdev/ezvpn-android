package dev.flexaccess.ezvpn

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.flexaccess.ezvpn.E2e.HOME_TEXT
import dev.flexaccess.ezvpn.E2e.RECONNECT_TIMEOUT
import dev.flexaccess.ezvpn.E2e.SITE
import dev.flexaccess.ezvpn.E2e.SITE_IP
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A first connect to a server that is down waits for it, as the CLI does,
 * instead of failing; a disconnect ends that wait, and a network change
 * during it starts the connect again on the new network.
 */
@RunWith(AndroidJUnit4::class)
class FirstConnectE2eTest {
    @Before
    fun setUp() = E2e.assumeServers()

    @After
    fun tearDown() = E2e.disconnectAndWait()

    @Test
    fun aFirstConnectWaitsForTheServerAndADisconnectEndsTheWait() {
        val key = E2e.reset()
        val profile = E2e.addProfile(SITE, key)
        E2e.connectAndWait(profile.id)

        // The control endpoint is reached only through the tunnel: ask for the
        // pause while connected, then go down with the server.
        E2e.control("POST", "/$SITE/pause/$PAUSE_SECONDS")
        val pausedAt = SystemClock.elapsedRealtime()
        E2e.waitFor(30_000, "the session to be lost") {
            E2e.manager.state.value.takeIf { it.status == TunnelStatus.RECONNECTING }
        }
        E2e.disconnectAndWait()

        // A connect while the server is down keeps trying.
        E2e.runOnMain { E2e.manager.connect(profile.id) }
        Thread.sleep(WAITING_MILLIS)
        assertEquals("a connect to a down server gave up", TunnelStatus.CONNECTING, E2e.manager.state.value.status)
        assertEquals(1, EzvpnVpnService.connectsInFlight.get())

        // A disconnect ends the retries, without an error: the native connect
        // returns too (after its bounded cleanup), long before the server is back.
        E2e.runOnMain { E2e.manager.disconnect() }
        E2e.waitFor(STOP_MILLIS, "the retries to end") {
            E2e.manager.state.value.takeIf { it.status == TunnelStatus.DISCONNECTED && it.pendingProfileId == null }
        }
        E2e.waitFor(NATIVE_STOP_MILLIS, "the native connect to return") {
            true.takeIf { EzvpnVpnService.connectsInFlight.get() == 0 }
        }
        assertTrue(
            "the native connect outlived the server's pause",
            SystemClock.elapsedRealtime() < pausedAt + PAUSE_SECONDS * 1_000,
        )
        assertEquals(null, E2e.manager.state.value.lastError)

        // Connected again only once the server is back, by the same connect.
        E2e.runOnMain { E2e.manager.connect(profile.id) }
        val connected = E2e.waitForConnected(profile.id, PAUSE_SECONDS * 1_000 + RECONNECT_TIMEOUT)
        assertTrue(
            "connected before the server came back",
            connected.connectedAtMillis!! >= pausedAt + PAUSE_SECONDS * 1_000,
        )
        assertTrue(HOME_TEXT in E2e.getSite(SITE_IP))
    }

    @Test
    fun aNetworkChangeDuringTheWaitConnectsAgainOnTheNewNetwork() {
        val key = E2e.reset()
        val profile = E2e.addProfile(SITE, key)
        E2e.connectAndWait(profile.id)
        E2e.control("POST", "/$SITE/pause/$PAUSE_SECONDS")
        val pausedAt = SystemClock.elapsedRealtime()
        E2e.waitFor(30_000, "the session to be lost") {
            E2e.manager.state.value.takeIf { it.status == TunnelStatus.RECONNECTING }
        }
        E2e.disconnectAndWait()

        E2e.runOnMain { E2e.manager.connect(profile.id) }
        Thread.sleep(WAITING_MILLIS)
        assertEquals(TunnelStatus.CONNECTING, E2e.manager.state.value.status)
        val begun = EzvpnVpnService.connectsBegun.get()
        try {
            // Off Wi-Fi: the waiting connect is ended and begun again on cellular.
            E2e.setWifi(false)
            E2e.waitFor(STOP_MILLIS * 2, "the connect to begin again") {
                true.takeIf { EzvpnVpnService.connectsBegun.get() > begun }
            }
            E2e.waitFor(NATIVE_STOP_MILLIS, "only the new connect to be left") {
                true.takeIf { EzvpnVpnService.connectsInFlight.get() == 1 }
            }
            assertEquals(TunnelStatus.CONNECTING, E2e.manager.state.value.status)
            assertEquals(null, E2e.manager.state.value.lastError)

            // And it is the one that comes up once the server is back.
            val connected = E2e.waitForConnected(profile.id, PAUSE_SECONDS * 1_000 + RECONNECT_TIMEOUT)
            assertTrue(connected.connectedAtMillis!! >= pausedAt + PAUSE_SECONDS * 1_000)
            assertTrue(HOME_TEXT in E2e.getSite(SITE_IP))
        } finally {
            E2e.setWifi(true)
        }
    }

    private companion object {
        const val PAUSE_SECONDS = 45L
        const val WAITING_MILLIS = 10_000L
        const val STOP_MILLIS = 5_000L

        /** A disconnect, then the connect's bounded close of its endpoint. */
        const val NATIVE_STOP_MILLIS = 12_000L
    }
}
