package dev.flexaccess.ezvpn

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.flexaccess.ezvpn.E2e.DNS_ZONE
import dev.flexaccess.ezvpn.E2e.LOCKED
import dev.flexaccess.ezvpn.E2e.SITE
import dev.flexaccess.ezvpn.E2e.SITE_IP
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Not a test: `scripts/e2e.sh --serve` runs it to leave the app set up for
 * trying by hand against the e2e servers, disconnected. The VPN consent
 * granted, the run's key, and a profile for each case: `site`, `site split
 * DNS` (match domain [DNS_ZONE], resolved by the responder on the site),
 * `locked` (refuses the key), and `site wrong fingerprint` (pins the locked
 * server's key, so the site cannot prove it). Skipped unless the script asks
 * for it.
 */
@RunWith(AndroidJUnit4::class)
class ManualSetup {
    @Test
    fun setUpForManualTesting() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("manualSetup") == "true")
        E2e.assumeServers()
        val key = E2e.reset()
        E2e.addProfile(SITE, key)
        E2e.addProfile(SITE, key, dnsServers = listOf(SITE_IP), dnsMatchDomains = listOf(DNS_ZONE), name = "$SITE split DNS")
        E2e.addProfile(LOCKED, key)
        E2e.addProfile(SITE, key, name = "$SITE wrong fingerprint", serverFingerprint = E2e.lockedFingerprint)
    }
}
