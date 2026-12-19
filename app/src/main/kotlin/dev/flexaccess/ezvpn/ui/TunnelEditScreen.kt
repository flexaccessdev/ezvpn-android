package dev.flexaccess.ezvpn.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.flexaccess.ezvpn.AuthKeyStore
import dev.flexaccess.ezvpn.TunnelsManager
import dev.flexaccess.ezvpn.TunnelsManagerException
import dev.flexaccess.ezvpn.tunnelcore.TunnelProfile
import dev.flexaccess.ezvpn.tunnelcore.TunnelProfileForm
import dev.flexaccess.ezvpn.tunnelcore.TunnelProfileFormException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID

/** Add (`profile == null`) or edit a profile. Save validates and, on success, leaves. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TunnelEditScreen(
    profile: TunnelProfile?,
    keys: List<AuthKeyStore.Key>,
    manager: TunnelsManager,
    onManageKeys: () -> Unit,
    onDone: () -> Unit,
) {
    val isAdd = profile == null
    var form by rememberSaveable(profile?.id, stateSaver = FormSaver) {
        mutableStateOf(if (profile == null) TunnelProfileForm() else TunnelProfileForm.from(profile))
    }
    // The relay token is a secret: it stays out of the saved instance state
    // (see FormSaver) and is read from the secret store off the main thread,
    // once per profile (and again after recreation, since it wasn't saved).
    // Only the token field is merged in, and only while the user hasn't typed
    // one, so other in-progress edits are untouched.
    if (profile != null) {
        LaunchedEffect(profile.id) {
            val token = withContext(Dispatchers.IO) {
                runCatching { manager.profileStore.relayAuthToken(profile.id) }.getOrNull()
            } ?: ""
            if (token.isNotEmpty() && form.relayAuthToken.isEmpty()) form = form.copy(relayAuthToken = token)
        }
    }
    var error by rememberSaveable { mutableStateOf<String?>(null) }
    // A malformed fingerprint is reported on its own field, which a failed
    // save scrolls back into view: the form-wide error sits below the fold.
    var fingerprintError by rememberSaveable { mutableStateOf<String?>(null) }
    val fingerprintInView = remember { BringIntoViewRequester() }
    // Counts failed saves, so each one scrolls (a second save with the same
    // error leaves the message as it was), and not across recreation.
    var fingerprintFailures by remember { mutableIntStateOf(0) }
    // Once the error is composed, so its line is part of what comes into view.
    LaunchedEffect(fingerprintFailures) {
        if (fingerprintFailures > 0) fingerprintInView.bringIntoView()
    }
    // Likewise a relay token with a relay URL that may not carry it,
    // reported on the relay URLs.
    var relayUrlsError by rememberSaveable { mutableStateOf<String?>(null) }
    val relayUrlsInView = remember { BringIntoViewRequester() }
    var relayUrlsFailures by remember { mutableIntStateOf(0) }
    LaunchedEffect(relayUrlsFailures) {
        if (relayUrlsFailures > 0) relayUrlsInView.bringIntoView()
    }
    val selectedKey = keys.firstOrNull { it.id == form.authKeyId }
    // The profile keeps its own copy of the secret, so a key deleted from the
    // list still connects — but there is nothing to preselect and nothing to
    // re-save with, so say so instead of showing an empty picker.
    // While the list was not read in full the key may be stored all the same,
    // so it is not called gone; and an empty picker is then not "no keys yet".
    val keysUnread by manager.authKeys.unread.collectAsState()
    val missingKeyNotice = when {
        form.authKeyId.isNotEmpty() && selectedKey == null && keysUnread == null ->
            "The auth key this profile used is no longer in the key list. Pick a key before saving."
        form.authKeyId.isNotEmpty() && selectedKey == null ->
            "The key list was not read in full, so the auth key this profile uses is not listed. " +
                "Pick another key to save with, or leave the profile as it is."
        else -> keysUnread?.message
    }

    fun save() {
        error = null
        fingerprintError = null
        relayUrlsError = null
        val id = profile?.id ?: UUID.randomUUID()
        try {
            val submission = form.makeSubmission(id)
            val key = keys.firstOrNull { it.id == submission.profile.authKeyId }
            if (key == null) {
                error = "Pick an auth key for this profile."
                return
            }
            // The profile stores only the key's id; its secret is copied into
            // the profile's own secret so the service can read it without the
            // key list.
            if (isAdd) {
                manager.add(submission.profile, key.secret, submission.relayAuthToken)
            } else {
                manager.modify(submission.profile, key.secret, submission.relayAuthToken)
            }
            onDone()
        } catch (e: TunnelProfileFormException.InvalidServerFingerprint) {
            fingerprintError = e.message
            fingerprintFailures++
        } catch (e: TunnelProfileFormException.RelayTokenWithoutTls) {
            relayUrlsError = e.message
            relayUrlsFailures++
        } catch (e: TunnelProfileFormException) {
            error = e.message
        } catch (e: TunnelsManagerException) {
            error = e.message
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (isAdd) "New profile" else "Edit profile") },
                navigationIcon = { IconButton(onClick = onDone) { Icon(Icons.Default.Close, contentDescription = "Cancel") } },
                actions = { TextButton(onClick = { save() }, enabled = form.hasRequiredFields, modifier = Modifier.testTag("save")) { Text("Save") } },
            )
        },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(ScreenPadding),
        ) {
            SectionTitle("Profile")
            Field("Name", form.name, { form = form.copy(name = it) }, tag = "name", capitalize = true)

            SectionTitle("Server")
            Field("Server node id", form.serverNodeId, { form = form.copy(serverNodeId = it) }, tag = "serverNodeId", monospace = true)
            Field(
                "Server key fingerprint",
                form.serverFingerprint,
                {
                    form = form.copy(serverFingerprint = it)
                    fingerprintError = null
                },
                tag = "serverFingerprint",
                hint = "SHA384:…",
                monospace = true,
                error = fingerprintError,
                modifier = Modifier.bringIntoViewRequester(fingerprintInView),
            )
            Footnote(
                "The fingerprint of the server's key. On every connection this device checks that the server " +
                    "proves that key before it sends its own public key and authentication proof. The server logs " +
                    "it at startup; the operator can also print it with flexaccess-keys show-server-key " +
                    "--private-key-file <server-auth-key-file>.",
            )
            KeyPicker(keys, selectedKey, keysRead = keysUnread == null, onPick = { form = form.copy(authKeyId = it.id) })
            selectedKey?.let {
                Footnote("Add this key's public key ID to the server's authorized_clients file.")
                PublicKeyIdActions(it.name, it.publicKeyId, tagPrefix = "selectedKey")
            }
            missingKeyNotice?.let { Footnote(it, color = MaterialTheme.colorScheme.tertiary) }
            TextButton(onClick = onManageKeys) { Text("Manage keys…") }
            Field(
                "Relay URLs",
                form.relayUrls,
                {
                    form = form.copy(relayUrls = it)
                    relayUrlsError = null
                },
                tag = "relayUrls",
                hint = "comma-separated, optional",
                monospace = true,
                error = relayUrlsError,
                modifier = Modifier.bringIntoViewRequester(relayUrlsInView),
            )
            Field(
                "Relay token",
                form.relayAuthToken,
                {
                    form = form.copy(relayAuthToken = it)
                    relayUrlsError = null
                },
                tag = "relayAuthToken",
                hint = "optional, custom https:// or wss:// relays, or http:// on localhost",
                secret = true,
                enabled = form.relayUrls.isNotBlank() || form.relayAuthToken.isNotEmpty(),
            )
            // Like the token, a custom-relay setting: it stays enabled while it
            // holds the non-default value with no relay URLs, so it can be reset
            // rather than stuck behind a control that would fail validation.
            // The whole row toggles, so TalkBack names the switch by its label.
            val quicEnabled = form.relayUrls.isNotBlank() || !form.relayQuicAddrDiscovery
            Row(
                Modifier
                    .fillMaxWidth()
                    .toggleable(
                        value = form.relayQuicAddrDiscovery,
                        enabled = quicEnabled,
                        role = Role.Switch,
                        onValueChange = { form = form.copy(relayQuicAddrDiscovery = it) },
                    )
                    .padding(vertical = 4.dp)
                    .testTag("relayQuicAddrDiscovery"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("QUIC address discovery", modifier = Modifier.weight(1f))
                Switch(checked = form.relayQuicAddrDiscovery, onCheckedChange = null, enabled = quicEnabled)
            }
            Footnote(
                "Leave the relay URLs blank to use iroh's default relays. Otherwise list every relay the server " +
                    "is configured with. Turn QUIC address discovery off when the relays are behind a Cloudflare " +
                    "Tunnel or another HTTP-only front, which cannot serve it and otherwise delay each connect by " +
                    "up to 3 s. It applies to all the relays or none.",
            )

            SectionTitle("Split tunnel")
            Field("IPv4 routes", form.routes, { form = form.copy(routes = it) }, tag = "routes", hint = "comma-separated CIDRs, optional", monospace = true)
            Field("IPv6 routes", form.routes6, { form = form.copy(routes6 = it) }, tag = "routes6", hint = "comma-separated CIDRs, optional", monospace = true)
            Footnote(
                "The server gateway is always routed automatically; add CIDRs here to route more. " +
                    "0.0.0.0/0 and ::/0 route all IPv4 or IPv6 traffic (full tunnel, experimental), " +
                    "each only if the server assigns that address family; the local network stays off the tunnel.",
            )

            SectionTitle("Split DNS (conditional forwarding)")
            Field("DNS servers", form.dnsServers, { form = form.copy(dnsServers = it) }, tag = "dnsServers", hint = "comma-separated IPs, optional", monospace = true)
            Field("Match domains", form.dnsMatchDomains, { form = form.copy(dnsMatchDomains = it) }, tag = "dnsMatchDomains", hint = "comma-separated, optional", monospace = true)
            Footnote(
                "Names under the match domains resolve via these DNS servers through the tunnel; " +
                    "everything else keeps the network's normal DNS. Android has no split DNS of its own, so " +
                    "ezvpn forwards in-tunnel (like Tailscale's MagicDNS). Servers should sit inside a tunnel " +
                    "route. Empty match domains send all DNS through the servers.",
            )

            error?.let {
                Spacer(Modifier.height(12.dp))
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("formError"))
            }
            Spacer(Modifier.height(32.dp))
        }
    }
}

@Composable
private fun Field(
    label: String,
    value: String,
    onChange: (String) -> Unit,
    tag: String,
    hint: String? = null,
    monospace: Boolean = false,
    secret: Boolean = false,
    capitalize: Boolean = false,
    enabled: Boolean = true,
    error: String? = null,
    modifier: Modifier = Modifier,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        placeholder = hint?.let { { Text(it) } },
        singleLine = true,
        enabled = enabled,
        isError = error != null,
        supportingText = error?.let { { Text(it, modifier = Modifier.testTag("${tag}Error")) } },
        visualTransformation = if (secret) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
        keyboardOptions = KeyboardOptions(
            keyboardType = if (secret) KeyboardType.Password else if (monospace) KeyboardType.Ascii else KeyboardType.Text,
            capitalization = if (capitalize) KeyboardCapitalization.Sentences else KeyboardCapitalization.None,
            autoCorrectEnabled = false,
        ),
        textStyle = if (monospace) MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace) else MaterialTheme.typography.bodyLarge,
        modifier = modifier.fillMaxWidth().padding(vertical = 4.dp).testTag(tag),
    )
}

@Composable
private fun KeyPicker(keys: List<AuthKeyStore.Key>, selected: AuthKeyStore.Key?, keysRead: Boolean, onPick: (AuthKeyStore.Key) -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth().testTag("authKeyPicker"), enabled = keys.isNotEmpty()) {
            Text(
                selected?.let { "Auth key: ${it.name}" } ?: when {
                    keys.isNotEmpty() -> "Choose an auth key…"
                    keysRead -> "No auth keys yet"
                    else -> "Auth keys not read"
                },
                modifier = Modifier.weight(1f),
            )
            Icon(Icons.Default.ArrowDropDown, contentDescription = null)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            keys.forEach { key ->
                DropdownMenuItem(
                    text = { Text(key.name) },
                    onClick = { open = false; onPick(key) },
                    modifier = Modifier.testTag("authKey:${key.name}"),
                )
            }
        }
    }
}

/**
 * Keeps the editor's text across rotation (the form is a plain data class) —
 * except the relay token, a secret that must not sit in plaintext in the
 * saved-state Bundle; the editor re-reads it from the secret store instead.
 */
private val FormSaver = androidx.compose.runtime.saveable.listSaver<TunnelProfileForm, String>(
    save = {
        listOf(
            it.name, it.serverNodeId, it.authKeyId, it.relayUrls, it.routes, it.routes6, it.dnsServers,
            it.dnsMatchDomains, it.relayQuicAddrDiscovery.toString(), it.serverFingerprint,
        )
    },
    restore = {
        TunnelProfileForm(
            name = it[0],
            serverNodeId = it[1],
            authKeyId = it[2],
            relayUrls = it[3],
            routes = it[4],
            routes6 = it[5],
            dnsServers = it[6],
            dnsMatchDomains = it[7],
            relayQuicAddrDiscovery = it[8].toBoolean(),
            serverFingerprint = it[9],
        )
    },
)
