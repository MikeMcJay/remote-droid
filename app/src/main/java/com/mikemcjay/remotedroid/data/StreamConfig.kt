package com.mikemcjay.remotedroid.data

enum class VideoResolutionPreset(
    val width: Int,
    val height: Int,
    val aapCode: Int,
    val label: String
) {
    SD_480P(800, 480, 1, "480p (800×480)"),
    HD_720P(1280, 720, 2, "720p (1280×720)"),
    FHD_1080P(1920, 1080, 3, "1080p (1920×1080)")
}

enum class VideoFpsPreset(
    val fps: Int,
    val aapCode: Int,
    val label: String
) {
    FPS_30(30, 2, "30 FPS"),
    FPS_60(60, 1, "60 FPS")
}

enum class StreamSourceMode(val label: String, val description: String) {
    ANDROID_AUTO(
        label = "Android Auto (Port 5277)",
        description = "Connects to Android Auto Head Unit Server on 127.0.0.1:5277"
    ),
    SYNTHETIC_TEST(
        label = "Test Stream (H.264 Loopback)",
        description = "Encodes a live animated test card via MediaCodec for browser testing"
    )
}

enum class ConnectionMode(val label: String) {
    LOCAL_DISPLAY("On-Device Player"),
    RECEIVER("Receiver (From Phone)"),
    LOCAL_HOTSPOT("Local Server"),
    DOMAIN_RELAY("Cloud Relay"),
    HYBRID_WEBRTC("Hybrid WebRTC"),
    BOTH("Both");

    val usesLocalDisplay: Boolean
        get() = this == LOCAL_DISPLAY || this == RECEIVER

    val isReceiver: Boolean
        get() = this == RECEIVER

    val usesRelay: Boolean
        get() = this == HYBRID_WEBRTC || this == DOMAIN_RELAY || this == BOTH

    val usesWebRtc: Boolean
        get() = this == HYBRID_WEBRTC || this == LOCAL_HOTSPOT || this == BOTH

    val usesLocalServer: Boolean
        get() = this == LOCAL_HOTSPOT || this == BOTH
}

enum class VideoFramingMode(val label: String, val shortLabel: String, val description: String) {
    ADAPTIVE(
        label = "Adaptive",
        shortLabel = "Auto",
        description = "Reflows Android Auto natively to fill the entire browser window"
    ),
    COVER(
        label = "Zoom Crop",
        shortLabel = "Crop",
        description = "Keeps 16:9 Android Auto and crops edges to fill browser"
    ),
    STRETCH(
        label = "Stretch",
        shortLabel = "Stretch",
        description = "Stretches 16:9 Android Auto to fill browser window"
    ),
    FIT(
        label = "Fit 16:9",
        shortLabel = "16:9",
        description = "Maintains fixed 16:9 aspect ratio with letterboxing"
    )
}

data class StreamConfig(
    val resolution: VideoResolutionPreset = VideoResolutionPreset.HD_720P,
    val fps: VideoFpsPreset = VideoFpsPreset.FPS_60,
    val dpi: Int = 160,
    val framingMode: VideoFramingMode = VideoFramingMode.ADAPTIVE,
    val connectionMode: ConnectionMode = ConnectionMode.LOCAL_DISPLAY,
    val relayBaseUrl: String = "",
    val relayRoomId: String = "stream1",
    val relaySecret: String = "change-me",
    val serverPort: Int = 8443,
    val customDomain: String = "stream.remotedroid.local",
    val useCustomTlsCert: Boolean = false,
    val customPkcs12Path: String = "",
    val customPkcs12Password: String = "",
    val useCustomAapCert: Boolean = false,
    val aapPkcs12Path: String = "",
    val aapPkcs12Password: String = "",
    val enableLocalVpn: Boolean = false,
    val vpnVirtualAddress: String = "9.9.0.1",
    val sourceMode: StreamSourceMode = StreamSourceMode.ANDROID_AUTO,
    val leftHandDrive: Boolean = true,
    val nightMode: Boolean = true,
    val isParked: Boolean = true,
    val appDarkMode: Boolean = false,
    val enableMediaAudio: Boolean = false,
    val receiverHostUrl: String = "",
    val receiverPlayAudio: Boolean = true
)
