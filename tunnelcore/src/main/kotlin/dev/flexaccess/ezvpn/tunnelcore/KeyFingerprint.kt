package dev.flexaccess.ezvpn.tunnelcore

import java.security.MessageDigest
import java.util.Base64

/**
 * `SHA384:` fingerprints of FlexAccess ML-DSA-87 keys: the SHA-384 of the raw
 * public key, written `SHA384:` and 64 unpadded base64url characters (the
 * shared flexaccess-keys format).
 *
 * A profile pins its server's fingerprint, which the core checks the server's
 * proof against on every connection. A public key is about 3.5 KB of text, so
 * the app shows a key by its fingerprint, which is also how the server's log
 * names the client key that connects.
 *
 * Only the text format is handled here; keys are still made and parsed by the
 * core.
 */
object KeyFingerprint {
    const val PREFIX = "SHA384:"
    private const val PUBLIC_KEY_PREFIX = "mldsa87-pub:"
    private const val HASH_LENGTH = 48
    private const val PUBLIC_KEY_LENGTH = 2592

    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private val decoder = Base64.getUrlDecoder()

    /**
     * Why [text] (trimmed) is not a fingerprint, or null when it is one. The
     * core does the same check; this one lets the editor say so on save.
     */
    fun validationError(text: String): String? {
        val trimmed = text.trim()
        val encoded = trimmed.removePrefix(PREFIX)
        if (encoded == trimmed) return "The server key fingerprint must start with $PREFIX"
        val bytes = decodeUnpadded(encoded)
            ?: return "The server key fingerprint is not valid base64url after $PREFIX"
        if (bytes.size != HASH_LENGTH) return "The server key fingerprint is too ${if (bytes.size < HASH_LENGTH) "short" else "long"}"
        return null
    }

    /**
     * The fingerprint of a public key (`mldsa87-pub:…`, with or without a
     * trailing comment), or null when it is not one.
     */
    fun ofPublicKey(publicKey: String): String? {
        val token = publicKey.trim().substringBefore(' ')
        val encoded = token.removePrefix(PUBLIC_KEY_PREFIX)
        if (encoded == token) return null
        val raw = decodeUnpadded(encoded)?.takeIf { it.size == PUBLIC_KEY_LENGTH } ?: return null
        return PREFIX + encoder.encodeToString(MessageDigest.getInstance("SHA-384").digest(raw))
    }

    /** Unpadded base64url only, as the Rust side writes and reads it. */
    private fun decodeUnpadded(encoded: String): ByteArray? {
        if (encoded.isEmpty() || '=' in encoded) return null
        return runCatching { decoder.decode(encoded) }.getOrNull()
    }
}
