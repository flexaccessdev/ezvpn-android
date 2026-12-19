package dev.flexaccess.ezvpn

import android.content.Intent
import android.net.ConnectivityManager
import android.net.InetAddresses
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import dev.flexaccess.ezvpn.tunnelcore.DnsProxy
import dev.flexaccess.ezvpn.tunnelcore.DnsProxyRequest
import dev.flexaccess.ezvpn.tunnelcore.IpLiteral
import dev.flexaccess.ezvpn.tunnelcore.NetworkConfig
import dev.flexaccess.ezvpn.tunnelcore.RunState
import dev.flexaccess.ezvpn.tunnelcore.TunnelConfigJson
import dev.flexaccess.ezvpn.tunnelcore.TunnelPlan
import dev.flexaccess.ezvpn.tunnelcore.TunnelProfile
import java.net.Inet6Address
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * The VPN service: the Android counterpart of the packet-tunnel provider. It
 * bridges `VpnService` to the Rust core (libezvpn.so via [EzvpnNative]):
 * connect + handshake first to learn the assigned addresses and bypass set,
 * program the interface from the resulting [TunnelPlan], `establish()` it, and
 * hand the fd to the Rust data loop.
 *
 * The core reconnects a lost session in place on the same interface; the
 * worker polls [EzvpnNative.state] every second and shows that as
 * *Reconnecting…*. When the server hands back different network settings
 * (`reconfigure`) the interface is stale: the service stops the handle and
 * connects afresh on a new one, as the Apple extension does. An `ended` state
 * tears the session down.
 *
 * The session rides through network changes, as on the Apple app and the
 * desktop client: a [NetworkWatch] tells the core (Android gives iroh no way
 * to watch the networks itself) and re-plans the interface. While a
 * split-tunnel route overlaps a network the device is on, the session stands
 * by on an interface with its addresses only ([TunnelPlan.standby]); it
 * resumes on its own once the overlap is gone. Android changes an
 * interface's routes only by establishing a new one, so each change
 * establishes the new interface and moves the running session onto it
 * ([EzvpnNative.swapTun]).
 *
 * Everything that touches the session runs on one worker thread, so stop,
 * the connect continuation, the state poll, and path queries never race
 * into a double `stop` (which would double-free the handle). The blocking
 * `connect` itself runs on its own thread — parking the worker on it would
 * also park the disconnect the user taps while a connect to an offline server
 * is still timing out — and re-checks on the worker whether it was stopped
 * meanwhile.
 *
 * No foreground notification: the system binds the service while the
 * interface is established, which keeps the process alive (the WireGuard app
 * relies on the same).
 */
class EzvpnVpnService : VpnService() {
    private class Session(val profileId: UUID) {
        var handle = 0L
        /** The cancel of the connect in flight (it retries while the server is unreachable), or 0. */
        var connectCancel = 0L
        /** The underlying networks when that connect began (see [underlyingNetworks]). */
        var connectNetworks: Set<String> = emptySet()
        var tun: ParcelFileDescriptor? = null
        /** What [tun] was established from. */
        var plan: TunnelPlan? = null
        var stopRequested = false
        var watch: NetworkWatch? = null
        /** The pending re-plan after a burst of network callbacks. */
        var recheck: ScheduledFuture<*>? = null
        var poll: ScheduledFuture<*>? = null
        /** Whether the last poll saw the core reconnecting. */
        var reconnecting = false
        /** What the server assigned to the current handle. */
        var net: NetworkConfig? = null
        /** Why [plan] is the standby plan, or null when it is the full one. */
        var standby: String? = null
        /** The underlying resolvers the split-DNS forwarder was given at connect. */
        var dnsFallback: List<String> = emptyList()
    }

    private lateinit var manager: TunnelsManager
    private lateinit var worker: ScheduledExecutorService
    private var current: Session? = null
    private val connectivity: ConnectivityManager? by lazy { getSystemService(ConnectivityManager::class.java) }

