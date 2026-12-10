package com.mikemcjay.remotedroid.server

import java.net.Inet4Address
import java.net.NetworkInterface

object NetworkUtils {

    data class InterfaceAddressInfo(
        val interfaceName: String,
        val ipAddress: String,
        val isHotspotCandidate: Boolean,
        val isEmulatorNat: Boolean = false,
        val isSoftAp: Boolean = false
    )

    fun discoverLocalIpv4Addresses(): List<InterfaceAddressInfo> {
        val result = mutableListOf<InterfaceAddressInfo>()
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback) continue
                val name = iface.name.lowercase()
                // Ignore VPN TUN and cellular carrier interfaces (unreachable from external browsers)
                if (name.startsWith("tun") ||
                    name.startsWith("rmnet") ||
                    name.startsWith("ccmni") ||
                    name.startsWith("pdp")
                ) {
                    continue
                }
                val isSoftAp = name.startsWith("ap") ||
                    name.startsWith("swlan") ||
                    name.contains("tether") ||
                    name.contains("rndis")
                val isHotspot = isSoftAp || name.contains("wlan")
                for (addr in iface.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        val isEmulator = ip.startsWith("10.0.2.")
                        result.add(InterfaceAddressInfo(iface.name, ip, isHotspot, isEmulator, isSoftAp))
                    }
                }
            }
            result.sortedWith(
                compareByDescending<InterfaceAddressInfo> { it.isSoftAp }
                    .thenByDescending { it.isHotspotCandidate }
                    .thenBy { it.isEmulatorNat }
            )
        } catch (_: Exception) {
            emptyList()
        }
    }
}
