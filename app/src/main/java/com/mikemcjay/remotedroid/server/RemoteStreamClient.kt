package com.mikemcjay.remotedroid.server

import android.annotation.SuppressLint
import android.util.Log
import com.mikemcjay.remotedroid.data.AapStatus
import com.mikemcjay.remotedroid.data.StreamConfig
import com.mikemcjay.remotedroid.player.RemoteAudioPlayer
import java.net.URI
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.CompletableDeferred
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
import org.json.JSONObject

/**
 * WebSocket client used when RemoteDroid runs in Receiver Mode on a tablet or secondary display,
 * pulling live Android Auto H.264 video + audio from a host phone's [WebServer] (or relay) and
 * sending touch, viewport, and parked-state updates back upstream.
 */
class RemoteStreamClient(
    private val streamHub: StreamHub,
    private val onStatusChanged: (AapStatus, String, String?) -> Unit,
    private val onTouchCountIncrement: () -> Unit
) {
    companion object {
        private const val TAG = "RemoteStreamClient"
        const val DEFAULT_HOST_PORT = 8443

        fun buildViewerWsUrl(rawInput: String, defaultPort: Int = DEFAULT_HOST_PORT): String? {
            val trimmed = rawInput.trim()
            if (trimmed.isBlank()) return null

            val hadExplicitScheme = trimmed.contains("://")
            val schemeNormalized = when {
                trimmed.startsWith("https://", ignoreCase = true) ->
                    "wss://" + trimmed.substring(8)
                trimmed.startsWith("http://", ignoreCase = true) ->
                    "ws://" + trimmed.substring(7)
                trimmed.startsWith("wss://", ignoreCase = true) ||
                    trimmed.startsWith("ws://", ignoreCase = true) -> trimmed
                else -> "wss://$trimmed"
            }

            val uri = runCatching { URI(schemeNormalized) }.getOrNull() ?: return null
            val host = uri.host ?: return null
            if (host.isBlank()) return null

            val effectivePort = when {
                uri.port > 0 -> uri.port
                !hadExplicitScheme -> defaultPort
                else -> -1
            }
            val hostAuthority = if (host.contains(":") && !host.startsWith("[")) "[$host]" else host
            val portSuffix = if (effectivePort > 0) ":$effectivePort" else ""
            val path = when {
                uri.rawPath.isNullOrBlank() || uri.rawPath == "/" -> "/ws"
                else -> uri.rawPath
            }
            val querySuffix = if (!uri.rawQuery.isNullOrBlank()) "?${uri.rawQuery}" else ""
            return "${uri.scheme.lowercase()}://$hostAuthority$portSuffix$path$querySuffix"
        }

        fun isLocalOrPrivateHost(host: String): Boolean {
            val lower = host.trim().trimStart('[').trimEnd(']').lowercase()
            if (lower == "localhost" || lower.endsWith(".local")) return true
            if (lower.startsWith("127.") || lower.startsWith("10.") ||
                lower.startsWith("192.168.") || lower.startsWith("169.254.") ||
                lower.startsWith("fe80:")
            ) {
                return true
            }
            val octets = lower.split('.')
            if (octets.size == 4) {
                val first = octets[0].toIntOrNull()
                val second = octets[1].toIntOrNull()
                if (first == 172 && second != null && second in 16..31) return true
                if (first == 100 && second != null && second in 64..127) return true
            }
            return false
        }
    }

    private val standardClient: OkHttpClient = OkHttpClient.Builder()
        .pingInterval(15, TimeUnit.SECONDS)
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    // Dedicated client accepting self-signed certificates from RemoteDroid's local hotspot WebServer.
    private val localSelfSignedClient: OkHttpClient by lazy {
        @SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager")
        val trustAll = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val sslContext = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf<TrustManager>(trustAll), SecureRandom())
        }
        standardClient.newBuilder()
            .sslSocketFactory(sslContext.socketFactory, trustAll)
            .hostnameVerifier { _, _ -> true }
            .build()
    }

    private val audioPlayer = RemoteAudioPlayer()
    private var job: Job? = null

    @Volatile
    private var activeWebSocket: WebSocket? = null

    @Volatile
    private var activeConfig: StreamConfig = StreamConfig()

    @Volatile
    private var latestViewport: ViewportReport? = null

    fun start(scope: CoroutineScope, config: StreamConfig) {
        stop()
        activeConfig = config
        val wsUrl = buildViewerWsUrl(config.receiverHostUrl)
        if (wsUrl == null) {
            onStatusChanged(
                AapStatus.ERROR,
                "Enter a valid phone host IP or URL before starting Receiver Mode",
                "Receiver host address is empty or invalid"
            )
            return
        }

        val host = runCatching { URI(wsUrl).host }.getOrNull().orEmpty()
        val client = if (isLocalOrPrivateHost(host)) localSelfSignedClient else standardClient

        job = scope.launch(Dispatchers.IO) {
            var backoffMs = 1500L
            while (isActive) {
                onStatusChanged(AapStatus.CONNECTING, "Connecting to host $host...", null)
                val wasConnected = connectOnce(client, wsUrl, config)
                if (!isActive) break
                backoffMs = if (wasConnected) 1500L else (backoffMs * 2).coerceAtMost(8000L)
                delay(backoffMs)
            }
        }
    }

    private suspend fun connectOnce(
        client: OkHttpClient,
        wsUrl: String,
        config: StreamConfig
    ): Boolean {
        val doneSignal = CompletableDeferred<Boolean>()
        var wasConnected = false

        val request = Request.Builder().url(wsUrl).build()
        val ws = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                wasConnected = true
                Log.i(TAG, "Receiver connected to $wsUrl")
                onStatusChanged(
                    AapStatus.HANDSHAKING,
                    "Connected to phone — waiting for Android Auto video...",
                    null
                )
                val hello = JSONObject().apply {
                    put("type", "receiver-hello")
                    put("audio", config.receiverPlayAudio)
                }
                webSocket.send(hello.toString())
                webSocket.send("""{"type":"transport-state","mode":"wss"}""")
                latestViewport?.let { sendViewportOverSocket(webSocket, it) }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val data = bytes.toByteArray()
                if (data.isEmpty()) return
                when (data[0]) {
                    StreamHub.MSG_TYPE_CONFIG -> {
                        streamHub.injectRemotePacket(data)
                    }
                    StreamHub.MSG_TYPE_STATUS -> {
                        streamHub.injectRemotePacket(data)
                        parseAndReportStatus(data)
                    }
                    StreamHub.MSG_TYPE_VIDEO -> {
                        streamHub.injectRemotePacket(data)
                    }
                    StreamHub.MSG_TYPE_AUDIO -> {
                        if (activeConfig.receiverPlayAudio) {
                            audioPlayer.playAudioPacket(data)
                        }
                    }
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                audioPlayer.release()
                val msg = if (reason.isNotBlank()) "Host closed ($reason)" else "Host disconnected"
                onStatusChanged(AapStatus.DISCONNECTED, msg, null)
                doneSignal.complete(wasConnected)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                audioPlayer.release()
                val err = response?.message ?: t.message ?: "Unable to reach host"
                Log.w(TAG, "Receiver WebSocket failure ($wsUrl): $err")
                onStatusChanged(AapStatus.ERROR, "Waiting for host ($err)...", err)
                doneSignal.complete(wasConnected)
            }
        })

        activeWebSocket = ws
        return try {
            doneSignal.await()
        } finally {
            activeWebSocket = null
            ws.cancel()
        }
    }

    private fun parseAndReportStatus(packet: ByteArray) {
        if (packet.size <= 1) return
        val json = runCatching {
            JSONObject(packet.copyOfRange(1, packet.size).toString(Charsets.UTF_8))
        }.getOrNull() ?: return
        val aapConnected = json.optBoolean("aapConnected", false)
        val message = json.optString("message", "").ifBlank {
            if (aapConnected) "Android Auto active on host" else "Waiting for Android Auto on host..."
        }
        onStatusChanged(
            if (aapConnected) AapStatus.STREAMING else AapStatus.HANDSHAKING,
            message,
            null
        )
    }

    fun sendTouch(event: BrowserTouchEvent) {
        val ws = activeWebSocket ?: return
        val pkt = StreamHub.encodeTouchPacket(event, streamHub.activeFraming) ?: return
        if (ws.send(pkt.toByteString())) {
            onTouchCountIncrement()
        }
    }

    fun sendViewport(report: ViewportReport) {
        latestViewport = report
        val ws = activeWebSocket ?: return
        sendViewportOverSocket(ws, report)
    }

    fun sendParkedState(isParked: Boolean) {
        val ws = activeWebSocket ?: return
        val json = JSONObject().apply {
            put("type", "parked-state")
            put("isParked", isParked)
        }
        ws.send(json.toString())
    }

    private fun sendViewportOverSocket(ws: WebSocket, report: ViewportReport) {
        val json = JSONObject().apply {
            put("type", "viewport")
            put("width", report.width)
            put("height", report.height)
            report.framingMode?.let { put("framingMode", it.name) }
        }
        ws.send(json.toString())
    }

    fun stop() {
        job?.cancel()
        job = null
        try {
            activeWebSocket?.close(1000, "Stopped")
        } catch (_: Exception) {}
        activeWebSocket = null
        audioPlayer.release()
        streamHub.clearVideoCache()
        onStatusChanged(AapStatus.DISCONNECTED, "Stopped", null)
    }
}
