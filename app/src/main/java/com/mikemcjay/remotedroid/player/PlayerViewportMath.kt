package com.mikemcjay.remotedroid.player

import com.mikemcjay.remotedroid.data.VideoFramingMode
import com.mikemcjay.remotedroid.server.BrowserTouchPointer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class PlayerViewportTransform(
    val scaleX: Float,
    val scaleY: Float,
    val pivotX: Float,
    val pivotY: Float,
    val displayWidth: Float,
    val displayHeight: Float,
    val offsetX: Float,
    val offsetY: Float
)

/**
 * Pure viewport transform and touch coordinate mapping helpers for rendering an
 * active-cropped H.264 Android Auto feed inside an Android view.
 */
object PlayerViewportMath {

    fun computeTransform(
        viewWidth: Int,
        viewHeight: Int,
        streamWidth: Int,
        streamHeight: Int,
        activeWidth: Int,
        activeHeight: Int,
        framingMode: VideoFramingMode
    ): PlayerViewportTransform {
        val vw = viewWidth.coerceAtLeast(1).toFloat()
        val vh = viewHeight.coerceAtLeast(1).toFloat()
        val sw = streamWidth.coerceAtLeast(1).toFloat()
        val sh = streamHeight.coerceAtLeast(1).toFloat()
        val aw = activeWidth.coerceAtLeast(1).toFloat()
        val ah = activeHeight.coerceAtLeast(1).toFloat()

        val dispW: Float
        val dispH: Float
        when (framingMode) {
            VideoFramingMode.FIT -> {
                val scale = min(vw / aw, vh / ah)
                dispW = aw * scale
                dispH = ah * scale
            }
            VideoFramingMode.COVER -> {
                val scale = max(vw / aw, vh / ah)
                dispW = aw * scale
                dispH = ah * scale
            }
            VideoFramingMode.ADAPTIVE,
            VideoFramingMode.STRETCH -> {
                dispW = vw
                dispH = vh
            }
        }

        val offsetX = (vw - dispW) / 2f
        val offsetY = (vh - dispH) / 2f
        val scaleX = (dispW / vw) * (sw / aw)
        val scaleY = (dispH / vh) * (sh / ah)

        return PlayerViewportTransform(
            scaleX = scaleX,
            scaleY = scaleY,
            pivotX = vw / 2f,
            pivotY = vh / 2f,
            displayWidth = dispW,
            displayHeight = dispH,
            offsetX = offsetX,
            offsetY = offsetY
        )
    }

    fun mapTouchToActivePixel(
        touchX: Float,
        touchY: Float,
        transform: PlayerViewportTransform,
        activeWidth: Int,
        activeHeight: Int,
        pointerId: Int
    ): BrowserTouchPointer {
        val nx = ((touchX - transform.offsetX) / transform.displayWidth.coerceAtLeast(1f)).coerceIn(0f, 1f)
        val ny = ((touchY - transform.offsetY) / transform.displayHeight.coerceAtLeast(1f)).coerceIn(0f, 1f)
        val maxW = (activeWidth - 1).coerceAtLeast(0)
        val maxH = (activeHeight - 1).coerceAtLeast(0)
        return BrowserTouchPointer(
            pointerId = pointerId,
            xPx = (nx * maxW).roundToInt().coerceIn(0, maxW),
            yPx = (ny * maxH).roundToInt().coerceIn(0, maxH)
        )
    }
}
