package com.mikemcjay.remotedroid.aap

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

object AapProtocol {
    const val MAX_FRAME_PAYLOAD = 16384 // 0x4000

    // Logical Channels
    const val CH_CONTROL = 0
    const val CH_SENSOR = 1
    const val CH_VIDEO = 2
    const val CH_INPUT = 3
    const val CH_AUDIO_MEDIA = 4
    const val CH_AUDIO_GUIDANCE = 5
    const val CH_AUDIO_SYSTEM = 6
    const val CH_AUDIO_INPUT = 7

    // Frame Flags
    const val FLAG_FIRST = 0x01
    const val FLAG_LAST = 0x02
    const val FLAG_BULK = FLAG_FIRST or FLAG_LAST // 0x03
    const val FLAG_CONTROL = 0x04
    const val FLAG_ENCRYPTED = 0x08

    // Control Message IDs (Channel 0 or Control-flagged messages)
    const val MSG_VERSION_REQUEST = 0x0001
    const val MSG_VERSION_RESPONSE = 0x0002
    const val MSG_SSL_HANDSHAKE = 0x0003
    const val MSG_AUTH_COMPLETE = 0x0004
    const val MSG_SERVICE_DISCOVERY_REQUEST = 0x0005
    const val MSG_SERVICE_DISCOVERY_RESPONSE = 0x0006
    const val MSG_CHANNEL_OPEN_REQUEST = 0x0007
    const val MSG_CHANNEL_OPEN_RESPONSE = 0x0008
    const val MSG_PING_REQUEST = 0x000B
    const val MSG_PING_RESPONSE = 0x000C
    const val MSG_NAV_FOCUS_REQUEST = 0x000D
    const val MSG_NAV_FOCUS_RESPONSE = 0x000E
    const val MSG_BYEBYE_REQUEST = 0x000F
    const val MSG_BYEBYE_RESPONSE = 0x0010
    const val MSG_VOICE_SESSION_REQUEST = 0x0011
    const val MSG_AUDIO_FOCUS_REQUEST = 0x0012
    const val MSG_AUDIO_FOCUS_RESPONSE = 0x0013

    // AV / Video Channel Message IDs
    const val MSG_MEDIA_WITH_TIMESTAMP = 0x0000
    const val MSG_MEDIA_INDICATION = 0x0001
    const val MSG_AV_SETUP_REQUEST = 0x8000
    const val MSG_AV_START_INDICATION = 0x8001
    const val MSG_AV_STOP_INDICATION = 0x8002
    const val MSG_AV_SETUP_RESPONSE = 0x8003
    const val MSG_AV_MEDIA_ACK = 0x8004
    const val MSG_AV_INPUT_OPEN_REQUEST = 0x8005
    const val MSG_AV_INPUT_OPEN_RESPONSE = 0x8006
    const val MSG_VIDEO_FOCUS_REQUEST = 0x8007
    const val MSG_VIDEO_FOCUS_INDICATION = 0x8008

    // Input Channel Message IDs
    const val MSG_INPUT_EVENT_INDICATION = 0x8001
    const val MSG_BINDING_REQUEST = 0x8002
    const val MSG_BINDING_RESPONSE = 0x8003

    // Sensor Channel Message IDs
    const val MSG_SENSOR_START_REQUEST = 0x8001
    const val MSG_SENSOR_START_RESPONSE = 0x8002
    const val MSG_SENSOR_EVENT_INDICATION = 0x8003

    // Sensor Types (ServiceDiscoveryResponse / SensorStartRequest / SensorEventIndication)
    const val SENSOR_SPEED = 3
    const val SENSOR_PARKING_BRAKE = 7
    const val SENSOR_GEAR = 8
    const val SENSOR_NIGHT_MODE = 10
    const val SENSOR_DRIVING_STATUS = 13

    // DrivingStatusData bitmask flags
    const val DRIVING_STATUS_UNRESTRICTED = 0
    const val DRIVING_STATUS_NO_VIDEO = 1
    const val DRIVING_STATUS_NO_KEYBOARD_INPUT = 2

    // GearData values (AAP CarSensorEvent)
    const val GEAR_NEUTRAL = 0
    const val GEAR_DRIVE = 100
    const val GEAR_PARK = 101
    const val GEAR_REVERSE = 102

    data class Frame(
        val channelId: Int,
        val flags: Int,
        val payload: ByteArray,
        val totalMessageSize: Int? = null
    ) {
        val isFirst: Boolean get() = (flags and FLAG_FIRST) != 0
        val isLast: Boolean get() = (flags and FLAG_LAST) != 0
        val isEncrypted: Boolean get() = (flags and FLAG_ENCRYPTED) != 0
        val isControl: Boolean get() = (flags and FLAG_CONTROL) != 0
    }

    data class AssembledMessage(
        val channelId: Int,
        val flags: Int,
        val payload: ByteArray
    ) {
        val messageId: Int
            get() = if (payload.size >= 2) {
                ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF)
            } else {
                -1
            }

