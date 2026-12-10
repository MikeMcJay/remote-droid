package com.mikemcjay.remotedroid.service

import android.content.Context
import com.mikemcjay.remotedroid.data.ConnectionState
import com.mikemcjay.remotedroid.data.SettingsRepository
import com.mikemcjay.remotedroid.data.StreamConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Process-wide reactive state holder bridging [StreamingForegroundService] and the Compose UI,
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
