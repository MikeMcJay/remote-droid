package com.mikemcjay.remotedroid.service

import android.content.Context
import com.mikemcjay.remotedroid.data.ConnectionState
import com.mikemcjay.remotedroid.data.SettingsRepository
import com.mikemcjay.remotedroid.data.StreamConfig
import com.mikemcjay.remotedroid.server.BrowserTouchEvent
import com.mikemcjay.remotedroid.server.StreamHub
import com.mikemcjay.remotedroid.server.ViewportReport
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Process-wide reactive state holder bridging [StreamingForegroundService] and the Compose UI / native player,
 * backed by [SettingsRepository] for persistent user configuration.
 */
object RemoteDroidRuntime {

    private val _config = MutableStateFlow(StreamConfig())
    val config: StateFlow<StreamConfig> = _config.asStateFlow()

    private val _connectionState = MutableStateFlow(ConnectionState())
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var initialized = false

    private val _activeStreamHub = MutableStateFlow<StreamHub?>(null)
    val activeStreamHubFlow: StateFlow<StreamHub?> = _activeStreamHub.asStateFlow()

    val activeStreamHub: StreamHub?
        get() = _activeStreamHub.value

    @Volatile
    private var onLocalTouchCallback: ((BrowserTouchEvent) -> Unit)? = null

    @Volatile
    private var onLocalViewportCallback: ((ViewportReport) -> Unit)? = null

    @Volatile
    private var onLocalParkedCallback: ((Boolean) -> Unit)? = null

    fun attachServiceBridge(
        streamHub: StreamHub,
        onTouch: (BrowserTouchEvent) -> Unit,
        onViewport: (ViewportReport) -> Unit,
        onParkedChanged: (Boolean) -> Unit = {}
    ) {
        onLocalTouchCallback = onTouch
        onLocalViewportCallback = onViewport
        onLocalParkedCallback = onParkedChanged
        _activeStreamHub.value = streamHub
    }

    fun detachServiceBridge() {
        _activeStreamHub.value = null
        onLocalTouchCallback = null
        onLocalViewportCallback = null
        onLocalParkedCallback = null
    }

    fun dispatchLocalTouch(event: BrowserTouchEvent) {
        onLocalTouchCallback?.invoke(event)
    }

    fun reportLocalViewport(report: ViewportReport) {
        onLocalViewportCallback?.invoke(report)
    }

    fun setParkedState(parked: Boolean) {
        updateConfig { it.copy(isParked = parked) }
        onLocalParkedCallback?.invoke(parked)
    }

    fun init(context: Context) {
        val app = context.applicationContext
        appContext = app
        if (!initialized) {
            synchronized(this) {
                if (!initialized) {
                    _config.value = SettingsRepository.load(app)
                    initialized = true
                }
            }
        }
    }

    fun updateConfig(transform: (StreamConfig) -> StreamConfig) {
        var updated: StreamConfig? = null
        _config.update { current ->
            transform(current).also { updated = it }
        }
        val ctx = appContext
        val cfg = updated
        if (ctx != null && cfg != null) {
            SettingsRepository.save(ctx, cfg)
        }
    }

    fun updateState(transform: (ConnectionState) -> ConnectionState) {
        _connectionState.update(transform)
    }
}
