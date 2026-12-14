package com.siconnect.sender.remote

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.util.Log
import kotlinx.coroutines.delay
import java.net.Inet4Address
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

data class DiscoveredAndroidTv(
    val name: String,
    val hostIp: String,
    val port: Int
)

/**
 * Discovers Android TV / Google TV / ATV ROM devices on LAN advertising `_androidtvremote2._tcp.`.
 */
class AndroidTvDiscoveryHelper(context: Context) {
    private val appContext = context.applicationContext
    private val nsdManager = appContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager

    @Suppress("DEPRECATION")
    suspend fun discoverDevices(durationMs: Long = 3_500L): List<DiscoveredAndroidTv> {
        val found = ConcurrentHashMap<String, DiscoveredAndroidTv>()
        val resolveLock = Any()
        val pending = ArrayDeque<NsdServiceInfo>()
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
            try {
                nsdManager.resolveService(next, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                        synchronized(resolveLock) { resolving = false }
                        resolveNext()
                    }

                    override fun onServiceResolved(resolved: NsdServiceInfo) {
                        val host = resolved.host
                        val ip = if (host is Inet4Address) host.hostAddress else host?.hostAddress
                        val name = resolved.serviceName.orEmpty().ifBlank { ip.orEmpty() }
                        val port = if (resolved.port in 1..65535) resolved.port else AndroidTvRemoteClient.REMOTE_PORT
                        if (!ip.isNullOrBlank()) {
                            found[ip] = DiscoveredAndroidTv(name = name, hostIp = ip, port = port)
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

        val listener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "ATV NSD start failed: $errorCode")
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onDiscoveryStarted(serviceType: String) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!active.get()) return
                synchronized(resolveLock) {
                    pending.addLast(serviceInfo)
                }
                resolveNext()
            }
        }

        try {
            nsdManager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
            delay(durationMs)
        } catch (e: Exception) {
            Log.w(TAG, "ATV NSD discovery error: ${e.message}")
        } finally {
            active.set(false)
            try {
                nsdManager.stopServiceDiscovery(listener)
            } catch (_: Exception) {
            }
            try {
                if (multicastLock?.isHeld == true) {
                    multicastLock.release()
                }
            } catch (_: Exception) {
            }
        }

        return found.values.sortedBy { it.name.lowercase() }
    }

    companion object {
        private const val TAG = "AtvDiscoveryHelper"
        private const val SERVICE_TYPE = "_androidtvremote2._tcp."
    }
}
