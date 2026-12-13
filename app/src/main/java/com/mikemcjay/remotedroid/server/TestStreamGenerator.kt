package com.mikemcjay.remotedroid.server

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.util.Log
import android.view.Surface
import com.mikemcjay.remotedroid.data.StreamConfig
import com.mikemcjay.remotedroid.data.VideoFramingMode
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Generates a live hardware/software-encoded H.264 Annex-B test stream via MediaCodec
 * so users can verify the HTTPS + WebSocket + WebCodecs + Touch pipeline in Chrome/Tesla
 * independently of Android Auto's Head Unit Server.
 */
class TestStreamGenerator(
    private val streamHub: StreamHub
) {
    companion object {
        private const val TAG = "TestStreamGenerator"
    }

    private var job: Job? = null

    @Volatile
    private var lastTapX: Float = -1f

    @Volatile
    private var lastTapY: Float = -1f

    @Volatile
    private var lastTapTimeMs: Long = 0L

    @Volatile
    private var activeConfig: StreamConfig = StreamConfig()

    @Volatile
    private var activeFraming: VideoFramingGeometry = VideoFramingGeometry(1280, 720)

    fun onTouch(event: BrowserTouchEvent) {
        val first = event.pointers.firstOrNull() ?: return
        lastTapX = first.xPx.toFloat()
        lastTapY = first.yPx.toFloat()
        lastTapTimeMs = System.currentTimeMillis()
    }

    fun updateFraming(geometry: VideoFramingGeometry, mode: VideoFramingMode) {
        activeFraming = geometry
        val cfg = activeConfig
        streamHub.updateStreamConfig(
            cfg.resolution.width,
            cfg.resolution.height,
            cfg.fps.fps,
            "test",
            geometry,
            mode
        )
    }

    fun start(
        scope: CoroutineScope,
        config: StreamConfig,
        initialFraming: VideoFramingGeometry = VideoFramingGeometry(config.resolution.width, config.resolution.height),
        framingMode: VideoFramingMode = config.framingMode
    ) {
        stop()
        activeConfig = config
        activeFraming = initialFraming
        val width = config.resolution.width
        val height = config.resolution.height
        val fps = config.fps.fps

        streamHub.updateStreamConfig(width, height, fps, "test", initialFraming, framingMode)
        streamHub.updateStatus("Test H.264 stream active (${initialFraming.activeWidth}x${initialFraming.activeHeight} @ ${fps}fps)", false)

        job = scope.launch(Dispatchers.Default) {
            var codec: MediaCodec? = null
            var inputSurface: Surface? = null
            try {
                val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, if (width >= 1920) 6_000_000 else 3_000_000)
                    setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                }

                codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                inputSurface = codec.createInputSurface()
                codec.start()

                val bufferInfo = MediaCodec.BufferInfo()
                val frameIntervalMs = (1000L / fps).coerceAtLeast(16L)
                var frameIndex = 0L
                val startNs = System.nanoTime()
                val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

                val bgPaint = Paint().apply { color = Color.rgb(12, 18, 30) }
                val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(24, 34, 54) }
                val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(59, 130, 246) }
                val greenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(34, 197, 94) }
                val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.WHITE
                    textSize = height * 0.055f
                }
                val subTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.rgb(148, 163, 184)
                    textSize = height * 0.032f
                }
                val tapPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.argb(180, 59, 130, 246)
                    style = Paint.Style.STROKE
                    strokeWidth = 6f
                }

                while (isActive) {
                    val canvas: Canvas = inputSurface.lockCanvas(null)
                    try {
                        val framing = activeFraming
                        canvas.drawColor(Color.BLACK)
                        canvas.save()
                        canvas.clipRect(
                            framing.cropX,
                            framing.cropY,
                            framing.cropX + framing.activeWidth,
                            framing.cropY + framing.activeHeight
                        )
                        canvas.translate(framing.cropX.toFloat(), framing.cropY.toFloat())
                        drawTestFrame(
                            canvas = canvas,
                            width = framing.activeWidth,
                            height = framing.activeHeight,
                            cropX = framing.cropX,
                            cropY = framing.cropY,
                            fps = fps,
                            frameIndex = frameIndex,
                            timeStr = timeFormat.format(Date()),
                            bgPaint = bgPaint,
                            cardPaint = cardPaint,
                            accentPaint = accentPaint,
                            greenPaint = greenPaint,
                            textPaint = textPaint,
                            subTextPaint = subTextPaint,
                            tapPaint = tapPaint
                        )
                        canvas.restore()
                    } finally {
                        inputSurface.unlockCanvasAndPost(canvas)
                    }

                    drainEncoder(codec, bufferInfo, startNs)
                    frameIndex++
                    delay(frameIntervalMs)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Test stream generator error", e)
            } finally {
                try { codec?.stop() } catch (_: Exception) {}
                try { codec?.release() } catch (_: Exception) {}
                try { inputSurface?.release() } catch (_: Exception) {}
            }
        }
    }

    private fun drawTestFrame(
        canvas: Canvas,
        width: Int,
        height: Int,
        cropX: Int,
        cropY: Int,
        fps: Int,
        frameIndex: Long,
        timeStr: String,
        bgPaint: Paint,
        cardPaint: Paint,
        accentPaint: Paint,
        greenPaint: Paint,
        textPaint: Paint,
        subTextPaint: Paint,
        tapPaint: Paint
    ) {
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)

        // Left AA-style sidebar
        val sidebarW = (width * 0.12f).coerceIn(48f, 128f)
        canvas.drawRect(0f, 0f, sidebarW, height.toFloat(), cardPaint)
        canvas.drawCircle(sidebarW / 2f, height * 0.16f, sidebarW * 0.24f, accentPaint)
        canvas.drawCircle(sidebarW / 2f, height * 0.36f, sidebarW * 0.18f, greenPaint)

        // Main card
        val pad = (minOf(width, height) * 0.04f).coerceAtLeast(12f)
        canvas.drawRoundRect(
            sidebarW + pad,
            pad,
            width - pad,
            height - pad,
            24f,
            24f,
            cardPaint
        )

        val minDim = minOf(width, height)
        textPaint.textSize = (minDim * 0.055f).coerceIn(18f, 40f)
        subTextPaint.textSize = (minDim * 0.034f).coerceIn(13f, 24f)

        val textX = sidebarW + pad * 2f
        canvas.drawText("RemoteDroid — WebCodecs H.264", textX, height * 0.22f, textPaint)
        canvas.drawText("Active: ${width}x$height @ $fps FPS", textX, height * 0.33f, subTextPaint)
        canvas.drawText("Time: $timeStr   |   Frame #$frameIndex", textX, height * 0.43f, subTextPaint)
        canvas.drawText("Tap anywhere to verify touch alignment.", textX, height * 0.55f, subTextPaint)

        // Moving progress bar to prove real-time motion
        val barLeft = textX
        val barRight = (width - pad * 2f).coerceAtLeast(barLeft + 40f)
        val barW = barRight - barLeft
        val progress = ((frameIndex % 120) / 120f)
        val dotX = barLeft + barW * progress
        canvas.drawLine(barLeft, height * 0.72f, barRight, height * 0.72f, subTextPaint)
        canvas.drawCircle(dotX, height * 0.72f, 14f, accentPaint)

        // Draw recent touch feedback ring mapped into active cropped coordinates
        val elapsedTap = System.currentTimeMillis() - lastTapTimeMs
        if (lastTapX >= 0f && elapsedTap in 0..1500) {
            val localX = lastTapX - cropX
            val localY = lastTapY - cropY
            val radius = 24f + (elapsedTap / 1500f) * 60f
            tapPaint.alpha = ((1f - elapsedTap / 1500f) * 255).toInt().coerceIn(0, 255)
            canvas.drawCircle(localX, localY, radius, tapPaint)
            canvas.drawText(
                "Tap: (${lastTapX.toInt()}, ${lastTapY.toInt()}) -> local (${localX.toInt()}, ${localY.toInt()})",
                textX,
                height * 0.85f,
                greenPaint.apply { textSize = subTextPaint.textSize }
            )
        }
    }

    private fun drainEncoder(codec: MediaCodec, bufferInfo: MediaCodec.BufferInfo, startNs: Long) {
        while (true) {
            val idx = codec.dequeueOutputBuffer(bufferInfo, 0)
            if (idx < 0) break
            try {
                val outBuf = codec.getOutputBuffer(idx)
                if (outBuf != null && bufferInfo.size > 0) {
                    val bytes = ByteArray(bufferInfo.size)
                    outBuf.position(bufferInfo.offset)
                    outBuf.limit(bufferInfo.offset + bufferInfo.size)
                    outBuf.get(bytes)
                    val tsUs = (System.nanoTime() - startNs) / 1000L
                    streamHub.broadcastVideoFrame(bytes, tsUs)
                }
            } finally {
                codec.releaseOutputBuffer(idx, false)
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }
}
