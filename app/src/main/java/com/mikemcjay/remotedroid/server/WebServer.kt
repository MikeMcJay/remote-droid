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
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.pingPeriod
import io.ktor.server.websocket.timeout
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readBytes
import io.ktor.websocket.readText
import java.time.Duration
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class WebServer(
    private val context: Context,
    private val streamHub: StreamHub,
    private val certManager: TlsCertificateManager,
    private val onTouchEvent: (BrowserTouchEvent) -> Unit,
    private val onViewportReported: (Int, Int) -> Unit = { _, _ -> }
) {
    companion object {
        private const val TAG = "RemoteDroidWebServer"
    }

    private var engine: ApplicationEngine? = null

    @Volatile
    private var activeConfig: StreamConfig = StreamConfig()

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
                    get("/health") {
                        call.respondText("OK", ContentType.Text.Plain)
                    }

                    webSocket("/ws") {
                        val clientId = UUID.randomUUID().toString()
                        val outbound = streamHub.subscribe(clientId)
                        Log.i(TAG, "Browser client connected: $clientId")

                        val senderJob = launch(Dispatchers.IO) {
                            try {
                                for (packet in outbound) {
                                    send(Frame.Binary(true, packet))
                                }
                            } catch (_: CancellationException) {
                            } catch (e: Exception) {
                                Log.w(TAG, "Sender error for $clientId: ${e.message}")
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
                                                    val res = activeConfig.resolution
                                                    StreamHub.parseTouchPacket(data, res.width, res.height)
                                                        ?.let(onTouchEvent)
                                                }
                                                StreamHub.MSG_TYPE_PING -> {
                                                    send(Frame.Binary(true, data))
                                                }
                                            }
                                        }
                                    }
                                    is Frame.Text -> {
                                        val msg = frame.readText()
                                        if (msg.contains("\"viewport\"")) {
                                            val w = Regex("\"width\"\\s*:\\s*(\\d+)").find(msg)?.groupValues?.get(1)?.toIntOrNull()
                                            val h = Regex("\"height\"\\s*:\\s*(\\d+)").find(msg)?.groupValues?.get(1)?.toIntOrNull()
                                            if (w != null && h != null) {
                                                onViewportReported(w, h)
                                            }
                                        }
                                    }
                                    else -> Unit
                                }
                            }
                        } catch (e: Exception) {
                            Log.d(TAG, "Client $clientId disconnected: ${e.message}")
                        } finally {
                            senderJob.cancel()
                            streamHub.unsubscribe(clientId)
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

    fun stop() {
        try {
            engine?.stop(gracePeriodMillis = 250, timeoutMillis = 1000)
        } catch (e: Exception) {
            Log.w(TAG, "Error stopping Ktor engine: ${e.message}")
        } finally {
            engine = null
        }
    }
}
