package com.mikemcjay.remotedroid.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.mikemcjay.remotedroid.MainActivity
import com.mikemcjay.remotedroid.R
import com.mikemcjay.remotedroid.aap.AapClient
import com.mikemcjay.remotedroid.data.AapStatus
import com.mikemcjay.remotedroid.data.ConnectionMode
import com.mikemcjay.remotedroid.data.PipelineStatus
import com.mikemcjay.remotedroid.data.RelayStatus
import com.mikemcjay.remotedroid.data.StreamConfig
import com.mikemcjay.remotedroid.data.StreamSourceMode
import com.mikemcjay.remotedroid.data.VideoFramingMode
import com.mikemcjay.remotedroid.server.BrowserTouchEvent
import com.mikemcjay.remotedroid.server.HostDiscoveryManager
import com.mikemcjay.remotedroid.server.NetworkUtils
import com.mikemcjay.remotedroid.server.RelayClient
import com.mikemcjay.remotedroid.server.RemoteStreamClient
import com.mikemcjay.remotedroid.server.StreamHub
import com.mikemcjay.remotedroid.server.TestStreamGenerator
import com.mikemcjay.remotedroid.server.TlsCertificateManager
import com.mikemcjay.remotedroid.server.WebRtcManager
import com.mikemcjay.remotedroid.server.VideoFramingGeometry
import com.mikemcjay.remotedroid.server.ViewportReport
import com.mikemcjay.remotedroid.server.WebServer
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class StreamingForegroundService : Service() {

    companion object {
        private const val TAG = "StreamingFgService"
        private const val CHANNEL_ID = "remotedroid_streaming"
        private const val NOTIFICATION_ID = 1001

        const val ACTION_START = "com.mikemcjay.remotedroid.START_STREAM"
        const val ACTION_STOP = "com.mikemcjay.remotedroid.STOP_STREAM"

        fun start(context: Context) {
            val intent = Intent(context, StreamingForegroundService::class.java).apply {
                action = ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, StreamingForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var pipelineJob: kotlinx.coroutines.Job? = null
    private val streamHub = StreamHub()
    private lateinit var certManager: TlsCertificateManager
    private lateinit var webServer: WebServer
    private lateinit var relayClient: RelayClient
    private lateinit var webRtcManager: WebRtcManager
    private lateinit var aapClient: AapClient
    private lateinit var testGenerator: TestStreamGenerator
    private lateinit var remoteStreamClient: RemoteStreamClient
    private lateinit var hostDiscoveryManager: HostDiscoveryManager

    private var wakeLock: PowerManager.WakeLock? = null
    private val touchCounter = AtomicLong(0L)

    @Volatile
    private var latestViewport: ViewportReport? = null

    @Volatile
    private var framingModeOverride: VideoFramingMode? = null

    override fun onCreate() {
        super.onCreate()
        RemoteDroidRuntime.init(applicationContext)
        createNotificationChannel()
        certManager = TlsCertificateManager(applicationContext)
        hostDiscoveryManager = HostDiscoveryManager(applicationContext)
        testGenerator = TestStreamGenerator(streamHub)
        remoteStreamClient = RemoteStreamClient(
            streamHub = streamHub,
            onStatusChanged = { aapStatus, msg, err ->
                RemoteDroidRuntime.updateState {
                    it.copy(
                        aapStatus = aapStatus,
                        statusMessage = msg,
                        lastError = err
                    )
                }
            },
            onTouchCountIncrement = {
                val count = touchCounter.incrementAndGet()
                RemoteDroidRuntime.updateState { it.copy(touchEventsReceived = count) }
            }
        )
        aapClient = AapClient(
            context = applicationContext,
            streamHub = streamHub,
            onStatusChanged = { aapStatus, msg ->
                RemoteDroidRuntime.updateState {
                    it.copy(aapStatus = aapStatus, statusMessage = msg)
                }
            },
            onTouchCountIncrement = {
                val count = touchCounter.incrementAndGet()
                RemoteDroidRuntime.updateState { it.copy(touchEventsReceived = count) }
            }
        )

        webServer = WebServer(
            context = applicationContext,
            streamHub = streamHub,
            certManager = certManager,
            onTouchEvent = ::handleBrowserTouch,
            onViewportReported = ::handleViewportReport,
            onSignalingMessage = { msg -> webRtcManager.handleSignalingMessage(msg) },
            onParkedChanged = { parked -> RemoteDroidRuntime.setParkedState(parked) }
        )

        relayClient = RelayClient(
            streamHub = streamHub,
            onTouchEvent = ::handleBrowserTouch,
            onRelayStatusChanged = { relayStatus, err ->
                RemoteDroidRuntime.updateState {
                    it.copy(
                        relayStatus = relayStatus,
                        lastError = if (relayStatus == RelayStatus.CONNECTED) null else (err ?: it.lastError)
                    )
                }
            },
            onViewportReported = ::handleViewportReport,
            onSignalingMessage = { msg -> webRtcManager.handleSignalingMessage(msg) },
            onParkedChanged = { parked -> RemoteDroidRuntime.setParkedState(parked) }
        )

        webRtcManager = WebRtcManager(
            context = applicationContext,
            streamHub = streamHub,
            sendSignalingText = { json ->
                val sentLocal = webServer.sendText(json)
                val sentRelay = relayClient.sendText(json)
                sentLocal || sentRelay
            },
            onTouchEvent = ::handleBrowserTouch,
            onViewportReported = ::handleViewportReport,
            onTransportStatusChanged = { transport ->
                RemoteDroidRuntime.updateState { it.copy(transportStatus = transport) }
            }
        )

        RemoteDroidRuntime.attachServiceBridge(
            streamHub = streamHub,
            onTouch = ::handleBrowserTouch,
            onViewport = ::handleViewportReport,
            onParkedChanged = { parked ->
                val cfg = RemoteDroidRuntime.config.value
                when {
                    cfg.connectionMode.isReceiver -> remoteStreamClient.sendParkedState(parked)
                    cfg.sourceMode == StreamSourceMode.ANDROID_AUTO -> aapClient.updateParkedState(parked)
                }
            }
        )
        observeMetrics()
    }

    private fun handleViewportReport(report: ViewportReport) {
        latestViewport = report
        if (report.framingMode != null) {
            framingModeOverride = report.framingMode
        }
        val cfg = RemoteDroidRuntime.config.value
        if (cfg.connectionMode.isReceiver) {
            remoteStreamClient.sendViewport(report)
            return
        }
        val effectiveMode = framingModeOverride ?: cfg.framingMode
        val framing = StreamHub.computeFramingGeometry(
            baseWidth = cfg.resolution.width,
            baseHeight = cfg.resolution.height,
            viewportWidth = report.width,
            viewportHeight = report.height,
            framingMode = effectiveMode
        )
        Log.i(
            TAG,
            "Viewport ${report.width}x${report.height} (${effectiveMode.name}) -> " +
                "active ${framing.activeWidth}x${framing.activeHeight} (margins=${framing.marginWidth}x${framing.marginHeight})"
        )
        if (cfg.sourceMode == StreamSourceMode.ANDROID_AUTO) {
            aapClient.updateFraming(framing, effectiveMode)
        } else {
            testGenerator.updateFraming(framing, effectiveMode)
        }
    }

    private fun currentFramingFor(config: StreamConfig): Pair<VideoFramingGeometry, VideoFramingMode> {
        val effectiveMode = framingModeOverride ?: config.framingMode
        val vp = latestViewport
        val geometry = if (vp != null) {
            StreamHub.computeFramingGeometry(
                baseWidth = config.resolution.width,
                baseHeight = config.resolution.height,
                viewportWidth = vp.width,
                viewportHeight = vp.height,
                framingMode = effectiveMode
            )
        } else {
            VideoFramingGeometry(config.resolution.width, config.resolution.height)
        }
        return geometry to effectiveMode
    }

    private fun handleBrowserTouch(touchEvent: BrowserTouchEvent) {
        val cfg = RemoteDroidRuntime.config.value
        if (cfg.connectionMode.isReceiver) {
            remoteStreamClient.sendTouch(touchEvent)
        } else if (cfg.sourceMode == StreamSourceMode.ANDROID_AUTO) {
            aapClient.sendTouch(touchEvent)
        } else {
            testGenerator.onTouch(touchEvent)
            val count = touchCounter.incrementAndGet()
            RemoteDroidRuntime.updateState { it.copy(touchEventsReceived = count) }
        }
    }

    private fun observeMetrics() {
        scope.launch {
            streamHub.clientCount.collect { clients ->
                RemoteDroidRuntime.updateState { it.copy(connectedClients = clients) }
            }
        }
        scope.launch {
            streamHub.framesSent.collect { frames ->
                RemoteDroidRuntime.updateState { it.copy(framesSent = frames) }
            }
        }
        scope.launch {
            LocalVpnService.isRunning.collect { vpnRunning ->
                RemoteDroidRuntime.updateState { it.copy(vpnActive = vpnRunning) }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                pipelineJob?.cancel()
                pipelineJob = scope.launch(Dispatchers.IO) {
                    stopPipeline()
                    withContext(Dispatchers.Main.immediate) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                }
            }
            ACTION_START, null -> {
                val notification = buildNotification("Starting RemoteDroid stream...")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val hasMic = ContextCompat.checkSelfPermission(
                        this,
                        Manifest.permission.RECORD_AUDIO
                    ) == PackageManager.PERMISSION_GRANTED
                    val fgsType = if (hasMic) {
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                    } else {
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                    }
                    startForeground(NOTIFICATION_ID, notification, fgsType)
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
                startPipeline(RemoteDroidRuntime.config.value)
            }
        }
        return START_NOT_STICKY
    }

    private fun startPipeline(config: StreamConfig) {
        pipelineJob?.cancel()
        pipelineJob = scope.launch(Dispatchers.IO) {
            stopPipelineComponentsOnly()
            framingModeOverride = null
            touchCounter.set(0L)
            streamHub.clearVideoCache()

            RemoteDroidRuntime.updateState {
                it.copy(
                    serviceStatus = PipelineStatus.STARTING,
                    statusMessage = "Starting HTTPS/WSS server...",
                    lastError = null
                )
            }

            acquireWakeLock()

            if (config.connectionMode.isReceiver) {
                RemoteDroidRuntime.updateState {
                    it.copy(
                        serviceStatus = PipelineStatus.RUNNING,
                        serverActive = false,
                        hotspotIps = emptyList(),
                        primaryUrl = "",
                        vpnUrl = "",
                        httpTestUrl = "",
                        domainUrl = "",
                        relayBrowserUrl = "",
                        transportStatus = "Receiver (Remote Host)",
                        statusMessage = "Connecting to ${config.receiverHostUrl.ifBlank { "phone host" }}..."
                    )
                }
                updateNotification("RemoteDroid Receiver connecting...")
                latestViewport?.let { remoteStreamClient.sendViewport(it) }
                remoteStreamClient.start(scope, config)
                return@launch
            }

            val addresses = NetworkUtils.discoverLocalIpv4Addresses()
            val ipList = addresses.map { it.ipAddress }
            val preferredIp = addresses.firstOrNull()?.ipAddress ?: config.vpnVirtualAddress

            val startLocal = config.connectionMode.usesLocalServer
            val startRelay = config.connectionMode.usesRelay
            val startWebRtc = config.connectionMode.usesWebRtc

            if (startLocal && config.enableLocalVpn) {
                if (VpnService.prepare(this@StreamingForegroundService) == null) {
                    val vpnIntent = Intent(this@StreamingForegroundService, LocalVpnService::class.java).apply {
                        action = LocalVpnService.ACTION_START
                        putExtra(LocalVpnService.EXTRA_VIRTUAL_IP, config.vpnVirtualAddress)
                        putExtra(LocalVpnService.EXTRA_DOMAIN, config.customDomain)
                        putExtra(LocalVpnService.EXTRA_TARGET_IP, preferredIp)
                    }
                    startService(vpnIntent)
                } else {
                    RemoteDroidRuntime.updateState {
                        it.copy(
                            lastError = "Local VPN permission not active (another VPN like NordVPN may be running). Disconnect other VPNs and restart stream."
                        )
                    }
                }
            }

            try {
                if (startLocal) {
                    webServer.start(config, ipList)
                    hostDiscoveryManager.startAdvertising(config.serverPort, config.sourceMode.name)
                }
                if (startWebRtc) {
                    webRtcManager.start(config)
                }
                if (startRelay) {
                    relayClient.start(scope, config)
                }

                val initialTransport = when {
                    config.connectionMode.usesLocalDisplay -> "On-Device Native Player"
                    startWebRtc -> "Hybrid WebRTC (Negotiating)"
                    startRelay -> "Cloud Relay (WSS)"
                    startLocal -> "Local HTTPS"
                    else -> "Idle"
                }

                val primaryUrl = if (startLocal) "https://$preferredIp:${config.serverPort}" else ""
                val httpPort = if (config.serverPort == 8080) 8081 else 8080
                val vpnUrl = if (startLocal && config.enableLocalVpn) "https://${config.vpnVirtualAddress}:${config.serverPort}" else ""
                val httpTestUrl = if (startLocal) {
                    if (config.enableLocalVpn) "http://${config.vpnVirtualAddress}:$httpPort" else "http://$preferredIp:$httpPort"
                } else ""
                val domainUrl = if (startLocal) "https://${config.customDomain}:${config.serverPort}" else ""
                val relayBrowserUrl = if (startRelay && config.relayBaseUrl.isNotBlank()) {
                    RelayClient.buildBrowserUrl(config.relayBaseUrl, config.relayRoomId)
                } else ""

                val displayUrl = relayBrowserUrl.ifBlank { vpnUrl.ifBlank { primaryUrl } }

                RemoteDroidRuntime.updateState {
                    it.copy(
                        serviceStatus = PipelineStatus.RUNNING,
                        serverActive = startLocal,
                        hotspotIps = ipList,
                        primaryUrl = primaryUrl,
                        vpnUrl = vpnUrl,
                        httpTestUrl = httpTestUrl,
                        domainUrl = domainUrl,
                        relayBrowserUrl = relayBrowserUrl,
                        transportStatus = initialTransport,
                        statusMessage = when {
                            config.connectionMode.usesLocalDisplay -> "Android Auto On-Device Player active"
                            displayUrl.isNotBlank() -> "Streaming ready: $displayUrl"
                            else -> "Streaming active"
                        }
                    )
                }
                updateNotification(
                    if (config.connectionMode.usesLocalDisplay) {
                        "Android Auto player running on device"
                    } else {
                        "Open $displayUrl in Tesla browser"
                    }
                )

                val (initialFraming, initialFramingMode) = currentFramingFor(config)
                when (config.sourceMode) {
                    StreamSourceMode.ANDROID_AUTO -> {
                        aapClient.start(scope, config, initialFraming, initialFramingMode)
                    }
                    StreamSourceMode.SYNTHETIC_TEST -> {
                        RemoteDroidRuntime.updateState {
                            it.copy(aapStatus = AapStatus.TEST_STREAM)
                        }
                        testGenerator.start(scope, config, initialFraming, initialFramingMode)
                    }
                }

                // Periodically refresh hotspot IPs in case hotspot was toggled after start
                while (isActive && RemoteDroidRuntime.connectionState.value.serviceStatus == PipelineStatus.RUNNING) {
                    delay(4000)
                    if (startLocal) {
                        val refreshed = NetworkUtils.discoverLocalIpv4Addresses()
                        val refreshedIps = refreshed.map { it.ipAddress }
                        val best = refreshed.firstOrNull()?.ipAddress ?: config.vpnVirtualAddress
                        RemoteDroidRuntime.updateState {
                            it.copy(
                                hotspotIps = refreshedIps,
                                primaryUrl = "https://$best:${config.serverPort}"
                            )
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start streaming pipeline", e)
                RemoteDroidRuntime.updateState {
                    it.copy(
                        serviceStatus = PipelineStatus.ERROR,
                        serverActive = false,
                        statusMessage = "Failed to start server",
                        lastError = e.message ?: e.javaClass.simpleName
                    )
                }
            }
        }
    }

    @Synchronized
    private fun stopPipelineComponentsOnly() {
        hostDiscoveryManager.stopAdvertising()
        remoteStreamClient.stop()
        aapClient.stop()
        testGenerator.stop()
        webRtcManager.stop()
        relayClient.stop()
        webServer.stop()
    }

    private fun stopPipeline() {
        stopPipelineComponentsOnly()
        if (LocalVpnService.isRunning.value) {
            runCatching {
                startService(Intent(this, LocalVpnService::class.java).apply {
                    action = LocalVpnService.ACTION_STOP
                })
            }
        }
        releaseWakeLock()
        RemoteDroidRuntime.updateState {
            it.copy(
                serviceStatus = PipelineStatus.STOPPED,
                aapStatus = AapStatus.DISCONNECTED,
                relayStatus = RelayStatus.DISABLED,
                transportStatus = "Idle",
                serverActive = false,
                vpnActive = false,
                connectedClients = 0,
                statusMessage = "Stopped"
            )
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RemoteDroid::StreamWakeLock").apply {
            acquire(6 * 60 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {}
        wakeLock = null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "RemoteDroid Streaming",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Active Android Auto to Tesla browser streaming session"
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(contentText: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, StreamingForegroundService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("RemoteDroid")
            .setContentText(contentText)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, "Stop", stopIntent)
            .build()
    }

    private fun updateNotification(contentText: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification(contentText))
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        pipelineJob?.cancel()
        RemoteDroidRuntime.detachServiceBridge()
        stopPipeline()
        scope.cancel()
        super.onDestroy()
    }
}
