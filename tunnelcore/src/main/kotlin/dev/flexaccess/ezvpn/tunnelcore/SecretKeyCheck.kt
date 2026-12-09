package dev.flexaccess.ezvpn.tunnelcore

import org.json.JSONException
import org.json.JSONObject

/**
 * Why the core refused a secret key ("mldsa87-sec:…"). A secret key ends in a
 * checksum, so the core tells one that was mistyped from something that is
 * not a secret key at all; [message] says what to do about each, and repeats
 * nothing of the key.
 */
enum class SecretKeyRefusal(val message: String) {
    /** It has a secret key's shape and its checksum does not match. */
    MISTYPED("The secret key's checksum does not match: check it for a mistyped character."),

    /** It is not a secret key: another prefix, characters or length. */
    MALFORMED("Not a valid secret key (expected mldsa87-sec: and 48 more characters)."),
}

/** What the core makes of a secret key. */
sealed interface SecretKeyCheck {
    /** It is a key, with this public key ID ("mldsa87-id:…"). */
    data class Valid(val publicKeyId: String) : SecretKeyCheck

    /** It is not a key. */
    data class Refused(val why: SecretKeyRefusal) : SecretKeyCheck

    /**
     * The check itself failed (the key library on a well-formed key, or an
     * answer that is none of the core's), which says nothing about the key:
     * a stored one must be kept. [reason] is the failure alone, with no full
     * stop: whoever shows it says what could not be done.
     */
    data class Failed(val reason: String) : SecretKeyCheck

    companion object {
        /**
         * The native library's `clientPublicKeyId` document:
         * `{"public_key_id":"mldsa87-id:…"}`, or `{"refused":"mistyped"}` or
         * `{"refused":"malformed"}` for text that is not a key.
         */
        fun decode(json: String): SecretKeyCheck {
            val obj = try {
                JSONObject(json)
            } catch (_: JSONException) {
                return unexpected
            }
            // One field or the other, each a string: anything else is not
            // the core's answer, and must not pass for a key or a refusal.
            val publicKeyId = obj.opt("public_key_id")
            val refused = obj.opt("refused")
            return when {
                publicKeyId is String && publicKeyId.isNotEmpty() && refused == null -> Valid(publicKeyId)
                publicKeyId != null -> unexpected
                refused == "mistyped" -> Refused(SecretKeyRefusal.MISTYPED)
                refused == "malformed" -> Refused(SecretKeyRefusal.MALFORMED)
                else -> unexpected
            }
        }

        /** The native call threw [message], the core's own words for the failure. */
        fun failed(message: String?): SecretKeyCheck = Failed(message?.trim()?.trimEnd('.')?.takeIf { it.isNotEmpty() } ?: "unknown error")

        private val unexpected = Failed("the core's answer was not understood")
    }
}
