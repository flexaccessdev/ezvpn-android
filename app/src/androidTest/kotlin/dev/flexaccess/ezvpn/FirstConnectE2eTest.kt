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
 * instead of failing, and a disconnect ends that wait at once.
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

        // A disconnect ends the retries at once, without an error.
        val disconnectAt = System.currentTimeMillis()
        E2e.runOnMain { E2e.manager.disconnect() }
        E2e.waitFor(STOP_MILLIS, "the retries to end") {
            E2e.manager.state.value.takeIf { it.status == TunnelStatus.DISCONNECTED && it.pendingProfileId == null }
        }
        assertTrue("the disconnect waited for an attempt", System.currentTimeMillis() - disconnectAt < STOP_MILLIS)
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

    private companion object {
        const val PAUSE_SECONDS = 45L
        const val WAITING_MILLIS = 10_000L
        const val STOP_MILLIS = 5_000L
    }
}