    override fun onCreate() {
        super.onCreate()
        manager = TunnelsManager.get(this)
        worker = Executors.newSingleThreadScheduledExecutor { Thread(it, "ezvpn-vpn") }
        instance = this
    }

    /**
     * Run [block] on the worker. False once the service is destroyed and the
     * worker shut down: a network callback or a connect can still land
     * after that, and has nothing to do.
     */
    private fun post(block: () -> Unit): Boolean = try {
        worker.execute(block)
        true
    } catch (e: RejectedExecutionException) {
        Log.i(TAG, "service gone, dropped a late task")
        false
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val id = intent?.getStringExtra(EXTRA_PROFILE_ID)?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            ?: manager.profileStore.lastProfileId
        if (intent == null) Log.i(TAG, "started by the system (always-on): profile $id")
        post { startTunnel(id) }
        return START_NOT_STICKY
    }

    /** The user turned the VPN off in Settings, or another VPN app took over. */
    override fun onRevoke() {
        post { current?.let { teardown(it, "VPN permission was revoked.") } }
    }

    override fun onDestroy() {
        instance = null
        worker.execute { current?.let { teardown(it, null) } }
        worker.shutdown()
        super.onDestroy()
    }

    fun disconnect() {
        post { current?.let { teardown(it, null) } }
    }

    /** The `connPath` JSON of the running session, or null. Serialized with stop. */
    fun connPathBlocking(): String? = try {
        worker.submit<String?> {
            current?.takeIf { it.handle != 0L }?.let { runCatching { EzvpnNative.connPath(it.handle) }.getOrNull() }
        }.get(3, TimeUnit.SECONDS)
    } catch (e: Exception) {
        null
    }

    // ---------------------------------------------------------------------
    // Worker-thread session lifecycle

    private fun startTunnel(id: UUID?) {
        if (current != null) {
            Log.i(TAG, "connect ignored: a session is already running")
            return
        }
        if (id == null) {
            manager.onDisconnected(null, "No profile to connect.")
            stopSelf()
            return
        }
        val session = Session(id)
        current = session
        manager.onConnecting(id)

        val profile = manager.profileStore.profile(id)
        if (profile == null) {
            teardown(session, "Profile not found.")
            return
        }
        // A profile saved before the server key was pinned has none; say so
        // rather than pass the core an empty fingerprint.
        if (profile.serverFingerprint.isBlank()) {
            teardown(session, "No server key fingerprint: edit the profile and enter the one the server logs at startup.")
            return
        }
        val authKey = try {
            manager.profileStore.authKey(id)
        } catch (e: SecretStoreException) {
            teardown(session, "Couldn't read the auth key: ${e.message}")
            return
        }
        if (authKey.isNullOrEmpty()) {
            teardown(session, "The profile has no auth key; edit it and pick one.")
            return
        }
        val cm = connectivity
        if (cm == null) {
            teardown(session, "The connectivity service is unavailable.")
            return
        }
        // An overlap with the network the device is on is checked after the
        // handshake, for the families the server assigned: the session then
        // comes up on standby rather than refusing to start.
        beginConnect(session, profile, authKey, cm)
    }

