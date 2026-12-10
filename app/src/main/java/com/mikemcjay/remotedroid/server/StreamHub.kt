package com.mikemcjay.remotedroid.server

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
    val pointers: List<BrowserTouchPointer>
)

class StreamHub {

    companion object {
        const val MSG_TYPE_CONFIG: Byte = 0x01
        const val MSG_TYPE_VIDEO: Byte = 0x02
        const val MSG_TYPE_STATUS: Byte = 0x04
        const val MSG_TYPE_TOUCH: Byte = 0x10
        const val MSG_TYPE_PING: Byte = 0x12

        fun parseTouchPacket(
            bytes: ByteArray,
            targetWidth: Int,
            targetHeight: Int
        ): BrowserTouchEvent? {
            if (bytes.size < 4 || bytes[0] != MSG_TYPE_TOUCH) return null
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
                val xPx = ((xNorm / 65535.0) * (targetWidth - 1)).roundToInt().coerceIn(0, targetWidth - 1)
                val yPx = ((yNorm / 65535.0) * (targetHeight - 1)).roundToInt().coerceIn(0, targetHeight - 1)
                pointers.add(BrowserTouchPointer(pid, xPx, yPx))
            }
            return BrowserTouchEvent(
                action = action,
                actionIndex = actionIndex.coerceIn(0, pointers.lastIndex),
                pointers = pointers
            )
        }

        fun containsIdrOrConfigNalu(annexB: ByteArray): Boolean {
            var i = 0
            while (i + 3 < annexB.size) {
                val scLen = when {
                    i + 4 < annexB.size && annexB[i] == 0.toByte() && annexB[i + 1] == 0.toByte() &&
                        annexB[i + 2] == 0.toByte() && annexB[i + 3] == 1.toByte() -> 4
                    annexB[i] == 0.toByte() && annexB[i + 1] == 0.toByte() && annexB[i + 2] == 1.toByte() -> 3
                    else -> 0
                }
                if (scLen > 0) {
                    val naluType = annexB[i + scLen].toInt() and 0x1F
                    if (naluType == 5 || naluType == 7 || naluType == 8) {
                        return true
                    }
                    i += scLen + 1
                } else {
                    i++
                }
            }
            return false
        }

        fun containsCodecConfigNalu(annexB: ByteArray): Boolean {
            var i = 0
            while (i + 3 < annexB.size) {
                val scLen = when {
                    i + 4 < annexB.size && annexB[i] == 0.toByte() && annexB[i + 1] == 0.toByte() &&
                        annexB[i + 2] == 0.toByte() && annexB[i + 3] == 1.toByte() -> 4
                    annexB[i] == 0.toByte() && annexB[i + 1] == 0.toByte() && annexB[i + 2] == 1.toByte() -> 3
                    else -> 0
                }
                if (scLen > 0) {
                    val naluType = annexB[i + scLen].toInt() and 0x1F
                    if (naluType == 7 || naluType == 8) {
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

    private val subscribers = ConcurrentHashMap<String, Channel<ByteArray>>()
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

    private val frameCounter = AtomicLong(0L)

    fun subscribe(clientId: String): Channel<ByteArray> {
        val channel = Channel<ByteArray>(capacity = 32)
        subscribers[clientId] = channel
        _clientCount.value = subscribers.size
        cachedConfigPacket?.let { channel.trySend(it) }
        cachedStatusPacket?.let { channel.trySend(it) }
        cachedCodecConfigFrame?.let { channel.trySend(it) }
        return channel
    }

    fun unsubscribe(clientId: String) {
        subscribers.remove(clientId)?.close()
        _clientCount.value = subscribers.size
    }

    fun updateStreamConfig(width: Int, height: Int, fps: Int, mode: String) {
        val json = """{"width":$width,"height":$height,"fps":$fps,"codec":"h264","mode":"$mode"}"""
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

        if (containsCodecConfigNalu(annexB)) {
            cachedCodecConfigFrame = packet
        }

        val isImportant = containsIdrOrConfigNalu(annexB)
        if (subscribers.isNotEmpty()) {
            subscribers.values.forEach { ch ->
                if (isImportant) {
                    ch.trySend(packet)
                } else {
                    // Only send delta frames if queue is healthy
                    ch.trySend(packet)
                }
            }
            _framesSent.value = frameCounter.incrementAndGet()
        }
    }

    fun clearVideoCache() {
        cachedCodecConfigFrame = null
        frameCounter.set(0L)
        _framesSent.value = 0L
    }

    private fun broadcastControl(packet: ByteArray) {
        subscribers.values.forEach { it.trySend(packet) }
    }
}
