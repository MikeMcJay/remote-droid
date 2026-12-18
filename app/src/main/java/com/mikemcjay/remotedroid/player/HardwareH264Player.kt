package com.mikemcjay.remotedroid.player

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import android.view.Surface
import com.mikemcjay.remotedroid.data.VideoFramingMode
import com.mikemcjay.remotedroid.server.StreamHub
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject

data class PlayerStreamConfig(
    val streamWidth: Int = 1280,
    val streamHeight: Int = 720,
    val cropX: Int = 0,
    val cropY: Int = 0,
    val activeWidth: Int = 1280,
    val activeHeight: Int = 720,
    val framingMode: VideoFramingMode = VideoFramingMode.ADAPTIVE
)

/**
 * Hardware-accelerated low-latency H.264 Annex-B decoder that renders [StreamHub] frames
 * straight to a [Surface] via Android's [MediaCodec] without network or WebCodecs hops.
 */
class HardwareH264Player(
    private val onConfigChanged: (PlayerStreamConfig) -> Unit,
    private val onStatusChanged: (message: String, aapConnected: Boolean) -> Unit,
    private val onFirstFrameRendered: (width: Int, height: Int) -> Unit,
    private val onFpsUpdated: (Int) -> Unit,
    private val onError: (String) -> Unit
) {
    companion object {
        private const val TAG = "HardwareH264Player"
        private const val SUBSCRIBER_ID = "local-native-player"
        private const val INPUT_TIMEOUT_US = 10_000L
        private const val FIRST_FRAME_OUTPUT_TIMEOUT_US = 15_000L
        private const val FIRST_FRAME_DRAIN_ATTEMPTS = 6
    }

    private val codecLock = Any()
    private var job: Job? = null
    private var playerScope: CoroutineScope? = null
    private var attachedHub: StreamHub? = null

    @Volatile private var codec: MediaCodec? = null
    @Volatile private var targetSurface: Surface? = null
    @Volatile private var streamConfig = PlayerStreamConfig()
    @Volatile private var spsWithStartCode: ByteArray? = null
    @Volatile private var ppsWithStartCode: ByteArray? = null
    @Volatile private var latestKeyframePacket: ByteArray? = null
    @Volatile private var configuredSignature: String? = null
    @Volatile private var waitingForKeyframe = true
    @Volatile private var hasRenderedFirstFrame = false

    private var frameCount = 0
    private var lastFpsWindowMs = 0L

    fun start(scope: CoroutineScope, streamHub: StreamHub) {
        stop()
        playerScope = scope
        attachedHub = streamHub
        hasRenderedFirstFrame = false
        waitingForKeyframe = true
        frameCount = 0
        lastFpsWindowMs = System.currentTimeMillis()

        val channel: Channel<ByteArray> = streamHub.subscribe(SUBSCRIBER_ID)
        job = scope.launch(Dispatchers.Default) {
            try {
                for (packet in channel) {
                    if (!isActive) break
                    if (packet.isEmpty()) continue
                    when (packet[0]) {
                        StreamHub.MSG_TYPE_CONFIG -> handleConfigPacket(packet)
                        StreamHub.MSG_TYPE_STATUS -> handleStatusPacket(packet)
                        StreamHub.MSG_TYPE_VIDEO -> handleVideoPacket(packet)
                    }
                }
            } catch (e: Exception) {
                if (isActive) {
                    Log.w(TAG, "Player loop ended: ${e.message}")
                    onError(e.message ?: "Hardware decoder error")
                }
            }
        }
    }

    fun setSurface(surface: Surface?) {
        var replayKeyframe: ByteArray? = null
        synchronized(codecLock) {
            if (targetSurface === surface) return
            releaseCodecLocked()
            targetSurface = surface
            waitingForKeyframe = true
            hasRenderedFirstFrame = false
            if (surface != null && surface.isValid) {
                replayKeyframe = latestKeyframePacket
            }
        }
        val pkt = replayKeyframe
        if (pkt != null) {
            playerScope?.launch(Dispatchers.Default) {
                handleVideoPacket(pkt)
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        playerScope = null
        attachedHub?.unsubscribe(SUBSCRIBER_ID)
        attachedHub = null
        synchronized(codecLock) {
            releaseCodecLocked()
            targetSurface = null
            spsWithStartCode = null
            ppsWithStartCode = null
            latestKeyframePacket = null
            waitingForKeyframe = true
            hasRenderedFirstFrame = false
        }
    }

    private fun handleConfigPacket(packet: ByteArray) {
        if (packet.size <= 1) return
        val jsonText = packet.copyOfRange(1, packet.size).toString(Charsets.UTF_8)
        val json = runCatching { JSONObject(jsonText) }.getOrNull() ?: return
        val baseW = json.optInt("width", 1280).coerceAtLeast(1)
        val baseH = json.optInt("height", 720).coerceAtLeast(1)
        val cropX = json.optInt("cropX", 0).coerceAtLeast(0)
        val cropY = json.optInt("cropY", 0).coerceAtLeast(0)
        val activeW = json.optInt("activeWidth", baseW).coerceAtLeast(1)
        val activeH = json.optInt("activeHeight", baseH).coerceAtLeast(1)
        val modeRaw = json.optString("framingMode", "")
        val mode = VideoFramingMode.entries.firstOrNull { it.name.equals(modeRaw, ignoreCase = true) }
            ?: streamConfig.framingMode

        val next = PlayerStreamConfig(
            streamWidth = baseW,
            streamHeight = baseH,
            cropX = cropX,
            cropY = cropY,
            activeWidth = activeW,
            activeHeight = activeH,
            framingMode = mode
        )
        streamConfig = next
        onConfigChanged(next)
    }

    private fun handleStatusPacket(packet: ByteArray) {
        if (packet.size <= 1) return
        val jsonText = packet.copyOfRange(1, packet.size).toString(Charsets.UTF_8)
        val json = runCatching { JSONObject(jsonText) }.getOrNull() ?: return
        val message = json.optString("message", "")
        val connected = json.optBoolean("aapConnected", false)
        if (message.isNotBlank()) {
            onStatusChanged(message, connected)
        }
    }

    private fun handleVideoPacket(packet: ByteArray) {
        if (packet.size <= 9) return
        val tsUs = ByteBuffer.wrap(packet, 1, 8).long
        val nalus = splitAnnexBNalus(packet, offset = 9)
        if (nalus.isEmpty()) return

        var hasIdr = false
        var configChanged = false
        val frameSlices = ArrayList<ByteArray>(nalus.size)

        for (nalu in nalus) {
            if (nalu.isEmpty()) continue
            val naluType = nalu[0].toInt() and 0x1F
            when (naluType) {
                7 -> {
                    val withSc = prependStartCode(nalu)
                    if (!withSc.contentEquals(spsWithStartCode)) {
                        spsWithStartCode = withSc
                        configChanged = true
                    }
                }
                8 -> {
                    val withSc = prependStartCode(nalu)
                    if (!withSc.contentEquals(ppsWithStartCode)) {
                        ppsWithStartCode = withSc
                        configChanged = true
                    }
                }
                5 -> {
                    hasIdr = true
                    frameSlices.add(nalu)
                }
                1, 6 -> frameSlices.add(nalu)
            }
        }

        if (hasIdr) {
            latestKeyframePacket = packet
        } else if (configChanged) {
            latestKeyframePacket = null
        }

        val sps = spsWithStartCode ?: return
        val pps = ppsWithStartCode ?: return

        synchronized(codecLock) {
            val surface = targetSurface ?: return
            if (!surface.isValid) return

            val cfg = streamConfig
            val signature = "${cfg.streamWidth}x${cfg.streamHeight}:${sps.contentHashCode()}:${pps.contentHashCode()}"
            if (codec == null || configChanged || configuredSignature != signature) {
                if (!configureCodecLocked(surface, cfg.streamWidth, cfg.streamHeight, sps, pps, signature)) {
                    return
                }
            }

            if (frameSlices.isEmpty()) return
            if (waitingForKeyframe && !hasIdr) return

            val activeCodec = codec ?: return
            val payload = if (hasIdr) {
                concatWithStartCodes(listOf(sps.copyOfRange(4, sps.size), pps.copyOfRange(4, pps.size)) + frameSlices)
            } else {
                concatWithStartCodes(frameSlices)
            }

            try {
                val inputIdx = activeCodec.dequeueInputBuffer(INPUT_TIMEOUT_US)
                if (inputIdx >= 0) {
                    val inputBuf = activeCodec.getInputBuffer(inputIdx)
                    if (inputBuf != null) {
                        inputBuf.clear()
                        if (payload.size > inputBuf.remaining()) {
                            Log.w(TAG, "Encoded frame (${payload.size} B) exceeds codec input buffer (${inputBuf.remaining()} B)")
                            activeCodec.queueInputBuffer(inputIdx, 0, 0, tsUs, 0)
                            waitingForKeyframe = true
                            return
                        }
                        inputBuf.put(payload)
                        val flags = if (hasIdr) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                        activeCodec.queueInputBuffer(inputIdx, 0, payload.size, tsUs, flags)
                        if (hasIdr) {
                            waitingForKeyframe = false
                        }
                    }
                } else {
                    drainOutputLocked(activeCodec, waitForFirstFrame = !hasRenderedFirstFrame)
                    if (!hasIdr) {
                        waitingForKeyframe = true
                    }
                    return
                }

                drainOutputLocked(activeCodec, waitForFirstFrame = !hasRenderedFirstFrame)
            } catch (e: IllegalStateException) {
                Log.w(TAG, "MediaCodec state error, resetting for next IDR: ${e.message}")
                releaseCodecLocked()
                waitingForKeyframe = true
            }
        }
    }

    private fun configureCodecLocked(
        surface: Surface,
        width: Int,
        height: Int,
        sps: ByteArray,
        pps: ByteArray,
        signature: String
    ): Boolean {
        releaseCodecLocked()
        return try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setByteBuffer("csd-0", ByteBuffer.wrap(sps))
                setByteBuffer("csd-1", ByteBuffer.wrap(pps))
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    runCatching { setInteger(MediaFormat.KEY_LOW_LATENCY, 1) }
                }
            }
            val decoder = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            decoder.configure(format, surface, null, 0)
            decoder.start()
            codec = decoder
            configuredSignature = signature
            waitingForKeyframe = true
            Log.i(TAG, "Configured hardware H.264 MediaCodec for ${width}x$height")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to configure hardware H.264 MediaCodec", e)
            releaseCodecLocked()
            onError(e.message ?: "Failed to initialize hardware H.264 decoder")
            false
        }
    }

    private fun drainOutputLocked(activeCodec: MediaCodec, waitForFirstFrame: Boolean) {
        val info = MediaCodec.BufferInfo()
        var waitAttempts = if (waitForFirstFrame && !hasRenderedFirstFrame) FIRST_FRAME_DRAIN_ATTEMPTS else 0
        while (true) {
            val timeoutUs = if (!hasRenderedFirstFrame && waitAttempts > 0) {
                FIRST_FRAME_OUTPUT_TIMEOUT_US
            } else {
                0L
            }
            val outIdx = activeCodec.dequeueOutputBuffer(info, timeoutUs)
            when {
                outIdx >= 0 -> {
                    activeCodec.releaseOutputBuffer(outIdx, true)
                    if (!hasRenderedFirstFrame) {
                        hasRenderedFirstFrame = true
                        val cfg = streamConfig
                        onFirstFrameRendered(cfg.activeWidth, cfg.activeHeight)
                    }
                    frameCount++
                    val now = System.currentTimeMillis()
                    val elapsed = now - lastFpsWindowMs
                    if (elapsed >= 1000L) {
                        val fps = ((frameCount * 1000L) / elapsed).toInt()
                        frameCount = 0
                        lastFpsWindowMs = now
                        onFpsUpdated(fps)
                    }
                }
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    Log.d(TAG, "Decoder output format: ${activeCodec.outputFormat}")
                }
                outIdx == MediaCodec.INFO_TRY_AGAIN_LATER && !hasRenderedFirstFrame && waitAttempts > 0 -> {
                    waitAttempts--
                }
                else -> break
            }
        }
    }

    private fun releaseCodecLocked() {
        val existing = codec
        codec = null
        configuredSignature = null
        if (existing != null) {
            runCatching { existing.stop() }
            runCatching { existing.release() }
        }
    }

    private fun splitAnnexBNalus(data: ByteArray, offset: Int): List<ByteArray> {
        val nalus = ArrayList<ByteArray>(4)
        var i = offset
        var naluStart = -1
        while (i < data.size) {
            val scLen = when {
                i + 3 < data.size && data[i] == 0.toByte() && data[i + 1] == 0.toByte() &&
                    data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte() -> 4
                i + 2 < data.size && data[i] == 0.toByte() && data[i + 1] == 0.toByte() &&
                    data[i + 2] == 1.toByte() -> 3
                else -> 0
            }
            if (scLen > 0) {
                if (naluStart >= 0 && i > naluStart) {
                    nalus.add(data.copyOfRange(naluStart, i))
                }
                naluStart = i + scLen
                i += scLen
            } else {
                i++
            }
        }
        if (naluStart >= 0 && naluStart < data.size) {
            nalus.add(data.copyOfRange(naluStart, data.size))
        }
        return nalus
    }

    private fun prependStartCode(nalu: ByteArray): ByteArray {
        val out = ByteArray(4 + nalu.size)
        out[3] = 1
        System.arraycopy(nalu, 0, out, 4, nalu.size)
        return out
    }

    private fun concatWithStartCodes(nalus: List<ByteArray>): ByteArray {
        val baos = ByteArrayOutputStream(nalus.sumOf { it.size + 4 })
        for (nalu in nalus) {
            baos.write(0)
            baos.write(0)
            baos.write(0)
            baos.write(1)
            baos.write(nalu)
        }
        return baos.toByteArray()
    }
}