    /**
     * Build the config and run the blocking connect on its own thread; the
     * worker continues in [afterConnect]. Also how a `reconfigure` connects
     * afresh, on the same session.
     */
    private fun beginConnect(
        session: Session,
        profile: TunnelProfile,
        authKey: String,
        cm: ConnectivityManager,
        networks: Set<String> = underlyingNetworks(cm),
    ) {
        // The connect waits for an unreachable server, and its endpoint takes
        // the networks as they are now: a change meanwhile starts it again
        // (see [recheck]), so the networks are watched from here on. A
        // reconnect afresh passes the snapshot its held interface was planned
        // from, so a change since then counts too.
        session.connectNetworks = networks
        connectsBegun.incrementAndGet()
        if (session.watch == null) {
            session.watch = NetworkWatch(cm) {
                post { scheduleRecheck(session, profile, authKey) }
            }.also { it.start() }
        }
        val relayToken = runCatching { manager.profileStore.relayAuthToken(profile.id) }.getOrNull()

        // Split DNS (match domains) needs the in-tunnel forwarder: give the core
        // the underlying network's resolvers and sockets that bypass the VPN to
        // reach them (protect() works before establish(), and on a socket made
        // while our interface is up). The resolvers come from the underlying,
        // non-VPN network. The connect thread owns these sockets: the core
        // borrows their fds until connect returns (it keeps its own dups), so
        // they are closed there, never by a teardown racing it.
        val dnsSockets = if (DnsProxy.isEnabled(profile)) {
            listOfNotNull(protectedUdpSocket(OsConstants.AF_INET), protectedUdpSocket(OsConstants.AF_INET6))
        } else {
            emptyList()
        }
        val dnsProxy = if (DnsProxy.isEnabled(profile)) {
            DnsProxyRequest(
                fallbackServers = underlyingDnsServers(cm),
                fallbackFds = dnsSockets.map { it.fd },
            ).also { Log.i(TAG, "split DNS: fallback resolvers ${it.fallbackServers}") }
        } else {
            null
        }
        session.dnsFallback = dnsProxy?.fallbackServers.orEmpty()

        val configJson = TunnelConfigJson.build(profile, authKey, relayToken, dnsProxy)
        // The connect retries while the server is unreachable; a teardown
        // ends it through this cancel. It is freed on the worker, after the
        // connect returned, so never while a teardown may be cancelling it.
        val cancel = EzvpnNative.connectCancelNew()
        session.connectCancel = cancel
        thread(name = "ezvpn-connect") {
            connectsInFlight.incrementAndGet()
            val result = try {
                runCatching { EzvpnNative.connect(configJson, cancel) }
            } finally {
                connectsInFlight.decrementAndGet()
                dnsSockets.forEach { runCatching { it.close() } }
            }
            val posted = post {
                // Another connect replaced this one (see [restartConnect]).
                val superseded = session.connectCancel != cancel
                if (!superseded) session.connectCancel = 0L
                EzvpnNative.connectCancelFree(cancel)
                if (superseded) {
                    result.onSuccess { EzvpnNative.stop(it) }
                } else {
                    afterConnect(session, profile, authKey, result)
                }
            }
            if (!posted) {
                // The service went away meanwhile: nobody else holds this
                // handle, and the cancel is ours once the worker's last
                // teardown is done with it.
                result.onSuccess { EzvpnNative.stop(it) }
                if (worker.awaitTermination(10, TimeUnit.SECONDS)) EzvpnNative.connectCancelFree(cancel)
            }
        }
    }

