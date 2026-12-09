package dev.flexaccess.ezvpn.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.flexaccess.ezvpn.AuthKey
import dev.flexaccess.ezvpn.AuthKeyStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The auth-key manager: the app's shared, named ML-DSA-87 keys, with generate,
 * import (paste a secret from another device), rename, copy, share, and
 * delete. A key shows as its public key ID (`mldsa87-id:…`), which
 * leaves by copy or share; secrets never render — export copies straight to the
 * clipboard, behind a confirmation.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun KeysScreen(keys: List<AuthKeyStore.Key>, store: AuthKeyStore, onBack: () -> Unit) {
    val context = LocalContext.current
    var addMenu by remember { mutableStateOf(false) }
    var dialog by remember { mutableStateOf<KeyDialog?>(null) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    // Why the list on screen is not the whole stored one, if it isn't.
    val unread by store.unread.collectAsState()

    // Key generation (native RNG) and every store write (keystore-encrypted
    // secret store) are blocking work: run them off the main thread and bring
    // only the outcome back to the UI.
    fun runInBackground(op: () -> String?) {
        scope.launch {
            val message = withContext(Dispatchers.IO) { op() }
            if (message != null) errorMessage = message
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Auth keys") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") } },
                actions = {
                    Box {
                        // Refused anyway while the list is not the whole stored one.
                        IconButton(onClick = { addMenu = true }, enabled = unread == null, modifier = Modifier.testTag("addKey")) {
                            Icon(Icons.Default.Add, contentDescription = "Add key")
                        }
                        DropdownMenu(expanded = addMenu, onDismissRequest = { addMenu = false }) {
                            DropdownMenuItem(text = { Text("Generate new key…") }, onClick = { addMenu = false; dialog = KeyDialog.Generate })
                            DropdownMenuItem(text = { Text("Enter existing key…") }, onClick = { addMenu = false; dialog = KeyDialog.Import })
                        }
                    }
                },
            )
        },
    ) { padding ->
        val notRead = unread
        if (keys.isEmpty() && notRead != null) {
            // Not "no auth keys": what is stored was not read.
            Box(Modifier.fillMaxSize().padding(padding).padding(24.dp), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("Auth keys not read", style = MaterialTheme.typography.titleMedium)
                    Text(
                        notRead.message,
                        modifier = Modifier.testTag("keysUnread"),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    if (notRead == AuthKeyStore.Unread.Undecodable) {
                        TextButton(onClick = { dialog = KeyDialog.Reset }, modifier = Modifier.testTag("resetKeys")) {
                            Text("Reset key list…", color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        } else if (keys.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(padding).padding(24.dp), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("No auth keys", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Generate a key (or paste one from another device), then add its public key ID to the server's authorized_clients file.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        } else {
            LazyColumn(Modifier.fillMaxSize().padding(padding)) {
                // Some keys were read and one was not.
                notRead?.let { item { Footnote(it.message, color = MaterialTheme.colorScheme.tertiary) } }
                items(keys, key = { it.id }) { key ->
                    KeyRow(
                        key,
                        canChange = notRead == null,
                        onCopyPublicKeyId = { Clipboard.copy(context, "ezvpn public key ID", key.publicKeyId) },
                        onSharePublicKeyId = { ShareText.send(context, "ezvpn public key ID: ${key.name}", key.publicKeyId) },
                        onCopySecret = { dialog = KeyDialog.Export(key) },
                        onRename = { dialog = KeyDialog.Rename(key) },
                        onDelete = { dialog = KeyDialog.Delete(key) },
                    )
                    HorizontalDivider()
                }
                item {
                    Footnote(
                        "A profile authenticates with the key it selects. Deleting a key here doesn't " +
                            "disconnect profiles already saved with it — re-save a profile to change the key it uses.",
                    )
                }
            }
        }
    }

    when (val d = dialog) {
        null, KeyDialog.Reset -> {}
        KeyDialog.Generate -> NameDialog(
            title = "Name the new key",
            message = "Names only exist in this app's key list.",
            confirm = "Generate",
            onDismiss = { dialog = null },
        ) { name ->
            dialog = null
            runInBackground {
                val pair = AuthKey.generate() ?: return@runInBackground "Key generation failed."
                store.add(name, pair.secretKey).exceptionOrNull()?.message
            }
        }
        KeyDialog.Import -> ImportDialog(onDismiss = { dialog = null }) { name, secret ->
            dialog = null
            runInBackground { store.add(name, secret).exceptionOrNull()?.message }
        }
        is KeyDialog.Rename -> NameDialog(
            title = "Rename key",
            message = null,
            confirm = "Rename",
            initial = d.key.name,
            onDismiss = { dialog = null },
        ) { name ->
            dialog = null
            runInBackground { store.rename(d.key.id, name) }
        }
        is KeyDialog.Export -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text("Copy the secret key?") },
            text = { Text("Anyone holding the secret key can connect as \"${d.key.name}\". Paste it into another device's key import.") },
            confirmButton = {
                TextButton(onClick = {
                    dialog = null
                    Clipboard.copy(context, "ezvpn secret key", d.key.secret, isSecret = true)
                }) { Text("Copy secret key") }
            },
            dismissButton = { TextButton(onClick = { dialog = null }) { Text("Cancel") } },
        )
        is KeyDialog.Delete -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text("Delete \"${d.key.name}\"?") },
            text = { Text("The secret key is removed from this device's key list. The server keeps trusting this key until its public key ID is removed from the authorized_clients file.") },
            confirmButton = {
                TextButton(onClick = {
                    dialog = null
                    runInBackground { store.delete(d.key.id) }
                }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { dialog = null }) { Text("Cancel") } },
        )
    }

    if (dialog == KeyDialog.Reset) {
        AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text("Reset the key list?") },
            text = {
                Text(
                    "What is stored can't be read as a key list, and is removed from this device. Add your keys again " +
                        "afterwards: enter the ones exported elsewhere, or generate new ones. Profiles already saved keep " +
                        "their own copy of the key they use.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    dialog = null
                    runInBackground { store.reset() }
                }) { Text("Reset key list", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { dialog = null }) { Text("Cancel") } },
        )
    }

    errorMessage?.let { message ->
        AlertDialog(
            onDismissRequest = { errorMessage = null },
            title = { Text("Can't do that") },
            text = { Text(message) },
            confirmButton = { TextButton(onClick = { errorMessage = null }) { Text("OK") } },
        )
    }
}

