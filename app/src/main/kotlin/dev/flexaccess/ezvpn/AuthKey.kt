package dev.flexaccess.ezvpn

import dev.flexaccess.ezvpn.tunnelcore.SecretKeyCheck
import org.json.JSONObject

/**
 * Client auth keypair primitives, via the Rust FFI. A secret key
 * ("mldsa87-sec:…", an ML-DSA-87 seed) authenticates the tunnel handshake;
 * its public key ID ("mldsa87-id:…", the public key's SHA-384 and a checksum,
 * 81 characters) is not a secret — it's what the user adds to the server's
 * authorized_clients file, and it's re-derived from the secret whenever needed
 * rather than stored. The app's named key list lives in [AuthKeyStore].
 * Keys are never generated or parsed in Kotlin: the shared FlexAccess key
 * format is owned by the Rust side.
 */
object AuthKey {
    data class Keypair(val secretKey: String, val publicKeyId: String)

    /** Generate a fresh ML-DSA-87 keypair; null only if the system RNG failed. */
    fun generate(): Keypair? {
        val json = runCatching { EzvpnNative.generateClientKey() }.getOrNull() ?: return null
        val obj = runCatching { JSONObject(json) }.getOrNull() ?: return null
        val secret = obj.optString("secret_key", "")
        val publicKeyId = obj.optString("public_key_id", "")
        if (secret.isEmpty() || publicKeyId.isEmpty()) return null
        return Keypair(secret, publicKeyId)
    }

    /**
     * What the core makes of `secret`, which it trims first: its public key
     * ID, or which refusal it gets — that makes this the validator for a
     * pasted key. The core says which; nothing is read out of a message. A
     * check that itself failed (the native call threw: the key library on a
     * well-formed key, or it came back with nothing) is
     * [SecretKeyCheck.Failed], never a refusal, so a stored key is not taken
     * for something that is no key.
     */
    fun check(secret: String): SecretKeyCheck = try {
        SecretKeyCheck.decode(EzvpnNative.clientPublicKeyId(secret))
    } catch (e: RuntimeException) {
        SecretKeyCheck.failed(e.message)
    }
}
