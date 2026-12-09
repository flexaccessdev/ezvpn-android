package dev.flexaccess.ezvpn.tunnelcore

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The document `EzvpnNative.clientPublicKeyId` returns (the core's
 * `client_public_key_id_json`). The app's e2e ScreensE2eTest holds the
 * linked core to it.
 */
class SecretKeyCheckTest {
    @Test fun aKeysDocumentCarriesItsPublicKeyId() {
        assertEquals(SecretKeyCheck.Valid("mldsa87-id:abc"), SecretKeyCheck.decode("""{"public_key_id":"mldsa87-id:abc"}"""))
    }

    /** The core says which refusal it is; nothing is read out of a message. */
    @Test fun aRefusalSaysWhetherTheKeyWasMistyped() {
        assertEquals(SecretKeyCheck.Refused(SecretKeyRefusal.MISTYPED), SecretKeyCheck.decode("""{"refused":"mistyped"}"""))
        assertEquals(SecretKeyCheck.Refused(SecretKeyRefusal.MALFORMED), SecretKeyCheck.decode("""{"refused":"malformed"}"""))
    }

    /**
     * An answer that is none of the core's is a failed check, never a
     * refusal: a refusal drops a stored key, and this says nothing about one.
     */
    @Test fun anAnswerThatIsNotTheCoresIsAFailedCheck() {
        val notTheCores = listOf(
            "", "nope", "[]", "{}", """{"refused":"expired"}""", """{"refused":null}""", """{"refused":1}""",
            """{"public_key_id":null}""", """{"public_key_id":""}""", """{"public_key_id":123}""",
            // Both fields: a key and a refusal at once is neither.
            """{"public_key_id":"mldsa87-id:abc","refused":"mistyped"}""",
        )
        for (json in notTheCores) {
            assertEquals(json, SecretKeyCheck.Failed("the core's answer was not understood"), SecretKeyCheck.decode(json))
        }
    }

    /** A thrown failure keeps the core's words, with no full stop of its own to double up. */
    @Test fun aThrownFailureIsItsReasonAlone() {
        val reason = "could not read the secret key: Failed to expand an ML-DSA-87 seed"
        assertEquals(SecretKeyCheck.Failed(reason), SecretKeyCheck.failed(reason))
        assertEquals(SecretKeyCheck.Failed(reason), SecretKeyCheck.failed(" $reason.\n"))
        assertEquals(SecretKeyCheck.Failed("unknown error"), SecretKeyCheck.failed(null))
        assertEquals(SecretKeyCheck.Failed("unknown error"), SecretKeyCheck.failed(""))
    }

    /** What the Keys screen shows says what to check, and what a secret key looks like. */
    @Test fun refusalsSayWhatToCheck() {
        assertTrue("mistyped character" in SecretKeyRefusal.MISTYPED.message)
        assertTrue("mldsa87-sec: and 48 more" in SecretKeyRefusal.MALFORMED.message)
        assertFalse("checksum" in SecretKeyRefusal.MALFORMED.message)
    }
}
