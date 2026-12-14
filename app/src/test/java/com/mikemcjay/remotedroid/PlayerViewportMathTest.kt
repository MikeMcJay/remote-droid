package com.mikemcjay.remotedroid

import com.mikemcjay.remotedroid.data.VideoFramingMode
import com.mikemcjay.remotedroid.player.PlayerViewportMath
import org.junit.Assert.assertEquals
import org.junit.Test

class PlayerViewportMathTest {

    @Test
    fun adaptiveTransformCancelsMarginsAndMapsEdgeTouches() {
        // Tablet display 2560x1600, stream 1280x720 with symmetric horizontal margins (active 1152x720)
        val tr = PlayerViewportMath.computeTransform(
            viewWidth = 2560,
            viewHeight = 1600,
            streamWidth = 1280,
            streamHeight = 720,
            activeWidth = 1152,
            activeHeight = 720,
            framingMode = VideoFramingMode.ADAPTIVE
        )
        assertEquals(1280f / 1152f, tr.scaleX, 0.001f)
        assertEquals(1f, tr.scaleY, 0.001f)
        assertEquals(0f, tr.offsetX, 0.001f)
        assertEquals(0f, tr.offsetY, 0.001f)

        val topLeft = PlayerViewportMath.mapTouchToActivePixel(0f, 0f, tr, 1152, 720, 0)
        assertEquals(0, topLeft.xPx)
        assertEquals(0, topLeft.yPx)

        val bottomRight = PlayerViewportMath.mapTouchToActivePixel(2560f, 1600f, tr, 1152, 720, 0)
        assertEquals(1151, bottomRight.xPx)
        assertEquals(719, bottomRight.yPx)

        val center = PlayerViewportMath.mapTouchToActivePixel(1280f, 800f, tr, 1152, 720, 1)
        assertEquals(576, center.xPx)
        assertEquals(360, center.yPx)
    }

    @Test
    fun fitTransformLetterboxesAndClampsBarTouches() {
        // 16:9 1280x720 inside tall 1080x2400 phone display -> height becomes 1080 * 9/16 = 607.5
        val tr = PlayerViewportMath.computeTransform(
            viewWidth = 1080,
            viewHeight = 2400,
            streamWidth = 1280,
            streamHeight = 720,
            activeWidth = 1280,
            activeHeight = 720,
            framingMode = VideoFramingMode.FIT
        )
        assertEquals(1080f, tr.displayWidth, 0.01f)
        assertEquals(607.5f, tr.displayHeight, 0.01f)
        assertEquals(0f, tr.offsetX, 0.01f)
        assertEquals((2400f - 607.5f) / 2f, tr.offsetY, 0.01f)

        // Touch in top black bar clamps cleanly to y=0
        val topBarTouch = PlayerViewportMath.mapTouchToActivePixel(540f, 100f, tr, 1280, 720, 0)
        assertEquals(640, topBarTouch.xPx)
        assertEquals(0, topBarTouch.yPx)
    }

    @Test
    fun portraitAdaptiveDragMapsProportionallyAcrossAxes() {
        val tr = PlayerViewportMath.computeTransform(
            viewWidth = 800,
            viewHeight = 1340,
            streamWidth = 1920,
            streamHeight = 1080,
            activeWidth = 644,
            activeHeight = 1080,
            framingMode = VideoFramingMode.ADAPTIVE
        )
        assertEquals(1920f / 644f, tr.scaleX, 0.001f)
        assertEquals(1f, tr.scaleY, 0.001f)

        val start = PlayerViewportMath.mapTouchToActivePixel(200f, 400f, tr, 644, 1080, 0)
        val end = PlayerViewportMath.mapTouchToActivePixel(600f, 900f, tr, 644, 1080, 0)
        assertEquals(161, start.xPx)
        assertEquals(322, start.yPx)
        assertEquals(482, end.xPx)
        assertEquals(725, end.yPx)
    }
}