    private fun afterConnect(session: Session, profile: TunnelProfile, authKey: String, connected: Result<Long>) {
        val handle = connected.getOrElse { e ->
            if (session.stopRequested || current !== session) return
            Log.e(TAG, "connect failed: ${e.message}")
            teardown(session, "Connect failed: ${e.message}")
            return
        }
        if (session.stopRequested || current !== session) {
            // Stopped while the handshake was in flight: nothing published this
            // handle, so it is ours to free.
            EzvpnNative.stop(handle)
            return
        }
        session.handle = handle
        val result = runCatching { EzvpnNative.networkConfig(handle) }.getOrDefault("")
        Log.i(TAG, "handshake result: $result")

        val net = NetworkConfig.parse(result)
        if (net == null) {
            teardown(session, "Bad network config from the server: $result")
            return
        }
        val cm = connectivity
        if (cm == null) {
            teardown(session, "The connectivity service is unavailable.")
            return
        }
        // The on-link subnets are read now, before this session's interface
        // exists (a VPN network is skipped anyway), and again on every
        // network change ([recheck]).
        val (plan, standby) = TunnelPlan.forNetworks(net, profile, AndroidLocalNetworks.current(cm))
        plan.warnings.forEach { Log.w(TAG, it) }
        if (plan.remoteAddress == null) {
            teardown(session, "The server assigned no address.")
            return
        }
        standby?.let { Log.w(TAG, "standing by: $it") }

        // On a reconnect afresh the previous interface is still up: the new
        // one replaces it, and the old fd is closed only after that, so the
        // routes never fall back to the underlying network in between.
        val tun = establishInterface(session, profile, plan) ?: return
        session.tun?.let { old -> runCatching { old.close() } }
        session.tun = tun
        session.plan = plan
        session.net = net
        session.standby = standby

        try {
            EzvpnNative.run(handle, tun.fd)
        } catch (e: IllegalStateException) {
            teardown(session, "Couldn't start the tunnel data loop: ${e.message}")
            return
        }
        Log.i(TAG, "tunnel running on fd ${tun.fd}")
        session.reconnecting = false
        session.poll = try {
            worker.scheduleWithFixedDelay({ poll(session, profile, authKey) }, POLL_MILLIS, POLL_MILLIS, TimeUnit.MILLISECONDS)
        } catch (e: RejectedExecutionException) {
            // The service is being destroyed; its queued teardown follows.
            return
        }
        manager.onConnected(profile.id, plan.runtimeInfo(), standby)
        // A network change during the handshake of a reconnect afresh was
        // skipped (no handle ran), and the watch reports nothing new for it.
        scheduleRecheck(session, profile, authKey)
    }

    /**
     * An interface for [plan], or null once the session is torn down because
     * it could not be established. The caller closes the previous one after
     * moving the session onto this.
     */
    private fun establishInterface(session: Session, profile: TunnelProfile, plan: TunnelPlan): ParcelFileDescriptor? {
        val builder = interfaceBuilder(profile, plan, plan.dnsServers.map { InetAddresses.parseNumericAddress(it) })
        val tun = try {
            builder.establish()
        } catch (e: Exception) {
            teardown(session, "Couldn't establish the VPN interface: ${e.message}")
            return null
        }
        if (tun == null) {
            teardown(session, "VPN permission is missing — connect from the app to grant it.")
            return null
        }
        return tun
    }

    /**
     * Re-plan [RECHECK_MILLIS] after the last of a burst of network
     * callbacks (a Wi-Fi handover reports the loss, the new network and its
     * link properties one by one). Worker thread.
     */
    private fun scheduleRecheck(session: Session, profile: TunnelProfile, authKey: String) {
        if (current !== session) return
        session.recheck?.cancel(false)
        session.recheck = try {
            worker.schedule({ recheck(session, profile, authKey) }, RECHECK_MILLIS, TimeUnit.MILLISECONDS)
        } catch (e: RejectedExecutionException) {
            null
        }
    }

