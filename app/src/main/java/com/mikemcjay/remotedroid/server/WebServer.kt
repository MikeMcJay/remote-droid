package com.mikemcjay.remotedroid.server

import android.content.Context
import android.util.Log
import com.mikemcjay.remotedroid.data.StreamConfig
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.engine.ApplicationEngine
import io.ktor.server.engine.applicationEngineEnvironment
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.engine.sslConnector
import io.ktor.server.netty.Netty
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.pingPeriod
import io.ktor.server.websocket.timeout
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readBytes
import io.ktor.websocket.readText
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

class WebServer(
    private val context: Context,
    private val streamHub: StreamHub,
    private val certManager: TlsCertificateManager,
    private val onTouchEvent: (BrowserTouchEvent) -> Unit,
    private val onViewportReported: (ViewportReport) -> Unit = {},
    private val onSignalingMessage: (String) -> Unit = {},
    private val onParkedChanged: (Boolean) -> Unit = {}
) {
    companion object {
        private const val TAG = "RemoteDroidWebServer"
        private val VIEWER_ID_REGEX = Regex(""""viewerId"\s*:\s*"([^"]+)"""")
    }

    private data class LocalViewer(
        val id: String,
        val session: DefaultWebSocketServerSession,
        val textOutbound: Channel<String> = Channel(capacity = 32),
        val closedSignal: CompletableDeferred<Unit> = CompletableDeferred(),
        @Volatile var relayVideoEnabled: Boolean = true
    )

    private var engine: ApplicationEngine? = null
    private val viewers = ConcurrentHashMap<String, LocalViewer>()

    @Volatile
    private var activeConfig: StreamConfig = StreamConfig()

    fun sendText(text: String): Boolean {
        if (viewers.isEmpty()) return false
        val targetId = VIEWER_ID_REGEX.find(text)?.groupValues?.get(1)
        if (!targetId.isNullOrBlank()) {
            return viewers[targetId]?.textOutbound?.trySend(text)?.isSuccess == true
        }
        var sent = false
        viewers.values.forEach { viewer ->
            if (viewer.textOutbound.trySend(text).isSuccess) {
                sent = true
            }
        }
        return sent
    }

    fun start(config: StreamConfig, hotspotIps: List<String>) {
        stop()
        activeConfig = config

        val sanIps = (hotspotIps + config.vpnVirtualAddress).distinct()
        val keystoreInfo = certManager.loadOrCreateKeystore(
            customDomain = config.customDomain,
            sanIps = sanIps,
            useCustomCert = config.useCustomTlsCert,
            customPkcs12Path = config.customPkcs12Path,
            customPassword = config.customPkcs12Password
        )

        val httpRedirectPort = if (config.serverPort == 8080) 8081 else 8080

        val env = applicationEngineEnvironment {
            connector {
                host = "0.0.0.0"
                port = httpRedirectPort
            }
            sslConnector(
                keyStore = keystoreInfo.keyStore,
                keyAlias = keystoreInfo.keyAlias,
                keyStorePassword = { keystoreInfo.storePassword },
                privateKeyPassword = { keystoreInfo.keyPassword }
            ) {
                host = "0.0.0.0"
                port = config.serverPort
            }

            module {
                install(WebSockets) {
                    pingPeriod = Duration.ofSeconds(10)
                    timeout = Duration.ofSeconds(20)
                    maxFrameSize = Long.MAX_VALUE
                    masking = false
                }

                routing {
                    get("/") {
                        serveAsset(call, "web/index.html", ContentType.Text.Html)
                    }
                    get("/index.html") {
                        serveAsset(call, "web/index.html", ContentType.Text.Html)
                    }
                    get("/styles.css") {
                        serveAsset(call, "web/styles.css", ContentType.Text.CSS)
                    }
                    get("/decoder.js") {
                        serveAsset(call, "web/decoder.js", ContentType.Application.JavaScript)
                    }
                    get("/input.js") {
                        serveAsset(call, "web/input.js", ContentType.Application.JavaScript)
                    }
                    get("/webrtc.js") {
                        serveAsset(call, "web/webrtc.js", ContentType.Application.JavaScript)
                    }
                    get("/health") {
                        call.respondText("OK", ContentType.Text.Plain)
                    }

                    webSocket("/ws") {
                        val clientId = UUID.randomUUID().toString()
                        val viewer = LocalViewer(id = clientId, session = this)
                        viewers[clientId] = viewer
                        val outbound = streamHub.subscribe(clientId)
                        var audioSenderJob: Job? = null
                        Log.i(TAG, "Browser client connected: $clientId")

                        viewer.textOutbound.trySend("""{"type":"welcome","viewerId":"$clientId"}""")
                        onSignalingMessage("""{"type":"viewer-joined","viewerId":"$clientId"}""")

                        val senderJob = launch(Dispatchers.IO) {
                            try {
                                for (packet in outbound) {
                                    if (!viewer.relayVideoEnabled &&
                                        packet.isNotEmpty() && packet[0] == StreamHub.MSG_TYPE_VIDEO
                                    ) {
                                        continue
                                    }
                                    send(Frame.Binary(true, packet))
                                }
                            } catch (_: CancellationException) {
                            } catch (e: Exception) {
                                Log.w(TAG, "Sender error for $clientId: ${e.message}")
                            }
                        }

                        val textSenderJob = launch(Dispatchers.IO) {
                            try {
                                for (msg in viewer.textOutbound) {
                                    send(Frame.Text(msg))
                                }
                            } catch (_: CancellationException) {
                            } catch (e: Exception) {
                                Log.w(TAG, "Signaling sender error for $clientId: ${e.message}")
                            }
                        }

                        try {
                            for (frame in incoming) {
                                when (frame) {
                                    is Frame.Binary -> {
                                        val data = frame.readBytes()
                                        if (data.isNotEmpty()) {
                                            when (data[0]) {
                                                StreamHub.MSG_TYPE_TOUCH -> {
                                                    StreamHub.parseTouchPacket(data, streamHub.activeFraming)
                                                        ?.let(onTouchEvent)
                                                }
                                                StreamHub.MSG_TYPE_PING -> {
                                                    send(Frame.Binary(true, data))
                                                }
                                            }
                                        }
                                    }
                                    is Frame.Text -> {
                                        val text = frame.readText()
                                        StreamHub.parseViewportMessage(text)
                                            ?.let(onViewportReported)
                                        val json = runCatching { JSONObject(text) }.getOrNull()
                                        if (json != null) {
                                            val type = json.optString("type")
                                            if (type == "receiver-hello") {
                                                val wantsAudio = json.optBoolean("audio", false)
                                                viewer.relayVideoEnabled = true
                                                audioSenderJob?.cancel()
                                                streamHub.unsubscribeAudio(clientId)
                                                if (wantsAudio) {
                                                    val audioOutbound = streamHub.subscribeAudio(clientId)
                                                    audioSenderJob = launch(Dispatchers.IO) {
                                                        try {
                                                            for (pkt in audioOutbound) {
                                                                send(Frame.Binary(true, pkt))
                                                            }
                                                        } catch (_: CancellationException) {
                                                        } catch (e: Exception) {
                                                            Log.w(TAG, "Audio sender error for $clientId: ${e.message}")
                                                        }
                                                    }
                                                }
                                            } else if (type == "parked-state" && json.has("isParked")) {
                                                onParkedChanged(json.optBoolean("isParked", true))
                                            } else if (type == "transport-state") {
                                                val wasEnabled = viewer.relayVideoEnabled
                                                val enableWss = json.optString("mode") != "webrtc"
                                                viewer.relayVideoEnabled = enableWss
                                                if (!wasEnabled && enableWss) {
                                                    streamHub.getCachedReconnectPackets().forEach { pkt ->
                                                        send(Frame.Binary(true, pkt))
                                                    }
                                                }
                                                json.put("viewerId", clientId)
                                                onSignalingMessage(json.toString())
                                            } else if (type.startsWith("rtc-")) {
                                                json.put("viewerId", clientId)
                                                onSignalingMessage(json.toString())
                                            }
                                        }
                                    }
                                    else -> Unit
                                }
                            }
                        } catch (e: Exception) {
                            Log.d(TAG, "Client $clientId disconnected: ${e.message}")
                        } finally {
                            audioSenderJob?.cancel()
                            streamHub.unsubscribeAudio(clientId)
                            senderJob.cancel()
                            textSenderJob.cancel()
                            viewer.textOutbound.close()
                            viewers.remove(clientId)
                            streamHub.unsubscribe(clientId)
                            onSignalingMessage("""{"type":"viewer-left","viewerId":"$clientId"}""")
                            viewer.closedSignal.complete(Unit)
                            Log.i(TAG, "Browser client removed: $clientId")
                        }
                    }
                }
            }
        }

        engine = embeddedServer(Netty, env).start(wait = false)
        Log.i(TAG, "HTTPS/WSS server started on port ${config.serverPort}")
    }

    private suspend fun serveAsset(
        call: io.ktor.server.application.ApplicationCall,
        assetPath: String,
        contentType: ContentType
    ) {
        try {
            val bytes = context.assets.open(assetPath).use { it.readBytes() }
            call.respondBytes(bytes, contentType)
        } catch (e: Exception) {
            Log.e(TAG, "Missing asset $assetPath", e)
            call.respondText("Not found", status = HttpStatusCode.NotFound)
        }
    }

    @Synchronized
    fun stop() {
        val currentEngine = engine ?: return
        engine = null
        try {
            val activeViewers = viewers.values.toList()
            activeViewers.forEach { it.textOutbound.close() }
            if (activeViewers.isNotEmpty()) {
                // Drain active WebSocket sessions while Netty's EventLoopGroup is still alive so
                // internal ws-pinger/ws-ponger coroutines never resume onto a terminated executor.
                runBlocking(Dispatchers.IO) {
                    activeViewers.forEach { viewer ->
                        launch {
                            runCatching {
                                viewer.session.close(
                                    CloseReason(CloseReason.Codes.GOING_AWAY, "Server stopping")
                                )
                            }
                        }
                    }
                    val drained = withTimeoutOrNull(500L) {
                        activeViewers.map { it.closedSignal }.awaitAll()
                        true
                    } ?: false
                    if (!drained) {
                        activeViewers.forEach { viewer ->
                            runCatching { viewer.session.cancel("Server stopping") }
                        }
                        withTimeoutOrNull(300L) {
                            activeViewers.map { it.closedSignal }.awaitAll()
                        }
                    }
                    delay(150L)
                }
            }
            viewers.clear()
            currentEngine.stop(gracePeriodMillis = 1000L, timeoutMillis = 3000L)
        } catch (e: Exception) {
            Log.w(TAG, "Error stopping Ktor engine: ${e.message}")
        }
    }
}
