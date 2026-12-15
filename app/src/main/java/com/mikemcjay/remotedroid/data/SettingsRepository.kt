package com.mikemcjay.remotedroid.data

import android.content.Context

object SettingsRepository {
    private const val PREFS_NAME = "remotedroid_settings"

    private const val KEY_RESOLUTION = "resolution"
    private const val KEY_FPS = "fps"
    private const val KEY_DPI = "dpi"
    private const val KEY_FRAMING_MODE = "framing_mode"
    private const val KEY_CONNECTION_MODE = "connection_mode"
    private const val KEY_RELAY_BASE_URL = "relay_base_url"
    private const val KEY_RELAY_ROOM_ID = "relay_room_id"
    private const val KEY_RELAY_SECRET = "relay_secret"
    private const val KEY_SERVER_PORT = "server_port"
    private const val KEY_CUSTOM_DOMAIN = "custom_domain"
    private const val KEY_USE_CUSTOM_TLS = "use_custom_tls"
    private const val KEY_CUSTOM_P12_PATH = "custom_p12_path"
    private const val KEY_CUSTOM_P12_PASS = "custom_p12_pass"
    private const val KEY_USE_CUSTOM_AAP_CERT = "use_custom_aap_cert"
    private const val KEY_AAP_P12_PATH = "aap_p12_path"
    private const val KEY_AAP_P12_PASS = "aap_p12_pass"
    private const val KEY_ENABLE_VPN = "enable_vpn"
    private const val KEY_VPN_IP = "vpn_ip"
    private const val KEY_SOURCE_MODE = "source_mode"
    private const val KEY_LHD = "left_hand_drive"
    private const val KEY_NIGHT_MODE = "night_mode"
    private const val KEY_IS_PARKED = "is_parked"
    private const val KEY_APP_DARK_MODE = "app_dark_mode"
    private const val KEY_ENABLE_MEDIA_AUDIO = "enable_media_audio"
    private const val KEY_RECEIVER_HOST_URL = "receiver_host_url"
    private const val KEY_RECEIVER_PLAY_AUDIO = "receiver_play_audio"

    fun load(context: Context): StreamConfig {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val defaults = StreamConfig()

        val resolution = enumOrDefault(prefs.getString(KEY_RESOLUTION, null), defaults.resolution)
        val fps = enumOrDefault(prefs.getString(KEY_FPS, null), defaults.fps)
        val framingMode = enumOrDefault(prefs.getString(KEY_FRAMING_MODE, null), defaults.framingMode)
        val connectionMode = enumOrDefault(prefs.getString(KEY_CONNECTION_MODE, null), defaults.connectionMode)
        val sourceMode = enumOrDefault(prefs.getString(KEY_SOURCE_MODE, null), defaults.sourceMode)

        return StreamConfig(
            resolution = resolution,
            fps = fps,
            dpi = prefs.getInt(KEY_DPI, defaults.dpi),
            framingMode = framingMode,
            connectionMode = connectionMode,
            relayBaseUrl = prefs.getString(KEY_RELAY_BASE_URL, defaults.relayBaseUrl) ?: defaults.relayBaseUrl,
            relayRoomId = prefs.getString(KEY_RELAY_ROOM_ID, defaults.relayRoomId) ?: defaults.relayRoomId,
            relaySecret = prefs.getString(KEY_RELAY_SECRET, defaults.relaySecret) ?: defaults.relaySecret,
            serverPort = prefs.getInt(KEY_SERVER_PORT, defaults.serverPort),
            customDomain = prefs.getString(KEY_CUSTOM_DOMAIN, defaults.customDomain) ?: defaults.customDomain,
            useCustomTlsCert = prefs.getBoolean(KEY_USE_CUSTOM_TLS, defaults.useCustomTlsCert),
            customPkcs12Path = prefs.getString(KEY_CUSTOM_P12_PATH, defaults.customPkcs12Path) ?: defaults.customPkcs12Path,
            customPkcs12Password = prefs.getString(KEY_CUSTOM_P12_PASS, defaults.customPkcs12Password) ?: defaults.customPkcs12Password,
            useCustomAapCert = prefs.getBoolean(KEY_USE_CUSTOM_AAP_CERT, defaults.useCustomAapCert),
            aapPkcs12Path = prefs.getString(KEY_AAP_P12_PATH, defaults.aapPkcs12Path) ?: defaults.aapPkcs12Path,
            aapPkcs12Password = prefs.getString(KEY_AAP_P12_PASS, defaults.aapPkcs12Password) ?: defaults.aapPkcs12Password,
            enableLocalVpn = prefs.getBoolean(KEY_ENABLE_VPN, defaults.enableLocalVpn),
            vpnVirtualAddress = prefs.getString(KEY_VPN_IP, defaults.vpnVirtualAddress) ?: defaults.vpnVirtualAddress,
            sourceMode = sourceMode,
            leftHandDrive = prefs.getBoolean(KEY_LHD, defaults.leftHandDrive),
            nightMode = prefs.getBoolean(KEY_NIGHT_MODE, defaults.nightMode),
            isParked = prefs.getBoolean(KEY_IS_PARKED, defaults.isParked),
            appDarkMode = prefs.getBoolean(KEY_APP_DARK_MODE, defaults.appDarkMode),
            enableMediaAudio = prefs.getBoolean(KEY_ENABLE_MEDIA_AUDIO, defaults.enableMediaAudio),
            receiverHostUrl = prefs.getString(KEY_RECEIVER_HOST_URL, defaults.receiverHostUrl) ?: defaults.receiverHostUrl,
            receiverPlayAudio = prefs.getBoolean(KEY_RECEIVER_PLAY_AUDIO, defaults.receiverPlayAudio)
        )
    }

