package com.mikemcjay.remotedroid.service

import com.mikemcjay.remotedroid.data.ConnectionState
import com.mikemcjay.remotedroid.data.StreamConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Process-wide reactive state holder bridging [StreamingForegroundService] and the Compose UI.
 */
object RemoteDroidRuntime {

    private val _config = MutableStateFlow(StreamConfig())
    val config: StateFlow<StreamConfig> = _config.asStateFlow()

    private val _connectionState = MutableStateFlow(ConnectionState())
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    fun updateConfig(transform: (StreamConfig) -> StreamConfig) {
        _config.update(transform)
    }

    fun updateState(transform: (ConnectionState) -> ConnectionState) {
        _connectionState.update(transform)
    }
}