    /**
     * The networks changed: tell the core, then re-plan the interface for the
     * networks the device is on now (standby, resume, a full tunnel's local
     * exclusions) and move the session onto a new interface when the plan
     * differs. Under split DNS a change of the underlying resolvers connects
     * afresh instead, since the forwarder took its fallback resolvers at
     * connect. While a connect still waits for the server, a change of the
     * networks starts it again on them ([restartConnect]); the plan is made
     * when it lands. Worker thread.
     */
    private fun recheck(session: Session, profile: TunnelProfile, authKey: String) {
        session.recheck = null
        if (current !== session) return
        val cm = connectivity ?: return
        if (session.handle == 0L) {
            // A connect still waiting for the server: its endpoint, and a held
            // interface's resolvers, are the networks' from when it began.
            if (session.connectCancel != 0L && underlyingNetworks(cm) != session.connectNetworks) {
                restartConnect(session, profile, authKey, cm)
            }
            return
        }
        val net = session.net ?: return
        runCatching { EzvpnNative.networkChanged(session.handle) }
        val (plan, standby) = TunnelPlan.forNetworks(net, profile, AndroidLocalNetworks.current(cm))
        if (DnsProxy.isEnabled(profile)) {
            val fallback = underlyingDnsServers(cm)
            if (fallback.isNotEmpty() && fallback != session.dnsFallback) {
                // Hold the routes for the networks the device is on now: the
                // old ones may capture the new network's resolvers (standby
                // on an overlap), which the new connect needs.
                session.plan = plan
                session.standby = standby
                reconnectAfresh(session, profile, authKey, "the underlying resolvers changed to $fallback")
                return
            }
        }
        if (plan == session.plan && standby == session.standby) return
        val tun = establishInterface(session, profile, plan) ?: return
        try {
            EzvpnNative.swapTun(session.handle, tun.fd)
        } catch (e: IllegalStateException) {
            runCatching { tun.close() }
            teardown(session, "Couldn't move the tunnel to the new interface: ${e.message}")
            return
        }
        session.tun?.let { old -> runCatching { old.close() } }
        session.tun = tun
        session.plan = plan
        when {
            standby != null && session.standby == null -> Log.w(TAG, "standing by: $standby")
            standby == null && session.standby != null -> Log.i(TAG, "overlap gone, routes restored")
            else -> Log.i(TAG, "interface re-planned for the new networks")
        }
        session.standby = standby
        manager.onInterfaceChanged(plan.runtimeInfo(), standby)
    }

    /**
     * The networks changed while a connect waited for the server: end it and
     * connect again on the networks as they are now, holding an interface
     * with their resolvers again for a reconnect afresh. Worker thread.
     */
    private fun restartConnect(session: Session, profile: TunnelProfile, authKey: String, cm: ConnectivityManager) {
        Log.i(TAG, "the networks changed during the connect: connecting again")
        EzvpnNative.connectCancel(session.connectCancel)
        session.connectCancel = 0L
        if (session.tun != null) {
            reconnectAfresh(session, profile, authKey, "the networks changed during the connect")
        } else {
            beginConnect(session, profile, authKey, cm)
        }
    }

    /** One look at the run loop's state. Worker thread. */
    private fun poll(session: Session, profile: TunnelProfile, authKey: String) {
        if (current !== session || session.handle == 0L) return
        val state = try {
            RunState.parse(EzvpnNative.state(session.handle))
        } catch (e: IllegalStateException) {
            RunState.Ended(e.message)
        }
        when (state) {
            RunState.Up -> if (session.reconnecting) {
                session.reconnecting = false
                Log.i(TAG, "session reconnected")
                manager.onReconnected()
            }
            is RunState.Reconnecting -> {
                if (!session.reconnecting) Log.i(TAG, "session lost, reconnecting: ${state.reason}")
                session.reconnecting = true
                manager.onReconnecting(state.reason)
            }
            is RunState.Ended -> teardown(session, state.error ?: "The tunnel was closed.")
            is RunState.Reconfigure ->
                reconnectAfresh(session, profile, authKey, "the server changed network settings: ${state.change}")
        }
    }

