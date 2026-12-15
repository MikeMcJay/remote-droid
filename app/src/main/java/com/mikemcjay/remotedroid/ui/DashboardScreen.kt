package com.mikemcjay.remotedroid.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.DirectionsCar
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material.icons.filled.WifiTethering
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.mikemcjay.remotedroid.data.AapStatus
import com.mikemcjay.remotedroid.data.ConnectionMode
import com.mikemcjay.remotedroid.data.ConnectionState
import com.mikemcjay.remotedroid.data.DeviceCapabilities
import com.mikemcjay.remotedroid.data.PipelineStatus
import com.mikemcjay.remotedroid.data.RelayStatus
import com.mikemcjay.remotedroid.data.StreamConfig
import com.mikemcjay.remotedroid.data.StreamSourceMode
import com.mikemcjay.remotedroid.server.HostDiscoveryManager
import com.mikemcjay.remotedroid.service.RemoteDroidRuntime

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DashboardScreen(
    config: StreamConfig,
    state: ConnectionState,
    onSelectSourceMode: (StreamSourceMode) -> Unit,
    onSelectConnectionMode: (ConnectionMode) -> Unit,
    onStartClick: () -> Unit,
    onStopClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val isRunning = state.serviceStatus == PipelineStatus.RUNNING ||
        state.serviceStatus == PipelineStatus.STARTING
    var showQr by remember { mutableStateOf(false) }
    val androidAutoInstalled = remember(context) { DeviceCapabilities.isAndroidAutoInstalled(context) }

    DisposableEffect(isRunning, config.connectionMode) {
        val discovery = if (!isRunning && config.connectionMode.isReceiver) {
            HostDiscoveryManager(context).apply {
                startDiscovery { hosts ->
                    RemoteDroidRuntime.updateState { it.copy(discoveredHosts = hosts) }
                    if (hosts.size == 1 && RemoteDroidRuntime.config.value.receiverHostUrl.isBlank()) {
                        RemoteDroidRuntime.updateConfig { cfg ->
                            cfg.copy(receiverHostUrl = hosts.first().endpoint)
                        }
                    }
                }
            }
        } else {
            null
        }
        onDispose {
            discovery?.stopDiscovery()
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Primary Start/Stop Card
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
            )
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    val dotColor = when (state.serviceStatus) {
                        PipelineStatus.RUNNING -> Color(0xFF22C55E)
                        PipelineStatus.STARTING -> Color(0xFFEAB308)
                        PipelineStatus.ERROR -> Color(0xFFEF4444)
                        PipelineStatus.STOPPED -> Color(0xFF64748B)
                    }
                    Box(
                        modifier = Modifier
                            .size(12.dp)
                            .clip(CircleShape)
                            .background(dotColor)
                    )
                    Text(
                        text = when (state.serviceStatus) {
                            PipelineStatus.RUNNING -> if (config.connectionMode.isReceiver) {
                                "Receiver Session Active"
                            } else {
                                "Streaming Server Active"
                            }
                            PipelineStatus.STARTING -> if (config.connectionMode.isReceiver) {
                                "Connecting Receiver..."
                            } else {
                                "Starting Pipeline..."
                            }
                            PipelineStatus.ERROR -> "Error"
                            PipelineStatus.STOPPED -> if (config.connectionMode.isReceiver) {
                                "Receiver Idle"
                            } else {
                                "Server Stopped"
                            }
                        },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                }

                Text(
                    text = state.statusMessage,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                state.lastError?.let { err ->
                    Text(
                        text = "Error: $err",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }

                // Stream source quick switcher (host modes only; Receiver displays whatever the phone streams)
                if (!config.connectionMode.isReceiver) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        StreamSourceMode.entries.forEach { mode ->
                            FilterChip(
                                selected = config.sourceMode == mode,
                                onClick = { if (!isRunning) onSelectSourceMode(mode) },
                                enabled = !isRunning,
                                label = {
                                    Text(
                                        text = if (mode == StreamSourceMode.ANDROID_AUTO) "Android Auto" else "Test Stream",
                                        maxLines = 1
                                    )
                                }
                            )
                        }
                    }
                }

                // Warn clearly on tablets / devices where Android Auto is not installed
                if (!androidAutoInstalled && !config.connectionMode.isReceiver && config.sourceMode == StreamSourceMode.ANDROID_AUTO) {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f)
                        )
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.WarningAmber,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    text = "Android Auto is not installed on this device",
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer
                                )
                            }
                            Text(
                                text = "Use Receiver Mode to stream Android Auto wirelessly from a phone running RemoteDroid, or choose Test Stream for local playback checks.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                            if (!isRunning) {
                                FilledTonalButton(
                                    onClick = { onSelectConnectionMode(ConnectionMode.RECEIVER) }
                                ) {
                                    Icon(Icons.Default.Devices, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Switch to Receiver Mode")
                                }
                            }
                        }
                    }
                }

                // Connection transport quick switcher
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    listOf(
                        ConnectionMode.LOCAL_DISPLAY,
                        ConnectionMode.RECEIVER,
                        ConnectionMode.LOCAL_HOTSPOT,
                        ConnectionMode.DOMAIN_RELAY,
                        ConnectionMode.HYBRID_WEBRTC
                    ).forEach { mode ->
                        FilterChip(
                            selected = config.connectionMode == mode,
                            onClick = { if (!isRunning) onSelectConnectionMode(mode) },
                            enabled = !isRunning,
                            label = { Text(mode.label, maxLines = 1) }
                        )
                    }
                }

                if (config.connectionMode.isReceiver) {
                    OutlinedTextField(
                        value = config.receiverHostUrl,
                        onValueChange = { hostUrl ->
                            RemoteDroidRuntime.updateConfig { it.copy(receiverHostUrl = hostUrl) }
                        },
                        enabled = !isRunning,
                        label = { Text("Phone Host IP or URL (e.g. 192.168.43.1:8443)") },
                        placeholder = { Text("192.168.43.1:8443") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.AutoMirrored.Filled.VolumeUp, contentDescription = null, modifier = Modifier.size(18.dp))
                            Text(
                                text = "Play streamed audio on this device",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        Switch(
                            checked = config.receiverPlayAudio,
                            enabled = !isRunning,
                            onCheckedChange = { play ->
                                RemoteDroidRuntime.updateConfig { it.copy(receiverPlayAudio = play) }
                            }
                        )
                    }

                    if (!isRunning) {
                        if (state.discoveredHosts.isNotEmpty()) {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    text = "Nearby RemoteDroid Hosts (tap to select):",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    state.discoveredHosts.forEach { host ->
                                        FilterChip(
                                            selected = config.receiverHostUrl.trim() == host.endpoint,
                                            onClick = {
                                                RemoteDroidRuntime.updateConfig {
                                                    it.copy(receiverHostUrl = host.endpoint)
                                                }
                                            },
                                            label = { Text("${host.serviceName} (${host.endpoint})") }
                                        )
                                    }
                                }
                            }
                        } else {
                            Text(
                                text = "Scanning Wi-Fi / Hotspot for RemoteDroid phones running Local Server...",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    if (!isRunning && config.receiverHostUrl.isBlank()) {
                        Text(
                            text = "Start Local Server on your phone, join the same Wi-Fi or Hotspot, and select a discovered host or type its IP:port above.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }

                if (!isRunning && config.connectionMode.usesRelay && config.relayBaseUrl.isBlank()) {
                    Text(
                        text = "Enter your Relay Base URL in Settings before starting ${config.connectionMode.label}.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }

                // Live Parked / Driving vehicle sensor state switcher
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilterChip(
                        selected = config.isParked,
                        onClick = { RemoteDroidRuntime.setParkedState(true) },
                        label = { Text("Parked (Unrestricted)", maxLines = 1) }
                    )
                    FilterChip(
                        selected = !config.isParked,
                        onClick = { RemoteDroidRuntime.setParkedState(false) },
                        label = { Text("Driving", maxLines = 1) }
                    )
                }

                Button(
                    onClick = { if (isRunning) onStopClick() else onStartClick() },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (isRunning) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                    )
                ) {
                    Icon(
                        imageVector = if (isRunning) Icons.Default.Stop else Icons.Default.PlayArrow,
                        contentDescription = null
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = when {
                            isRunning && config.connectionMode.isReceiver -> "Stop Receiver"
                            isRunning -> "Stop Streaming"
                            config.connectionMode.isReceiver -> "Connect & Launch Player"
                            else -> "Start Streaming"
                        },
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                }

                if (isRunning && config.connectionMode.usesLocalDisplay) {
                    FilledTonalButton(
                        onClick = {
                            context.startActivity(Intent(context, AndroidAutoPlayerActivity::class.java))
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.DirectionsCar, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Open Android Auto Player")
                    }
                }
            }
        }

        // Tesla Browser URL Card
        if (isRunning && (state.relayBrowserUrl.isNotBlank() || state.primaryUrl.isNotBlank())) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "Open in Tesla Browser",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )

                    if (state.relayBrowserUrl.isNotBlank()) {
                        UrlCopyRow(
                            label = "Domain Relay HTTPS (Port 443 — works on Tesla without VPN)",
                            url = state.relayBrowserUrl,
                            onOpen = { openUrlInBrowser(context, state.relayBrowserUrl) },
                            onCopy = { copyToClipboard(context, state.relayBrowserUrl) },
                            onQrClick = { showQr = !showQr }
                        )
                    }

                    if (state.vpnUrl.isNotBlank() && state.vpnActive) {
                        UrlCopyRow(
                            label = "Tesla Bridge HTTPS (Non-RFC1918 VPN IP)",
                            url = state.vpnUrl,
                            onOpen = { openUrlInBrowser(context, state.vpnUrl) },
                            onCopy = { copyToClipboard(context, state.vpnUrl) },
                            onQrClick = null
                        )
                    } else if (state.serverActive && config.enableLocalVpn && !state.vpnActive) {
                        Text(
                            text = "Local VPN Bridge (${config.vpnVirtualAddress}) is NOT active. If another VPN (such as NordVPN) is connected or Always-On, pause/disconnect it and restart streaming.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }

                    if (state.httpTestUrl.isNotBlank() && (!config.enableLocalVpn || state.vpnActive)) {
                        UrlCopyRow(
                            label = "HTTP Connectivity Test",
                            url = state.httpTestUrl,
                            onOpen = { openUrlInBrowser(context, state.httpTestUrl) },
                            onCopy = { copyToClipboard(context, state.httpTestUrl) },
                            onQrClick = null
                        )
                    }

                    if (state.primaryUrl.isNotBlank()) {
                        UrlCopyRow(
                            label = "Hotspot / Wi-Fi Direct HTTPS (Phone / Mac)",
                            url = state.primaryUrl,
                            onOpen = { openUrlInBrowser(context, state.primaryUrl) },
                            onCopy = { copyToClipboard(context, state.primaryUrl) },
                            onQrClick = if (state.relayBrowserUrl.isBlank()) { { showQr = !showQr } } else null
                        )
                    }

                    if (state.domainUrl.isNotBlank()) {
                        UrlCopyRow(
                            label = "On-Device VPN Domain",
                            url = state.domainUrl,
                            onOpen = { openUrlInBrowser(context, state.domainUrl) },
                            onCopy = { copyToClipboard(context, state.domainUrl) },
                            onQrClick = null
                        )
                    }

                    val hasOnlyEmulatorNat = state.serverActive && state.hotspotIps.isNotEmpty() &&
                        state.hotspotIps.all { it.startsWith("10.0.2.") }
                    if (hasOnlyEmulatorNat) {
                        Text(
                            text = "Emulator detected: to view from your computer's browser, run 'adb forward tcp:${config.serverPort} tcp:${config.serverPort}' and open https://localhost:${config.serverPort} (or tap Open above on the emulator).",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    } else if (state.serverActive && state.hotspotIps.isEmpty()) {
                        Text(
                            text = "No Wi-Fi or Hotspot IP detected. Turn on your phone Hotspot or Wi-Fi so local browsers can reach this device.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }

                    val qrTarget = state.relayBrowserUrl.ifBlank { state.primaryUrl }
                    if (showQr && qrTarget.isNotBlank()) {
                        val bmp = remember(qrTarget) { generateQrBitmap(qrTarget) }
                        bmp?.let {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 8.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Image(
                                    bitmap = it.asImageBitmap(),
                                    contentDescription = "QR Code for Tesla URL",
                                    modifier = Modifier
                                        .size(180.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                )
                            }
                        }
                    }

                    if (state.hotspotIps.size > 1) {
                        Text(
                            text = "Detected interfaces: ${state.hotspotIps.joinToString(", ")}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        // Live Telemetry Grid
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "Live Pipeline Telemetry",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                MetricRow("Video Preset", "${config.resolution.label} @ ${config.fps.label}")
                MetricRow("Vehicle State", if (config.isParked) "Parked (Unrestricted)" else "Driving (Restricted)")
                MetricRow("Source State", state.aapStatus.label, highlight = state.aapStatus == AapStatus.STREAMING || state.aapStatus == AapStatus.TEST_STREAM)
                MetricRow("Active Transport", state.transportStatus, highlight = state.transportStatus.startsWith("WebRTC P2P"))
                MetricRow("Domain Relay", state.relayStatus.label, highlight = state.relayStatus == RelayStatus.CONNECTED)
                MetricRow("Local VPN Bridge", if (state.vpnActive) "Active (${config.vpnVirtualAddress})" else "Inactive")
                MetricRow("Browser Clients", "${state.connectedClients} connected")
                MetricRow("Video Frames Sent", state.framesSent.toString())
                MetricRow("Touch Events", state.touchEventsReceived.toString())
            }
        }

        // Quick Android System Shortcuts
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            OutlinedButton(
                onClick = {
                    runCatching {
                        context.startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS))
                    }
                },
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Default.WifiTethering, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Hotspot Settings", maxLines = 1)
            }

            OutlinedButton(
                onClick = { openAndroidAutoSettings(context) },
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Default.DirectionsCar, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(if (androidAutoInstalled) "Android Auto" else "AA Not Installed", maxLines = 1)
            }
        }
    }
}

@Composable
private fun UrlCopyRow(
    label: String,
    url: String,
    onOpen: () -> Unit,
    onCopy: () -> Unit,
    onQrClick: (() -> Unit)?
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surface)
            .padding(horizontal = 12.dp, vertical = 8.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = url,
                style = MaterialTheme.typography.bodyMedium,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.weight(1f)
            )
            IconButton(onClick = onOpen, modifier = Modifier.size(34.dp)) {
                Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = "Open in Browser")
            }
            if (onQrClick != null) {
                IconButton(onClick = onQrClick, modifier = Modifier.size(34.dp)) {
                    Icon(Icons.Default.QrCode2, contentDescription = "Show QR Code")
                }
            }
            IconButton(onClick = onCopy, modifier = Modifier.size(34.dp)) {
                Icon(Icons.Default.ContentCopy, contentDescription = "Copy URL")
            }
        }
    }
}