private sealed interface KeyDialog {
    data object Generate : KeyDialog
    data object Import : KeyDialog
    data class Rename(val key: AuthKeyStore.Key) : KeyDialog
    data class Export(val key: AuthKeyStore.Key) : KeyDialog
    data class Delete(val key: AuthKeyStore.Key) : KeyDialog
    data object Reset : KeyDialog
}

@Composable
private fun KeyRow(
    key: AuthKeyStore.Key,
    // Whether the list was read in full: renaming and deleting are writes,
    // refused while it was not.
    canChange: Boolean,
    onCopyPublicKeyId: () -> Unit,
    onSharePublicKeyId: () -> Unit,
    onCopySecret: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(key.name, style = MaterialTheme.typography.bodyLarge)
            Text(
                key.publicKeyId,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                // 81 characters, wrapped over as many lines as it takes and
                // never cut, so it can be compared with the server's file and log.
                modifier = Modifier.testTag("keyPublicKeyId:${key.name}"),
            )
        }
        Box {
            IconButton(onClick = { menu = true }, modifier = Modifier.testTag("keyActions:${key.name}")) { Icon(Icons.Default.MoreVert, contentDescription = "Actions for ${key.name}") }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text("Copy public key ID") }, onClick = { menu = false; onCopyPublicKeyId() }, modifier = Modifier.testTag("copyPublicKeyId"))
                DropdownMenuItem(text = { Text("Share public key ID…") }, onClick = { menu = false; onSharePublicKeyId() }, modifier = Modifier.testTag("sharePublicKeyId"))
                DropdownMenuItem(text = { Text("Copy secret key…") }, onClick = { menu = false; onCopySecret() })
                DropdownMenuItem(text = { Text("Rename…") }, onClick = { menu = false; onRename() }, enabled = canChange)
                DropdownMenuItem(text = { Text("Delete…", color = MaterialTheme.colorScheme.error) }, onClick = { menu = false; onDelete() }, enabled = canChange)
            }
        }
    }
}

@Composable
private fun NameDialog(
    title: String,
    message: String?,
    confirm: String,
    initial: String = "",
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    // Keyed on `initial`: the same dialog slot may be reused for another key.
    var name by remember(initial) { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                message?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Name") }, singleLine = true, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
            }
        },
        confirmButton = { TextButton(onClick = { onConfirm(name) }, enabled = name.isNotBlank()) { Text(confirm) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun ImportDialog(onDismiss: () -> Unit, onConfirm: (String, String) -> Unit) {
    var name by remember { mutableStateOf("") }
    var secret by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Enter existing key") },
        text = {
            Column {
                Text(
                    "Paste a secret key generated elsewhere — copied from another device, or by \"flexaccess-keys generate-client-key\" — to reuse its identity.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Name") }, singleLine = true, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
                OutlinedTextField(
                    value = secret,
                    onValueChange = { secret = it },
                    label = { Text("mldsa87-sec:…") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                )
            }
        },
        confirmButton = { TextButton(onClick = { onConfirm(name, secret) }, enabled = name.isNotBlank() && secret.isNotBlank()) { Text("Add key") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
