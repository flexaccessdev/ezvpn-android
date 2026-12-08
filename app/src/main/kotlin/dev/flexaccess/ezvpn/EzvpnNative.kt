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
 *     A lost session is reconnected in place; [state] reports it.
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

    /** `{"authorized_key":"mldsa87-sha384:…","created":…,"secret_key":"mldsa87-sec:…"}`. */
    @JvmStatic external fun generateClientKey(): String

    /**
     * The authorized-keys entry (`mldsa87-sha384:…`, the public key's SHA-384)
     * of a secret key; throws for one that doesn't parse.
     */
    @JvmStatic external fun clientAuthorizedKey(secret: String): String

    /** Connect and handshake; returns the handle. Blocks for seconds: off the main thread. */
    @JvmStatic external fun connect(configJson: String): Long

    /** The network-config JSON the handle's connect returned. */
    @JvmStatic external fun networkConfig(handle: Long): String

    /** Start the data loop on the fd (dup'ed before this returns). */
    @JvmStatic external fun run(handle: Long, tunFd: Int)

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