        val body: ByteArray
            get() = if (payload.size > 2) payload.copyOfRange(2, payload.size) else ByteArray(0)
    }

    private fun readExact(input: InputStream, dest: ByteArray, length: Int) {
        var offset = 0
        while (offset < length) {
            val read = input.read(dest, offset, length - offset)
            if (read < 0) throw EOFException("Unexpected end of AAP stream")
            offset += read
        }
    }

    fun readRawFrame(input: InputStream): Frame {
        val header = ByteArray(4)
        readExact(input, header, 4)

        val channelId = header[0].toInt() and 0xFF
        val flags = header[1].toInt() and 0xFF
        val length = ((header[2].toInt() and 0xFF) shl 8) or (header[3].toInt() and 0xFF)

        val isFirst = (flags and FLAG_FIRST) != 0
        val isLast = (flags and FLAG_LAST) != 0
        val totalSize: Int? = if (isFirst && !isLast) {
            val sizeBuf = ByteArray(4)
            readExact(input, sizeBuf, 4)
            ByteBuffer.wrap(sizeBuf).order(ByteOrder.BIG_ENDIAN).int
        } else {
            null
        }

        val payload = ByteArray(length)
        readExact(input, payload, length)
        return Frame(channelId, flags, payload, totalSize)
    }

    fun encodeFrame(
        channelId: Int,
        flags: Int,
        payloadChunk: ByteArray,
        totalMessageSize: Int? = null
    ): ByteArray {
        val hasTotal = (flags and FLAG_FIRST) != 0 && (flags and FLAG_LAST) == 0 && totalMessageSize != null
        val headerSize = if (hasTotal) 8 else 4
        val out = ByteArray(headerSize + payloadChunk.size)
        out[0] = channelId.toByte()
        out[1] = flags.toByte()
        out[2] = ((payloadChunk.size ushr 8) and 0xFF).toByte()
        out[3] = (payloadChunk.size and 0xFF).toByte()
        if (hasTotal) {
            ByteBuffer.wrap(out, 4, 4).order(ByteOrder.BIG_ENDIAN).putInt(totalMessageSize!!)
        }
        System.arraycopy(payloadChunk, 0, out, headerSize, payloadChunk.size)
        return out
    }

    fun prependMessageId(messageId: Int, body: ByteArray): ByteArray {
        val out = ByteArray(2 + body.size)
        out[0] = ((messageId ushr 8) and 0xFF).toByte()
        out[1] = (messageId and 0xFF).toByte()
        System.arraycopy(body, 0, out, 2, body.size)
        return out
    }

    class FrameAssembler {
        private val buffers = HashMap<Int, ByteArrayOutputStream>()

        fun accept(frame: Frame, tls: AapTlsTransport?): AssembledMessage? {
            val plainChunk = if (frame.isEncrypted && tls != null) {
                tls.decrypt(frame.payload)
            } else {
                frame.payload
            }

            if (frame.isFirst && frame.isLast) {
                buffers.remove(frame.channelId)
                return AssembledMessage(frame.channelId, frame.flags, plainChunk)
            }

            val stream = if (frame.isFirst) {
                ByteArrayOutputStream(frame.totalMessageSize ?: plainChunk.size).also {
                    buffers[frame.channelId] = it
                }
            } else {
                buffers[frame.channelId] ?: ByteArrayOutputStream().also {
                    buffers[frame.channelId] = it
                }
            }

            stream.write(plainChunk)

            if (frame.isLast) {
                buffers.remove(frame.channelId)
                return AssembledMessage(frame.channelId, frame.flags, stream.toByteArray())
            }
            return null
        }
    }

    fun writePacket(
        output: OutputStream,
        channelId: Int,
        baseFlags: Int,
        messageId: Int,
        body: ByteArray,
        tls: AapTlsTransport?
    ) {
        val fullPayload = prependMessageId(messageId, body)
        synchronized(output) {
            val wirePayload = if ((baseFlags and FLAG_ENCRYPTED) != 0 && tls != null) {
                tls.encrypt(fullPayload)
            } else {
                fullPayload
            }

            if (wirePayload.size <= MAX_FRAME_PAYLOAD) {
                val frameBytes = encodeFrame(
                    channelId = channelId,
                    flags = baseFlags or FLAG_BULK,
                    payloadChunk = wirePayload
                )
                output.write(frameBytes)
                output.flush()
                return
            }

            var offset = 0
            val total = wirePayload.size
            while (offset < total) {
                val end = minOf(offset + MAX_FRAME_PAYLOAD, total)
                val chunk = wirePayload.copyOfRange(offset, end)
                val isFirst = offset == 0
                val isLast = end == total
                var flags = baseFlags
                if (isFirst) flags = flags or FLAG_FIRST
                if (isLast) flags = flags or FLAG_LAST

                val frameBytes = encodeFrame(
                    channelId = channelId,
                    flags = flags,
                    payloadChunk = chunk,
                    totalMessageSize = if (isFirst && !isLast) total else null
                )
                output.write(frameBytes)
                offset = end
            }
            output.flush()
        }
    }
}
