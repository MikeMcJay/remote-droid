package com.mikemcjay.remotedroid.server

import com.mikemcjay.remotedroid.data.VideoFramingMode
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class BrowserTouchPointer(
    val pointerId: Int,
    val xPx: Int,
    val yPx: Int
)

data class BrowserTouchEvent(
    val action: Int,
    val actionIndex: Int,
    val pointers: List<BrowserTouchPointer>,
    val timestampUs: Long = System.nanoTime() / 1000L
)

data class ViewportReport(
    val width: Int,
    val height: Int,
    val framingMode: VideoFramingMode? = null
)

/**
 * Active visible sub-rectangle inside the encoded video frame produced by Android Auto
 * (or [TestStreamGenerator]) when symmetric [marginWidth] / [marginHeight] padding is applied.
 */
data class VideoFramingGeometry(
    val streamWidth: Int,
    val streamHeight: Int,
    val marginWidth: Int = 0,
    val marginHeight: Int = 0,
    val cropX: Int = 0,
    val cropY: Int = 0,
    val activeWidth: Int = streamWidth,
    val activeHeight: Int = streamHeight
) {
    val hasMargins: Boolean
        get() = marginWidth > 0 || marginHeight > 0
}

class StreamHub {

    companion object {
        const val MSG_TYPE_CONFIG: Byte = 0x01
        const val MSG_TYPE_VIDEO: Byte = 0x02
        const val MSG_TYPE_STATUS: Byte = 0x04
        const val MSG_TYPE_TOUCH: Byte = 0x10
        const val MSG_TYPE_PING: Byte = 0x12

        private const val MIN_ACTIVE_WIDTH_FRACTION = 0.25
        private const val MIN_ACTIVE_HEIGHT_FRACTION = 0.30
        private const val MIN_ACTIVE_WIDTH_PX = 320
        private const val MIN_ACTIVE_HEIGHT_PX = 240
        private const val NEGLIGIBLE_MARGIN_PX = 8
        private const val SUBSCRIBER_QUEUE_CAPACITY = 24

        private val VIEWPORT_WIDTH_REGEX = Regex("\"width\"\\s*:\\s*(\\d+)")
        private val VIEWPORT_HEIGHT_REGEX = Regex("\"height\"\\s*:\\s*(\\d+)")
        private val VIEWPORT_MODE_REGEX = Regex("\"framingMode\"\\s*:\\s*\"([A-Za-z0-9_]+)\"")

        /**
         * Computes Android Auto symmetric margins so the active viewport inside [baseWidth]x[baseHeight]
         * matches the browser aspect ratio [viewportWidth]x[viewportHeight] when [framingMode] is
         * [VideoFramingMode.ADAPTIVE]. Margins are aligned to multiples of 4 px so half-offsets
         * ([cropX], [cropY]) remain even for clean YUV 4:2:0 cropping.
         */
        fun computeFramingGeometry(
            baseWidth: Int,
            baseHeight: Int,
            viewportWidth: Int,
            viewportHeight: Int,
            framingMode: VideoFramingMode
        ): VideoFramingGeometry {
            if (framingMode != VideoFramingMode.ADAPTIVE ||
                baseWidth <= 0 || baseHeight <= 0 ||
                viewportWidth <= 0 || viewportHeight <= 0
            ) {
                return VideoFramingGeometry(baseWidth, baseHeight)
            }

            val baseAspect = baseWidth.toDouble() / baseHeight.toDouble()
            val viewAspect = viewportWidth.toDouble() / viewportHeight.toDouble()

            return if (viewAspect < baseAspect) {
                val minActiveW = (baseWidth * MIN_ACTIVE_WIDTH_FRACTION)
                    .roundToInt()
                    .coerceAtLeast(MIN_ACTIVE_WIDTH_PX)
                    .coerceAtMost(baseWidth)
                val maxMarginW = ((baseWidth - minActiveW) / 4) * 4
                val targetActiveW = (baseHeight * viewAspect).roundToInt().coerceIn(minActiveW, baseWidth)
                val roundedMarginW = ((((baseWidth - targetActiveW) + 2) / 4) * 4).coerceIn(0, maxMarginW)
                val marginW = if (roundedMarginW <= NEGLIGIBLE_MARGIN_PX) 0 else roundedMarginW
                val activeW = baseWidth - marginW
                VideoFramingGeometry(
                    streamWidth = baseWidth,
                    streamHeight = baseHeight,
                    marginWidth = marginW,
                    marginHeight = 0,
                    cropX = marginW / 2,
                    cropY = 0,
                    activeWidth = activeW,
                    activeHeight = baseHeight
                )
            } else {
                val minActiveH = (baseHeight * MIN_ACTIVE_HEIGHT_FRACTION)
                    .roundToInt()
                    .coerceAtLeast(MIN_ACTIVE_HEIGHT_PX)
                    .coerceAtMost(baseHeight)
                val maxMarginH = ((baseHeight - minActiveH) / 4) * 4
                val targetActiveH = (baseWidth / viewAspect).roundToInt().coerceIn(minActiveH, baseHeight)
                val roundedMarginH = ((((baseHeight - targetActiveH) + 2) / 4) * 4).coerceIn(0, maxMarginH)
                val marginH = if (roundedMarginH <= NEGLIGIBLE_MARGIN_PX) 0 else roundedMarginH
                val activeH = baseHeight - marginH
                VideoFramingGeometry(
                    streamWidth = baseWidth,
                    streamHeight = baseHeight,
                    marginWidth = 0,
                    marginHeight = marginH,
                    cropX = 0,
                    cropY = marginH / 2,
                    activeWidth = baseWidth,
                    activeHeight = activeH
                )
            }
        }

        fun parseViewportMessage(text: String): ViewportReport? {
            if (!text.contains("\"viewport\"")) return null
            val w = VIEWPORT_WIDTH_REGEX.find(text)?.groupValues?.get(1)?.toIntOrNull() ?: return null
            val h = VIEWPORT_HEIGHT_REGEX.find(text)?.groupValues?.get(1)?.toIntOrNull() ?: return null
            if (w <= 0 || h <= 0) return null
            val modeRaw = VIEWPORT_MODE_REGEX.find(text)?.groupValues?.get(1)
            val mode = modeRaw?.let { raw ->
                VideoFramingMode.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
            }
            return ViewportReport(width = w, height = h, framingMode = mode)
        }

        fun parseTouchPacket(
            bytes: ByteArray,
            targetWidth: Int,
            targetHeight: Int
        ): BrowserTouchEvent? = parseTouchPacket(
            bytes = bytes,
            framing = VideoFramingGeometry(targetWidth, targetHeight)
        )

        fun parseTouchPacket(
            bytes: ByteArray,
            framing: VideoFramingGeometry
        ): BrowserTouchEvent? {
            if (bytes.size < 4 || bytes[0] != MSG_TYPE_TOUCH) return null
            if (framing.activeWidth <= 0 || framing.activeHeight <= 0) return null
            val action = bytes[1].toInt() and 0xFF
            val actionIndex = bytes[2].toInt() and 0xFF
            val pointerCount = bytes[3].toInt() and 0xFF
            if (pointerCount <= 0 || bytes.size < 4 + pointerCount * 5) return null

            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
            buf.position(4)
            val pointers = ArrayList<BrowserTouchPointer>(pointerCount)
            for (i in 0 until pointerCount) {
                val pid = buf.get().toInt() and 0xFF
                val xNorm = buf.short.toInt() and 0xFFFF
                val yNorm = buf.short.toInt() and 0xFFFF
                val xPx = ((xNorm / 65535.0) * (framing.activeWidth - 1))
                    .roundToInt()
                    .coerceIn(0, framing.activeWidth - 1)
                val yPx = ((yNorm / 65535.0) * (framing.activeHeight - 1))
                    .roundToInt()
                    .coerceIn(0, framing.activeHeight - 1)
                pointers.add(BrowserTouchPointer(pid, xPx, yPx))
            }
            return BrowserTouchEvent(
                action = action,
                actionIndex = actionIndex.coerceIn(0, pointers.lastIndex),
                pointers = pointers
            )
        }

        fun containsIdrOrConfigNalu(annexB: ByteArray, offset: Int = 0): Boolean =
            containsNaluType(annexB, offset, includeIdr = true)

        fun containsCodecConfigNalu(annexB: ByteArray, offset: Int = 0): Boolean =
            containsNaluType(annexB, offset, includeIdr = false)

        private fun containsNaluType(annexB: ByteArray, offset: Int, includeIdr: Boolean): Boolean {
            var i = offset.coerceAtLeast(0)
            while (i + 3 < annexB.size) {
                val scLen = when {
                    i + 4 < annexB.size && annexB[i] == 0.toByte() && annexB[i + 1] == 0.toByte() &&
                        annexB[i + 2] == 0.toByte() && annexB[i + 3] == 1.toByte() -> 4
                    annexB[i] == 0.toByte() && annexB[i + 1] == 0.toByte() && annexB[i + 2] == 1.toByte() -> 3
                    else -> 0
                }
                if (scLen > 0) {
                    val naluType = annexB[i + scLen].toInt() and 0x1F
                    if (naluType == 7 || naluType == 8 || (includeIdr && naluType == 5)) {
                        return true
                    }
                    i += scLen + 1
                } else {
                    i++
                }
            }
            return false
        }
    }

