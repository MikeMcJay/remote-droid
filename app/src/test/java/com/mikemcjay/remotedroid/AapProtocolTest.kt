package com.mikemcjay.remotedroid

import com.mikemcjay.remotedroid.aap.AapProtocol
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class AapProtocolTest {

    @Test
    fun singleFrameRoundTrip() {
        val out = ByteArrayOutputStream()
        val payload = byteArrayOf(10, 20, 30, 40)

        AapProtocol.writePacket(
            output = out,
            channelId = AapProtocol.CH_CONTROL,
            baseFlags = 0,
            messageId = AapProtocol.MSG_VERSION_REQUEST,
            body = payload,
            tls = null
        )

        val frame = AapProtocol.readRawFrame(ByteArrayInputStream(out.toByteArray()))
        assertEquals(AapProtocol.CH_CONTROL, frame.channelId)
        assertEquals(AapProtocol.FLAG_BULK, frame.flags)
        assertNull(frame.totalMessageSize)

        val assembler = AapProtocol.FrameAssembler()
        val assembled = assembler.accept(frame, null)
        assertNotNull(assembled)
        assertEquals(AapProtocol.MSG_VERSION_REQUEST, assembled!!.messageId)
        assertArrayEquals(payload, assembled.body)
    }

    @Test
    fun multiFrameFragmentationAndReassembly() {
        val largeBody = ByteArray(AapProtocol.MAX_FRAME_PAYLOAD * 2 + 123) { (it and 0xFF).toByte() }
        val out = ByteArrayOutputStream()

        AapProtocol.writePacket(
            output = out,
            channelId = AapProtocol.CH_VIDEO,
            baseFlags = 0,
            messageId = AapProtocol.MSG_MEDIA_INDICATION,
            body = largeBody,
            tls = null
        )

        val input = ByteArrayInputStream(out.toByteArray())
        val assembler = AapProtocol.FrameAssembler()
        var assembled: AapProtocol.AssembledMessage? = null
        var frameCount = 0
        while (input.available() > 0) {
            val frame = AapProtocol.readRawFrame(input)
            frameCount++
            assembled = assembler.accept(frame, null)
        }

        assertEquals(3, frameCount)
        assertNotNull(assembled)
        assertEquals(AapProtocol.MSG_MEDIA_INDICATION, assembled!!.messageId)
        assertArrayEquals(largeBody, assembled.body)
    }
}
