package dev.flexaccess.ezvpn

import android.content.ClipboardManager
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.flexaccess.ezvpn.E2e.HOME_TEXT
import dev.flexaccess.ezvpn.E2e.SITE
import dev.flexaccess.ezvpn.E2e.SITE_IP
import dev.flexaccess.ezvpn.tunnelcore.SecretKeyCheck
import dev.flexaccess.ezvpn.tunnelcore.SecretKeyRefusal
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The screens a user goes through: add a profile, connect, look at the session, disconnect. */
@RunWith(AndroidJUnit4::class)
class ScreensE2eTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    private lateinit var key: AuthKeyStore.Key

    @Before
    fun setUp() {
        E2e.assumeServers()
        key = E2e.reset()
    }

    @After
    fun tearDown() = E2e.disconnectAndWait()

    private fun waitForTag(tag: String, timeoutMs: Long = 10_000) =
        compose.waitUntil(timeoutMs) { compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty() }

    @Test
    fun addAProfileConnectAndDisconnect() {
        compose.onNodeWithTag("addProfile").performClick()
        waitForTag("name")
        compose.onNodeWithTag("save").assertIsNotEnabled()
        compose.onNodeWithTag("name").performTextInput(SITE)
        compose.onNodeWithTag("serverNodeId").performTextInput(E2e.siteNodeId)
        compose.onNodeWithTag("authKeyPicker").performClick()
        compose.onNodeWithTag("authKey:${key.name}").performClick()
        // The picked key shows as its public key ID, to add to the server's file.
        compose.onNodeWithTag("selectedKeyPublicKeyId").performScrollTo().assertTextEquals(key.publicKeyId)
        compose.onNodeWithTag("selectedKeyCopyPublicKeyId").assertIsEnabled()
        // The server key fingerprint is required, and checked on save.
        compose.onNodeWithTag("save").assertIsNotEnabled()
        compose.onNodeWithTag("serverFingerprint").performScrollTo().performTextInput("SHA384:nope")
        // Saved from further down the form, the error shows on the field,
        // scrolled back into view, and goes away with an edit.
        compose.onNodeWithTag("dnsMatchDomains").performScrollTo()
        compose.onNodeWithTag("save").assertIsEnabled().performClick()
        compose.onNodeWithTag("serverFingerprintError", useUnmergedTree = true).assertTextEquals("The server key fingerprint is too short")
        // On screen: a node scrolled out of the form's viewport has empty
        // bounds. A second failed save, from down the form again, scrolls too.
        repeat(2) { attempt ->
            if (attempt > 0) {
                compose.onNodeWithTag("dnsMatchDomains").performScrollTo()
                compose.onNodeWithTag("save").performClick()
            }
            val shown = compose.onNodeWithTag("serverFingerprintError", useUnmergedTree = true).fetchSemanticsNode().boundsInWindow
            assertTrue("save ${attempt + 1}: the error is off screen: $shown", shown.height > 0f)
        }
        compose.onNodeWithTag("serverFingerprint").performTextReplacement(E2e.siteFingerprint)
        compose.onNodeWithTag("serverFingerprintError", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("save").performClick()

        waitForTag("profile:$SITE")
        val saved = E2e.manager.profiles.value.single()
        assertEquals(E2e.siteNodeId, saved.serverNodeId)
        assertEquals(E2e.siteFingerprint, saved.serverFingerprint)
        assertEquals(key.id, saved.authKeyId)
        compose.onNodeWithTag("switch:$SITE").assertIsOff()

        // Connect from the detail screen and watch it come up there.
        compose.onNodeWithTag("profile:$SITE").performClick()
        waitForTag("connect")
        compose.onNodeWithTag("connect").performClick()
        compose.waitUntil(E2e.CONNECT_TIMEOUT) {
            compose.onAllNodes(hasTestTag("status") and hasText("Connected")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("$SITE_IP/32").performScrollTo()
        assertTrue(HOME_TEXT in E2e.getSite(SITE_IP))

        // The connection path sheet lists how the session reaches the server.
        compose.onNodeWithTag("connPath").performScrollTo().performClick()
        compose.waitUntil(30_000) { compose.onAllNodes(hasTestTag("path")).fetchSemanticsNodes().isNotEmpty() }
        // Back goes to the sheet's own window, which has the focus, and closes it.
        Espresso.pressBack()
        compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag("path")).fetchSemanticsNodes().isEmpty() }

        // Editing is off while connected; disconnect turns it back on.
        compose.onNodeWithTag("edit").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("disconnect").performScrollTo().performClick()
        compose.waitUntil(30_000) {
            compose.onAllNodes(hasTestTag("status") and hasText("Disconnected")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("edit").performScrollTo().assertIsEnabled()
    }

    /** The linked core's answers, through the JNI: which refusal a secret gets, and a key's ID. */
    @Test
    fun aRefusedSecretSaysWhetherItWasMistyped() {
        val secret = E2e.authKey
        assertEquals(SecretKeyCheck.Valid(key.publicKeyId), AuthKey.check(" $secret\n"))
        // One character changed: the key's checksum no longer matches.
        val mistyped = secret.dropLast(1) + if (secret.endsWith("A")) "B" else "A"
        assertEquals(SecretKeyCheck.Refused(SecretKeyRefusal.MISTYPED), AuthKey.check(mistyped))
        val message = E2e.manager.authKeys.add("mistyped", mistyped).exceptionOrNull()?.message.orEmpty()
        assertEquals(SecretKeyRefusal.MISTYPED.message, message)
        // Something that is no key at all has no checksum to fail.
        // Named by a label: a failure's message must not print a secret.
        val notKeys = mapOf(
            "nothing" to "",
            "other text" to "not-a-secret",
            "a public key ID" to key.publicKeyId,
            "a secret one character short" to secret.dropLast(1),
        )
        for ((label, notAKey) in notKeys) {
            assertEquals(label, SecretKeyCheck.Refused(SecretKeyRefusal.MALFORMED), AuthKey.check(notAKey))
        }
        val other = E2e.manager.authKeys.add("mistyped", "not-a-secret").exceptionOrNull()?.message.orEmpty()
        assertEquals(SecretKeyRefusal.MALFORMED.message, other)
    }

    @Test
    fun theKeyListShowsPublicKeyIds() {
        compose.onNodeWithTag("keys").performClick()
        waitForTag("keyPublicKeyId:${key.name}")
        assertTrue(key.publicKeyId, key.publicKeyId.startsWith("mldsa87-id:"))
        compose.onNodeWithTag("keyPublicKeyId:${key.name}").assertTextEquals(key.publicKeyId)
        compose.onNodeWithTag("keyActions:${key.name}").performClick()
        compose.onNodeWithTag("copyPublicKeyId").performClick()
        // The public key ID goes to the clipboard. The app is in the
        // foreground, which Android requires to read it back.
        val clipboard = InstrumentationRegistry.getInstrumentation().targetContext.getSystemService(ClipboardManager::class.java)
        var copied: String? = null
        E2e.runOnMain { copied = clipboard.primaryClip?.getItemAt(0)?.text?.toString() }
        assertEquals(key.publicKeyId, copied)
    }

    @Test
    fun theFooterShowsTheProtocolVersion() {
        // What the user compares with the server's `ezvpn --version`; the
        // connect tests prove it matches the e2e servers'.
        val expected = "ezvpn ${BuildConfig.VERSION_NAME} · core ${BuildConfig.EZVPN_CORE_VERSION} · protocol ${EzvpnNative.protocolVersion()} · alpha"
        compose.onNodeWithTag("version").assertTextEquals(expected)
        assertTrue(EzvpnNative.protocolVersion() > 0)
    }

    @Test
    fun theListSwitchConnects() {
        E2e.addProfile(SITE, key)
        waitForTag("switch:$SITE")
        compose.onNodeWithTag("switch:$SITE").performClick()
        compose.waitUntil(E2e.CONNECT_TIMEOUT) {
            compose.onAllNodes(hasTestTag("rowStatus:$SITE") and hasText("Connected"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("switch:$SITE").assertIsOn()
        assertTrue(HOME_TEXT in E2e.getSite(SITE_IP))
        compose.onNodeWithTag("switch:$SITE").performClick()
        compose.waitUntil(30_000) {
            compose.onAllNodes(hasTestTag("rowStatus:$SITE") and hasText("Disconnected"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun theQuicDiscoverySwitchNeedsCustomRelays() {
        compose.onNodeWithTag("addProfile").performClick()
        waitForTag("name")
        compose.onNodeWithTag("name").performTextInput("quic")
        compose.onNodeWithTag("serverNodeId").performTextInput(E2e.siteNodeId)
        compose.onNodeWithTag("serverFingerprint").performTextInput(E2e.siteFingerprint)
        compose.onNodeWithTag("authKeyPicker").performClick()
        compose.onNodeWithTag("authKey:${key.name}").performClick()
        // Only custom relays take the setting: off until there is a relay URL.
        compose.onNodeWithTag("relayQuicAddrDiscovery").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("relayUrls").performTextInput("https://relay.example/")
        compose.onNodeWithTag("relayQuicAddrDiscovery").performScrollTo().assertIsEnabled().performClick()
        compose.onNodeWithTag("relayQuicAddrDiscovery").assertIsOff()
        compose.onNodeWithTag("save").performClick()
        waitForTag("profile:quic")
        assertEquals(false, E2e.manager.profiles.value.single().relayQuicAddrDiscovery)
    }

    @Test
    fun aRelayTokenNeedsTlsRelays() {
        compose.onNodeWithTag("addProfile").performClick()
        waitForTag("name")
        compose.onNodeWithTag("name").performTextInput("token")
        compose.onNodeWithTag("serverNodeId").performTextInput(E2e.siteNodeId)
        compose.onNodeWithTag("serverFingerprint").performTextInput(E2e.siteFingerprint)
        compose.onNodeWithTag("authKeyPicker").performClick()
        compose.onNodeWithTag("authKey:${key.name}").performClick()
        compose.onNodeWithTag("relayUrls").performScrollTo().performTextInput("https://relay.example/, http://plain.example/")
        compose.onNodeWithTag("relayAuthToken").performScrollTo().performTextInput("shared-secret")
        // The core sends the token only over TLS or to a relay on the device,
        // so the form refuses the plain-HTTP relay elsewhere by name, on the
        // relay URLs. Saved from further down the form, the error is scrolled
        // into view, every time.
        repeat(2) { attempt ->
            compose.onNodeWithTag("dnsMatchDomains").performScrollTo()
            compose.onNodeWithTag("save").performClick()
            compose.onNodeWithTag("relayUrlsError", useUnmergedTree = true).assertTextEquals(
                "A relay token is only sent over https:// or wss:// relay URLs, or http:// or ws:// ones on this " +
                    "device (a loopback address or localhost), and http://plain.example/ is neither.",
            )
            // On screen: a node scrolled out of the form's viewport has empty bounds.
            val shown = compose.onNodeWithTag("relayUrlsError", useUnmergedTree = true).fetchSemanticsNode().boundsInWindow
            assertTrue("save ${attempt + 1}: the error is off screen: $shown", shown.height > 0f)
        }
        assertTrue(E2e.manager.profiles.value.isEmpty())
        compose.onNodeWithTag("relayUrls").performScrollTo().performTextReplacement("https://relay.example/, wss://other.example/")
        compose.onNodeWithTag("relayUrlsError", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("save").performClick()
        waitForTag("profile:token")
        val saved = E2e.manager.profiles.value.single()
        assertEquals("shared-secret", E2e.manager.profileStore.relayAuthToken(saved.id))
    }
}
