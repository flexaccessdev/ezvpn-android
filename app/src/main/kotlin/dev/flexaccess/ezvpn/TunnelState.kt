package dev.flexaccess.ezvpn

import dev.flexaccess.ezvpn.tunnelcore.TunnelRuntimeInfo
import java.util.UUID

enum class TunnelStatus {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    /** The session was lost; the core is reconnecting it on the same interface. */
    RECONNECTING,
    DISCONNECTING,
    ;

    val isInOperation: Boolean get() = this != DISCONNECTED

    /** The interface is up: connected, or reconnecting with the routes kept. */
    val isUp: Boolean get() = this == CONNECTED || this == RECONNECTING
}

/**
 * What the one VPN session is doing right now, as the UI sees it. The service
 * owns at most one session; `profileId` names the profile it is operating (or,
 * once disconnected, the one whose `lastError` this is).
 */
data class TunnelState(
    val profileId: UUID? = null,
    val status: TunnelStatus = TunnelStatus.DISCONNECTED,
    /** What was actually applied to the interface; set while connected. */
    val runtimeInfo: TunnelRuntimeInfo? = null,
    val connectedAtMillis: Long? = null,
    /** Why the session is reconnecting; set while [TunnelStatus.RECONNECTING]. */
    val reconnectReason: String? = null,
    /**
     * Why the session stands by (a split-tunnel route overlaps a network the
     * device is on); its interface then carries no routes. Set while up.
     */
    val standbyReason: String? = null,
    /** Why the last session ended (or failed to start); cleared on the next connect. */
    val lastError: String? = null,
    /** A profile queued to connect once the current session has stopped. */
    val pendingProfileId: UUID? = null,
) {
    fun statusOf(id: UUID): TunnelStatus =
        if (profileId == id) status else TunnelStatus.DISCONNECTED

    fun isWaiting(id: UUID): Boolean = pendingProfileId == id

    /** Why `id` stands by, while its session is up and standing by. */
    fun standbyOf(id: UUID): String? =
        standbyReason?.takeIf { profileId == id && status.isUp }
}
