package dev.flexaccess.ezvpn

import android.content.Context

/**
 * The JNI surface of libezvpn.so (../ezvpn's `src/ffi_android.rs`). The Rust
 * symbol names are bound to exactly this class, so it must stay
 * `dev.flexaccess.ezvpn.EzvpnNative` whatever the applicationId is.
 *
 * Failures throw [IllegalStateException] with the core's message. JSON shapes
 * are the ones ezvpn's `ios/ezvpn.h` documents, plus the Android-only
 * `dns_proxy` config object. One session at a time:
 *  1. [connect] — connect + handshake (blocks; call off the main thread);
 *     [networkConfig] then has what the server assigned.
 *  2. [run] — hand the `VpnService.Builder.establish()` fd to the data loop.
 *     A lost session is reconnected in place; [state] reports it. [swapTun]
 *     moves it onto a newly established interface, [networkChanged] reports
 *     a network change.
 *  3. [stop] — exactly once per successful connect, and never while another
 *     call on the handle is in flight ([EzvpnVpnService] makes every call on
 *     a handle from its one session thread).
 */
object EzvpnNative {
    init {
        System.loadLibrary("ezvpn")
    }

    /**
     * One-time process setup: logcat logging (tag `ezvpn`) and the JVM/context
     * registration iroh's Android DNS and interface discovery need. Call from
     * `Application.onCreate` before any other entry point. Idempotent.
     */
    @JvmStatic external fun init(context: Context)

    /**
     * The VPN protocol this library speaks. A client reaches a server only when
     * it matches the server's `ezvpn --version` ("ezvpn 0.0.77 (protocol 8)"),
     * whatever the two core releases are; the footer shows it.
     */
    @JvmStatic external fun protocolVersion(): Int

    /** `{"created":…,"public_key_id":"mldsa87-id:…","secret_key":"mldsa87-sec:…"}`. */
    @JvmStatic external fun generateClientKey(): String

    /**
     * What the core makes of a secret key, trimmed first:
     * `{"public_key_id":"mldsa87-id:…"}` (the public key's SHA-384 and a
     * checksum), or `{"refused":"mistyped"}` or `{"refused":"malformed"}` for
     * text that is not a key (see `tunnelcore.SecretKeyCheck`). Throws only
     * when the key library fails on a well-formed key, which says nothing
     * about the key.
     */
    @JvmStatic external fun clientPublicKeyId(secret: String): String

    /**
     * Connect and handshake; returns the handle. A server that is down or not
     * up yet is retried with backoff, so this blocks until it connects, fails
     * for good (throws), or [connectCancel] ends it (throws "Connect
     * cancelled"): off the main thread. [cancel] is from [connectCancelNew],
     * or 0 for none.
     */
    @JvmStatic external fun connect(configJson: String, cancel: Long): Long

    /** A cancel for [connect]. Free it with [connectCancelFree] once that connect has returned. */
    @JvmStatic external fun connectCancelNew(): Long

    /** Ends the [connect] given [cancel]. Any thread, more than once; 0 is a no-op. */
    @JvmStatic external fun connectCancel(cancel: Long)

    /** Frees [cancel], once its [connect] has returned and no [connectCancel] on it runs. 0 is a no-op. */
    @JvmStatic external fun connectCancelFree(cancel: Long)

    /** The network-config JSON the handle's connect returned. */
    @JvmStatic external fun networkConfig(handle: Long): String

    /** Start the data loop on the fd (dup'ed before this returns). */
    @JvmStatic external fun run(handle: Long, tunFd: Int)

    /**
     * Move the running loop onto the fd of a newly established interface (the
     * way to change routes on Android); the session carries on. The fd is
     * dup'ed before this returns, so the caller may then close it and the
     * previous one. Throws before [run]; once the loop has ended the fd is
     * only dropped, and [state] reports the end.
     */
    @JvmStatic external fun swapTun(handle: Long, tunFd: Int)

    /** Tell the core the device's networks changed, so iroh re-probes its paths now. */
    @JvmStatic external fun networkChanged(handle: Long)

    /**
     * The run loop's latest state:
     * `{"state":"up"|"reconnecting"|"ended"|"reconfigure","message":…}`
     * (see `tunnelcore.RunState`). `ended` and `reconfigure` are final.
     */
    @JvmStatic external fun state(handle: Long): String

    /** The live iroh path / custom-relay snapshot JSON. Blocks on relay health checks. */
    @JvmStatic external fun connPath(handle: Long): String

    @JvmStatic external fun stop(handle: Long)
}
