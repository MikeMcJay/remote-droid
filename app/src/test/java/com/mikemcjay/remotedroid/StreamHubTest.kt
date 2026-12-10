package com.mikemcjay.remotedroid

import com.mikemcjay.remotedroid.server.StreamHub
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class StreamHubTest {

    @Test
    fun parseTouchPacketMapsNormalizedCoordinates() {
        // 2 pointers: (0, 65535) and (32768, 32768)
        val buf = ByteBuffer.allocate(4 + 2 * 5).order(ByteOrder.BIG_ENDIAN)
        buf.put(StreamHub.MSG_TYPE_TOUCH)
        buf.put(5.toByte()) // POINTER_DOWN
        buf.put(1.toByte()) // actionIndex = 1
        buf.put(2.toByte()) // pointerCount = 2

        buf.put(0.toByte())
        buf.putShort(0)
        buf.putShort(65535.toShort())

        buf.put(1.toByte())
        buf.putShort(32768.toShort())
        buf.putShort(32768.toShort())

        val parsed = StreamHub.parseTouchPacket(buf.array(), 1280, 720)
        assertNotNull(parsed)
        assertEquals(5, parsed!!.action)
        assertEquals(1, parsed.actionIndex)
        assertEquals(2, parsed.pointers.size)

        assertEquals(0, parsed.pointers[0].pointerId)
        assertEquals(0, parsed.pointers[0].xPx)
        assertEquals(719, parsed.pointers[0].yPx)

        assertEquals(1, parsed.pointers[1].pointerId)
        assertEquals(640, parsed.pointers[1].xPx)
        assertEquals(360, parsed.pointers[1].yPx)
    }

    @Test
    fun detectsSpsPpsAndIdrNalus() {
        val spsPps = byteArrayOf(
            0, 0, 0, 1, 0x67, 0x42, 0xE0.toByte(), 0x1F,
            0, 0, 0, 1, 0x68, 0xCE.toByte(), 0x3C, 0x80.toByte()
        )
        assertTrue(StreamHub.containsCodecConfigNalu(spsPps))
        assertTrue(StreamHub.containsIdrOrConfigNalu(spsPps))

        val idr = byteArrayOf(0, 0, 1, 0x65, 0x88.toByte(), 0x84.toByte())
        assertFalse(StreamHub.containsCodecConfigNalu(idr))
        assertTrue(StreamHub.containsIdrOrConfigNalu(idr))

        val delta = byteArrayOf(0, 0, 0, 1, 0x41, 0x9A.toByte(), 0x22)
        assertFalse(StreamHub.containsCodecConfigNalu(delta))
        assertFalse(StreamHub.containsIdrOrConfigNalu(delta))
    }
}
