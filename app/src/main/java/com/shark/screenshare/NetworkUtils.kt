package com.shark.screenshare

import java.net.Inet4Address
import java.net.NetworkInterface

object NetworkUtils {
    /** Returns this device's LAN IPv4 (Wi-Fi or hotspot), or null. */
    fun localIpAddress(): String? {
        val candidates = runCatching { NetworkInterface.getNetworkInterfaces().toList() }
            .getOrDefault(emptyList())
            .filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) }
            .flatMap { nif ->
                nif.inetAddresses.toList()
                    .filterIsInstance<Inet4Address>()
                    .filter { it.isSiteLocalAddress }
                    .map { nif.name to it.hostAddress }
            }
        // Prefer Wi-Fi / hotspot interfaces over mobile data or VPN
        return (candidates.firstOrNull { (name, _) ->
            name.startsWith("wlan") || name.startsWith("ap") || name.startsWith("swlan")
        } ?: candidates.firstOrNull())?.second
    }
}
