package com.directsend.transfer.netcat

import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections

data class NetworkInterfaceInfo(
    val name: String,
    val displayName: String,
    val ipAddress: String,
    val label: String
)

object NetworkUtils {

    fun getLocalIpAddresses(): List<NetworkInterfaceInfo> {
        val result = mutableListOf<NetworkInterfaceInfo>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            for (networkInterface in Collections.list(interfaces)) {
                if (!networkInterface.isUp || networkInterface.isLoopback) continue

                val addresses = networkInterface.inetAddresses
                for (inetAddress in Collections.list(addresses)) {
                    if (inetAddress is Inet4Address && !inetAddress.isLoopbackAddress) {
                        val ip = inetAddress.hostAddress ?: continue
                        val name = networkInterface.name
                        val label = getInterfaceLabel(name)
                        result.add(
                            NetworkInterfaceInfo(
                                name = name,
                                displayName = networkInterface.displayName ?: name,
                                ipAddress = ip,
                                label = label
                            )
                        )
                    }
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return result
    }

    private fun getInterfaceLabel(name: String): String {
        val lower = name.lowercase()
        return when {
            lower.startsWith("ap") || lower.startsWith("swlan") || lower.contains("softap") -> "Hotspot AP"
            lower.startsWith("wlan") -> "Wi-Fi"
            lower.startsWith("rndis") || lower.startsWith("usb") -> "USB Tether"
            lower.startsWith("eth") -> "Ethernet"
            lower.startsWith("tun") || lower.startsWith("tap") -> "VPN / Tunnel"
            else -> name
        }
    }
}