    private class SubscriberEntry(
        val channel: Channel<ByteArray> = Channel(capacity = SUBSCRIBER_QUEUE_CAPACITY),
        @Volatile var dropUntilKeyframe: Boolean = false
    )

    private val subscribers = ConcurrentHashMap<String, SubscriberEntry>()
    private val _clientCount = MutableStateFlow(0)
    val clientCount: StateFlow<Int> = _clientCount.asStateFlow()

    private val _framesSent = MutableStateFlow(0L)
    val framesSent: StateFlow<Long> = _framesSent.asStateFlow()

    @Volatile
    private var cachedConfigPacket: ByteArray? = null

    @Volatile
    private var cachedCodecConfigFrame: ByteArray? = null

    @Volatile
    private var cachedStatusPacket: ByteArray? = null

    @Volatile
    var activeFraming: VideoFramingGeometry = VideoFramingGeometry(1280, 720)
        private set

    @Volatile
    private var encodedFrameListener: ((ByteArray, Long, Boolean, Boolean) -> Unit)? = null

    @Volatile
    private var controlPacketListener: ((ByteArray) -> Unit)? = null

    private val frameCounter = AtomicLong(0L)

    fun setWebRtcListeners(
        onEncodedFrame: ((annexB: ByteArray, timestampUs: Long, isImportant: Boolean, isCodecConfig: Boolean) -> Unit)?,
        onControlPacket: ((ByteArray) -> Unit)?
    ) {
        encodedFrameListener = onEncodedFrame
        controlPacketListener = onControlPacket
        if (onControlPacket != null) {
            cachedConfigPacket?.let(onControlPacket)
            cachedStatusPacket?.let(onControlPacket)
        }
    }

