package dev.flexaccess.ezvpn.tunnelcore

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class KeyFingerprintTest {
    /** A key fingerprint as `flexaccess-keys show-auth-key --fingerprint` prints it. */
    private val fingerprint = "SHA384:xCeHhaxIuH5m0c4vz7L4xxwXG2voL4HPXCZrwud7Vkl97H1LYSsBE9QBfkqZS0Ua"

    @Test
    fun validatesFingerprintText() {
        assertNull(KeyFingerprint.validationError(fingerprint))
        assertNull(KeyFingerprint.validationError("  $fingerprint\n"))
        assertNotNull(KeyFingerprint.validationError(fingerprint.removePrefix("SHA384:")))
        assertNotNull(KeyFingerprint.validationError(fingerprint.replace("SHA384:", "sha384:")))
        // The same key's public key ID, as `flexaccess-keys show-auth-key`
        // prints it, carries the same hash, but it is not a server fingerprint.
        assertNotNull(
            KeyFingerprint.validationError(
                "mldsa87-id:xCeHhaxIuH5m0c4vz7L4xxwXG2voL4HPXCZrwud7Vkl97H1LYSsBE9QBfkqZS0Ua8e_Elw",
            ),
        )
        assertNotNull(KeyFingerprint.validationError(fingerprint.dropLast(1)))
        assertNotNull(KeyFingerprint.validationError("${fingerprint}AAAA"))
        assertNotNull(KeyFingerprint.validationError("$fingerprint="))
        assertNotNull(KeyFingerprint.validationError(fingerprint.dropLast(2) + "/+"))
    }
}
