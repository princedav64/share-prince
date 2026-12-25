package com.proprince.proxy

import java.net.Inet4Address
import java.net.NetworkInterface

data class LocalIpInfo(
    val primaryIp: String,
    val allInterfaces: List<Pair<String, String>>
)

object NetworkUtils {

    fun getLocalIpInfo(): LocalIpInfo {
        val candidates = mutableListOf<Pair<String, String>>()

        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
                ?: return LocalIpInfo("Unavailable", emptyList())
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue

                val addresses = iface.inetAddresses
                while (addresses.hasMoreElements()) {
                    val addr = addresses.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        val ip = addr.hostAddress ?: continue
                        candidates.add(iface.name to ip)
                    }
                }
            }
        } catch (_: Exception) {
        }

        if (candidates.isEmpty()) {
            return LocalIpInfo("Not connected", emptyList())
        }

        val sorted = candidates.sortedBy { (name, ip) -> priorityOf(name.lowercase(), ip) }
        return LocalIpInfo(
            primaryIp = sorted.first().second,
            allInterfaces = sorted
        )
    }

    private fun priorityOf(ifaceName: String, ip: String): Int {
        if (ifaceName.startsWith("ap") ||
            ifaceName.startsWith("swlan") ||
            ifaceName.startsWith("softap") ||
            ifaceName == "wlan1" ||
            ifaceName == "wlan2" ||
            ifaceName.startsWith("rndis") ||
            ifaceName.startsWith("usb")
        ) {
            return 0
        }
        if (ip.startsWith("192.168.43.") || ip.startsWith("192.168.137.")) {
            return 1
        }
        if (ifaceName.startsWith("wlan") || ifaceName.startsWith("wifi")) {
            return 2
        }
        if (ip.startsWith("192.168.") || ip.startsWith("10.") || isPrivate172(ip)) {
            return 3
        }
        return 4
    }

    private fun isPrivate172(ip: String): Boolean {
        if (!ip.startsWith("172.")) return false
        val secondOctet = ip.split(".").getOrNull(1)?.toIntOrNull() ?: return false
        return secondOctet in 16..31
    }
}