    fun getCachedReconnectPackets(): List<ByteArray> = buildList {
        cachedConfigPacket?.let(::add)
        cachedStatusPacket?.let(::add)
        cachedCodecConfigFrame?.let(::add)
    }

    fun subscribe(clientId: String): Channel<ByteArray> {
        val entry = SubscriberEntry()
        subscribers[clientId] = entry
        _clientCount.value = subscribers.size
        cachedConfigPacket?.let { entry.channel.trySend(it) }
        cachedStatusPacket?.let { entry.channel.trySend(it) }
        cachedCodecConfigFrame?.let { entry.channel.trySend(it) }
        return entry.channel
    }

    fun unsubscribe(clientId: String) {
        subscribers.remove(clientId)?.channel?.close()
        _clientCount.value = subscribers.size
    }

    fun updateStreamConfig(
        width: Int,
        height: Int,
        fps: Int,
        mode: String,
        framing: VideoFramingGeometry = VideoFramingGeometry(width, height),
        framingMode: VideoFramingMode = VideoFramingMode.ADAPTIVE
    ) {
        activeFraming = framing
        val json = buildString {
            append('{')
            append("\"width\":").append(width).append(',')
            append("\"height\":").append(height).append(',')
            append("\"marginWidth\":").append(framing.marginWidth).append(',')
            append("\"marginHeight\":").append(framing.marginHeight).append(',')
            append("\"cropX\":").append(framing.cropX).append(',')
            append("\"cropY\":").append(framing.cropY).append(',')
            append("\"activeWidth\":").append(framing.activeWidth).append(',')
            append("\"activeHeight\":").append(framing.activeHeight).append(',')
            append("\"fps\":").append(fps).append(',')
            append("\"codec\":\"h264\",")
            append("\"mode\":\"").append(mode).append("\",")
            append("\"framingMode\":\"").append(framingMode.name).append('"')
            append('}')
        }
        val payload = json.toByteArray(Charsets.UTF_8)
        val packet = ByteArray(1 + payload.size)
        packet[0] = MSG_TYPE_CONFIG
        System.arraycopy(payload, 0, packet, 1, payload.size)
        cachedConfigPacket = packet
        broadcastControl(packet)
    }

