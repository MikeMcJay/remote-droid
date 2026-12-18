package com.mikemcjay.remotedroid.ui

import android.annotation.SuppressLint
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AspectRatio
import androidx.compose.material.icons.filled.DirectionsCar
import androidx.compose.material.icons.filled.LocalParking
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface as ComposeSurface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.mikemcjay.remotedroid.data.AapStatus
import com.mikemcjay.remotedroid.data.PipelineStatus
import com.mikemcjay.remotedroid.data.StreamSourceMode
import com.mikemcjay.remotedroid.data.VideoFramingMode
import com.mikemcjay.remotedroid.player.HardwareH264Player
import com.mikemcjay.remotedroid.player.PlayerStreamConfig
import com.mikemcjay.remotedroid.player.PlayerViewportMath
import com.mikemcjay.remotedroid.player.PlayerViewportTransform
import com.mikemcjay.remotedroid.server.BrowserTouchEvent
import com.mikemcjay.remotedroid.server.BrowserTouchPointer
import com.mikemcjay.remotedroid.server.ViewportReport
import com.mikemcjay.remotedroid.service.RemoteDroidRuntime
import com.mikemcjay.remotedroid.service.StreamingForegroundService
import com.mikemcjay.remotedroid.ui.theme.RemoteDroidTheme
import kotlin.math.abs
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Full-screen immersive native player that decodes Android Auto H.264 frames directly
 * via [HardwareH264Player] and forwards multi-touch events in-process to AapClient.
 */
class AndroidAutoPlayerActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        hideSystemBars()

        setContent {
            val config by RemoteDroidRuntime.config.collectAsState()
            RemoteDroidTheme(darkTheme = config.appDarkMode) {
                AndroidAutoPlayerScreen(
                    onBackToDashboard = { finish() },
                    onStopStreaming = {
                        StreamingForegroundService.stop(this)
                        finish()
                    }
                )
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            hideSystemBars()
        }
    }

    private fun hideSystemBars() {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }
}