    /**
     * The interface is stale (the server handed back different network
     * settings), or the split-DNS forwarder's resolvers are: stop the handle
     * and connect again, keeping the interface (and so the routes) up until
     * the new one replaces it.
     *
     * By design the UI keeps the last connected session's readout (routes,
     * DNS, standby reason; *Reconnecting…* unless it stood by) until the new
     * session lands, a few seconds later, and is not updated for the held
     * interface in between: that one is a stopgap, whose resolvers are the
     * underlying network's and whose forwarder is stopped. The detail screen
     * keeps calling that readout "Active routes", and a session that stood
     * by keeps showing *Standby* rather than *Reconnecting…*: the routes stay
     * held off either way, which is what the status is there to tell.
     */
    private fun reconnectAfresh(session: Session, profile: TunnelProfile, authKey: String, reason: String) {
        Log.i(TAG, "reconnecting afresh: $reason")
        session.poll?.cancel(false)
        session.poll = null
        EzvpnNative.stop(session.handle)
        session.handle = 0L
        manager.onReconnecting(reason)
        val cm = connectivity
        if (cm == null) {
            teardown(session, "The connectivity service is unavailable.")
            return
        }
        // Hold the routes planned for the networks the device is on now, from
        // the last session's addresses (the new one's replace them when it
        // lands): the device may have moved since that plan was made. The
        // snapshot comes first, so a change while planning is one it misses.
        val networks = underlyingNetworks(cm)
        session.net?.let { net ->
            val (plan, standby) = TunnelPlan.forNetworks(net, profile, AndroidLocalNetworks.current(cm))
            session.plan = plan
            session.standby = standby
        }
        val held = holdInterface(session, profile, cm)
        if (held == null) {
            beginConnect(session, profile, authKey, cm, networks)
        } else {
            whenPublished(session, cm, held.toSet(), SystemClock.elapsedRealtime()) {
                // The networks changed while the held interface's resolvers
                // were being published: hold it again for the new ones.
                if (underlyingNetworks(cm) != networks) {
                    reconnectAfresh(session, profile, authKey, "the networks changed during the reconnect")
                } else {
                    beginConnect(session, profile, authKey, cm, networks)
                }
            }
        }
    }

    /**
     * Run [then] on the worker once the active network (ours, as this app is
     * not excluded from its own VPN) lists [dns] as its resolvers, or after
     * [HOLD_PUBLISH_MILLIS] regardless: Android publishes an established
     * interface's link properties after establish() returns, and the next
     * endpoint reads them. Dropped if the session ends meanwhile.
     */
    private fun whenPublished(session: Session, cm: ConnectivityManager, dns: Set<InetAddress>, since: Long, then: () -> Unit) {
        if (session.stopRequested || current !== session) return
        val seen = cm.activeNetwork?.let { cm.getLinkProperties(it) }?.dnsServers?.toSet()
        val waited = SystemClock.elapsedRealtime() - since
        if (seen == dns || waited >= HOLD_PUBLISH_MILLIS) {
            if (seen == dns) {
                Log.i(TAG, "held interface published after ${waited}ms")
            } else {
                Log.w(TAG, "held interface not published after ${waited}ms (active DNS $seen), connecting anyway")
            }
            then()
            return
        }
        try {
            worker.schedule({ whenPublished(session, cm, dns, since, then) }, 50, TimeUnit.MILLISECONDS)
        } catch (e: RejectedExecutionException) {
            Log.i(TAG, "service gone, dropped a late task")
        }
    }

    /**
     * The VPN interface for [plan]: its addresses and routes, the underlay
     * bypass, and [dnsServers] as its resolvers.
     */
    private fun interfaceBuilder(profile: TunnelProfile, plan: TunnelPlan, dnsServers: List<InetAddress>): Builder {
        val builder = Builder().setSession(profile.name).setMtu(plan.mtu)
        plan.address4?.let { builder.addAddress(it.address, 32) }
        plan.address6?.let { builder.addAddress(it.address, 128) }
        (plan.routes4 + plan.routes6).forEach { builder.addRoute(it.address, it.prefixLength) }
        // Underlay hosts stay reachable off-tunnel as throw routes inside the
        // routed prefixes (longest match wins).
        (plan.bypass4 + plan.bypass6).forEach {
            builder.excludeRoute(android.net.IpPrefix(InetAddress.getByAddress(it.bytes), it.prefixLength))
        }
        dnsServers.forEach { builder.addDnsServer(it) }
        // An address family with no address on the interface is blocked for
        // every app by default; we are a split tunnel, so let it bypass instead.
        if (plan.address4 == null) builder.allowFamily(OsConstants.AF_INET)
        if (plan.address6 == null) builder.allowFamily(OsConstants.AF_INET6)
        // Full tunnel: the app's own sockets (the core's transport, including
        // discovery and addresses learned mid-session) stay on the underlying
        // network, so the plan carries no underlay bypass. This also takes the
        // app's UI off the VPN, which has nothing to reach through it.
        if (plan.fullTunnel) builder.addDisallowedApplication(packageName)
        return builder
    }

