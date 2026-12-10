package com.mikemcjay.remotedroid.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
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
        GuideStepCard(
            step = "1. Enable Android Auto Head Unit Server",
            body = "Open Android Auto settings on your phone, scroll to Version, and tap it 10 times to unlock Developer Mode. Open the top-right menu -> Developer settings -> Start head unit server (listens on 127.0.0.1:5277)."
        )
        GuideStepCard(
            step = "2. Connect Audio via Bluetooth A2DP",
            body = "Pair and connect your phone to your Tesla over standard Bluetooth. RemoteDroid keeps audio on Bluetooth A2DP for minimal latency and full Tesla media control integration."
        )
        GuideStepCard(
            step = "3. Start Phone Wi-Fi Hotspot",
            body = "Enable your phone's mobile hotspot (disable AP/Client isolation if your phone has that toggle) and connect your Tesla's Wi-Fi to your phone's hotspot."
        )
        GuideStepCard(
            step = "4. Start Streaming & Open in Tesla Browser",
            body = "Tap Start Streaming on the Dashboard, then open the displayed https:// URL in your Tesla's built-in browser. Until your custom domain certificate is plugged in, proceed past the browser's self-signed HTTPS warning."
        )
        GuideStepCard(
            step = "5. Desktop Browser / Test Stream Mode",
            body = "To verify video & touch decoding without sitting in the car, switch the source pill to Test Stream, connect a laptop to the same Wi-Fi/hotspot, and open the displayed HTTPS URL in Chrome."
        )
    }
}

@Composable
private fun GuideStepCard(step: String, body: String) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = step,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = body,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
