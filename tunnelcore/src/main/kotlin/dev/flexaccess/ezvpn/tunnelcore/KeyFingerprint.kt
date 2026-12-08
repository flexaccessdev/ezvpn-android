package dev.flexaccess.ezvpn.tunnelcore

import java.util.Base64

/**
 * `SHA384:` fingerprints of FlexAccess ML-DSA-87 keys: the SHA-384 of the raw
 * public key, written `SHA384:` and 64 unpadded base64url characters (the
 * shared flexaccess-keys format).
 *
 * A profile pins its server's fingerprint, which the core checks the server's
 * proof against on every connection. (A client key goes by its
 * `mldsa87-sha384:` authorized-keys entry instead, which the core derives.)
 *
 * Only the text format is handled here; keys are still made and parsed by the
 * core.
 */
object KeyFingerprint {
    const val PREFIX = "SHA384:"
    private const val HASH_LENGTH = 48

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

    /** Unpadded base64url only, as the Rust side writes and reads it. */
    private fun decodeUnpadded(encoded: String): ByteArray? {
        if (encoded.isEmpty() || '=' in encoded) return null
        return runCatching { decoder.decode(encoded) }.getOrNull()
    }
}
