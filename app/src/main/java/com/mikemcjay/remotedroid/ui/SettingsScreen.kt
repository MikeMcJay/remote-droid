package com.mikemcjay.remotedroid.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.mikemcjay.remotedroid.data.StreamConfig
import com.mikemcjay.remotedroid.data.VideoFpsPreset
import com.mikemcjay.remotedroid.data.VideoResolutionPreset

@Composable
fun SettingsScreen(
    config: StreamConfig,
    lockedWhileRunning: Boolean,
    onUpdateConfig: ((StreamConfig) -> StreamConfig) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        if (lockedWhileRunning) {
            Text(
                text = "Stop the active stream to modify video or network settings.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary
            )
        }

        // Video Settings
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "Video Stream",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )

                Text("Resolution", style = MaterialTheme.typography.labelMedium)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    VideoResolutionPreset.entries.forEach { preset ->
                        FilterChip(
                            selected = config.resolution == preset,
                            onClick = { onUpdateConfig { it.copy(resolution = preset) } },
                            enabled = !lockedWhileRunning,
                            label = { Text(preset.label.substringBefore(" ")) }
                        )
                    }
                }

                Text("Frame Rate", style = MaterialTheme.typography.labelMedium)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    VideoFpsPreset.entries.forEach { preset ->
                        FilterChip(
                            selected = config.fps == preset,
                            onClick = { onUpdateConfig { it.copy(fps = preset) } },
                            enabled = !lockedWhileRunning,
                            label = { Text(preset.label) }
                        )
                    }
                }

                Text("Android Auto UI DPI", style = MaterialTheme.typography.labelMedium)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    listOf(120, 160, 200, 240).forEach { dpi ->
                        FilterChip(
                            selected = config.dpi == dpi,
                            onClick = { onUpdateConfig { it.copy(dpi = dpi) } },
                            enabled = !lockedWhileRunning,
                            label = { Text("$dpi") }
                        )
                    }
                }

                ToggleSettingRow(
                    title = "Night Mode",
                    subtitle = "Tell Android Auto to render dark maps/UI",
                    checked = config.nightMode,
                    enabled = !lockedWhileRunning,
                    onCheckedChange = { checked -> onUpdateConfig { it.copy(nightMode = checked) } }
                )

                ToggleSettingRow(
                    title = "Left-Hand Drive",
                    subtitle = "Places Android Auto taskbar on driver side",
                    checked = config.leftHandDrive,
                    enabled = !lockedWhileRunning,
                    onCheckedChange = { checked -> onUpdateConfig { it.copy(leftHandDrive = checked) } }
                )
            }
        }

        // Domain Relay (Port 443 HTTPS)
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "Domain Relay Uplink (Port 443)",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "Point RemoteDroid at your purchased domain running the relay/ folder so your Tesla connects over standard HTTPS port 443 with no private-IP or VPN conflicts.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                OutlinedTextField(
                    value = config.relayBaseUrl,
                    onValueChange = { url -> onUpdateConfig { it.copy(relayBaseUrl = url) } },
                    enabled = !lockedWhileRunning,
                    label = { Text("Relay Base URL (e.g. https://stream.yourdomain.com)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = config.relayRoomId,
                    onValueChange = { room -> onUpdateConfig { it.copy(relayRoomId = room) } },
                    enabled = !lockedWhileRunning,
                    label = { Text("Room ID") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = config.relaySecret,
                    onValueChange = { secret -> onUpdateConfig { it.copy(relaySecret = secret) } },
                    enabled = !lockedWhileRunning,
                    label = { Text("Relay Ingest Secret") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }

        // Networking & Local VPN
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "Networking & Local VPN",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )

                ToggleSettingRow(
                    title = "Enable Local VPN Bridge",
                    subtitle = "Creates a local TUN interface & DNS resolver for your domain",
                    checked = config.enableLocalVpn,
                    enabled = !lockedWhileRunning,
                    onCheckedChange = { checked -> onUpdateConfig { it.copy(enableLocalVpn = checked) } }
                )

                OutlinedTextField(
                    value = config.serverPort.toString(),
                    onValueChange = { raw ->
                        val port = raw.toIntOrNull()?.coerceIn(1024, 65535)
                        if (port != null) onUpdateConfig { it.copy(serverPort = port) }
                    },
                    enabled = !lockedWhileRunning,
                    label = { Text("HTTPS / WSS Port") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = config.customDomain,
                    onValueChange = { domain -> onUpdateConfig { it.copy(customDomain = domain) } },
                    enabled = !lockedWhileRunning,
                    label = { Text("Custom Domain Hostname") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = config.vpnVirtualAddress,
                    onValueChange = { ip -> onUpdateConfig { it.copy(vpnVirtualAddress = ip) } },
                    enabled = !lockedWhileRunning && config.enableLocalVpn,
                    label = { Text("VPN Virtual IPv4 Address") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }

        // Custom Domain TLS Certificate (Plug-in for later)
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "HTTPS Certificate",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "Currently using an auto-generated self-signed certificate. Once your domain certificate is ready, enable custom PKCS12 (.p12/.pfx) below.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                ToggleSettingRow(
                    title = "Use Custom Domain PKCS12 Certificate",
                    subtitle = "Load your signed .p12 / .pfx certificate instead of self-signed",
                    checked = config.useCustomTlsCert,
                    enabled = !lockedWhileRunning,
                    onCheckedChange = { checked -> onUpdateConfig { it.copy(useCustomTlsCert = checked) } }
                )

                if (config.useCustomTlsCert) {
                    OutlinedTextField(
                        value = config.customPkcs12Path,
                        onValueChange = { path -> onUpdateConfig { it.copy(customPkcs12Path = path) } },
                        enabled = !lockedWhileRunning,
                        label = { Text("Path to .p12 / .pfx keystore") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )

                    OutlinedTextField(
                        value = config.customPkcs12Password,
                        onValueChange = { pwd -> onUpdateConfig { it.copy(customPkcs12Password = pwd) } },
                        enabled = !lockedWhileRunning,
                        label = { Text("Keystore Password") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }
    }
}

@Composable
private fun ToggleSettingRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(text = title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled
        )
    }
}
