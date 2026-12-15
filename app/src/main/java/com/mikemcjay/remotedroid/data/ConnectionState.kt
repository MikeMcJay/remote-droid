package com.mikemcjay.remotedroid.data

enum class PipelineStatus {
    STOPPED,
    STARTING,
    RUNNING,
    ERROR
}

enum class AapStatus(val label: String) {
    DISCONNECTED("Disconnected"),
    CONNECTING("Connecting to :5277"),
    HANDSHAKING("TLS / Service Discovery"),
    STREAMING("Android Auto Active"),
    TEST_STREAM("Test Pattern Active"),
    ERROR("Connection Failed")
}

enum class RelayStatus(val label: String) {
    DISABLED("Disabled"),
    CONNECTING("Connecting to Relay..."),
    CONNECTED("Connected"),
    ERROR("Relay Disconnected")
}

data class DiscoveredHost(
    val serviceName: String,
    val host: String,
    val port: Int,
    val sourceMode: String = ""
) {
    val endpoint: String
        get() = "$host:$port"
}

data class ConnectionState(
    val serviceStatus: PipelineStatus = PipelineStatus.STOPPED,
    val aapStatus: AapStatus = AapStatus.DISCONNECTED,
    val relayStatus: RelayStatus = RelayStatus.DISABLED,
    val vpnActive: Boolean = false,
    val serverActive: Boolean = false,
    val connectedClients: Int = 0,
    val hotspotIps: List<String> = emptyList(),
    val discoveredHosts: List<DiscoveredHost> = emptyList(),
    val primaryUrl: String = "",
    val vpnUrl: String = "",
    val httpTestUrl: String = "",
    val domainUrl: String = "",
    val relayBrowserUrl: String = "",
    val framesSent: Long = 0,
    val touchEventsReceived: Long = 0,
    val transportStatus: String = "Idle",
    val statusMessage: String = "Ready to start",
    val lastError: String? = null
)
