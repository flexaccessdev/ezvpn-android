package dev.flexaccess.ezvpn.tunnelcore

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class TunnelProfileFormTest {
    private val id = UUID.randomUUID()
    private val valid = TunnelProfileForm(
        name = " Home ",
        serverNodeId = "node ",
        serverFingerprint = " SHA384:xCeHhaxIuH5m0c4vz7L4xxwXG2voL4HPXCZrwud7Vkl97H1LYSsBE9QBfkqZS0Ua\n",
        authKeyId = "k1",
        relayUrls = "https://a.example/, https://b.example/",
        relayAuthToken = " tok ",
        routes = "10.0.0.0/8, 172.16.0.0/12",
        routes6 = "fd00::/8",
        dnsServers = "10.0.0.53",
    )

    @Test
    fun trimsAndSplits() {
        val s = valid.makeSubmission(id)
        assertEquals("Home", s.profile.name)
        assertEquals("node", s.profile.serverNodeId)
        assertEquals("SHA384:xCeHhaxIuH5m0c4vz7L4xxwXG2voL4HPXCZrwud7Vkl97H1LYSsBE9QBfkqZS0Ua", s.profile.serverFingerprint)
        assertEquals(listOf("https://a.example/", "https://b.example/"), s.profile.relayUrls)
        assertEquals(listOf("10.0.0.0/8", "172.16.0.0/12"), s.profile.routes)
        assertEquals(listOf("fd00::/8"), s.profile.routes6)
        assertEquals("tok", s.relayAuthToken)
        assertEquals(id, s.profile.id)
    }

    @Test
    fun requiredFields() {
        assertTrue(!TunnelProfileForm().hasRequiredFields)
        assertThrows(TunnelProfileFormException.MissingRequiredFields::class.java) {
            valid.copy(authKeyId = "").makeSubmission(id)
        }
        assertTrue(!valid.copy(serverFingerprint = " ").hasRequiredFields)
    }

    @Test
    fun rejectsBadServerFingerprints() {
        for (bad in listOf("abc", "SHA256:abc", "SHA384:", "SHA384:!!!", "SHA384:AAAA", "${valid.serverFingerprint.trim()}AAAA")) {
            assertThrows(bad, TunnelProfileFormException.InvalidServerFingerprint::class.java) {
                valid.copy(serverFingerprint = bad).makeSubmission(id)
            }
        }
    }

    @Test
    fun quicAddrDiscoveryOffNeedsRelays() {
        assertThrows(TunnelProfileFormException.QuicAddrDiscoveryOffWithoutRelays::class.java) {
            valid.copy(relayUrls = "", relayAuthToken = "", relayQuicAddrDiscovery = false).makeSubmission(id)
        }
        assertEquals(false, valid.copy(relayQuicAddrDiscovery = false).makeSubmission(id).profile.relayQuicAddrDiscovery)
        val saved = valid.copy(relayQuicAddrDiscovery = false).makeSubmission(id).profile
        assertEquals(false, TunnelProfile.fromJson(saved.toJson())?.relayQuicAddrDiscovery)
        assertEquals(false, TunnelProfileForm.from(saved).relayQuicAddrDiscovery)
    }

    @Test
    fun tokenNeedsRelays() {
        assertThrows(TunnelProfileFormException.RelayTokenWithoutRelays::class.java) {
            valid.copy(relayUrls = "").makeSubmission(id)
        }
        assertNull(valid.copy(relayAuthToken = "").makeSubmission(id).relayAuthToken)
    }

    @Test
    fun tokenNeedsTlsOffTheDevice() {
        val e = assertThrows(TunnelProfileFormException.RelayTokenWithoutTls::class.java) {
            valid.copy(relayUrls = "https://a.example/, http://b.example/").makeSubmission(id)
        }
        assertTrue(e.message!!, "http://b.example/ is neither" in e.message!!)
        assertThrows(TunnelProfileFormException.RelayTokenWithoutTls::class.java) {
            valid.copy(relayUrls = "ws://a.example/").makeSubmission(id)
        }
        assertThrows(TunnelProfileFormException.RelayTokenWithoutTls::class.java) {
            valid.copy(relayUrls = "relay.example").makeSubmission(id)
        }
        // wss:// qualifies too, and schemes compare case-insensitively.
        assertEquals("tok", valid.copy(relayUrls = "wss://a.example/, HTTPS://b.example/").makeSubmission(id).relayAuthToken)
        // So does http:// or ws:// on this device: a loopback address or localhost.
        assertEquals(
            "tok",
            valid.copy(
                relayUrls = "http://localhost:3340, HTTP://LocalHost./, ws://127.0.0.1:3340/, http://127.9.8.7/, " +
                    "http://[::1]:3340/, http://[0:0:0:0:0:0:0:1]/, https://a.example/",
            ).makeSubmission(id).relayAuthToken,
        )
        // Plain HTTP anywhere else is not, and neither is a name that only
        // looks local.
        for (url in listOf(
            "http://192.0.2.7:3340",
            "http://0.0.0.0:3340",
            "http://[::]:3340",
            "http://[::ffff:127.0.0.1]/",
            "http://[2001:db8::7]:3340",
            "http://localhost.example.com",
            "http://127.0.0.1.example.com",
            "http://256.0.0.1/",
            "htp://127.0.0.1:3340",
        )) {
            val err = assertThrows(url, TunnelProfileFormException.RelayTokenWithoutTls::class.java) {
                valid.copy(relayUrls = "http://localhost:3340, $url").makeSubmission(id)
            }
            assertTrue(err.message!!, "$url is neither" in err.message!!)
        }
        // Without a token a plain-HTTP relay is fine.
        assertEquals(
            listOf("http://a.example/"),
            valid.copy(relayUrls = "http://a.example/", relayAuthToken = "").makeSubmission(id).profile.relayUrls,
        )
    }

    @Test
    fun rejectsBadRoutesAndDns() {
        assertThrows(TunnelProfileFormException.InvalidRoute::class.java) {
            valid.copy(routes = "10.0.0.0").makeSubmission(id)
        }
        assertThrows(TunnelProfileFormException.InvalidRoute::class.java) {
            valid.copy(routes = "fd00::/8").makeSubmission(id)
        }
        assertThrows(TunnelProfileFormException.InvalidRoute::class.java) {
            valid.copy(routes6 = "10.0.0.0/8").makeSubmission(id)
        }
        assertThrows(TunnelProfileFormException.InvalidDns::class.java) {
            valid.copy(dnsServers = "dns.example").makeSubmission(id)
        }
        assertThrows(TunnelProfileFormException.InvalidDns::class.java) {
            valid.copy(dnsServers = "", dnsMatchDomains = "corp.example").makeSubmission(id)
        }
        assertThrows(TunnelProfileFormException.InvalidDns::class.java) {
            valid.copy(dnsMatchDomains = "corp example").makeSubmission(id)
        }
    }

    @Test
    fun normalizesMatchDomains() {
        val s = valid.copy(dnsMatchDomains = " Corp.Example., lab ").makeSubmission(id)
        assertEquals(listOf("corp.example", "lab"), s.profile.dnsMatchDomains)
        assertTrue(DnsProxy.isEnabled(s.profile))
        assertTrue(!DnsProxy.isEnabled(valid.makeSubmission(id).profile))
        val back = TunnelProfileForm.from(s.profile)
        assertEquals("corp.example, lab", back.dnsMatchDomains)
        val list = TunnelProfile.listFromJson(TunnelProfile.listToJson(listOf(s.profile)))
        assertEquals(listOf("corp.example", "lab"), list[0].dnsMatchDomains)
    }

    @Test
    fun roundTripsThroughProfile() {
        val s = valid.makeSubmission(id)
        val back = TunnelProfileForm.from(s.profile, s.relayAuthToken ?: "")
        assertEquals("Home", back.name)
        assertEquals("10.0.0.0/8, 172.16.0.0/12", back.routes)
        assertEquals("tok", back.relayAuthToken)
    }

    @Test
    fun profileJsonRoundTrip() {
        val p = valid.makeSubmission(id).profile
        val list = TunnelProfile.listFromJson(TunnelProfile.listToJson(listOf(p)))
        assertEquals(listOf(p), list)
        // Entries without an id are dropped, not fatal.
        assertEquals(emptyList<TunnelProfile>(), TunnelProfile.listFromJson("""[{"name":"x"}]"""))
    }

    @Test
    fun nameValidation() {
        assertEquals(NameResult.Valid("Home"), TunnelNames.validate(" Home ", listOf("work")))
        assertEquals(NameResult.Invalid(TunnelNameError.EMPTY), TunnelNames.validate("  ", emptyList()))
        assertEquals(NameResult.Invalid(TunnelNameError.DUPLICATE), TunnelNames.validate("home", listOf("Home")))
        assertEquals(NameResult.Invalid(TunnelNameError.DUPLICATE), TunnelNames.validate("résumé", listOf("resume")))
        assertEquals(NameResult.Valid("Home"), TunnelNames.validate("Home", listOf("Home"), excluding = "home"))
    }

    @Test
    fun naturalSort() {
        val sorted = listOf("tunnel10", "Tunnel2", "alpha", "tunnel1").sortedWith(TunnelNames.comparator)
        assertEquals(listOf("alpha", "tunnel1", "Tunnel2", "tunnel10"), sorted)
    }

    @Test
    fun snapshotDecoder() {
        val snap = TunnelSnapshotDecoder.connectionSnapshot(
            """{"paths":[{"kind":"direct","display":"Direct 1.2.3.4:1 (rtt 1ms)","selected":true},
                        {"kind":"relay","display":"Relay https://r/ (rtt 40ms)","selected":false},
                        {"kind":"weird","display":"x"}],
                "custom_relays":[{"url":"https://r/","working":true,"error":null},{"url":"https://s/","working":null,"error":"timeout"}]}""",
        )
        assertEquals(3, snap.paths.size)
        assertEquals(TunnelConnectionPath.Kind.DIRECT, snap.paths[0].kind)
        assertTrue(snap.paths[0].selected)
        assertEquals(TunnelConnectionPath.Kind.OTHER, snap.paths[2].kind)
        assertEquals(true, snap.customRelays[0].working)
        assertNull(snap.customRelays[1].working)
        assertEquals("timeout", snap.customRelays[1].error)
        assertEquals(TunnelConnectionSnapshot(), TunnelSnapshotDecoder.connectionSnapshot("not json"))
        assertEquals(TunnelConnectionSnapshot(), TunnelSnapshotDecoder.connectionSnapshot(null))
    }
}