    fun save(context: Context, config: StreamConfig) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_RESOLUTION, config.resolution.name)
            .putString(KEY_FPS, config.fps.name)
            .putInt(KEY_DPI, config.dpi)
            .putString(KEY_FRAMING_MODE, config.framingMode.name)
            .putString(KEY_CONNECTION_MODE, config.connectionMode.name)
            .putString(KEY_RELAY_BASE_URL, config.relayBaseUrl)
            .putString(KEY_RELAY_ROOM_ID, config.relayRoomId)
            .putString(KEY_RELAY_SECRET, config.relaySecret)
            .putInt(KEY_SERVER_PORT, config.serverPort)
            .putString(KEY_CUSTOM_DOMAIN, config.customDomain)
            .putBoolean(KEY_USE_CUSTOM_TLS, config.useCustomTlsCert)
            .putString(KEY_CUSTOM_P12_PATH, config.customPkcs12Path)
            .putString(KEY_CUSTOM_P12_PASS, config.customPkcs12Password)
            .putBoolean(KEY_USE_CUSTOM_AAP_CERT, config.useCustomAapCert)
            .putString(KEY_AAP_P12_PATH, config.aapPkcs12Path)
            .putString(KEY_AAP_P12_PASS, config.aapPkcs12Password)
            .putBoolean(KEY_ENABLE_VPN, config.enableLocalVpn)
            .putString(KEY_VPN_IP, config.vpnVirtualAddress)
            .putString(KEY_SOURCE_MODE, config.sourceMode.name)
            .putBoolean(KEY_LHD, config.leftHandDrive)
            .putBoolean(KEY_NIGHT_MODE, config.nightMode)
            .putBoolean(KEY_IS_PARKED, config.isParked)
            .putBoolean(KEY_APP_DARK_MODE, config.appDarkMode)
            .putBoolean(KEY_ENABLE_MEDIA_AUDIO, config.enableMediaAudio)
            .putString(KEY_RECEIVER_HOST_URL, config.receiverHostUrl)
            .putBoolean(KEY_RECEIVER_PLAY_AUDIO, config.receiverPlayAudio)
            .apply()
    }

    private inline fun <reified T : Enum<T>> enumOrDefault(raw: String?, fallback: T): T {
        if (raw.isNullOrBlank()) return fallback
        return runCatching { enumValueOf<T>(raw) }.getOrDefault(fallback)
    }
}