@Composable
private fun MetricRow(
    label: String,
    value: String,
    highlight: Boolean = false
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            color = if (highlight) Color(0xFF22C55E) else MaterialTheme.colorScheme.onSurface
        )
    }
}

private fun openUrlInBrowser(context: Context, url: String) {
    runCatching {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    }.onFailure {
        Toast.makeText(context, "No browser available to open $url", Toast.LENGTH_SHORT).show()
    }
}

private fun copyToClipboard(context: Context, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText("RemoteDroid URL", text))
    Toast.makeText(context, "Copied $text", Toast.LENGTH_SHORT).show()
}

private fun openAndroidAutoSettings(context: Context) {
    val gearheadPkg = "com.google.android.projection.gearhead"
    val candidates = listOfNotNull(
        Intent("com.google.android.projection.gearhead.SETTINGS").setPackage(gearheadPkg),
        Intent(Intent.ACTION_APPLICATION_PREFERENCES).setPackage(gearheadPkg),
        Intent().setClassName(
            gearheadPkg,
            "com.google.android.projection.gearhead.companion.settings.DefaultSettingsActivity"
        ),
        context.packageManager.getLaunchIntentForPackage(gearheadPkg),
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$gearheadPkg"))
    )

    for (intent in candidates) {
        if (runCatching { context.startActivity(intent) }.isSuccess) {
            return
        }
    }
    Toast.makeText(context, "Android Auto settings not found on this device", Toast.LENGTH_SHORT).show()
}
