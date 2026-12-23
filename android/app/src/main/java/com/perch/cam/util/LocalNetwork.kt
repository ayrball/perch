package com.perch.cam.util

import java.net.Inet4Address
import java.net.NetworkInterface

object LocalNetwork {

    /**
     * Every IPv4 address another device could use to reach this phone, Wi-Fi first. Tailscale and
     * similar private networks use 100.64.0.0/10, which Java does not count as a private range.
     */
    fun addresses(): List<String> = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .filter { it.isSiteLocalAddress || isSharedRange(it.address) }
            .sortedBy { isSharedRange(it.address) }
            .mapNotNull { it.hostAddress }
            .distinct()
    } catch (_: Exception) {
        emptyList()
    }

    internal fun isSharedRange(a: ByteArray): Boolean = a.size == 4 && a[0].toInt() == 100 && (a[1].toInt() and 0xC0) == 64

    /** The phone's LAN IPv4 address (e.g. 192.168.1.50), or null when it is not on a network. */
    fun ipv4Address(): String? = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .firstOrNull { it.isSiteLocalAddress }
            ?.hostAddress
    } catch (_: Exception) {
        null
    }
}