@OptIn(ExperimentalLayoutApi::class)
@SuppressLint("ClickableViewAccessibility")
@Composable
private fun AndroidAutoPlayerScreen(
    onBackToDashboard: () -> Unit,
    onStopStreaming: () -> Unit
) {
    val config by RemoteDroidRuntime.config.collectAsState()
    val state by RemoteDroidRuntime.connectionState.collectAsState()
    val activeHub by RemoteDroidRuntime.activeStreamHubFlow.collectAsState()
    val scope = rememberCoroutineScope()

    var streamCfg by remember { mutableStateOf(PlayerStreamConfig(framingMode = config.framingMode)) }
    var framingMode by remember { mutableStateOf(config.framingMode) }
    var hasFirstFrame by remember { mutableStateOf(false) }
    var currentFps by remember { mutableIntStateOf(0) }
    var decoderError by remember { mutableStateOf<String?>(null) }
    var hudVisible by remember { mutableStateOf(true) }
    var hudInteractionTick by remember { mutableIntStateOf(0) }
    var sawActivePipeline by remember { mutableStateOf(false) }

    var viewWidth by remember { mutableIntStateOf(0) }
    var viewHeight by remember { mutableIntStateOf(0) }
    var lastReportedW by remember { mutableIntStateOf(0) }
    var lastReportedH by remember { mutableIntStateOf(0) }
    var lastReportedMode by remember { mutableStateOf<VideoFramingMode?>(null) }
    var viewportDebounceJob by remember { mutableStateOf<Job?>(null) }
    var textureViewRef by remember { mutableStateOf<TextureView?>(null) }
    var activeSurface by remember { mutableStateOf<Surface?>(null) }

    LaunchedEffect(state.serviceStatus) {
        if (state.serviceStatus == PipelineStatus.RUNNING || state.serviceStatus == PipelineStatus.STARTING) {
            sawActivePipeline = true
        } else if (sawActivePipeline && state.serviceStatus == PipelineStatus.STOPPED) {
            onBackToDashboard()
        }
    }

    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val player = remember {
        HardwareH264Player(
            onConfigChanged = { next ->
                mainHandler.post {
                    streamCfg = next
                    framingMode = next.framingMode
                }
            },
            onStatusChanged = { _, _ -> },
            onFirstFrameRendered = { _, _ ->
                mainHandler.post {
                    hasFirstFrame = true
                    decoderError = null
                    hudInteractionTick++
                }
            },
            onFpsUpdated = { fps ->
                mainHandler.post {
                    currentFps = fps
                }
            },
            onError = { err ->
                mainHandler.post {
                    decoderError = err
                }
            }
        )
    }

    val currentTransform = remember(viewWidth, viewHeight, streamCfg, framingMode) {
        if (viewWidth > 0 && viewHeight > 0) {
            PlayerViewportMath.computeTransform(
                viewWidth = viewWidth,
                viewHeight = viewHeight,
                streamWidth = streamCfg.streamWidth,
                streamHeight = streamCfg.streamHeight,
                activeWidth = streamCfg.activeWidth,
                activeHeight = streamCfg.activeHeight,
                framingMode = framingMode
            )
        } else {
            PlayerViewportTransform(1f, 1f, 0f, 0f, 1f, 1f, 0f, 0f)
        }
    }

    fun applyTransformToTextureView(tv: TextureView?, tr: PlayerViewportTransform) {
        if (tv == null || viewWidth <= 0 || viewHeight <= 0) return
        val matrix = Matrix().apply {
            setScale(tr.scaleX, tr.scaleY, tr.pivotX, tr.pivotY)
        }
        tv.setTransform(matrix)
    }

    fun syncViewportToService(w: Int, h: Int, mode: VideoFramingMode, force: Boolean) {
        if (w <= 0 || h <= 0) return
        val sizeChanged = abs(w - lastReportedW) >= 24 || abs(h - lastReportedH) >= 24
        val modeChanged = lastReportedMode != mode
        if (!force && !sizeChanged && !modeChanged) return
        lastReportedW = w
        lastReportedH = h
        lastReportedMode = mode
        RemoteDroidRuntime.reportLocalViewport(
            ViewportReport(
                width = w,
                height = h,
                framingMode = mode
            )
        )
    }

    LaunchedEffect(textureViewRef, currentTransform) {
        applyTransformToTextureView(textureViewRef, currentTransform)
    }

    LaunchedEffect(activeHub) {
        val hub = activeHub
        if (hub != null) {
            hasFirstFrame = false
            decoderError = null
            player.start(scope, hub)
            activeSurface?.let { surf -> player.setSurface(surf) }
            if (viewWidth > 0 && viewHeight > 0) {
                syncViewportToService(viewWidth, viewHeight, framingMode, force = true)
            }
        } else {
            player.stop()
        }
    }

    // Auto-hide the floating HUD pill 4 seconds after video renders or HUD interaction;
    // system Back brings the HUD back without colliding with top-screen Android Auto buttons.
    LaunchedEffect(hasFirstFrame, hudInteractionTick) {
        if (!hasFirstFrame) {
            hudVisible = true
        } else {
            hudVisible = true
            delay(4000)
            hudVisible = false
        }
    }

    BackHandler {
        if (hasFirstFrame && !hudVisible) {
            hudVisible = true
            hudInteractionTick++
        } else {
            onBackToDashboard()
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            viewportDebounceJob?.cancel()
            player.stop()
            activeSurface?.release()
            activeSurface = null
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                TextureView(ctx).apply {
                    isOpaque = true
                    textureViewRef = this

                    surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                        override fun onSurfaceTextureAvailable(
                            st: SurfaceTexture,
                            w: Int,
                            h: Int
                        ) {
                            viewWidth = w
                            viewHeight = h
                            activeSurface?.release()
                            val surf = Surface(st)
                            activeSurface = surf
                            player.setSurface(surf)
                            syncViewportToService(w, h, framingMode, force = true)
                        }

                        override fun onSurfaceTextureSizeChanged(
                            st: SurfaceTexture,
                            w: Int,
                            h: Int
                        ) {
                            viewWidth = w
                            viewHeight = h
                            viewportDebounceJob?.cancel()
                            viewportDebounceJob = scope.launch {
                                delay(450)
                                syncViewportToService(w, h, framingMode, force = false)
                            }
                        }

                        override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                            player.setSurface(null)
                            activeSurface?.release()
                            activeSurface = null
                            return true
                        }

                        override fun onSurfaceTextureUpdated(st: SurfaceTexture) {
                            if (!hasFirstFrame) {
                                hasFirstFrame = true
                                decoderError = null
                                hudInteractionTick++
                            }
                        }
                    }

                    setOnTouchListener { view, event ->
                        val action = when (event.actionMasked) {
                            MotionEvent.ACTION_DOWN -> {
                                view.parent?.requestDisallowInterceptTouchEvent(true)
                                MotionEvent.ACTION_DOWN
                            }
                            MotionEvent.ACTION_MOVE -> MotionEvent.ACTION_MOVE
                            MotionEvent.ACTION_UP -> MotionEvent.ACTION_UP
                            MotionEvent.ACTION_POINTER_DOWN -> MotionEvent.ACTION_POINTER_DOWN
                            MotionEvent.ACTION_POINTER_UP -> MotionEvent.ACTION_POINTER_UP
                            MotionEvent.ACTION_CANCEL -> MotionEvent.ACTION_UP
                            else -> return@setOnTouchListener false
                        }
                        val tr = if (viewWidth > 0 && viewHeight > 0) {
                            PlayerViewportMath.computeTransform(
                                viewWidth = viewWidth,
                                viewHeight = viewHeight,
                                streamWidth = streamCfg.streamWidth,
                                streamHeight = streamCfg.streamHeight,
                                activeWidth = streamCfg.activeWidth,
                                activeHeight = streamCfg.activeHeight,
                                framingMode = framingMode
                            )
                        } else {
                            null
                        }
                        if (tr != null && event.pointerCount > 0) {
                            val pointers = ArrayList<BrowserTouchPointer>(event.pointerCount)
                            for (i in 0 until event.pointerCount) {
                                pointers.add(
                                    PlayerViewportMath.mapTouchToActivePixel(
                                        touchX = event.getX(i),
                                        touchY = event.getY(i),
                                        transform = tr,
                                        activeWidth = streamCfg.activeWidth,
                                        activeHeight = streamCfg.activeHeight,
                                        pointerId = event.getPointerId(i)
                                    )
                                )
                            }
                            RemoteDroidRuntime.dispatchLocalTouch(
                                BrowserTouchEvent(
                                    action = action,
                                    actionIndex = event.actionIndex.coerceIn(0, pointers.lastIndex),
                                    pointers = pointers,
                                    timestampUs = System.nanoTime() / 1000L
                                )
                            )
                        }
                        true
                    }
                }
            }
        )

        // Waiting / error overlay until first video frame renders
        AnimatedVisibility(
            visible = !hasFirstFrame || decoderError != null,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.Center)
        ) {
            Card(
                modifier = Modifier
                    .padding(24.dp)
                    .widthIn(max = 420.dp),
                colors = CardDefaults.cardColors(containerColor = Color(0xE6111622)),
                shape = RoundedCornerShape(18.dp)
            ) {
                Column(
                    modifier = Modifier.padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    if (decoderError == null) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(34.dp),
                            strokeWidth = 3.dp,
                            color = Color(0xFF3B82F6)
                        )
                    }
                    Text(
                        text = when {
                            decoderError != null -> "Decoder Error"
                            config.connectionMode.isReceiver -> "Android Auto Receiver"
                            else -> "Android Auto Display"
                        },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White
                    )
                    Text(
                        text = decoderError ?: state.lastError ?: state.statusMessage,
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color(0xFFCBD5E1),
                        textAlign = TextAlign.Center
                    )
                    Text(
                        text = when {
                            config.connectionMode.isReceiver ->
                                "Start Local Server on your phone, connect both devices to the same hotspot/Wi-Fi, and verify the phone address."
                            config.sourceMode == StreamSourceMode.SYNTHETIC_TEST ->
                                "Generating live H.264 test card on this device."
                            else ->
                                "Ensure Android Auto Developer Settings -> Start head unit server is active on this device."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFF94A3B8),
                        textAlign = TextAlign.Center
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally)
                    ) {
                        OutlinedButton(onClick = onBackToDashboard) {
                            Text("Dashboard", color = Color.White)
                        }
                        Button(
                            onClick = onStopStreaming,
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFEF4444))
                        ) {
                            Text("Stop Stream")
                        }
                    }
                }
            }
        }

        // Minimal floating HUD bar (auto-hides 4s after video starts; press system Back to reveal)
        AnimatedVisibility(
            visible = hudVisible && hasFirstFrame,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 12.dp, start = 16.dp, end = 16.dp)
        ) {
            ComposeSurface(
                color = Color(0xCC0F172A),
                shape = RoundedCornerShape(24.dp),
                tonalElevation = 4.dp
            ) {
                FlowRow(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(
                        modifier = Modifier.align(Alignment.CenterVertically),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(9.dp)
                                .clip(CircleShape)
                                .background(
                                    if (state.aapStatus == AapStatus.STREAMING || state.aapStatus == AapStatus.TEST_STREAM) {
                                        Color(0xFF22C55E)
                                    } else {
                                        Color(0xFFEAB308)
                                    }
                                )
                        )
                        Text(
                            text = "${streamCfg.activeWidth}×${streamCfg.activeHeight} • ${currentFps} fps",
                            style = MaterialTheme.typography.labelLarge,
                            color = Color.White
                        )
                    }
                    FilledTonalButton(
                        onClick = {
                            val entries = VideoFramingMode.entries
                            val next = entries[(entries.indexOf(framingMode) + 1) % entries.size]
                            framingMode = next
                            hudInteractionTick++
                            syncViewportToService(viewWidth, viewHeight, next, force = true)
                        }
                    ) {
                        Icon(Icons.Default.AspectRatio, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(framingMode.shortLabel)
                    }
                    FilledTonalButton(
                        onClick = {
                            hudInteractionTick++
                            RemoteDroidRuntime.setParkedState(!config.isParked)
                        }
                    ) {
                        Icon(
                            imageVector = if (config.isParked) Icons.Default.LocalParking else Icons.Default.DirectionsCar,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(if (config.isParked) "Parked" else "Driving")
                    }
                    OutlinedButton(onClick = onBackToDashboard) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back to Dashboard",
                            modifier = Modifier.size(16.dp),
                            tint = Color.White
                        )
                        Spacer(Modifier.width(4.dp))
                        Text("Dashboard", color = Color.White)
                    }
                    Button(
                        onClick = onStopStreaming,
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFEF4444))
                    ) {
                        Icon(Icons.Default.Stop, contentDescription = "Stop", modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Stop")
                    }
                }
            }
        }
    }
}
