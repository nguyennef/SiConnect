package com.siconnect.sender.remote

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.util.Log
import com.siconnect.shared.SiConnectConfig
import kotlinx.coroutines.delay
import java.net.Inet4Address
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

data class DiscoveredAndroidTv(
    val name: String,
    val hostIp: String,
    val port: Int,
    val hasAtvV2: Boolean = false
)

/**
 * Discovers TVs on LAN across all relevant mDNS service types simultaneously:
 * - `_androidtvremote2._tcp.` (Android TV Remote v2)
 * - `_androidtvremote._tcp.` (Legacy Android TV Remote v1)
 * - `_lowlatencycast._tcp.` (SiConnect TV receiver app)
 *
 * This guarantees that any TV Box reachable by SiConnect Screen Casting is also immediately
 * discovered in the Remote TV tab.
 */
class AndroidTvDiscoveryHelper(context: Context) {
    private val appContext = context.applicationContext
    private val nsdManager = appContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager

    @Suppress("DEPRECATION")
    suspend fun discoverDevices(durationMs: Long = 3_500L): List<DiscoveredAndroidTv> {
        val found = ConcurrentHashMap<String, DiscoveredAndroidTv>()
        val resolveLock = Any()
        val pending = ArrayDeque<Pair<String, NsdServiceInfo>>()
        var resolving = false
        val active = AtomicBoolean(true)

        val multicastLock = try {
            wifiManager?.createMulticastLock("SiConnectAtvDiscovery")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
            null
        }

        fun resolveNext() {
            val next = synchronized(resolveLock) {
                if (resolving || !active.get() || pending.isEmpty()) return
                resolving = true
                pending.removeFirst()
            }
            val (serviceType, info) = next
            try {
                nsdManager.resolveService(info, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                        synchronized(resolveLock) { resolving = false }
                        resolveNext()
                    }

                    override fun onServiceResolved(resolved: NsdServiceInfo) {
                        val host = resolved.host
                        val ip = if (host is Inet4Address) host.hostAddress else host?.hostAddress
                        if (!ip.isNullOrBlank()) {
                            val isAtv2 = serviceType == SERVICE_ATV_V2
                            val rawName = resolved.serviceName.orEmpty()
                            val cleanName = when {
                                serviceType == SiConnectConfig.NSD_SERVICE_TYPE -> "SiConnect TV ($ip)"
                                rawName.isNotBlank() -> rawName
                                else -> "Android TV ($ip)"
                            }
                            val existing = found[ip]
                            // Prefer real TV name & ATV v2 flag over fallback SiConnect name
                            if (existing == null || (isAtv2 && !existing.hasAtvV2)) {
                                found[ip] = DiscoveredAndroidTv(
                                    name = if (isAtv2 && rawName.isNotBlank()) rawName else (existing?.name ?: cleanName),
                                    hostIp = ip,
                                    port = AndroidTvRemoteClient.REMOTE_PORT,
                                    hasAtvV2 = isAtv2 || (existing?.hasAtvV2 == true)
                                )
                            }
                        }
                        synchronized(resolveLock) { resolving = false }
                        resolveNext()
                    }
                })
            } catch (_: Exception) {
                synchronized(resolveLock) { resolving = false }
                resolveNext()
            }
        }

        val serviceTypes = listOf(
            SERVICE_ATV_V2,
            SERVICE_ATV_V1,
            SiConnectConfig.NSD_SERVICE_TYPE
        )
        val activeListeners = mutableListOf<NsdManager.DiscoveryListener>()

        for (type in serviceTypes) {
            val listener = object : NsdManager.DiscoveryListener {
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                    Log.w(TAG, "NSD start failed for $type: $errorCode")
                }

                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
                override fun onDiscoveryStarted(serviceType: String) = Unit
                override fun onDiscoveryStopped(serviceType: String) = Unit
                override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit

                override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                    if (!active.get()) return
                    synchronized(resolveLock) {
                        pending.addLast(type to serviceInfo)
                    }
                    resolveNext()
                }
            }
            try {
                nsdManager.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener)
                activeListeners.add(listener)
            } catch (e: Exception) {
                Log.w(TAG, "discoverServices failed for $type: ${e.message}")
            }
        }

        try {
            delay(durationMs)
        } finally {
            active.set(false)
            for (l in activeListeners) {
                try {
                    nsdManager.stopServiceDiscovery(l)
                } catch (_: Exception) {
                }
            }
            try {
                if (multicastLock?.isHeld == true) {
                    multicastLock.release()
                }
            } catch (_: Exception) {
            }
        }

        return found.values.sortedWith(
            compareByDescending<DiscoveredAndroidTv> { it.hasAtvV2 }.thenBy { it.name.lowercase() }
        )
    }

    companion object {
        private const val TAG = "AtvDiscoveryHelper"
        private const val SERVICE_ATV_V2 = "_androidtvremote2._tcp."
        private const val SERVICE_ATV_V1 = "_androidtvremote._tcp."
    }
}
