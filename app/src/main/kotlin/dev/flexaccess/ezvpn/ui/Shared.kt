package dev.flexaccess.ezvpn.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.PersistableBundle
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dev.flexaccess.ezvpn.TunnelStatus

val TunnelStatus.displayText: String
    get() = when (this) {
        TunnelStatus.DISCONNECTED -> "Disconnected"
        TunnelStatus.CONNECTING -> "Connecting…"
        TunnelStatus.CONNECTED -> "Connected"
        TunnelStatus.RECONNECTING -> "Reconnecting…"
        TunnelStatus.DISCONNECTING -> "Disconnecting…"
    }

val TunnelStatus.indicatorColor: Color
    get() = when (this) {
        TunnelStatus.CONNECTED -> Color(0xFF2E7D32)
        TunnelStatus.CONNECTING, TunnelStatus.RECONNECTING, TunnelStatus.DISCONNECTING -> Color(0xFFF9A825)
        TunnelStatus.DISCONNECTED -> Color(0xFF9E9E9E)
    }

@Composable
fun StatusDot(color: Color, size: Int = 10) {
    Box(
        Modifier
            .size(size.dp)
            .background(color, CircleShape),
    )
}

/** A titled block with one line per value (the "Active routes" readout). */
@Composable
fun ValueRows(title: String, values: List<String>) {
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Text(title, style = MaterialTheme.typography.labelLarge)
        if (values.isEmpty()) {
            Text("none", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            values.forEach {
                Text(it, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
            }
        }
    }
}

@Composable
fun SectionTitle(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 16.dp, bottom = 4.dp),
    )
}

@Composable
fun Footnote(text: String, color: Color = MaterialTheme.colorScheme.onSurfaceVariant) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = color, modifier = Modifier.padding(top = 4.dp))
}

val ScreenPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)

/**
 * The one clipboard call the key screen needs. Secrets are flagged sensitive
 * so the system clipboard preview hides them (Android 13+ honors the flag;
 * older versions ignore it).
 */
object Clipboard {
    fun copy(context: Context, label: String, value: String, isSecret: Boolean = false) {
        val cm = context.getSystemService(ClipboardManager::class.java) ?: return
        val clip = ClipData.newPlainText(label, value)
        if (isSecret) {
            clip.description.extras = PersistableBundle().apply {
                putBoolean("android.content.extra.IS_SENSITIVE", true)
            }
        }
        cm.setPrimaryClip(clip)
    }
}

/**
 * Hands text to another app through the share sheet. A public key is about
 * 3.5 KB, which is easier to send to the server's operator (or to a notes app
 * on the way to the server) than to read off the screen.
 */
object ShareText {
    fun send(context: Context, title: String, text: String) {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
            putExtra(Intent.EXTRA_SUBJECT, title)
        }
        context.startActivity(Intent.createChooser(send, title))
    }
}

/**
 * A key's fingerprint with copy and share actions for the whole public key,
 * which is too long to show (the editor's selected key, a key-list row).
 */
@Composable
fun PublicKeyActions(name: String, publicKey: String, fingerprint: String, tagPrefix: String) {
    val context = LocalContext.current
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Text("Fingerprint", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            fingerprint,
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.testTag("${tagPrefix}Fingerprint"),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(
                onClick = { Clipboard.copy(context, "ezvpn public key", publicKey) },
                modifier = Modifier.testTag("${tagPrefix}CopyPublicKey"),
            ) { Text("Copy public key") }
            TextButton(
                onClick = { ShareText.send(context, "ezvpn public key: $name", publicKey) },
                modifier = Modifier.testTag("${tagPrefix}SharePublicKey"),
            ) { Text("Share public key…") }
        }
    }
}
