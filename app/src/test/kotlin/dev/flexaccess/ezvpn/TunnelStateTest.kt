package dev.flexaccess.ezvpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class TunnelStateTest {
    private val a = UUID.randomUUID()
    private val b = UUID.randomUUID()

    @Test
    fun statusIsPerProfile() {
        val state = TunnelState(profileId = a, status = TunnelStatus.CONNECTED)
        assertEquals(TunnelStatus.CONNECTED, state.statusOf(a))
        assertEquals(TunnelStatus.DISCONNECTED, state.statusOf(b))
        assertTrue(TunnelStatus.CONNECTING.isInOperation)
        assertTrue(TunnelStatus.DISCONNECTING.isInOperation)
        assertFalse(TunnelStatus.DISCONNECTED.isInOperation)
    }

    @Test
    fun standbyShowsOnlyWhileUp() {
        val reason = "split-tunnel route 10.0.0.0/8 overlaps current network 10.1.0.0/16 on wlan0"
        val up = TunnelState(profileId = a, status = TunnelStatus.CONNECTED, standbyReason = reason)
        assertEquals(reason, up.standbyOf(a))
        assertEquals(null, up.standbyOf(b))
        assertEquals(reason, up.copy(status = TunnelStatus.RECONNECTING).standbyOf(a))
        assertEquals(null, up.copy(status = TunnelStatus.DISCONNECTING).standbyOf(a))
    }

    @Test
    fun queuedProfileIsWaiting() {
        val state = TunnelState(profileId = a, status = TunnelStatus.DISCONNECTING, pendingProfileId = b)
        assertTrue(state.isWaiting(b))
        assertFalse(state.isWaiting(a))
        assertEquals(TunnelStatus.DISCONNECTED, state.statusOf(b))
    }
}
