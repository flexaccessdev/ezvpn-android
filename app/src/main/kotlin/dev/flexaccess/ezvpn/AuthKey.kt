package dev.flexaccess.ezvpn

import org.json.JSONObject

/**
 * Client auth keypair primitives, via the Rust FFI. A secret key
 * ("mldsa87-sec:…", an ML-DSA-87 seed) authenticates the tunnel handshake;
 * its authorized-keys entry ("mldsa87-sha384:…", the public key's SHA-384,
 * 79 characters) is not a secret — it's what the user puts on the server's
 * authorized_keys file, and it's re-derived from the secret whenever needed
 * rather than stored. The app's named key list lives in [AuthKeyStore].
 * Keys are never generated or parsed in Kotlin: the shared FlexAccess key
 * format is owned by the Rust side.
 */
object AuthKey {
    data class Keypair(val secretKey: String, val authorizedKey: String)

    /** Generate a fresh ML-DSA-87 keypair; null only if the system RNG failed. */
    fun generate(): Keypair? {
        val json = runCatching { EzvpnNative.generateClientKey() }.getOrNull() ?: return null
        val obj = runCatching { JSONObject(json) }.getOrNull() ?: return null
        val secret = obj.optString("secret_key", "")
        val entry = obj.optString("authorized_key", "")
        if (secret.isEmpty() || entry.isEmpty()) return null
        return Keypair(secret, entry)
    }

    /**
     * The authorized-keys entry of `secret`, or null when it isn't a valid
     * secret key (the native side throws for an unparsable secret; a failure
     * to reach it at all is treated the same way, as in [generate]).
     */
    fun authorizedKey(secret: String): String? {
        if (secret.isEmpty()) return null
        return runCatching { EzvpnNative.clientAuthorizedKey(secret) }.getOrNull()
    }
}