    /**
     * Between the two sessions of a reconnect afresh, swap the stale interface
     * for one with the same addresses and routes but the underlying network's
     * resolvers. The new session's iroh endpoint resolves its names (discovery,
     * relay hostnames) with the active network's DNS servers, which on the
     * stale interface are the stopped session's proxy or the tunnel's own
     * resolvers, neither answering now. The new session's interface replaces
     * this one; nothing reads it meanwhile, as nothing read the stale one.
     * The resolvers it holds with, or null when it could not.
     *
     * Known trade-off: while held, every app's lookups (match-domain names
     * included) go to the underlying resolvers, as with the VPN off, instead
     * of failing. Keeping them in the tunnel needs the core to take an
     * explicit underlay resolver for its endpoint and flexaccess-iroh's relay
     * probes (see README, reconnect).
     */
    private fun holdInterface(session: Session, profile: TunnelProfile, cm: ConnectivityManager): List<InetAddress>? {
        val plan = session.plan ?: return null
        val dns = underlyingLink(cm)?.dnsServers.orEmpty()
        val held = try {
            interfaceBuilder(profile, plan, dns).establish()
        } catch (e: Exception) {
            Log.w(TAG, "cannot hold the interface for the reconnect: ${e.message}")
            null
        } ?: return null
        session.tun?.let { old -> runCatching { old.close() } }
        session.tun = held
        Log.i(TAG, "holding the interface with the underlying resolvers $dns")
        return dns
    }

    /** Tear the session down (idempotent per session) and report. Worker thread. */
    private fun teardown(session: Session, error: String?) {
        if (current !== session) return
        session.stopRequested = true
        session.poll?.cancel(false)
        session.poll = null
        session.recheck?.cancel(false)
        session.recheck = null
        session.watch?.stop()
        session.watch = null
        if (session.connectCancel != 0L) EzvpnNative.connectCancel(session.connectCancel)
        if (session.handle != 0L) {
            manager.onDisconnecting()
            EzvpnNative.stop(session.handle)
            session.handle = 0L
        }
        // Close our fd only after the data loop is dead; the interface goes
        // away with it.
        runCatching { session.tun?.close() }
        session.tun = null
        session.plan = null
        session.net = null
        session.standby = null
        current = null
        Log.i(TAG, "tunnel stopped" + (error?.let { ": $it" } ?: ""))
        manager.onDisconnected(session.profileId, error)
        stopSelf()
    }

    /**
     * A UDP socket of `family` marked to bypass the VPN (`protect()`), as a
     * ParcelFileDescriptor we own; null when the OS refused.
     */
    private fun protectedUdpSocket(family: Int): ParcelFileDescriptor? {
        return try {
            val fd = Os.socket(family, OsConstants.SOCK_DGRAM, 0)
            try {
                if (family == OsConstants.AF_INET6) {
                    Os.setsockoptInt(fd, OsConstants.IPPROTO_IPV6, OsConstants.IPV6_V6ONLY, 1)
                }
                val pfd = ParcelFileDescriptor.dup(fd)
                if (!protect(pfd.fd)) {
                    pfd.close()
                    Log.w(TAG, "split DNS: protect() refused a fallback socket")
                    null
                } else {
                    pfd
                }
            } finally {
                Os.close(fd)
            }
        } catch (e: ErrnoException) {
            Log.w(TAG, "split DNS: cannot create a fallback socket: ${e.message}")
            null
        } catch (e: java.io.IOException) {
            Log.w(TAG, "split DNS: cannot dup a fallback socket: ${e.message}")
            null
        }
    }

