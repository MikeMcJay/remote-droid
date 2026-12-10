package com.mikemcjay.remotedroid.aap

import android.util.Log
import com.mikemcjay.remotedroid.aap.proto.AapProtos
import com.mikemcjay.remotedroid.data.AapStatus
import com.mikemcjay.remotedroid.data.StreamConfig
import com.mikemcjay.remotedroid.server.BrowserTouchEvent
import com.mikemcjay.remotedroid.server.StreamHub
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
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
    private val streamHub: StreamHub,
    private val onStatusChanged: (AapStatus, String) -> Unit,
    private val onTouchCountIncrement: () -> Unit
) {
    companion object {
        private const val TAG = "AapClient"
        private const val HU_HOST = "127.0.0.1"
        private const val HU_PORT = 5277
    }

    private var job: Job? = null
    private var socket: Socket? = null
    private var output: OutputStream? = null
    private var tls: AapTlsTransport? = null
    private val inputChannelReady = AtomicBoolean(false)

    @Volatile
    private var activeVideoSession = 0

    @Volatile
    private var activeConfig: StreamConfig = StreamConfig()

    fun start(scope: CoroutineScope, config: StreamConfig) {
        stop()
        activeConfig = config
        streamHub.updateStreamConfig(
            config.resolution.width,
            config.resolution.height,
            config.fps.fps,
            "aap"
        )

        job = scope.launch(Dispatchers.IO) {
            while (isActive) {
                try {
                    runSession(config)
                } catch (e: Exception) {
                    if (!isActive) break
                    Log.w(TAG, "AAP session ended: ${e.message}")
                    onStatusChanged(
                        AapStatus.ERROR,
                        "Waiting for Head Unit Server on :5277 (${e.message ?: "connection failed"})"
                    )
                    streamHub.updateStatus("Waiting for Android Auto Head Unit Server (:5277)...", false)
                } finally {
                    closeSocket()
                }
                if (isActive) {
                    delay(2000)
                }
            }
        }
    }

    private fun runSession(config: StreamConfig) {
        onStatusChanged(AapStatus.CONNECTING, "Connecting to Android Auto on 127.0.0.1:5277...")
        streamHub.updateStatus("Connecting to Android Auto Head Unit Server...", false)

        val sock = Socket()
        sock.tcpNoDelay = true
        sock.connect(InetSocketAddress(HU_HOST, HU_PORT), 3000)
        socket = sock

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

        // 2. Encapsulated TLS Handshake
        onStatusChanged(AapStatus.HANDSHAKING, "Performing AAP TLS handshake...")
        val tlsTransport = AapTlsTransport()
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
                val resp = buildServiceDiscoveryResponse(config)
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
                val nextState = if (req.type == 4) 6 else 1 // RELEASE -> LOSS, else GAIN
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
            sendChannelOpenResponse(AapProtocol.CH_SENSOR, out, tls)
            return
        }
        if (msg.messageId == AapProtocol.MSG_SENSOR_START_REQUEST) {
            val req = AapProtos.SensorStartRequest.parseFrom(msg.body)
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

            // Push initial DrivingStatus (UNRESTRICTED) and NightMode
            val eventBuilder = AapProtos.SensorEventIndication.newBuilder()
            if (req.sensorType == 13) {
                eventBuilder.addDrivingStatusData(
                    AapProtos.DrivingStatusData.newBuilder().setStatus(0).build()
                )
            } else if (req.sensorType == 10) {
                eventBuilder.addNightModeData(
                    AapProtos.NightModeData.newBuilder().setIsNight(config.nightMode).build()
                )
            }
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

    private fun handleVideoMessage(
        msg: AapProtocol.AssembledMessage,
        out: OutputStream,
        tls: AapTlsTransport
    ) {
        when (msg.messageId) {
            AapProtocol.MSG_CHANNEL_OPEN_REQUEST -> {
                sendChannelOpenResponse(AapProtocol.CH_VIDEO, out, tls)
            }
            AapProtocol.MSG_AV_SETUP_REQUEST -> {
                val setupResp = AapProtos.AVChannelSetupResponse.newBuilder()
                    .setMediaStatus(2) // MEDIA_STATUS_READY
                    .setMaxUnacked(1)
                    .addConfigs(0)
                    .build()
                    .toByteArray()
                AapProtocol.writePacket(
                    output = out,
                    channelId = AapProtocol.CH_VIDEO,
                    baseFlags = AapProtocol.FLAG_ENCRYPTED,
                    messageId = AapProtocol.MSG_AV_SETUP_RESPONSE,
                    body = setupResp,
                    tls = tls
                )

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
            AapProtocol.MSG_AV_START_INDICATION -> {
                val startInd = AapProtos.AVChannelStartIndication.parseFrom(msg.body)
                activeVideoSession = startInd.session
                onStatusChanged(AapStatus.STREAMING, "Streaming Android Auto H.264 video")
                streamHub.updateStatus("Android Auto active", true)
            }
            AapProtocol.MSG_VIDEO_FOCUS_REQUEST -> {
                val focus = AapProtos.VideoFocusIndication.newBuilder()
                    .setFocusMode(1)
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
            AapProtocol.MSG_MEDIA_WITH_TIMESTAMP -> {
                if (msg.body.size > 8) {
                    val tsUs = ByteBuffer.wrap(msg.body, 0, 8).order(ByteOrder.BIG_ENDIAN).long
                    val h264 = msg.body.copyOfRange(8, msg.body.size)
                    streamHub.broadcastVideoFrame(h264, tsUs)
                }
                sendVideoAck(out, tls)
            }
            AapProtocol.MSG_MEDIA_INDICATION -> {
                if (msg.body.isNotEmpty()) {
                    streamHub.broadcastVideoFrame(msg.body, System.nanoTime() / 1000L)
                }
                sendVideoAck(out, tls)
            }
        }
    }

    private fun sendVideoAck(out: OutputStream, tls: AapTlsTransport) {
        val ack = AapProtos.AVMediaAckIndication.newBuilder()
            .setSession(activeVideoSession)
            .setValue(1)
            .build()
            .toByteArray()
        AapProtocol.writePacket(
            output = out,
            channelId = AapProtocol.CH_VIDEO,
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
            .setTimestamp(System.nanoTime() / 1000L)
            .setDispChannel(AapProtocol.CH_VIDEO)
            .setTouchEvent(touchBuilder.build())
            .build()
            .toByteArray()

        try {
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

    private fun buildServiceDiscoveryResponse(config: StreamConfig): AapProtos.ServiceDiscoveryResponse {
        val res = config.resolution
        val sensorChannel = AapProtos.ChannelDescriptor.newBuilder()
            .setChannelId(AapProtocol.CH_SENSOR)
            .setSensorChannel(
                AapProtos.SensorChannel.newBuilder()
                    .addSensors(AapProtos.Sensor.newBuilder().setSensorType(10).build()) // NIGHT_DATA
                    .addSensors(AapProtos.Sensor.newBuilder().setSensorType(13).build()) // DRIVING_STATUS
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
                            .setMarginWidth(0)
                            .setMarginHeight(0)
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
                            .setWidth(res.width)
                            .setHeight(res.height)
                            .setType(1) // CAPACITIVE
                            .build()
                    )
                    .build()
            )
            .build()

        return AapProtos.ServiceDiscoveryResponse.newBuilder()
            .addChannels(sensorChannel)
            .addChannels(videoChannel)
            .addChannels(inputChannel)
            .setHeadUnitName("RemoteDroid Tesla")
            .setCarModel("Tesla")
            .setCarYear("2025")
            .setCarSerial("REMOTEDROID-01")
            .setLeftHandDriveVehicle(config.leftHandDrive)
            .setHeadunitManufacturer("RemoteDroid")
            .setHeadunitModel("BrowserDisplay")
            .setSwBuild("1.0")
            .setSwVersion("1.0.0")
            .setCanPlayNativeMediaDuringVr(true)
            .build()
    }

    private fun closeSocket() {
        inputChannelReady.set(false)
        try { socket?.close() } catch (_: Exception) {}
        socket = null
        output = null
        tls = null
    }

    fun stop() {
        job?.cancel()
        job = null
        closeSocket()
    }
}
