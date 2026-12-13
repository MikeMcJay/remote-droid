package com.mikemcjay.remotedroid.server

import android.util.Log
import com.mikemcjay.remotedroid.data.RelayStatus
import com.mikemcjay.remotedroid.data.StreamConfig
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString

/**
 * Outbound WebSocket uplink client connecting the Android phone to the public domain relay
 * (standard port 443 HTTPS/WSS) so Tesla browsers can connect without hitting local IP blocks
 * or Android hotspot firewall restrictions.
 */
class RelayClient(
    private val streamHub: StreamHub,
    private val onTouchEvent: (BrowserTouchEvent) -> Unit,
    private val onRelayStatusChanged: (RelayStatus, String?) -> Unit,
    private val onViewportReported: (ViewportReport) -> Unit = {}
) {
    companion object {
        private const val TAG = "RelayClient"
        private const val SUBSCRIBER_ID = "relay-uplink"
        private const val DELTA_DROP_QUEUE_BYTES = 256L * 1024L
        private const val HARD_DROP_QUEUE_BYTES = 1024L * 1024L

        fun buildIngestWsUrl(baseUrl: String, roomId: String, secret: String): String {
            val trimmed = baseUrl.trim().trimEnd('/')
            val wsBase = when {
                trimmed.startsWith("https://", ignoreCase = true) ->
                    "wss://" + trimmed.removePrefix("https://")
                trimmed.startsWith("http://", ignoreCase = true) ->
                    "ws://" + trimmed.removePrefix("http://")
                trimmed.startsWith("wss://", ignoreCase = true) ||
                    trimmed.startsWith("ws://", ignoreCase = true) -> trimmed
                else -> "wss://$trimmed"
            }
            val safeRoom = URLEncoder.encode(roomId.ifBlank { "default" }, "UTF-8")
            val safeSecret = URLEncoder.encode(secret, "UTF-8")
            return "$wsBase/ingest?room=$safeRoom&secret=$safeSecret"
        }

        fun buildBrowserUrl(baseUrl: String, roomId: String): String {
            val trimmed = baseUrl.trim().trimEnd('/')
            val httpBase = when {
                trimmed.startsWith("wss://", ignoreCase = true) ->
                    "https://" + trimmed.removePrefix("wss://")
                trimmed.startsWith("ws://", ignoreCase = true) ->
                    "http://" + trimmed.removePrefix("ws://")
                trimmed.startsWith("https://", ignoreCase = true) ||
                    trimmed.startsWith("http://", ignoreCase = true) -> trimmed
                else -> "https://$trimmed"
            }
            val safeRoom = URLEncoder.encode(roomId.ifBlank { "default" }, "UTF-8")
            return "$httpBase/?room=$safeRoom"
        }
    }

    private val client = OkHttpClient.Builder()
        .pingInterval(30, TimeUnit.SECONDS)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private var job: Job? = null
    private var senderJob: Job? = null
    private var activeWebSocket: WebSocket? = null

    fun start(scope: CoroutineScope, config: StreamConfig) {
        stop()
        if (config.relayBaseUrl.isBlank()) {
            onRelayStatusChanged(RelayStatus.ERROR, "Relay URL is blank")
            return
        }

        val ingestUrl = buildIngestWsUrl(config.relayBaseUrl, config.relayRoomId, config.relaySecret)
        job = scope.launch(Dispatchers.IO) {
            var backoffMs = 1500L
            while (isActive) {
                onRelayStatusChanged(RelayStatus.CONNECTING, null)
                val connected = connectOnce(scope, ingestUrl, config)
                if (!isActive) break
                backoffMs = if (connected) 1500L else (backoffMs * 2).coerceAtMost(10000L)
                delay(backoffMs)
            }
        }
    }

    private suspend fun connectOnce(
        scope: CoroutineScope,
        ingestUrl: String,
        config: StreamConfig
    ): Boolean {
        val doneSignal = kotlinx.coroutines.CompletableDeferred<Boolean>()
        var wasConnected = false

        val req = Request.Builder().url(ingestUrl).build()
        val ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                wasConnected = true
                Log.i(TAG, "Relay uplink connected to $ingestUrl")
                onRelayStatusChanged(RelayStatus.CONNECTED, null)

                val outbound = streamHub.subscribe(SUBSCRIBER_ID)
                senderJob?.cancel()
                senderJob = scope.launch(Dispatchers.IO) {
                    try {
                        for (packet in outbound) {
                            val queued = webSocket.queueSize()
                            if (packet.isNotEmpty() && packet[0] == StreamHub.MSG_TYPE_VIDEO && packet.size > 9) {
                                val annexB = packet.copyOfRange(9, packet.size)
                                val isConfig = StreamHub.containsCodecConfigNalu(annexB)
                                val isImportant = StreamHub.containsIdrOrConfigNalu(annexB)
                                if (!isImportant && queued > DELTA_DROP_QUEUE_BYTES) {
                                    continue
                                }
                                if (!isConfig && queued > HARD_DROP_QUEUE_BYTES) {
                                    continue
                                }
                            }
                            webSocket.send(packet.toByteString())
                        }
                    } catch (_: Exception) {
                    }
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                StreamHub.parseViewportMessage(text)?.let(onViewportReported)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val data = bytes.toByteArray()
                if (data.isEmpty()) return
                when (data[0]) {
                    StreamHub.MSG_TYPE_TOUCH -> {
                        StreamHub.parseTouchPacket(data, streamHub.activeFraming)?.let(onTouchEvent)
                    }
                    StreamHub.MSG_TYPE_PING -> {
                        webSocket.send(bytes)
                    }
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                Log.i(TAG, "Relay closed: $code $reason")
                streamHub.unsubscribe(SUBSCRIBER_ID)
                senderJob?.cancel()
                onRelayStatusChanged(RelayStatus.ERROR, if (reason.isNotBlank()) "Relay closed: $reason" else null)
                doneSignal.complete(wasConnected)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val msg = response?.message ?: t.message ?: "Relay connection failed"
                Log.w(TAG, "Relay failure: $msg")
                streamHub.unsubscribe(SUBSCRIBER_ID)
                senderJob?.cancel()
                onRelayStatusChanged(RelayStatus.ERROR, msg)
                doneSignal.complete(wasConnected)
            }
        })

        activeWebSocket = ws
        return try {
            doneSignal.await()
        } finally {
            senderJob?.cancel()
            streamHub.unsubscribe(SUBSCRIBER_ID)
            activeWebSocket = null
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        senderJob?.cancel()
        senderJob = null
        try {
            activeWebSocket?.close(1000, "Stopped")
        } catch (_: Exception) {}
        activeWebSocket = null
        streamHub.unsubscribe(SUBSCRIBER_ID)
        onRelayStatusChanged(RelayStatus.DISABLED, null)
    }
}
