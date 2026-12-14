package com.mikemcjay.remotedroid.server

import android.content.Context
import android.util.Log
import com.mikemcjay.remotedroid.data.StreamConfig
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.EncodedImage
import org.webrtc.IceCandidate
import org.webrtc.JavaI420Buffer
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RTCStatsReport
import org.webrtc.RtpParameters
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.VideoCodecInfo
import org.webrtc.VideoCodecStatus
import org.webrtc.VideoEncoder
import org.webrtc.VideoEncoderFactory
import org.webrtc.VideoFrame
import org.webrtc.VideoSource
import org.webrtc.VideoTrack

/**
 * Manages per-viewer WebRTC peer connections alongside the cloud signaling relay.
 *
 * Uses a zero-reencode H.264 passthrough [VideoEncoder] to forward Android Auto's Annex-B stream
 * directly over WebRTC RTP (`MediaStream`) and carries touch/Ping/viewport messages over a binary/text
 * `DataChannel`. When P2P ICE connects over the Wi-Fi hotspot, the relay stops forwarding video packets;
 * if WebRTC fails or drops, the browser stays on / falls back to WSS WebCodecs seamlessly.
 */
class WebRtcManager(
    private val context: Context,
    private val streamHub: StreamHub,
    private val sendSignalingText: (String) -> Unit,
    private val onTouchEvent: (BrowserTouchEvent) -> Unit,
    private val onViewportReported: (ViewportReport) -> Unit,
    private val onTransportStatusChanged: (String) -> Unit
) {
    companion object {
        private const val TAG = "WebRtcManager"
        private const val DATA_CHANNEL_LABEL = "remotedroid"

        private val initialized = AtomicBoolean(false)

        private fun ensureInitialized(context: Context) {
            if (initialized.compareAndSet(false, true)) {
                PeerConnectionFactory.initialize(
                    PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                        .createInitializationOptions()
                )
            }
        }

        /**
         * Extracts SPS (NALU type 7) and PPS (NALU type 8) NAL units with 4-byte Annex-B start codes.
         */
        fun extractSpsPpsPrefix(annexB: ByteArray): ByteArray? {
            val chunks = ArrayList<ByteArray>(2)
            var i = 0
            while (i < annexB.size) {
                val scLen = startCodeLen(annexB, i)
                if (scLen == 0) {
                    i++
                    continue
                }
                val naluStart = i + scLen
                var nextStart = annexB.size
                var j = naluStart
                while (j < annexB.size) {
                    if (startCodeLen(annexB, j) > 0) {
                        nextStart = j
                        break
                    }
                    j++
                }
                if (naluStart < nextStart) {
                    val naluType = annexB[naluStart].toInt() and 0x1F
                    if (naluType == 7 || naluType == 8) {
                        val out = ByteArray(4 + (nextStart - naluStart))
                        out[3] = 1
                        System.arraycopy(annexB, naluStart, out, 4, nextStart - naluStart)
                        chunks.add(out)
                    }
                }
                i = nextStart
            }
            if (chunks.isEmpty()) return null
            val total = chunks.sumOf { it.size }
            val merged = ByteArray(total)
            var pos = 0
            for (c in chunks) {
                System.arraycopy(c, 0, merged, pos, c.size)
                pos += c.size
            }
            return merged
        }

        /** Returns true if [annexB] contains at least one coded video slice (IDR type 5 or non-IDR type 1). */
        fun containsVideoSliceNalu(annexB: ByteArray): Boolean {
            var i = 0
            while (i < annexB.size) {
                val scLen = startCodeLen(annexB, i)
                if (scLen == 0) {
                    i++
                    continue
                }
                val naluStart = i + scLen
                if (naluStart < annexB.size) {
                    val naluType = annexB[naluStart].toInt() and 0x1F
                    if (naluType == 1 || naluType == 5) return true
                }
                i = naluStart + 1
            }
            return false
        }

        private fun startCodeLen(data: ByteArray, idx: Int): Int = when {
            idx + 3 < data.size && data[idx] == 0.toByte() && data[idx + 1] == 0.toByte() &&
                data[idx + 2] == 0.toByte() && data[idx + 3] == 1.toByte() -> 4
            idx + 2 < data.size && data[idx] == 0.toByte() && data[idx + 1] == 0.toByte() &&
                data[idx + 2] == 1.toByte() -> 3
            else -> 0
        }
    }

    private inner class ViewerPeer(val viewerId: String) {
        @Volatile var peerConnection: PeerConnection? = null
        @Volatile var dataChannel: DataChannel? = null
        var remoteDescriptionSet = false
        val pendingRemoteIce = ArrayList<IceCandidate>()
        @Volatile var isP2pConnected = false
        @Volatile var transportLabel = "Connecting P2P..."
        private val closed = AtomicBoolean(false)

        fun isClosed(): Boolean = closed.get()

        fun close() {
            if (!closed.compareAndSet(false, true)) return
            val dc = dataChannel
            dataChannel = null
            runCatching { dc?.unregisterObserver() }
            runCatching { dc?.close() }
            runCatching { dc?.dispose() }

            val pc = peerConnection
            peerConnection = null
            runCatching { pc?.close() }
            runCatching { pc?.dispose() }
        }
    }

    private val peers = ConcurrentHashMap<String, ViewerPeer>()
    private val fallbackViewers = ConcurrentHashMap.newKeySet<String>()
    private val cleanupExecutor = Executors.newSingleThreadExecutor()
    private val lifecycleLock = Any()

    @Volatile private var factory: PeerConnectionFactory? = null
    @Volatile private var videoSource: VideoSource? = null
    @Volatile private var videoTrack: VideoTrack? = null
    @Volatile private var activeConfig: StreamConfig = StreamConfig()
    @Volatile private var running = false

    @Volatile private var latestSpsPps: ByteArray? = null
    @Volatile private var latestKeyframeWithSpsPps: ByteArray? = null
    @Volatile private var fallbackI420: JavaI420Buffer? = null

    fun start(config: StreamConfig) {
        synchronized(lifecycleLock) {
            stopLocked()
            activeConfig = config
            ensureInitialized(context)

            val peerFactory = PeerConnectionFactory.builder()
                .setVideoEncoderFactory(PassthroughH264EncoderFactory())
                .createPeerConnectionFactory()

            val source = peerFactory.createVideoSource(false)
            val track = peerFactory.createVideoTrack("ARDAMSv0", source)
            track.setEnabled(true)

            factory = peerFactory
            videoSource = source
            videoTrack = track
            running = true
        }

        streamHub.setWebRtcListeners(
            onEncodedFrame = { annexB, timestampUs, isImportant, isCodecConfig ->
                onEncodedH264Frame(annexB, timestampUs, isImportant, isCodecConfig)
            },
            onControlPacket = { packet ->
                broadcastDataChannelPacket(packet)
            }
        )
        onTransportStatusChanged("Hybrid Ready (Awaiting Browser)")
        Log.i(TAG, "WebRtcManager started")
    }

    fun stop() {
        synchronized(lifecycleLock) {
            stopLocked()
        }
    }

    private fun stopLocked() {
        running = false
        streamHub.setWebRtcListeners(null, null)
        peers.values.forEach { it.close() }
        peers.clear()
        fallbackViewers.clear()
        latestSpsPps = null
        latestKeyframeWithSpsPps = null

        runCatching { videoTrack?.dispose() }
        videoTrack = null
        runCatching { videoSource?.dispose() }
        videoSource = null
        runCatching { factory?.dispose() }
        factory = null
        runCatching { fallbackI420?.release() }
        fallbackI420 = null
    }

    private fun closePeerAsync(peer: ViewerPeer) {
        if (peer.isClosed()) return
        cleanupExecutor.execute {
            synchronized(lifecycleLock) {
                if (!running) return@execute
                peer.close()
            }
        }
    }

    fun handleSignalingMessage(text: String) {
        if (!running) return
        val json = runCatching { JSONObject(text) }.getOrNull() ?: return
        val type = json.optString("type")
        val viewerId = json.optString("viewerId")

        when (type) {
            "viewer-joined", "rtc-hello" -> {
                if (viewerId.isNotBlank()) {
                    fallbackViewers.remove(viewerId)
                    startPeerForViewer(viewerId)
                }
            }
            "viewer-left" -> {
                if (viewerId.isNotBlank()) {
                    fallbackViewers.remove(viewerId)
                    peers.remove(viewerId)?.let(::closePeerAsync)
                    refreshAggregateTransportStatus()
                }
            }
            "transport-state" -> {
                if (viewerId.isNotBlank()) {
                    if (json.optString("mode") == "wss") {
                        fallbackViewers.add(viewerId)
                        // Tear down dead/timed-out WebRTC peer so video stops pushing into libwebrtc.
                        peers.remove(viewerId)?.let(::closePeerAsync)
                        refreshAggregateTransportStatus()
                    } else if (json.optString("mode") == "webrtc") {
                        fallbackViewers.remove(viewerId)
                    }
                }
            }
            "rtc-answer" -> {
                if (viewerId.isNotBlank()) {
                    handleRemoteAnswer(viewerId, json.optString("sdp"))
                }
            }
            "rtc-ice" -> {
                if (viewerId.isNotBlank()) {
                    val cand = json.optJSONObject("candidate") ?: return
                    handleRemoteIce(
                        viewerId = viewerId,
                        sdpMid = cand.optString("sdpMid"),
                        sdpMLineIndex = cand.optInt("sdpMLineIndex", 0),
                        candidate = cand.optString("candidate")
                    )
                }
            }
        }
    }

    private fun startPeerForViewer(viewerId: String) {
        synchronized(lifecycleLock) {
            if (!running) return
            val peerFactory = factory ?: return
            val track = videoTrack ?: return
            peers.remove(viewerId)?.close()
            val peer = ViewerPeer(viewerId)
            peers[viewerId] = peer

            val iceServers = listOf(
                PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
                PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer()
            )
            val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.ENABLED
                bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
                rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            }

            val pc = peerFactory.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
                override fun onSignalingChange(state: PeerConnection.SignalingState?) {
                    Log.d(TAG, "Peer $viewerId signalingState=$state")
                }

                override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                    Log.i(TAG, "Peer $viewerId iceConnectionState=$state")
                    when (state) {
                        PeerConnection.IceConnectionState.CONNECTED,
                        PeerConnection.IceConnectionState.COMPLETED -> {
                            peer.isP2pConnected = true
                            querySelectedCandidatePair(peer)
                        }
                        PeerConnection.IceConnectionState.DISCONNECTED -> {
                            peer.isP2pConnected = false
                            peer.transportLabel = "Cloud Relay (WSS Fallback)"
                            refreshAggregateTransportStatus()
                        }
                        PeerConnection.IceConnectionState.FAILED -> {
                            peer.isP2pConnected = false
                            peer.transportLabel = "Cloud Relay (WSS Fallback)"
                            fallbackViewers.add(viewerId)
                            if (peers.remove(viewerId, peer)) {
                                closePeerAsync(peer)
                            }
                            refreshAggregateTransportStatus()
                        }
                        PeerConnection.IceConnectionState.CLOSED -> {
                            peer.isP2pConnected = false
                            peer.transportLabel = "Cloud Relay (WSS Fallback)"
                            if (peers.remove(viewerId, peer)) {
                                fallbackViewers.add(viewerId)
                                closePeerAsync(peer)
                            }
                            refreshAggregateTransportStatus()
                        }
                        else -> Unit
                    }
                }

                override fun onIceConnectionReceivingChange(receiving: Boolean) {}
                override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
                    Log.d(TAG, "Peer $viewerId iceGatheringState=$state")
                }

                override fun onIceCandidate(candidate: IceCandidate?) {
                    if (candidate == null) return
                    Log.d(TAG, "Peer $viewerId local ICE: ${candidate.sdp}")
                    val candObj = JSONObject()
                        .put("sdpMid", candidate.sdpMid)
                        .put("sdpMLineIndex", candidate.sdpMLineIndex)
                        .put("candidate", candidate.sdp)
                    val msg = JSONObject()
                        .put("type", "rtc-ice")
                        .put("viewerId", viewerId)
                        .put("candidate", candObj)
                    sendSignalingText(msg.toString())
                }

                override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
                override fun onAddStream(stream: MediaStream?) {}
                override fun onRemoveStream(stream: MediaStream?) {}
                override fun onDataChannel(dc: DataChannel?) {}
                override fun onRenegotiationNeeded() {}
            }) ?: return

            peer.peerConnection = pc

            val sender = pc.addTrack(track, listOf("ARDAMS"))
            sender?.let {
                val params = it.parameters
                params.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
                params.encodings.firstOrNull()?.apply {
                    minBitrateBps = 1_000_000
                    maxBitrateBps = 8_000_000
                }
                it.parameters = params
            }

            val dcInit = DataChannel.Init().apply { ordered = true }
            val dc = pc.createDataChannel(DATA_CHANNEL_LABEL, dcInit)
            dc?.registerObserver(object : DataChannel.Observer {
                override fun onBufferedAmountChange(previousAmount: Long) {}
                override fun onStateChange() {
                    if (dc.state() == DataChannel.State.OPEN) {
                        Log.i(TAG, "WebRTC DataChannel open for viewer=$viewerId")
                        streamHub.getCachedReconnectPackets().forEach { pkt ->
                            if (pkt.isNotEmpty() && pkt[0] != StreamHub.MSG_TYPE_VIDEO) {
                                dc.send(DataChannel.Buffer(ByteBuffer.wrap(pkt), true))
                            }
                        }
                    }
                }

                override fun onMessage(buffer: DataChannel.Buffer) {
                    val bytes = ByteArray(buffer.data.remaining())
                    buffer.data.get(bytes)
                    if (!buffer.binary) {
                        val text = bytes.toString(Charsets.UTF_8)
                        StreamHub.parseViewportMessage(text)?.let(onViewportReported)
                        return
                    }
                    if (bytes.isEmpty()) return
                    when (bytes[0]) {
                        StreamHub.MSG_TYPE_TOUCH -> {
                            StreamHub.parseTouchPacket(bytes, streamHub.activeFraming)?.let(onTouchEvent)
                        }
                        StreamHub.MSG_TYPE_PING -> {
                            dc.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), true))
                        }
                    }
                }
            })
            peer.dataChannel = dc

            val offerConstraints = MediaConstraints().apply {
                mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"))
                mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "false"))
            }
            pc.createOffer(object : SdpObserver {
                override fun onCreateSuccess(desc: SessionDescription?) {
                    if (desc == null || peer.isClosed()) return
                    pc.setLocalDescription(object : SdpObserver {
                        override fun onCreateSuccess(p0: SessionDescription?) {}
                        override fun onSetSuccess() {
                            if (peer.isClosed()) return
                            val msg = JSONObject()
                                .put("type", "rtc-offer")
                                .put("viewerId", viewerId)
                                .put("sdp", desc.description)
                            sendSignalingText(msg.toString())
                            Log.i(TAG, "Sent WebRTC offer to viewer=$viewerId")
                        }

                        override fun onCreateFailure(err: String?) {}
                        override fun onSetFailure(err: String?) {
                            Log.w(TAG, "setLocalDescription failed: $err")
                        }
                    }, desc)
                }

                override fun onSetSuccess() {}
                override fun onCreateFailure(err: String?) {
                    Log.w(TAG, "createOffer failed: $err")
                }

                override fun onSetFailure(err: String?) {}
            }, offerConstraints)
        }
    }

    private fun handleRemoteAnswer(viewerId: String, sdp: String) {
        val peer = peers[viewerId] ?: return
        if (peer.isClosed()) return
        val pc = peer.peerConnection ?: return
        if (sdp.isBlank()) return

        pc.setRemoteDescription(object : SdpObserver {
            override fun onCreateSuccess(p0: SessionDescription?) {}
            override fun onSetSuccess() {
                if (peer.isClosed()) return
                synchronized(peer.pendingRemoteIce) {
                    peer.remoteDescriptionSet = true
                    peer.pendingRemoteIce.forEach { pc.addIceCandidate(it) }
                    peer.pendingRemoteIce.clear()
                }
            }

            override fun onCreateFailure(err: String?) {}
            override fun onSetFailure(err: String?) {
                Log.w(TAG, "setRemoteDescription failed: $err")
            }
        }, SessionDescription(SessionDescription.Type.ANSWER, sdp))
    }

    private fun handleRemoteIce(
        viewerId: String,
        sdpMid: String,
        sdpMLineIndex: Int,
        candidate: String
    ) {
        val peer = peers[viewerId] ?: return
        if (peer.isClosed()) return
        val pc = peer.peerConnection ?: return
        if (candidate.isBlank()) return
        val ice = IceCandidate(sdpMid, sdpMLineIndex, candidate)
        synchronized(peer.pendingRemoteIce) {
            if (peer.isClosed()) return
            if (peer.remoteDescriptionSet) {
                pc.addIceCandidate(ice)
            } else {
                peer.pendingRemoteIce.add(ice)
            }
        }
    }

    private fun querySelectedCandidatePair(peer: ViewerPeer) {
        if (peer.isClosed()) return
        val pc = peer.peerConnection ?: return
        pc.getStats { report: RTCStatsReport ->
            if (peer.isClosed()) return@getStats
            val stats = report.statsMap
            val selectedPair = stats.values.firstOrNull { st ->
                st.type == "candidate-pair" &&
                    (st.members["nominated"] == true || st.members["state"] == "succeeded")
            }
            val localId = selectedPair?.members?.get("localCandidateId") as? String
            val local = localId?.let { stats[it] }
            val candType = local?.members?.get("candidateType") as? String ?: "p2p"
            val ip = (local?.members?.get("address") ?: local?.members?.get("ip")) as? String ?: ""
            val proto = local?.members?.get("protocol") as? String ?: ""
            val details = listOf(candType, ip, proto).filter { it.isNotBlank() }.joinToString(" ")
            peer.transportLabel = "WebRTC P2P ($details)"
            refreshAggregateTransportStatus()
        }
    }

    private fun refreshAggregateTransportStatus() {
        val p2pPeer = peers.values.firstOrNull { it.isP2pConnected }
        if (p2pPeer != null) {
            onTransportStatusChanged(p2pPeer.transportLabel)
        } else if (peers.isNotEmpty() || fallbackViewers.isNotEmpty()) {
            onTransportStatusChanged("Cloud Relay (WSS Fallback)")
        } else {
            onTransportStatusChanged("Hybrid Ready (Awaiting Browser)")
        }
    }

    private fun broadcastDataChannelPacket(packet: ByteArray) {
        if (!running || peers.isEmpty()) return
        peers.values.forEach { peer ->
            if (peer.isClosed()) return@forEach
            val dc = peer.dataChannel
            if (dc != null) {
                runCatching {
                    if (dc.state() == DataChannel.State.OPEN) {
                        dc.send(DataChannel.Buffer(ByteBuffer.wrap(packet), true))
                    }
                }
            }
        }
    }

    private fun onEncodedH264Frame(
        annexB: ByteArray,
        timestampUs: Long,
        isImportant: Boolean,
        isCodecConfig: Boolean
    ) {
        if (!running) return

        if (isCodecConfig) {
            extractSpsPpsPrefix(annexB)?.let { latestSpsPps = it }
        }
        val hasSlice = containsVideoSliceNalu(annexB)
        if (!hasSlice) {
            return
        }

        val frameBytes = if (isImportant) {
            val withConfig = ensureSpsPpsPrefix(annexB)
            latestKeyframeWithSpsPps = withConfig
            withConfig
        } else {
            annexB
        }

        // Skip pushing VideoFrames into native WebRTC until at least one peer exists.
        if (peers.isEmpty()) return

        synchronized(lifecycleLock) {
            if (!running || peers.isEmpty()) return
            val source = videoSource ?: return
            val width = activeConfig.resolution.width
            val height = activeConfig.resolution.height
            val captureNs = System.nanoTime()

            val stubBuffer = PassthroughFrameBuffer(
                annexB = frameBytes,
                isKey = isImportant,
                bufWidth = width,
                bufHeight = height
            ) { w, h -> getOrCreateFallbackI420(w, h) }
            val vf = VideoFrame(stubBuffer, 0, captureNs)
            source.capturerObserver.onFrameCaptured(vf)
            vf.release()
        }
    }

    private fun ensureSpsPpsPrefix(annexB: ByteArray): ByteArray {
        if (StreamHub.containsCodecConfigNalu(annexB)) return annexB
        val prefix = latestSpsPps ?: return annexB
        val combined = ByteArray(prefix.size + annexB.size)
        System.arraycopy(prefix, 0, combined, 0, prefix.size)
        System.arraycopy(annexB, 0, combined, prefix.size, annexB.size)
        return combined
    }

    private fun getOrCreateFallbackI420(width: Int, height: Int): JavaI420Buffer {
        val current = fallbackI420
        if (current != null && current.width == width && current.height == height) {
            current.retain()
            return current
        }
        current?.release()
        val created = JavaI420Buffer.allocate(width, height)
        fallbackI420 = created
        created.retain()
        return created
    }

    private inner class PassthroughH264EncoderFactory : VideoEncoderFactory {
        private val supported = arrayOf(
            h264CodecInfo("42e01f"),
            h264CodecInfo("42001f"),
            h264CodecInfo("4d0028"),
            h264CodecInfo("640028")
        )

        override fun createEncoder(info: VideoCodecInfo): VideoEncoder? {
            if (!info.name.equals("H264", ignoreCase = true)) return null
            return PassthroughH264VideoEncoder()
        }

        override fun getSupportedCodecs(): Array<VideoCodecInfo> = supported

        private fun h264CodecInfo(profileLevelId: String): VideoCodecInfo = VideoCodecInfo(
            "H264",
            mapOf(
                VideoCodecInfo.H264_FMTP_LEVEL_ASYMMETRY_ALLOWED to "1",
                VideoCodecInfo.H264_FMTP_PACKETIZATION_MODE to "1",
                VideoCodecInfo.H264_FMTP_PROFILE_LEVEL_ID to profileLevelId
            ),
            emptyList()
        )
    }

    private inner class PassthroughH264VideoEncoder : VideoEncoder {
        @Volatile private var callback: VideoEncoder.Callback? = null
        @Volatile private var encodedWidth = activeConfig.resolution.width
        @Volatile private var encodedHeight = activeConfig.resolution.height
        private var encodedFrameCount = 0L

        override fun isHardwareEncoder(): Boolean = true

        override fun initEncode(
            settings: VideoEncoder.Settings,
            callback: VideoEncoder.Callback
        ): VideoCodecStatus {
            this.callback = callback
            this.encodedWidth = settings.width
            this.encodedHeight = settings.height
            this.encodedFrameCount = 0L
            Log.i(TAG, "PassthroughH264VideoEncoder initEncode ${settings.width}x${settings.height} @ ${settings.maxFramerate}fps")
            return VideoCodecStatus.OK
        }

        override fun release(): VideoCodecStatus {
            Log.i(TAG, "PassthroughH264VideoEncoder release after $encodedFrameCount frames")
            callback = null
            return VideoCodecStatus.OK
        }

        override fun encode(
            frame: VideoFrame,
            encodeInfo: VideoEncoder.EncodeInfo
        ): VideoCodecStatus {
            val cb = callback ?: return VideoCodecStatus.UNINITIALIZED
            val forceKey = encodeInfo.frameTypes?.any { it == EncodedImage.FrameType.VideoFrameKey } == true
            val passthroughBuf = frame.buffer as? PassthroughFrameBuffer

            val payload: ByteArray
            val isKey: Boolean
            val w: Int
            val h: Int

            if (passthroughBuf != null) {
                val cachedIdr = latestKeyframeWithSpsPps
                if (forceKey && !passthroughBuf.isKey && cachedIdr != null) {
                    payload = cachedIdr
                    isKey = true
                } else {
                    payload = passthroughBuf.annexB
                    isKey = passthroughBuf.isKey
                }
                w = passthroughBuf.width
                h = passthroughBuf.height
            } else {
                val cachedIdr = latestKeyframeWithSpsPps
                if (cachedIdr != null) {
                    payload = cachedIdr
                    isKey = true
                    w = frame.buffer.width
                    h = frame.buffer.height
                } else {
                    Log.w(TAG, "No PassthroughFrameBuffer or cached IDR for frame buffer=${frame.buffer.javaClass.simpleName}")
                    return VideoCodecStatus.NO_OUTPUT
                }
            }

            if (encodedFrameCount < 5 || isKey && encodedFrameCount % 30L == 0L) {
                Log.i(
                    TAG,
                    "encode #$encodedFrameCount bytes=${payload.size} key=$isKey forceKey=$forceKey ${w}x$h buf=${frame.buffer.javaClass.simpleName}"
                )
            }
            encodedFrameCount++

            val direct = ByteBuffer.allocateDirect(payload.size)
            direct.put(payload)
            direct.flip()

            val image = EncodedImage.builder()
                .setBuffer(direct, null)
                .setEncodedWidth(w)
                .setEncodedHeight(h)
                .setCaptureTimeNs(frame.timestampNs)
                .setFrameType(if (isKey) EncodedImage.FrameType.VideoFrameKey else EncodedImage.FrameType.VideoFrameDelta)
                .setRotation(0)
                .createEncodedImage()

            cb.onEncodedFrame(image, VideoEncoder.CodecSpecificInfoH264())
            image.release()
            return VideoCodecStatus.OK
        }

        override fun setRateAllocation(
            allocation: VideoEncoder.BitrateAllocation,
            framerate: Int
        ): VideoCodecStatus = VideoCodecStatus.OK

        override fun getScalingSettings(): VideoEncoder.ScalingSettings = VideoEncoder.ScalingSettings.OFF

        override fun getImplementationName(): String = "RemoteDroidH264Passthrough"
    }

    private class PassthroughFrameBuffer(
        val annexB: ByteArray,
        val isKey: Boolean,
        private val bufWidth: Int,
        private val bufHeight: Int,
        private val fallbackProvider: (Int, Int) -> JavaI420Buffer
    ) : VideoFrame.Buffer {
        private val refCount = AtomicInteger(1)

        override fun getWidth(): Int = bufWidth
        override fun getHeight(): Int = bufHeight
        override fun toI420(): VideoFrame.I420Buffer = fallbackProvider(bufWidth, bufHeight)
        override fun retain() { refCount.incrementAndGet() }
        override fun release() { refCount.decrementAndGet() }

        override fun cropAndScale(
            cropX: Int,
            cropY: Int,
            cropWidth: Int,
            cropHeight: Int,
            scaleWidth: Int,
            scaleHeight: Int
        ): VideoFrame.Buffer = PassthroughFrameBuffer(
            annexB = annexB,
            isKey = isKey,
            bufWidth = scaleWidth,
            bufHeight = scaleHeight,
            fallbackProvider = fallbackProvider
        )
    }
}