    fun updateStatus(message: String, aapConnected: Boolean) {
        val escaped = message.replace("\\", "\\\\").replace("\"", "\\\"")
        val json = """{"aapConnected":$aapConnected,"message":"$escaped"}"""
        val payload = json.toByteArray(Charsets.UTF_8)
        val packet = ByteArray(1 + payload.size)
        packet[0] = MSG_TYPE_STATUS
        System.arraycopy(payload, 0, packet, 1, payload.size)
        cachedStatusPacket = packet
        broadcastControl(packet)
    }

    fun broadcastVideoFrame(annexB: ByteArray, timestampUs: Long) {
        if (annexB.isEmpty()) return

        val packet = ByteArray(9 + annexB.size)
        packet[0] = MSG_TYPE_VIDEO
        ByteBuffer.wrap(packet, 1, 8).order(ByteOrder.BIG_ENDIAN).putLong(timestampUs)
        System.arraycopy(annexB, 0, packet, 9, annexB.size)

        val hasCodecConfig = containsCodecConfigNalu(annexB)
        if (hasCodecConfig) {
            cachedCodecConfigFrame = packet
        }

        val isImportant = containsIdrOrConfigNalu(annexB)
        encodedFrameListener?.invoke(annexB, timestampUs, isImportant, hasCodecConfig)

        if (subscribers.isNotEmpty()) {
            subscribers.values.forEach { entry ->
                sendWithRealTimeBackpressure(entry, packet, isImportant, hasCodecConfig)
            }
            _framesSent.value = frameCounter.incrementAndGet()
        }
    }

    private fun sendWithRealTimeBackpressure(
        entry: SubscriberEntry,
        packet: ByteArray,
        isImportant: Boolean,
        isCodecConfig: Boolean
    ) {
        if (isImportant || isCodecConfig) {
            entry.dropUntilKeyframe = false
            if (entry.channel.trySend(packet).isSuccess) return
            // Flush stale buffered delta frames so keyframes/configs are never dropped.
            repeat(SUBSCRIBER_QUEUE_CAPACITY) {
                if (entry.channel.tryReceive().isFailure) return@repeat
            }
            entry.channel.trySend(packet)
            return
        }

        if (entry.dropUntilKeyframe) return
        if (entry.channel.trySend(packet).isFailure) {
            entry.dropUntilKeyframe = true
        }
    }

    fun clearVideoCache() {
        cachedCodecConfigFrame = null
        frameCounter.set(0L)
        _framesSent.value = 0L
    }

    private fun broadcastControl(packet: ByteArray) {
        subscribers.values.forEach { it.channel.trySend(packet) }
        controlPacketListener?.invoke(packet)
    }
}