    /**
     * The resolvers of the [underlyingLink], as literals. IPv6 link-local
     * resolvers carry their interface index as `%<index>` so the core can
     * address them.
     */
    private fun underlyingDnsServers(cm: ConnectivityManager): List<String> =
        underlyingLink(cm)?.dnsServers.orEmpty().map { addr ->
            val text = IpLiteral.format(addr.address)
            val scope = (addr as? Inet6Address)?.takeIf { it.isLinkLocalAddress }?.scopeId ?: 0
            if (scope > 0) "$text%$scope" else text
        }

    /**
     * Each non-VPN network with its addresses and resolvers, to tell whether
     * the networks changed since a connect began.
     */
    private fun underlyingNetworks(cm: ConnectivityManager): Set<String> {
        @Suppress("DEPRECATION")
        val networks = cm.allNetworks
        return networks.mapNotNullTo(mutableSetOf()) { network ->
            val caps = cm.getNetworkCapabilities(network) ?: return@mapNotNullTo null
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@mapNotNullTo null
            val link = cm.getLinkProperties(network) ?: return@mapNotNullTo null
            "$network ${link.linkAddresses.map { "${it.address.hostAddress}/${it.prefixLength}" }.sorted()} ${link.dnsServers}"
        }
    }

    /**
     * The network the device would use without us: the first non-VPN network
     * with Internet, Wi-Fi/Ethernet preferred over cellular.
     */
    private fun underlyingLink(cm: ConnectivityManager): LinkProperties? {
        @Suppress("DEPRECATION")
        val candidates = cm.allNetworks.mapNotNull { network ->
            val caps = cm.getNetworkCapabilities(network) ?: return@mapNotNull null
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@mapNotNull null
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return@mapNotNull null
            val link = cm.getLinkProperties(network) ?: return@mapNotNull null
            val rank = if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) 1 else 0
            rank to link
        }
        return candidates.minByOrNull { it.first }?.second
    }

    /**
     * Watches the physical networks while the tunnel runs and reports every
     * change: a network appearing or going away, or one's link properties
     * changing (a new subnet on the same Wi-Fi). Local-only networks (no
     * Internet) count, as [AndroidLocalNetworks] counts them for the overlap
     * check. Our own VPN network is not watched. The callbacks arrive on the system's connectivity thread;
     * [onChange] hands them to the worker. The registration's first burst
     * reports the networks already there, which re-plans to the same plan.
     */
    private class NetworkWatch(
        private val cm: ConnectivityManager,
        private val onChange: () -> Unit,
    ) {
        private val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = onChange()

            override fun onLost(network: Network) = onChange()

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = onChange()
        }

        fun start() {
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                .build()
            cm.registerNetworkCallback(request, callback)
        }

        fun stop() {
            runCatching { cm.unregisterNetworkCallback(callback) }
        }
    }

    companion object {
        private const val TAG = "ezvpn"
        private const val POLL_MILLIS = 1000L

        /** How long the network callbacks must be quiet before a re-plan. */
        private const val RECHECK_MILLIS = 1000L

        /** How long a reconnect afresh waits for the held interface's DNS to show. */
        private const val HOLD_PUBLISH_MILLIS = 2000L
        const val ACTION_CONNECT = "dev.flexaccess.ezvpn.CONNECT"
        const val EXTRA_PROFILE_ID = "profile_id"

        /** Native connects not yet returned, for the e2e tests to see one end. */
        val connectsInFlight = AtomicInteger()

        /** Connects begun, for the e2e tests to see one start again. */
        val connectsBegun = AtomicInteger()

        /** The live service, while one exists (it runs in the app's process). */
        @Volatile
        var instance: EzvpnVpnService? = null
            private set
    }
}
