package com.siconnect.shared

import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.SecureRandom
import kotlin.math.max
import kotlin.math.roundToInt

object NetworkUtils {
    private val secureRandom = SecureRandom()

    /**
     * Generates a random 6-digit numeric session PIN (e.g., "482910").
     */
    fun generateSixDigitPin(): String {
        val number = secureRandom.nextInt(900_000) + 100_000
        return number.toString()
    }

    /**
     * Formats a 6-digit PIN as "482 910" for easy viewing from across the room.
     */
    fun formatPinForDisplay(pin: String): String {
        return if (pin.length == 6) "${pin.substring(0, 3)} ${pin.substring(3)}" else pin
    }

    /**
     * Finds the best active LAN IPv4 address, prioritizing Ethernet and Wi-Fi interfaces.
     */
    fun getLocalIpv4Address(): String? {
        val candidates = mutableListOf<Pair<Int, String>>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                val name = iface.name.lowercase()
                if (name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("tun") || name.startsWith("ppp")) {
                    continue
                }
                val priority = when {
                    name.startsWith("eth") -> 1
                    name.startsWith("wlan") -> 2
                    name.startsWith("ap") -> 3
                    else -> 4
                }
                val addresses = iface.inetAddresses
                while (addresses.hasMoreElements()) {
                    val addr = addresses.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        val host = addr.hostAddress ?: continue
                        val siteBonus = if (addr.isSiteLocalAddress) 0 else 10
                        candidates.add((priority + siteBonus) to host)
                    }
                }
            }
        } catch (_: Exception) {
            return null
        }
        return candidates.minByOrNull { it.first }?.second
    }

    /**
     * Scales raw screen width & height to fit within [maxEdge] while preserving aspect ratio
     * and aligning both dimensions to multiples of 16 for hardware H.264 encoder compatibility.
     */
    fun computeAlignedVideoSize(rawWidth: Int, rawHeight: Int, maxEdge: Int): Pair<Int, Int> {
        val safeW = max(rawWidth, 16)
        val safeH = max(rawHeight, 16)
        val longest = max(safeW, safeH)
        val scale = if (longest > maxEdge) maxEdge.toFloat() / longest.toFloat() else 1f
        val alignedW = alignTo16((safeW * scale).roundToInt()).coerceAtLeast(160)
        val alignedH = alignTo16((safeH * scale).roundToInt()).coerceAtLeast(160)
        return alignedW to alignedH
    }

    fun alignTo16(value: Int): Int {
        return ((value + 8) / 16) * 16
    }

    fun nowMicros(): Long = System.nanoTime() / 1_000L
}
