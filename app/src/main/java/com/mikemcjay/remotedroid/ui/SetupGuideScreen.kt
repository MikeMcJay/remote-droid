package com.mikemcjay.remotedroid.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

@Composable
fun SetupGuideScreen(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        GuideSectionHeader("Before You Start")
        GuideCard(
            title = "1. Android Auto Head Unit Server & AAP Certificate",
            body = "Open Android Auto settings on your device, scroll to Version, and tap it 10 times to unlock Developer Mode. Open the top-right menu -> Developer settings -> Start head unit server (listens on 127.0.0.1:5277). In RemoteDroid Settings, enable Use Custom AAP Client PKCS12 and pick your Android Auto DHU .p12/.pfx file so the mTLS handshake on :5277 succeeds."
        )
        GuideCard(
            title = "2. Audio Routing (Car Bluetooth vs. Device Speakers)",
            body = "If your phone/tablet is paired to your car via Bluetooth A2DP, leave Play Media Audio in App turned OFF in Settings so music plays directly over Bluetooth with steering-wheel controls. For a standalone tablet without car Bluetooth, turn Play Media Audio in App ON to hear media through the device speakers."
        )

        GuideSectionHeader("Streaming Modes")
        GuideCard(
            title = "On-Device Player (Default)",
            subtitle = "Best for phones or GMS tablets that can run Android Auto locally",
            body = "Decodes Android Auto's H.264 video stream locally via hardware MediaCodec with zero network latency. Select On-Device Player on the Dashboard and tap Start Streaming to launch the full-screen player automatically. Press the system Back button during playback to open the floating HUD (switch Auto/Crop/Stretch/16:9 framing, toggle Parked/Driving sensors live, return to Dashboard, or Stop)."
        )
        GuideCard(
            title = "Receiver (From Phone)",
            subtitle = "Best for Wi-Fi tablets or devices without Android Auto installed",
            body = "Turns this tablet into a native Android Auto display without needing Android Auto or Google Play Services on the tablet. Start Local Server on your phone (with Head Unit Server running on the phone), connect the tablet to your phone's hotspot or the same Wi-Fi, select Receiver (From Phone) on the tablet, tap the auto-discovered phone host (or type IP:8443), and tap Connect & Launch Player. Touch, viewport framing, audio, and Parked/Driving toggles sync directly with your phone."
        )
        GuideCard(
            title = "Local Server",
            subtitle = "Direct hotspot / Wi-Fi streaming to an external browser with no cloud VPS",
            body = "Starts the on-device HTTPS/WSS server and local WebRTC path over your Wi-Fi or mobile hotspot (turn off AP/Client isolation if your phone has that toggle). Connect the target browser to the same hotspot and open the HTTPS URL shown on the Dashboard, accepting the self-signed certificate prompt (or load your own .p12 TLS cert in Settings). Note: some restricted browsers block private LAN IPs unless bridged via Settings -> Enable Local VPN Bridge."
        )
        GuideCard(
            title = "Cloud Relay",
            subtitle = "Port 443 HTTPS relay via your own hosted server",
            body = "Routes the stream through your own self-hosted relay/ server (Node/Docker) over standard HTTPS/WSS port 443—no private-IP or local VPN hurdles in external browsers. In Settings -> Domain Relay Uplink, enter your own Relay Base URL (https://...), Room ID, and Relay Ingest Secret before starting, then open the generated room URL in your target browser."
        )
        GuideCard(
            title = "Hybrid WebRTC",
            subtitle = "Cloud Relay entry URL with direct P2P upgrade over hotspot",
            body = "Uses your self-hosted Cloud Relay (configure Relay Base URL, Room ID, and Secret in Settings) as the HTTPS landing page and signaling broker, then negotiates a direct peer-to-peer WebRTC link over your hotspot to cut relay latency. If direct P2P cannot connect behind strict NAT, it falls back automatically to Cloud Relay WebSockets."
        )

        GuideSectionHeader("Testing & Controls")
        GuideCard(
            title = "Test Stream & Portrait Tips",
            body = "Use the Test Stream pill on the Dashboard to generate a live H.264 test card without needing Android Auto running on :5277. In On-Device Player portrait mode, if Google Maps enters a limited top bar that blocks panning, press Back to open the HUD and switch framing from Auto to 16:9 (or rotate to landscape)."
        )
    }
}

@Composable
private fun GuideSectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 4.dp)
    )
}

@Composable
private fun GuideCard(
    title: String,
    body: String,
    subtitle: String? = null
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
        )
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            Text(
                text = body,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
