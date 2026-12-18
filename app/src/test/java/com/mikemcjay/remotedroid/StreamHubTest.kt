package com.mikemcjay.remotedroid

import com.mikemcjay.remotedroid.data.VideoFramingMode
import com.mikemcjay.remotedroid.server.BrowserTouchEvent
import com.mikemcjay.remotedroid.server.BrowserTouchPointer
import com.mikemcjay.remotedroid.server.StreamHub
import com.mikemcjay.remotedroid.server.VideoFramingGeometry
import com.mikemcjay.remotedroid.server.WebRtcManager
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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

    @Test
    fun computeFramingGeometryAdaptsNarrowAndWideViewportsWithEvenOffsets() {
        // Portrait-ish shrunk browser panel (~3:4) on 1280x720 base
        val narrow = StreamHub.computeFramingGeometry(
            baseWidth = 1280,
            baseHeight = 720,
            viewportWidth = 600,
            viewportHeight = 800,
            framingMode = VideoFramingMode.ADAPTIVE
        )
        assertEquals(1280, narrow.streamWidth)
        assertEquals(720, narrow.streamHeight)
        assertEquals(0, narrow.marginHeight)
        assertEquals(720, narrow.activeHeight)
        assertTrue(narrow.marginWidth > 0)
        assertEquals(0, narrow.marginWidth % 4)
        assertEquals(narrow.marginWidth / 2, narrow.cropX)
        assertEquals(1280 - narrow.marginWidth, narrow.activeWidth)
        assertEquals(540, narrow.activeWidth) // round(720 * 0.75) = 540 -> margin 740

        // Ultra-wide panel (~3.55:1) on 1280x720 base
        val wide = StreamHub.computeFramingGeometry(
            baseWidth = 1280,
            baseHeight = 720,
            viewportWidth = 1920,
            viewportHeight = 540,
            framingMode = VideoFramingMode.ADAPTIVE
        )
        assertEquals(0, wide.marginWidth)
        assertEquals(1280, wide.activeWidth)
        assertTrue(wide.marginHeight > 0)
        assertEquals(0, wide.marginHeight % 4)
        assertEquals(wide.marginHeight / 2, wide.cropY)
        assertEquals(720 - wide.marginHeight, wide.activeHeight)

        // Exact 16:9 or non-adaptive framing modes keep zero margins
        val exact = StreamHub.computeFramingGeometry(1280, 720, 1920, 1080, VideoFramingMode.ADAPTIVE)
        assertFalse(exact.hasMargins)

        val cover = StreamHub.computeFramingGeometry(1280, 720, 600, 800, VideoFramingMode.COVER)
        assertFalse(cover.hasMargins)
    }

    @Test
    fun parseTouchPacketMapsActiveAreaCoordinatesWithoutMarginOffset() {
        val framing = VideoFramingGeometry(
            streamWidth = 1280,
            streamHeight = 720,
            marginWidth = 560,
            marginHeight = 0,
            cropX = 280,
            cropY = 0,
            activeWidth = 720,
            activeHeight = 720
        )

        val buf = ByteBuffer.allocate(4 + 2 * 5).order(ByteOrder.BIG_ENDIAN)
        buf.put(StreamHub.MSG_TYPE_TOUCH)
        buf.put(0.toByte())
        buf.put(0.toByte())
        buf.put(2.toByte())

        // Pointer 0: top-left (0, 0) -> (0, 0) in CarDisplay space
        buf.put(0.toByte())
        buf.putShort(0)
        buf.putShort(0)

        // Pointer 1: bottom-right (65535, 65535) -> (719, 719) in CarDisplay space
        buf.put(1.toByte())
        buf.putShort(65535.toShort())
        buf.putShort(65535.toShort())

        val parsed = StreamHub.parseTouchPacket(buf.array(), framing)
        assertNotNull(parsed)
        assertEquals(0, parsed!!.pointers[0].xPx)
        assertEquals(0, parsed.pointers[0].yPx)
        assertEquals(719, parsed.pointers[1].xPx)
        assertEquals(719, parsed.pointers[1].yPx)
    }

    @Test
    fun parseViewportMessageExtractsDimensionsAndOptionalFramingMode() {
        val parsed = StreamHub.parseViewportMessage(
            """{"type":"viewport","width":640,"height":820,"dpr":1,"framingMode":"COVER"}"""
        )
        assertNotNull(parsed)
        assertEquals(640, parsed!!.width)
        assertEquals(820, parsed.height)
        assertEquals(VideoFramingMode.COVER, parsed.framingMode)

        val noMode = StreamHub.parseViewportMessage("""{"type":"viewport","width":1280,"height":720}""")
        assertNotNull(noMode)
        assertNull(noMode!!.framingMode)

        assertNull(StreamHub.parseViewportMessage("""{"type":"other","width":100,"height":100}"""))
    }

    @Test
    fun extractsSpsAndPpsPrefixWithFourByteStartCodes() {
        val mixed = byteArrayOf(
            0, 0, 1, 0x67, 0x42, 0xE0.toByte(), 0x1F,
            0, 0, 0, 1, 0x68, 0xCE.toByte(),
            0, 0, 0, 1, 0x65, 0x88.toByte(), 0x01
        )
        val extracted = WebRtcManager.extractSpsPpsPrefix(mixed)
        assertNotNull(extracted)
        assertArrayEquals(
            byteArrayOf(
                0, 0, 0, 1, 0x67, 0x42, 0xE0.toByte(), 0x1F,
                0, 0, 0, 1, 0x68, 0xCE.toByte()
            ),
            extracted
        )

        val deltaOnly = byteArrayOf(0, 0, 0, 1, 0x41, 0x9A.toByte(), 0x22)
        assertNull(WebRtcManager.extractSpsPpsPrefix(deltaOnly))
    }

    @Test
    fun returnsCachedReconnectPacketsInExpectedOrder() {
        val hub = StreamHub()
        hub.updateStreamConfig(1280, 720, 60, "test")
        hub.updateStatus("Streaming", aapConnected = true)
        hub.broadcastVideoFrame(byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0, 0, 0, 1, 0x65, 0x88.toByte()), 1000L)

        val packets = hub.getCachedReconnectPackets()
        assertEquals(3, packets.size)
        assertEquals(StreamHub.MSG_TYPE_CONFIG, packets[0][0])
        assertEquals(StreamHub.MSG_TYPE_STATUS, packets[1][0])
        assertEquals(StreamHub.MSG_TYPE_VIDEO, packets[2][0])
    }

    @Test
    fun detectsVideoSliceNalusVsCodecConfigOnly() {
        val configOnly = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0, 0, 0, 1, 0x68, 0xCE.toByte())
        val idr = byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte())
        val delta = byteArrayOf(0, 0, 1, 0x41, 0x9A.toByte())

        assertFalse(WebRtcManager.containsVideoSliceNalu(configOnly))
        assertTrue(WebRtcManager.containsVideoSliceNalu(idr))
        assertTrue(WebRtcManager.containsVideoSliceNalu(delta))
    }

    @Test
    fun inspectsNalusWithOffsetAndFlushesStaleFramesForKeyframe() {
        val hub = StreamHub()
        val ch = hub.subscribe("slow-viewer")

        // Fill subscriber capacity (24) with delta frames
        val delta = byteArrayOf(0, 0, 0, 1, 0x41, 0x9A.toByte())
        repeat(30) { idx ->
            hub.broadcastVideoFrame(delta, 1000L + idx)
        }

        // Next IDR keyframe should flush stale backlog rather than being dropped
        val idr = byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte(), 0x84.toByte())
        hub.broadcastVideoFrame(idr, 9999L)

        var sawIdr = false
        while (true) {
            val pkt = ch.tryReceive().getOrNull() ?: break
            if (StreamHub.containsIdrOrConfigNalu(pkt, offset = 9)) {
                sawIdr = true
                assertFalse(StreamHub.containsCodecConfigNalu(pkt, offset = 9))
            }
        }
        assertTrue(sawIdr)
    }

    @Test
    fun roundTripsTouchPacketWithActiveFraming() {
        val framing = VideoFramingGeometry(
            streamWidth = 1280,
            streamHeight = 720,
            marginWidth = 560,
            marginHeight = 0,
            cropX = 280,
            cropY = 0,
            activeWidth = 720,
            activeHeight = 720
        )
        val touch = BrowserTouchEvent(
            action = 5,
            actionIndex = 1,
            pointers = listOf(
                BrowserTouchPointer(pointerId = 0, xPx = 0, yPx = 719),
                BrowserTouchPointer(pointerId = 2, xPx = 360, yPx = 180)
            )
        )

        val encoded = StreamHub.encodeTouchPacket(touch, framing)
        assertNotNull(encoded)

        val decoded = StreamHub.parseTouchPacket(encoded!!, framing)
        assertNotNull(decoded)
        assertEquals(5, decoded!!.action)
        assertEquals(1, decoded.actionIndex)
        assertEquals(2, decoded.pointers.size)
        assertEquals(0, decoded.pointers[0].pointerId)
        assertEquals(0, decoded.pointers[0].xPx)
        assertEquals(719, decoded.pointers[0].yPx)
        assertEquals(2, decoded.pointers[1].pointerId)
        assertEquals(360, decoded.pointers[1].xPx)
        assertEquals(180, decoded.pointers[1].yPx)
    }

    @Test
    fun encodesAndBroadcastsAudioPacketsOnlyToAudioSubscribers() {
        val hub = StreamHub()
        val videoSub = hub.subscribe("video-only")
        val pcm = byteArrayOf(10, 20, 30, 40)

        assertFalse(hub.hasAudioSubscribers())
        hub.broadcastAudioFrame(channelId = 4, sampleRate = 16000, channels = 1, pcmData = pcm)
        assertNull(videoSub.tryReceive().getOrNull())

        val audioSub = hub.subscribeAudio("receiver-1")
        assertTrue(hub.hasAudioSubscribers())
        hub.broadcastAudioFrame(channelId = 6, sampleRate = 48000, channels = 2, pcmData = pcm)

        val pkt = audioSub.tryReceive().getOrNull()
        assertNotNull(pkt)
        val header = StreamHub.parseAudioPacketHeader(pkt!!)
        assertNotNull(header)
        assertEquals(6, header!!.channelId)
        assertEquals(48000, header.sampleRate)
        assertEquals(2, header.channels)
        assertEquals(4, header.pcmLength)
        assertArrayEquals(pcm, pkt.copyOfRange(header.pcmOffset, header.pcmOffset + header.pcmLength))
        assertNull(videoSub.tryReceive().getOrNull())

        hub.unsubscribeAudio("receiver-1")
        assertFalse(hub.hasAudioSubscribers())
    }

    @Test
    fun injectRemotePacketUpdatesFramingAndFeedsVideoSubscribers() {
        val hub = StreamHub()
        val sub = hub.subscribe("native-player")

        val configJson = """{"width":1280,"height":720,"marginWidth":480,"marginHeight":0,"cropX":240,"cropY":0,"activeWidth":800,"activeHeight":720}"""
        val configPkt = byteArrayOf(StreamHub.MSG_TYPE_CONFIG) + configJson.toByteArray(Charsets.UTF_8)
        hub.injectRemotePacket(configPkt)

        assertEquals(800, hub.activeFraming.activeWidth)
        assertEquals(720, hub.activeFraming.activeHeight)
        assertEquals(240, hub.activeFraming.cropX)

        val spsIdr = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0, 0, 0, 1, 0x65, 0x88.toByte())
        val videoPkt = ByteArray(9 + spsIdr.size).apply {
            this[0] = StreamHub.MSG_TYPE_VIDEO
            System.arraycopy(spsIdr, 0, this, 9, spsIdr.size)
        }
        hub.injectRemotePacket(videoPkt)

        assertEquals(StreamHub.MSG_TYPE_CONFIG, sub.tryReceive().getOrNull()!![0])
        assertEquals(StreamHub.MSG_TYPE_VIDEO, sub.tryReceive().getOrNull()!![0])
        assertEquals(2, hub.getCachedReconnectPackets().size)
    }

    @Test
    fun cachesSeparateCodecConfigAndIdrKeyframeForLateSubscribers() {
        val hub = StreamHub()
        val spsPps = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0, 0, 0, 1, 0x68, 0xCE.toByte())
        val idr = byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte(), 0x84.toByte())
        val pFrame = byteArrayOf(0, 0, 0, 1, 0x41, 0x9A.toByte(), 0x22)

        hub.broadcastVideoFrame(spsPps, 1000L)
        hub.broadcastVideoFrame(idr, 2000L)
        hub.broadcastVideoFrame(pFrame, 3000L)

        val packets = hub.getCachedReconnectPackets()
        assertEquals(2, packets.size)
        assertTrue(StreamHub.containsCodecConfigNalu(packets[0], offset = 9))
        assertTrue(StreamHub.containsIdrNalu(packets[1], offset = 9))

        val lateSub = hub.subscribe("late-player")
        val first = lateSub.tryReceive().getOrNull()!!
        val second = lateSub.tryReceive().getOrNull()!!
        assertTrue(StreamHub.containsCodecConfigNalu(first, offset = 9))
        assertTrue(StreamHub.containsIdrNalu(second, offset = 9))
        assertNull(lateSub.tryReceive().getOrNull())
    }
}
