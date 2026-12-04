package dev.flexaccess.ezvpn.tunnelcore

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class KeyFingerprintTest {
    /** A public key and its fingerprint, as `flexaccess-keys show-auth-key` printed them. */
    private val fixture = javaClass.getResource("/mldsa87-public-key.txt")!!.readText().lines()
    private val publicKey = fixture[0]
    private val fingerprint = fixture[1]

    @Test
    fun fingerprintsAPublicKeyAsFlexaccessKeysDoes() {
        assertEquals(fingerprint, KeyFingerprint.ofPublicKey(publicKey))
        // An authorized-keys entry carries a comment after the key.
        assertEquals(fingerprint, KeyFingerprint.ofPublicKey("$publicKey laptop\n"))
    }

    @Test
    fun noFingerprintForWhatIsNotAPublicKey() {
        assertNull(KeyFingerprint.ofPublicKey(""))
        assertNull(KeyFingerprint.ofPublicKey(publicKey.removePrefix("mldsa87-pub:")))
        assertNull(KeyFingerprint.ofPublicKey("ed25519-pub:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"))
        assertNull(KeyFingerprint.ofPublicKey(publicKey.dropLast(4)))
        assertNull(KeyFingerprint.ofPublicKey(publicKey.replace('A', '+')))
    }

    @Test
    fun validatesFingerprintText() {
        assertNull(KeyFingerprint.validationError(fingerprint))
        assertNull(KeyFingerprint.validationError("  $fingerprint\n"))
        assertNotNull(KeyFingerprint.validationError(fingerprint.removePrefix("SHA384:")))
        assertNotNull(KeyFingerprint.validationError(fingerprint.replace("SHA384:", "sha384:")))
        assertNotNull(KeyFingerprint.validationError(fingerprint.dropLast(1)))
        assertNotNull(KeyFingerprint.validationError("${fingerprint}AAAA"))
        assertNotNull(KeyFingerprint.validationError("$fingerprint="))
        assertNotNull(KeyFingerprint.validationError(fingerprint.dropLast(2) + "/+"))
    }
}
