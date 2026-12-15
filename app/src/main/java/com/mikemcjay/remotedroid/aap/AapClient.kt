package com.mikemcjay.remotedroid.aap

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.util.Log
import androidx.core.content.ContextCompat
import com.mikemcjay.remotedroid.aap.proto.AapProtos
import com.mikemcjay.remotedroid.data.AppVersionInfo
import com.mikemcjay.remotedroid.data.AapStatus
import com.mikemcjay.remotedroid.data.StreamConfig
import com.mikemcjay.remotedroid.data.VideoFramingMode
import com.mikemcjay.remotedroid.server.BrowserTouchEvent
import com.mikemcjay.remotedroid.server.StreamHub
import com.mikemcjay.remotedroid.server.VideoFramingGeometry
import kotlin.math.abs
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Connects to Android Auto's local Head Unit Server on 127.0.0.1:5277,
 * executes the AAP handshake (Version -> TLS -> AuthComplete -> ServiceDiscovery),
 * streams H.264 video frames to [StreamHub], and injects touch events back to AA.
 */
class AapClient(
    private val context: Context,
    private val streamHub: StreamHub,
    private val onStatusChanged: (AapStatus, String) -> Unit,
    private val onTouchCountIncrement: () -> Unit
) {
    companion object {
        private const val TAG = "AapClient"
        private const val HU_HOST = "127.0.0.1"
        private const val HU_PORT = 5277
        private const val MIN_MARGIN_CHANGE_PX = 32
        private const val BYEBYE_RESPONSE_TIMEOUT_MS = 1200L
        private const val RESTART_SETTLE_DELAY_MS = 2500L
        private const val RENEGOTIATE_COOLDOWN_MS = 5000L
        private const val MIC_SAMPLE_RATE = 16000
        private const val MIC_FRAME_BYTES = 1280 // 40ms @ 16kHz 16-bit mono
    }

    private var job: Job? = null
    private var pendingFramingJob: Job? = null
    private var micJob: Job? = null
    private var clientScope: CoroutineScope? = null
    private var socket: Socket? = null
    private var output: OutputStream? = null
    private var tls: AapTlsTransport? = null
    private val inputChannelReady = AtomicBoolean(false)
    private val sensorChannelReady = AtomicBoolean(false)
    private val sessionStreaming = AtomicBoolean(false)
    private val renegotiating = AtomicBoolean(false)
    private val micSessionCounter = AtomicInteger(1)
    private val touchExecutor = Executors.newSingleThreadExecutor()
    private val pendingMoveTouch = AtomicReference<BrowserTouchEvent?>(null)
    private val moveTouchScheduled = AtomicBoolean(false)
    private val startedSensorTypes = ConcurrentHashMap.newKeySet<Int>()

    @Volatile
    private var activeVideoSession = 0
    private val activeAudioSessions = HashMap<Int, Int>()
    private val activeAudioFormats = HashMap<Int, Pair<Int, Int>>()
    private val audioTracks = HashMap<Int, AudioTrack>()

    @Volatile
    private var activeConfig: StreamConfig = StreamConfig()

    @Volatile
    private var isParked: Boolean = true

    @Volatile
    private var desiredFraming: VideoFramingGeometry = VideoFramingGeometry(1280, 720)

    @Volatile
    private var sessionFraming: VideoFramingGeometry = VideoFramingGeometry(1280, 720)

    @Volatile
    private var desiredFramingMode: VideoFramingMode = VideoFramingMode.ADAPTIVE

    @Volatile
    private var quickReconnectRequested = false

    @Volatile
    private var lastRenegotiateAtMs = 0L

    fun start(
        scope: CoroutineScope,
        config: StreamConfig,
        initialFraming: VideoFramingGeometry = VideoFramingGeometry(config.resolution.width, config.resolution.height),
        framingMode: VideoFramingMode = config.framingMode
    ) {
        stop()
        clientScope = scope
        activeConfig = config
        isParked = config.isParked
        desiredFraming = initialFraming
        sessionFraming = initialFraming
        desiredFramingMode = framingMode
        quickReconnectRequested = false
        renegotiating.set(false)
        sessionStreaming.set(false)

        streamHub.updateStreamConfig(
            config.resolution.width,
            config.resolution.height,
            config.fps.fps,
            "aap",
            initialFraming,
            framingMode
        )

        job = scope.launch(Dispatchers.IO) {
            while (isActive) {
                val framingForSession = desiredFraming
                sessionFraming = framingForSession
                try {
                    runSession(config, framingForSession)
                } catch (e: Exception) {
                    if (!isActive) break
                    if (quickReconnectRequested) {
                        Log.i(TAG, "AAP restarting for updated viewport margins: ${desiredFraming.activeWidth}x${desiredFraming.activeHeight}")
                    } else {
                        Log.w(TAG, "AAP session ended: ${e.message}")
                        val uiMsg = if (e is SocketTimeoutException) {
                            "Head Unit Server (:5277) timed out — restart Head Unit Server in Android Auto settings"
                        } else {
                            "Waiting for Head Unit Server on :5277 (${e.message ?: "connection failed"})"
                        }
                        onStatusChanged(AapStatus.ERROR, uiMsg)
                        streamHub.updateStatus("Waiting for Android Auto Head Unit Server (:5277)...", false)
                    }
                } finally {
                    closeSocket()
                }
                if (isActive) {
                    val fastRestart = quickReconnectRequested
                    quickReconnectRequested = false
                    renegotiating.set(false)
                    if (fastRestart) {
                        streamHub.clearVideoCache()
                        // Give GH.DHUService sufficient time to finish tearing down surfaces/CarRegion before connecting again
                        delay(RESTART_SETTLE_DELAY_MS)
                    } else {
                        delay(2000)
                    }
                }
            }
        }
    }

    fun updateFraming(geometry: VideoFramingGeometry, mode: VideoFramingMode) {
        val prevMode = desiredFramingMode
        desiredFraming = geometry
        desiredFramingMode = mode

        if (!framingDiffersSignificantly(geometry, sessionFraming)) {
            if (prevMode != mode) {
                streamHub.updateStreamConfig(
                    activeConfig.resolution.width,
                    activeConfig.resolution.height,
                    activeConfig.fps.fps,
                    "aap",
                    sessionFraming,
                    mode
                )
            }
            return
        }

        // Only initiate a graceful teardown when AA has finished streaming; if a session is connecting
        // or restarting, the next runSession() picks up desiredFraming automatically (or checks on start).
        if (!sessionStreaming.get() || job?.isActive != true) {
            return
        }

        scheduleGracefulRestart()
    }

    private fun framingDiffersSignificantly(
        candidate: VideoFramingGeometry,
        baseline: VideoFramingGeometry
    ): Boolean {
        val marginDelta = abs(candidate.marginWidth - baseline.marginWidth) +
            abs(candidate.marginHeight - baseline.marginHeight)
        return marginDelta >= MIN_MARGIN_CHANGE_PX || (candidate.hasMargins != baseline.hasMargins)
    }

    private fun scheduleGracefulRestart() {
        val launchScope = clientScope ?: return
        val now = System.currentTimeMillis()
        val remainingCooldown = (lastRenegotiateAtMs + RENEGOTIATE_COOLDOWN_MS) - now

        pendingFramingJob?.cancel()
        pendingFramingJob = launchScope.launch(Dispatchers.IO) {
            if (remainingCooldown > 0) {
                delay(remainingCooldown)
            }
            if (!isActive || job?.isActive != true || !sessionStreaming.get()) return@launch
            val target = desiredFraming
            if (!framingDiffersSignificantly(target, sessionFraming)) return@launch
            if (!renegotiating.compareAndSet(false, true)) return@launch

            val currentOut = output
            val currentTls = tls
            val targetSock = socket
            if (currentOut == null || currentTls == null || targetSock == null) {
                renegotiating.set(false)
                return@launch
            }

            lastRenegotiateAtMs = System.currentTimeMillis()
            quickReconnectRequested = true
            streamHub.updateStatus("Adapting Android Auto to ${target.activeWidth}x${target.activeHeight}...", false)

            try {
                val bye = AapProtos.ByeByeRequest.newBuilder()
                    .setReason(1) // USER_SELECTION
                    .build()
                    .toByteArray()
                AapProtocol.writePacket(
                    output = currentOut,
                    channelId = AapProtocol.CH_CONTROL,
                    baseFlags = AapProtocol.FLAG_ENCRYPTED,
                    messageId = AapProtocol.MSG_BYEBYE_REQUEST,
                    body = bye,
                    tls = currentTls
                )
            } catch (_: Exception) {
                closeSocket()
                return@launch
            }

            delay(BYEBYE_RESPONSE_TIMEOUT_MS)
            if (socket === targetSock) {
                closeSocket()
            }
        }
    }

    private fun runSession(config: StreamConfig, framing: VideoFramingGeometry) {
        onStatusChanged(AapStatus.CONNECTING, "Connecting to Android Auto on 127.0.0.1:5277...")
        streamHub.updateStatus("Connecting to Android Auto Head Unit Server...", false)

        // Prepare TLS context before touching :5277 so an unreadable/bad .p12 never wedges AA.
        val tlsTransport = AapTlsTransport(
            useCustomCert = config.useCustomAapCert,
            customPkcs12Path = config.aapPkcs12Path,
            customPkcs12Password = config.aapPkcs12Password
        )

        val sock = Socket()
        sock.tcpNoDelay = true
        sock.connect(InetSocketAddress(HU_HOST, HU_PORT), 3000)
        sock.soTimeout = 5000
        socket = sock
        Log.i(TAG, "Connected to $HU_HOST:$HU_PORT")

        val input: InputStream = BufferedInputStream(sock.getInputStream(), 65536)
        val out: OutputStream = BufferedOutputStream(sock.getOutputStream(), 65536)
        output = out

        val assembler = AapProtocol.FrameAssembler()

        // 1. Version Exchange (1.6)
        onStatusChanged(AapStatus.HANDSHAKING, "Negotiating AAP version...")
        val versionReq = byteArrayOf(0x00, 0x01, 0x00, 0x06) // major=1, minor=6
        AapProtocol.writePacket(
            output = out,
            channelId = AapProtocol.CH_CONTROL,
            baseFlags = 0,
            messageId = AapProtocol.MSG_VERSION_REQUEST,
            body = versionReq,
            tls = null
        )

        val versionMsg = readNextMessage(input, assembler, null)
        if (versionMsg.messageId != AapProtocol.MSG_VERSION_RESPONSE) {
            error("Expected VERSION_RESPONSE, got 0x${versionMsg.messageId.toString(16)}")
        }
        Log.i(TAG, "AAP version response received (${versionMsg.body.size} bytes)")

        // 2. Encapsulated TLS Handshake
        onStatusChanged(AapStatus.HANDSHAKING, "Performing AAP TLS handshake...")
        tls = tlsTransport

        var step = tlsTransport.stepHandshake(null)
        step.outboundBytes?.let { bytes ->
            AapProtocol.writePacket(
                output = out,
                channelId = AapProtocol.CH_CONTROL,
                baseFlags = 0,
                messageId = AapProtocol.MSG_SSL_HANDSHAKE,
                body = bytes,
                tls = null
            )
        }

        while (!step.handshakeComplete) {
            val sslMsg = readNextMessage(input, assembler, null)
            if (sslMsg.messageId != AapProtocol.MSG_SSL_HANDSHAKE) {
                error("Expected SSL_HANDSHAKE, got 0x${sslMsg.messageId.toString(16)}")
            }
            step = tlsTransport.stepHandshake(sslMsg.body)
            step.outboundBytes?.let { bytes ->
                AapProtocol.writePacket(
                    output = out,
                    channelId = AapProtocol.CH_CONTROL,
                    baseFlags = 0,
                    messageId = AapProtocol.MSG_SSL_HANDSHAKE,
                    body = bytes,
                    tls = null
                )
            }
        }
        Log.i(TAG, "AAP TLS handshake complete")

        // 3. AuthComplete
        val authComplete = AapProtos.AuthCompleteIndication.newBuilder()
            .setStatus(0)
            .build()
            .toByteArray()
        AapProtocol.writePacket(
            output = out,
            channelId = AapProtocol.CH_CONTROL,
            baseFlags = 0,
            messageId = AapProtocol.MSG_AUTH_COMPLETE,
            body = authComplete,
            tls = null
        )
        Log.i(TAG, "Sent AUTH_COMPLETE, waiting for Service Discovery")

        onStatusChanged(AapStatus.HANDSHAKING, "Waiting for Service Discovery...")

        // 4. Main Encrypted Message Loop
        while (socket?.isClosed == false) {
            val msg = readNextMessage(input, assembler, tlsTransport)
            handleMessage(msg, out, tlsTransport, config)
        }
    }

    private fun readNextMessage(
        input: InputStream,
        assembler: AapProtocol.FrameAssembler,
        tls: AapTlsTransport?
    ): AapProtocol.AssembledMessage {
        while (true) {
            val frame = AapProtocol.readRawFrame(input)
            val assembled = assembler.accept(frame, tls)
            if (assembled != null) return assembled
        }
    }

    private fun handleMessage(
        msg: AapProtocol.AssembledMessage,
        out: OutputStream,
        tls: AapTlsTransport,
        config: StreamConfig
    ) {
        when (msg.channelId) {
            AapProtocol.CH_CONTROL -> handleControlMessage(msg, out, tls, config)
            AapProtocol.CH_SENSOR -> handleSensorMessage(msg, out, tls, config)
            AapProtocol.CH_VIDEO -> handleVideoMessage(msg, out, tls)
            AapProtocol.CH_INPUT -> handleInputMessage(msg, out, tls)
            AapProtocol.CH_AUDIO_MEDIA,
            AapProtocol.CH_AUDIO_GUIDANCE,
            AapProtocol.CH_AUDIO_SYSTEM -> handleAudioMessage(msg, out, tls)
            AapProtocol.CH_AUDIO_INPUT -> handleMicInputMessage(msg, out, tls)
            else -> {
                if (msg.messageId == AapProtocol.MSG_CHANNEL_OPEN_REQUEST) {
                    sendChannelOpenResponse(msg.channelId, out, tls)
                }
            }
        }
    }

    private fun handleControlMessage(
        msg: AapProtocol.AssembledMessage,
        out: OutputStream,
        tls: AapTlsTransport,
        config: StreamConfig
    ) {
        when (msg.messageId) {
            AapProtocol.MSG_SERVICE_DISCOVERY_REQUEST -> {
                socket?.soTimeout = 0
                Log.i(TAG, "Received SERVICE_DISCOVERY_REQUEST (margins=${sessionFraming.marginWidth}x${sessionFraming.marginHeight})")
                streamHub.updateStreamConfig(
                    config.resolution.width,
                    config.resolution.height,
                    config.fps.fps,
                    "aap",
                    sessionFraming,
                    desiredFramingMode
                )
                val resp = buildServiceDiscoveryResponse(config, sessionFraming)
                AapProtocol.writePacket(
                    output = out,
                    channelId = AapProtocol.CH_CONTROL,
                    baseFlags = AapProtocol.FLAG_ENCRYPTED,
                    messageId = AapProtocol.MSG_SERVICE_DISCOVERY_RESPONSE,
                    body = resp.toByteArray(),
                    tls = tls
                )
            }
            AapProtocol.MSG_CHANNEL_OPEN_REQUEST -> {
                val req = AapProtos.ChannelOpenRequest.parseFrom(msg.body)
                if (req.channelId == AapProtocol.CH_INPUT) {
                    inputChannelReady.set(true)
                }
                sendChannelOpenResponse(req.channelId, out, tls)
            }
            AapProtocol.MSG_PING_REQUEST -> {
                val pingReq = AapProtos.PingRequest.parseFrom(msg.body)
                val pingResp = AapProtos.PingResponse.newBuilder()
                    .setTimestamp(pingReq.timestamp)
                    .build()
                    .toByteArray()
                AapProtocol.writePacket(
                    output = out,
                    channelId = AapProtocol.CH_CONTROL,
                    baseFlags = AapProtocol.FLAG_ENCRYPTED,
                    messageId = AapProtocol.MSG_PING_RESPONSE,
                    body = pingResp,
                    tls = tls
                )
            }
            AapProtocol.MSG_AUDIO_FOCUS_REQUEST -> {
                val req = AapProtos.AudioFocusRequest.parseFrom(msg.body)
                val nextState = if (req.type == 4) 4 else 1 // RELEASE -> LOSS (4), else GAIN (1)
                val resp = AapProtos.AudioFocusResponse.newBuilder()
                    .setState(nextState)
                    .setUnsolicited(false)
                    .build()
                    .toByteArray()
                AapProtocol.writePacket(
                    output = out,
                    channelId = AapProtocol.CH_CONTROL,
                    baseFlags = AapProtocol.FLAG_ENCRYPTED,
                    messageId = AapProtocol.MSG_AUDIO_FOCUS_RESPONSE,
                    body = resp,
                    tls = tls
                )
            }
            AapProtocol.MSG_NAV_FOCUS_REQUEST -> {
                val resp = AapProtos.NavigationFocusResponse.newBuilder()
                    .setType(2) // NAVIGATING
                    .build()
                    .toByteArray()
                AapProtocol.writePacket(
                    output = out,
                    channelId = AapProtocol.CH_CONTROL,
                    baseFlags = AapProtocol.FLAG_ENCRYPTED,
                    messageId = AapProtocol.MSG_NAV_FOCUS_RESPONSE,
                    body = resp,
                    tls = tls
                )
            }
            AapProtocol.MSG_BYEBYE_REQUEST -> {
                val req = AapProtos.ByeByeRequest.parseFrom(msg.body)
                val resp = AapProtos.ByeByeResponse.newBuilder()
                    .setReason(req.reason)
                    .build()
                    .toByteArray()
                AapProtocol.writePacket(
                    output = out,
                    channelId = AapProtocol.CH_CONTROL,
                    baseFlags = AapProtocol.FLAG_ENCRYPTED,
                    messageId = AapProtocol.MSG_BYEBYE_RESPONSE,
                    body = resp,
                    tls = tls
                )
                closeSocket()
            }
            AapProtocol.MSG_BYEBYE_RESPONSE -> {
                closeSocket()
            }
        }
    }

    private fun sendChannelOpenResponse(channelId: Int, out: OutputStream, tls: AapTlsTransport) {
        val resp = AapProtos.ChannelOpenResponse.newBuilder()
            .setStatus(0)
            .build()
            .toByteArray()
        AapProtocol.writePacket(
            output = out,
            channelId = channelId,
            baseFlags = AapProtocol.FLAG_ENCRYPTED or AapProtocol.FLAG_CONTROL,
            messageId = AapProtocol.MSG_CHANNEL_OPEN_RESPONSE,
            body = resp,
            tls = tls
        )
    }

    private fun handleSensorMessage(
        msg: AapProtocol.AssembledMessage,
        out: OutputStream,
        tls: AapTlsTransport,
        config: StreamConfig
    ) {
        if (msg.messageId == AapProtocol.MSG_CHANNEL_OPEN_REQUEST) {
            Log.i(TAG, "Opened SENSOR channel")
            sensorChannelReady.set(true)
            sendChannelOpenResponse(AapProtocol.CH_SENSOR, out, tls)
            return
        }
        if (msg.messageId == AapProtocol.MSG_SENSOR_START_REQUEST) {
            val req = AapProtos.SensorStartRequest.parseFrom(msg.body)
            val currentParked = isParked
            Log.i(
                TAG,
                "SENSOR_START_REQUEST sensorType=${req.sensorType} interval=${req.refreshInterval} parked=$currentParked"
            )
            startedSensorTypes.add(req.sensorType)

            val resp = AapProtos.SensorStartResponse.newBuilder()
                .setStatus(0)
                .build()
                .toByteArray()
            AapProtocol.writePacket(
                output = out,
                channelId = AapProtocol.CH_SENSOR,
                baseFlags = AapProtocol.FLAG_ENCRYPTED,
                messageId = AapProtocol.MSG_SENSOR_START_RESPONSE,
                body = resp,
                tls = tls
            )

            val eventBuilder = AapProtos.SensorEventIndication.newBuilder()
            if (appendSensorData(eventBuilder, req.sensorType, currentParked, config.nightMode)) {
                AapProtocol.writePacket(
                    output = out,
                    channelId = AapProtocol.CH_SENSOR,
                    baseFlags = AapProtocol.FLAG_ENCRYPTED,
                    messageId = AapProtocol.MSG_SENSOR_EVENT_INDICATION,
                    body = eventBuilder.build().toByteArray(),
                    tls = tls
                )
            }
        }
    }

    /**
     * Updates whether the virtual head unit signals a stationary parked state (parking brake
     * engaged, Park gear, unrestricted driving status) or driving state, and pushes a live
     * [AapProtos.SensorEventIndication] if a session is currently active.
     */
    fun updateParkedState(parked: Boolean) {
        isParked = parked
        activeConfig = activeConfig.copy(isParked = parked)

        val currentOut = output
        val currentTls = tls
        val launchScope = clientScope
        if (currentOut == null || currentTls == null || !sensorChannelReady.get() || launchScope == null) {
            return
        }

        launchScope.launch(Dispatchers.IO) {
            try {
                val eventBuilder = AapProtos.SensorEventIndication.newBuilder()
                val targetTypes = listOf(
                    AapProtocol.SENSOR_SPEED,
                    AapProtocol.SENSOR_PARKING_BRAKE,
                    AapProtocol.SENSOR_GEAR,
                    AapProtocol.SENSOR_DRIVING_STATUS
                ).filter { startedSensorTypes.isEmpty() || it in startedSensorTypes }

                var hasAny = false
                for (sensorType in targetTypes) {
                    if (appendSensorData(eventBuilder, sensorType, parked, activeConfig.nightMode)) {
                        hasAny = true
                    }
                }
                if (!hasAny) return@launch

                AapProtocol.writePacket(
                    output = currentOut,
                    channelId = AapProtocol.CH_SENSOR,
                    baseFlags = AapProtocol.FLAG_ENCRYPTED,
                    messageId = AapProtocol.MSG_SENSOR_EVENT_INDICATION,
                    body = eventBuilder.build().toByteArray(),
                    tls = currentTls
                )
                Log.i(TAG, "Pushed live vehicle state update: parked=$parked sensors=$targetTypes")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to push live parked state update: ${e.message}")
            }
        }
    }

    private fun appendSensorData(
        builder: AapProtos.SensorEventIndication.Builder,
        sensorType: Int,
        parked: Boolean,
        nightMode: Boolean
    ): Boolean {
        return when (sensorType) {
            AapProtocol.SENSOR_SPEED -> {
                builder.addSpeedData(
                    AapProtos.SpeedData.newBuilder().setSpeedE3(0).build()
                )
                true
            }
            AapProtocol.SENSOR_PARKING_BRAKE -> {
                builder.addParkingBrakeData(
                    AapProtos.ParkingBrakeData.newBuilder().setParkingBrake(parked).build()
                )
                true
            }
            AapProtocol.SENSOR_GEAR -> {
                builder.addGearData(
                    AapProtos.GearData.newBuilder()
                        .setGear(if (parked) AapProtocol.GEAR_PARK else AapProtocol.GEAR_DRIVE)
                        .build()
                )
                true
            }
            AapProtocol.SENSOR_NIGHT_MODE -> {
                builder.addNightModeData(
                    AapProtos.NightModeData.newBuilder().setIsNight(nightMode).build()
                )
                true
            }
            AapProtocol.SENSOR_DRIVING_STATUS -> {
                val status = if (parked) {
                    AapProtocol.DRIVING_STATUS_UNRESTRICTED
                } else {
                    AapProtocol.DRIVING_STATUS_NO_VIDEO or AapProtocol.DRIVING_STATUS_NO_KEYBOARD_INPUT
                }
                builder.addDrivingStatusData(
                    AapProtos.DrivingStatusData.newBuilder().setStatus(status).build()
                )
                true
            }
            else -> false
        }
    }

    private fun handleVideoMessage(
        msg: AapProtocol.AssembledMessage,
        out: OutputStream,
        tls: AapTlsTransport
    ) {
        when (msg.messageId) {
            AapProtocol.MSG_CHANNEL_OPEN_REQUEST -> {
                Log.i(TAG, "Opened VIDEO channel")
                sendChannelOpenResponse(AapProtocol.CH_VIDEO, out, tls)
            }
            AapProtocol.MSG_AV_SETUP_REQUEST -> {
                Log.i(TAG, "VIDEO AV_SETUP_REQUEST received")
                sendAvSetupResponse(AapProtocol.CH_VIDEO, out, tls)
                sendVideoFocus(out, tls)
            }
            AapProtocol.MSG_AV_START_INDICATION -> {
                val startInd = AapProtos.AVChannelStartIndication.parseFrom(msg.body)
                activeVideoSession = startInd.session
                sessionStreaming.set(true)
                Log.i(TAG, "VIDEO AV_START_INDICATION session=$activeVideoSession")
                onStatusChanged(AapStatus.STREAMING, "Streaming Android Auto H.264 video")
                streamHub.updateStatus("Android Auto active", true)
                if (framingDiffersSignificantly(desiredFraming, sessionFraming)) {
                    scheduleGracefulRestart()
                }
            }
            AapProtocol.MSG_VIDEO_FOCUS_REQUEST -> {
                sendVideoFocus(out, tls)
            }
            AapProtocol.MSG_MEDIA_WITH_TIMESTAMP -> {
                sendAvMediaAck(AapProtocol.CH_VIDEO, activeVideoSession, out, tls)
                if (msg.payload.size > 10) {
                    val tsUs = ByteBuffer.wrap(msg.payload, 2, 8).order(ByteOrder.BIG_ENDIAN).long
                    val h264 = msg.payload.copyOfRange(10, msg.payload.size)
                    streamHub.broadcastVideoFrame(h264, tsUs)
                }
            }
            AapProtocol.MSG_MEDIA_INDICATION -> {
                sendAvMediaAck(AapProtocol.CH_VIDEO, activeVideoSession, out, tls)
                if (msg.payload.size > 2) {
                    val h264 = msg.payload.copyOfRange(2, msg.payload.size)
                    streamHub.broadcastVideoFrame(h264, System.nanoTime() / 1000L)
                }
            }
        }
    }

    private fun handleAudioMessage(
        msg: AapProtocol.AssembledMessage,
        out: OutputStream,
        tls: AapTlsTransport
    ) {
        val ch = msg.channelId
        when (msg.messageId) {
            AapProtocol.MSG_CHANNEL_OPEN_REQUEST -> {
                sendChannelOpenResponse(ch, out, tls)
            }
            AapProtocol.MSG_AV_SETUP_REQUEST -> {
                sendAvSetupResponse(ch, out, tls)
            }
            AapProtocol.MSG_AV_START_INDICATION -> {
                val startInd = AapProtos.AVChannelStartIndication.parseFrom(msg.body)
                activeAudioSessions[ch] = startInd.session
                startAudioOutputTrack(ch, startInd.config)
            }
            AapProtocol.MSG_AV_STOP_INDICATION -> {
                stopAudioOutputTrack(ch)
            }
            AapProtocol.MSG_MEDIA_WITH_TIMESTAMP,
            AapProtocol.MSG_MEDIA_INDICATION -> {
                sendAvMediaAck(ch, activeAudioSessions[ch] ?: 0, out, tls)
                val offset = if (msg.messageId == AapProtocol.MSG_MEDIA_WITH_TIMESTAMP) 8 else 0
                if (msg.body.size > offset) {
                    val pcmLen = msg.body.size - offset
                    val format = synchronized(audioTracks) { activeAudioFormats[ch] }
                    if (format != null) {
                        streamHub.broadcastAudioFrame(
                            channelId = ch,
                            sampleRate = format.first,
                            channels = format.second,
                            pcmData = msg.body,
                            offset = offset,
                            length = pcmLen
                        )
                    }
                    // Suppress phone speaker playback while a native Receiver is pulling audio so they don't echo.
                    if (!streamHub.hasAudioSubscribers()) {
                        val track = synchronized(audioTracks) { audioTracks[ch] }
                        track?.let {
                            runCatching {
                                it.write(msg.body, offset, pcmLen, AudioTrack.WRITE_NON_BLOCKING)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun startAudioOutputTrack(channelId: Int, configIndex: Int) {
        stopAudioOutputTrack(channelId)
        val isMedia = channelId == AapProtocol.CH_AUDIO_MEDIA
        val sampleRate = when (channelId) {
            AapProtocol.CH_AUDIO_MEDIA -> if (configIndex == 1) 44100 else 48000
            AapProtocol.CH_AUDIO_GUIDANCE -> if (configIndex == 1) 16000 else 48000
            else -> 16000
        }
        val channelMask = if (isMedia) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
        val contentType = if (isMedia) AudioAttributes.CONTENT_TYPE_MUSIC else AudioAttributes.CONTENT_TYPE_SPEECH
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            channelMask,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(sampleRate / 5 * (if (isMedia) 4 else 2))

        runCatching {
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        // Route via USAGE_MEDIA so Android Auto's TTS AudioMix never re-captures playback,
                        // allowing guidance/media prompts to play cleanly without capture loops.
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(contentType)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(channelMask)
                        .build()
                )
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(minBuf * 2)
                .build()
            track.play()
            synchronized(audioTracks) {
                activeAudioFormats[channelId] = sampleRate to (if (isMedia) 2 else 1)
                audioTracks[channelId] = track
            }
        }.onFailure { err ->
            Log.w(TAG, "Failed to start audio output track for ch=$channelId: ${err.message}")
        }
    }

    private fun stopAudioOutputTrack(channelId: Int) {
        val track = synchronized(audioTracks) {
            activeAudioFormats.remove(channelId)
            audioTracks.remove(channelId)
        } ?: return
        runCatching {
            track.pause()
            track.flush()
            track.release()
        }
    }

    private fun stopAllAudioOutputTracks() {
        val tracks = synchronized(audioTracks) {
            val copy = audioTracks.values.toList()
            activeAudioFormats.clear()
            audioTracks.clear()
            copy
        }
        tracks.forEach { track ->
            runCatching {
                track.pause()
                track.flush()
                track.release()
            }
        }
    }

    private fun handleMicInputMessage(
        msg: AapProtocol.AssembledMessage,
        out: OutputStream,
        tls: AapTlsTransport
    ) {
        when (msg.messageId) {
            AapProtocol.MSG_CHANNEL_OPEN_REQUEST -> {
                sendChannelOpenResponse(AapProtocol.CH_AUDIO_INPUT, out, tls)
            }
            AapProtocol.MSG_AV_SETUP_REQUEST -> {
                sendAvSetupResponse(AapProtocol.CH_AUDIO_INPUT, out, tls)
            }
            AapProtocol.MSG_AV_INPUT_OPEN_REQUEST -> {
                val req = AapProtos.AVInputOpenRequest.parseFrom(msg.body)
                if (req.open) {
                    val hasMic = ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.RECORD_AUDIO
                    ) == PackageManager.PERMISSION_GRANTED
                    if (!hasMic) {
                        Log.w(TAG, "AA opened mic channel, but RECORD_AUDIO permission is missing")
                        sendAvInputOpenResponse(status = 1, session = 0, out = out, tls = tls)
                        return
                    }
                    val sessionId = micSessionCounter.getAndIncrement()
                    sendAvInputOpenResponse(status = 0, session = sessionId, out = out, tls = tls)
                    startMicCapture(out, tls)
                } else {
                    stopMicCapture()
                    sendAvInputOpenResponse(status = 0, session = 0, out = out, tls = tls)
                }
            }
            AapProtocol.MSG_AV_STOP_INDICATION -> {
                stopMicCapture()
            }
        }
    }

    private fun sendAvInputOpenResponse(
        status: Int,
        session: Int,
        out: OutputStream,
        tls: AapTlsTransport
    ) {
        val resp = AapProtos.AVInputOpenResponse.newBuilder()
            .setStatus(status)
            .setSession(session)
            .build()
            .toByteArray()
        AapProtocol.writePacket(
            output = out,
            channelId = AapProtocol.CH_AUDIO_INPUT,
            baseFlags = AapProtocol.FLAG_ENCRYPTED,
            messageId = AapProtocol.MSG_AV_INPUT_OPEN_RESPONSE,
            body = resp,
            tls = tls
        )
    }

    @SuppressLint("MissingPermission")
    private fun startMicCapture(out: OutputStream, tls: AapTlsTransport) {
        stopMicCapture()
        val launchScope = clientScope ?: return
        micJob = launchScope.launch(Dispatchers.IO) {
            val minBuf = AudioRecord.getMinBufferSize(
                MIC_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(MIC_FRAME_BYTES * 2)

            var recorder: AudioRecord? = null
            try {
                recorder = createMicRecorder(minBuf) ?: run {
                    Log.w(TAG, "Unable to initialize AudioRecord for AA microphone")
                    return@launch
                }
                recorder.startRecording()
                Log.i(TAG, "Started AAP microphone capture (16kHz mono)")

                val pcm = ByteArray(MIC_FRAME_BYTES)
                while (isActive && socket?.isClosed == false && output === out) {
                    val read = recorder.read(pcm, 0, pcm.size)
                    if (read > 0) {
                        val packet = ByteArray(8 + read)
                        ByteBuffer.wrap(packet, 0, 8)
                            .order(ByteOrder.BIG_ENDIAN)
                            .putLong(System.nanoTime() / 1000L)
                        System.arraycopy(pcm, 0, packet, 8, read)
                        AapProtocol.writePacket(
                            output = out,
                            channelId = AapProtocol.CH_AUDIO_INPUT,
                            baseFlags = AapProtocol.FLAG_ENCRYPTED,
                            messageId = AapProtocol.MSG_MEDIA_WITH_TIMESTAMP,
                            body = packet,
                            tls = tls
                        )
                    } else if (read < 0) {
                        Log.w(TAG, "AudioRecord read error: $read")
                        break
                    }
                }
            } catch (e: Exception) {
                Log.d(TAG, "Mic capture stopped: ${e.message}")
            } finally {
                runCatching { recorder?.stop() }
                runCatching { recorder?.release() }
                Log.i(TAG, "Stopped AAP microphone capture")
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun createMicRecorder(bufferSize: Int): AudioRecord? {
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(MIC_SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()
        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC
        )
        for (source in sources) {
            val rec = runCatching {
                AudioRecord.Builder()
                    .setAudioSource(source)
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(bufferSize)
                    .build()
            }.getOrNull()
            if (rec != null && rec.state == AudioRecord.STATE_INITIALIZED) {
                return rec
            }
            runCatching { rec?.release() }
        }
        return null
    }

    private fun stopMicCapture() {
        micJob?.cancel()
        micJob = null
    }

    private fun sendAvSetupResponse(channelId: Int, out: OutputStream, tls: AapTlsTransport) {
        val setupResp = AapProtos.AVChannelSetupResponse.newBuilder()
            .setMediaStatus(2) // MEDIA_STATUS_READY
            .setMaxUnacked(4)
            .addConfigs(0)
            .build()
            .toByteArray()
        AapProtocol.writePacket(
            output = out,
            channelId = channelId,
            baseFlags = AapProtocol.FLAG_ENCRYPTED,
            messageId = AapProtocol.MSG_AV_SETUP_RESPONSE,
            body = setupResp,
            tls = tls
        )
    }

    private fun sendVideoFocus(out: OutputStream, tls: AapTlsTransport) {
        val focus = AapProtos.VideoFocusIndication.newBuilder()
            .setFocusMode(1) // FOCUSED
            .setUnrequested(false)
            .build()
            .toByteArray()
        AapProtocol.writePacket(
            output = out,
            channelId = AapProtocol.CH_VIDEO,
            baseFlags = AapProtocol.FLAG_ENCRYPTED,
            messageId = AapProtocol.MSG_VIDEO_FOCUS_INDICATION,
            body = focus,
            tls = tls
        )
    }

    private fun sendAvMediaAck(
        channelId: Int,
        session: Int,
        out: OutputStream,
        tls: AapTlsTransport
    ) {
        val ack = AapProtos.AVMediaAckIndication.newBuilder()
            .setSession(session)
            .setValue(1)
            .build()
            .toByteArray()
        AapProtocol.writePacket(
            output = out,
            channelId = channelId,
            baseFlags = AapProtocol.FLAG_ENCRYPTED,
            messageId = AapProtocol.MSG_AV_MEDIA_ACK,
            body = ack,
            tls = tls
        )
    }

    private fun handleInputMessage(
        msg: AapProtocol.AssembledMessage,
        out: OutputStream,
        tls: AapTlsTransport
    ) {
        when (msg.messageId) {
            AapProtocol.MSG_CHANNEL_OPEN_REQUEST -> {
                inputChannelReady.set(true)
                sendChannelOpenResponse(AapProtocol.CH_INPUT, out, tls)
            }
            AapProtocol.MSG_BINDING_REQUEST -> {
                inputChannelReady.set(true)
                val resp = AapProtos.BindingResponse.newBuilder()
                    .setStatus(0)
                    .build()
                    .toByteArray()
                AapProtocol.writePacket(
                    output = out,
                    channelId = AapProtocol.CH_INPUT,
                    baseFlags = AapProtocol.FLAG_ENCRYPTED,
                    messageId = AapProtocol.MSG_BINDING_RESPONSE,
                    body = resp,
                    tls = tls
                )
            }
        }
    }

    fun sendTouch(event: BrowserTouchEvent) {
        if (!inputChannelReady.get()) return
        if (event.action == android.view.MotionEvent.ACTION_MOVE) {
            pendingMoveTouch.set(event)
            if (moveTouchScheduled.compareAndSet(false, true)) {
                touchExecutor.execute {
                    moveTouchScheduled.set(false)
                    val moveEvent = pendingMoveTouch.getAndSet(null) ?: return@execute
                    writeTouchPacket(moveEvent)
                }
            }
            return
        }

        touchExecutor.execute {
            pendingMoveTouch.getAndSet(null)?.let { latestMove ->
                writeTouchPacket(latestMove)
            }
            writeTouchPacket(event)
        }
    }

    private fun writeTouchPacket(event: BrowserTouchEvent) {
        val out = output ?: return
        val tlsTransport = tls ?: return
        if (!inputChannelReady.get()) return

        val touchBuilder = AapProtos.TouchEvent.newBuilder()
            .setAction(event.action)
            .setActionIndex(event.actionIndex)

        event.pointers.forEach { ptr ->
            touchBuilder.addPointerData(
                AapProtos.Pointer.newBuilder()
                    .setPointerId(ptr.pointerId)
                    .setX(ptr.xPx)
                    .setY(ptr.yPx)
                    .build()
            )
        }

        val inputInd = AapProtos.InputEventIndication.newBuilder()
            .setTimestamp(event.timestampUs)
            .setDispChannel(AapProtocol.CH_VIDEO)
            .setTouchEvent(touchBuilder.build())
            .build()
            .toByteArray()

        try {
            if (event.action != android.view.MotionEvent.ACTION_MOVE) {
                val p0 = event.pointers.firstOrNull()
                Log.d(TAG, "AAP touch action=${event.action} ptr=(${p0?.xPx},${p0?.yPx}) active=${sessionFraming.activeWidth}x${sessionFraming.activeHeight}")
            }
            AapProtocol.writePacket(
                output = out,
                channelId = AapProtocol.CH_INPUT,
                baseFlags = AapProtocol.FLAG_ENCRYPTED,
                messageId = AapProtocol.MSG_INPUT_EVENT_INDICATION,
                body = inputInd,
                tls = tlsTransport
            )
            onTouchCountIncrement()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to forward touch event: ${e.message}")
        }
    }

    private fun buildServiceDiscoveryResponse(
        config: StreamConfig,
        framing: VideoFramingGeometry
    ): AapProtos.ServiceDiscoveryResponse {
        val res = config.resolution
        val sensorChannel = AapProtos.ChannelDescriptor.newBuilder()
            .setChannelId(AapProtocol.CH_SENSOR)
            .setSensorChannel(
                AapProtos.SensorChannel.newBuilder()
                    .addSensors(AapProtos.Sensor.newBuilder().setSensorType(AapProtocol.SENSOR_SPEED).build())
                    .addSensors(AapProtos.Sensor.newBuilder().setSensorType(AapProtocol.SENSOR_PARKING_BRAKE).build())
                    .addSensors(AapProtos.Sensor.newBuilder().setSensorType(AapProtocol.SENSOR_GEAR).build())
                    .addSensors(AapProtos.Sensor.newBuilder().setSensorType(AapProtocol.SENSOR_NIGHT_MODE).build())
                    .addSensors(AapProtos.Sensor.newBuilder().setSensorType(AapProtocol.SENSOR_DRIVING_STATUS).build())
                    .build()
            )
            .build()

        val videoChannel = AapProtos.ChannelDescriptor.newBuilder()
            .setChannelId(AapProtocol.CH_VIDEO)
            .setAvChannel(
                AapProtos.AVChannel.newBuilder()
                    .setStreamType(3) // VIDEO
                    .setDisplayType(0) // MAIN
                    .setAvailableWhileInCall(true)
                    .addVideoConfigs(
                        AapProtos.VideoConfig.newBuilder()
                            .setVideoResolution(res.aapCode)
                            .setVideoFps(config.fps.aapCode)
                            .setMarginWidth(framing.marginWidth)
                            .setMarginHeight(framing.marginHeight)
                            .setDpi(config.dpi)
                            .build()
                    )
                    .build()
            )
            .build()

        val inputChannel = AapProtos.ChannelDescriptor.newBuilder()
            .setChannelId(AapProtocol.CH_INPUT)
            .setInputChannel(
                AapProtos.InputChannel.newBuilder()
                    .addSupportedKeycodes(3)  // HOME
                    .addSupportedKeycodes(4)  // BACK
                    .addSupportedKeycodes(85) // MEDIA_PLAY_PAUSE
                    .addSupportedKeycodes(87) // MEDIA_NEXT
                    .addSupportedKeycodes(88) // MEDIA_PREVIOUS
                    .addTouchScreenConfig(
                        AapProtos.TouchConfig.newBuilder()
                            .setWidth(framing.activeWidth)
                            .setHeight(framing.activeHeight)
                            .setType(1) // CAPACITIVE
                            .build()
                    )
                    .build()
            )
            .build()

        val appVersion = AppVersionInfo.read(context)
        val builder = AapProtos.ServiceDiscoveryResponse.newBuilder()
            .addChannels(sensorChannel)
            .addChannels(videoChannel)
            .addChannels(inputChannel)
            // Keep guidance/system/mic channels so Android Auto satisfies required audio services.
            .addChannels(buildAudioSinkChannel(AapProtocol.CH_AUDIO_GUIDANCE, audioType = 1, sampleRates = listOf(48000, 16000), channels = 1))
            .addChannels(buildAudioSinkChannel(AapProtocol.CH_AUDIO_SYSTEM, audioType = 2, sampleRates = listOf(16000), channels = 1))
            .addChannels(buildMicSourceChannel())
            .setHeadUnitName("RemoteDroid Display")
            .setCarModel("AndroidDisplay")
            .setCarYear("2025")
            .setCarSerial("REMOTEDROID-01")
            .setLeftHandDriveVehicle(config.leftHandDrive)
            .setHeadunitManufacturer("RemoteDroid")
            .setHeadunitModel("NativeDisplay")
            .setSwBuild(appVersion.versionCode.toString())
            .setSwVersion(appVersion.versionName)
            .setCanPlayNativeMediaDuringVr(true)
        if (config.enableMediaAudio) {
            builder.addChannels(
                buildAudioSinkChannel(AapProtocol.CH_AUDIO_MEDIA, audioType = 3, sampleRates = listOf(48000, 44100), channels = 2)
            )
        }
        return builder.build()
    }

    private fun buildAudioSinkChannel(
        channelId: Int,
        audioType: Int,
        sampleRates: List<Int>,
        channels: Int
    ): AapProtos.ChannelDescriptor {
        val avBuilder = AapProtos.AVChannel.newBuilder()
            .setStreamType(1) // MEDIA_CODEC_AUDIO_PCM
            .setAudioType(audioType)
            .setAvailableWhileInCall(true)
        sampleRates.forEach { sr ->
            avBuilder.addAudioConfigs(
                AapProtos.AudioConfig.newBuilder()
                    .setSampleRate(sr)
                    .setBitDepth(16)
                    .setChannelCount(channels)
                    .build()
            )
        }
        return AapProtos.ChannelDescriptor.newBuilder()
            .setChannelId(channelId)
            .setAvChannel(avBuilder.build())
            .build()
    }

    private fun buildMicSourceChannel(): AapProtos.ChannelDescriptor =
        AapProtos.ChannelDescriptor.newBuilder()
            .setChannelId(AapProtocol.CH_AUDIO_INPUT)
            .setMediaSourceService(
                AapProtos.MediaSourceService.newBuilder()
                    .setAvailableType(1) // MEDIA_CODEC_AUDIO_PCM
                    .setAvailableWhileInCall(true)
                    .setAudioConfig(
                        AapProtos.AudioConfig.newBuilder()
                            .setSampleRate(16000)
                            .setBitDepth(16)
                            .setChannelCount(1)
                            .build()
                    )
                    .build()
            )
            .build()

    private fun closeSocket() {
        sessionStreaming.set(false)
        inputChannelReady.set(false)
        sensorChannelReady.set(false)
        pendingMoveTouch.set(null)
        moveTouchScheduled.set(false)
        startedSensorTypes.clear()
        stopMicCapture()
        stopAllAudioOutputTracks()
        try { socket?.close() } catch (_: Exception) {}
        socket = null
        output = null
        tls = null
    }

    fun stop() {
        pendingFramingJob?.cancel()
        pendingFramingJob = null
        job?.cancel()
        job = null
        closeSocket()
    }
}
