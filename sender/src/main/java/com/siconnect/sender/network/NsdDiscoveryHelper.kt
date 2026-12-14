package com.siconnect.sender.network

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.util.Log
import com.siconnect.shared.SiConnectConfig
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet4Address
import java.nio.charset.StandardCharsets
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

data class DiscoveredTv(
    val hostIp: String,
    val port: Int,
    val pin: String,
    val serviceName: String
)

/**
 * Resolves a 6-digit PIN into a local Android TV's LAN IPv4 address and TCP port
 * by discovering _lowlatencycast._tcp services via Android NsdManager.
 */
class NsdDiscoveryHelper(context: Context) {
    private val appContext = context.applicationContext
    private val nsdManager = appContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager

    suspend fun findTvByPin(targetPin: String, timeoutMs: Long = 6_000L): DiscoveredTv? {
        return withTimeoutOrNull(timeoutMs) {
            discoverSingleMatch(targetPin)
        }
    }

    /**
     * Automatically discovers the first active SiConnect TV receiver on the local network
     * along with its current IP, TCP port, and 6-digit PIN.
     */
    suspend fun findAnyTv(timeoutMs: Long = 2_500L): DiscoveredTv? {
        return withTimeoutOrNull(timeoutMs) {
            discoverSingleMatch(targetPin = null)
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun discoverSingleMatch(targetPin: String?): DiscoveredTv? =
        suspendCancellableCoroutine { continuation ->
            val finished = AtomicBoolean(false)
            val resolveLock = Any()
            val pendingQueue = ArrayDeque<NsdServiceInfo>()
            var resolving = false

            val multicastLock = try {
                wifiManager?.createMulticastLock("SiConnectNsdDiscovery")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            } catch (_: Exception) {
                null
            }

            var discoveryListener: NsdManager.DiscoveryListener? = null

            fun cleanup() {
                discoveryListener?.let { listener ->
                    discoveryListener = null
                    try {
                        nsdManager.stopServiceDiscovery(listener)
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

            fun complete(result: DiscoveredTv?) {
                if (finished.compareAndSet(false, true)) {
                    cleanup()
                    if (continuation.isActive) {
                        continuation.resume(result)
                    }
                }
            }

            fun resolveNext() {
                val nextInfo = synchronized(resolveLock) {
                    if (resolving || finished.get() || pendingQueue.isEmpty()) return
                    resolving = true
                    pendingQueue.removeFirst()
                }

                try {
                    nsdManager.resolveService(nextInfo, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                            Log.w(TAG, "NSD resolve failed for ${serviceInfo.serviceName}: code=$errorCode")
                            synchronized(resolveLock) { resolving = false }
                            resolveNext()
                        }

                        override fun onServiceResolved(resolved: NsdServiceInfo) {
                            val serviceName = resolved.serviceName.orEmpty()
                            val attrPin = resolved.attributes[SiConnectConfig.NSD_ATTR_PIN]
                                ?.let { String(it, StandardCharsets.UTF_8).trim() }
                            val namePin = serviceName
                                .removePrefix(SiConnectConfig.NSD_SERVICE_NAME_PREFIX)
                                .take(6)
                            val matchedPin = if (targetPin == null) {
                                when {
                                    attrPin != null && attrPin.length == 6 && attrPin.all { it.isDigit() } -> attrPin
                                    namePin.length == 6 && namePin.all { it.isDigit() } -> namePin
                                    else -> null
                                }
                            } else {
                                when {
                                    attrPin == targetPin -> attrPin
                                    namePin == targetPin -> namePin
                                    else -> null
                                }
                            }

                            val host = resolved.host
                            val ipv4 = if (host is Inet4Address) host.hostAddress else host?.hostAddress
                            val attrPort = resolved.attributes[SiConnectConfig.NSD_ATTR_PORT]
                                ?.let { String(it, StandardCharsets.UTF_8).trim().toIntOrNull() }
                            val port = attrPort ?: resolved.port

                            if (matchedPin != null && !ipv4.isNullOrBlank() && port in 1..65535) {
                                Log.i(TAG, "Matched TV via NSD: $ipv4:$port (PIN $matchedPin)")
                                complete(
                                    DiscoveredTv(
                                        hostIp = ipv4,
                                        port = port,
                                        pin = matchedPin,
                                        serviceName = serviceName
                                    )
                                )
                                return
                            }

                            synchronized(resolveLock) { resolving = false }
                            resolveNext()
                        }
                    })
                } catch (e: Exception) {
                    Log.w(TAG, "Exception invoking resolveService: ${e.message}")
                    synchronized(resolveLock) { resolving = false }
                    resolveNext()
                }
            }

            val listener = object : NsdManager.DiscoveryListener {
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                    Log.e(TAG, "NSD start discovery failed: $errorCode")
                    complete(null)
                }

                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                    Log.w(TAG, "NSD stop discovery failed: $errorCode")
                }

                override fun onDiscoveryStarted(serviceType: String) {
                    Log.d(TAG, "NSD discovery started for $serviceType")
                }

                override fun onDiscoveryStopped(serviceType: String) {
                    Log.d(TAG, "NSD discovery stopped")
                }

                override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                    if (finished.get()) return
                    val normalizedType = serviceInfo.serviceType.orEmpty().trimEnd('.')
                    if (!normalizedType.equals(SiConnectConfig.NSD_SERVICE_TYPE_RAW, ignoreCase = true)) {
                        return
                    }
                    synchronized(resolveLock) {
                        // Prioritize services whose name already contains the target PIN
                        if (targetPin != null && serviceInfo.serviceName.orEmpty().contains(targetPin)) {
                            pendingQueue.addFirst(serviceInfo)
                        } else {
                            pendingQueue.addLast(serviceInfo)
                        }
                    }
                    resolveNext()
                }

                override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                    Log.d(TAG, "NSD service lost: ${serviceInfo.serviceName}")
                }
            }

            discoveryListener = listener
            continuation.invokeOnCancellation {
                finished.set(true)
                cleanup()
            }

            try {
                nsdManager.discoverServices(
                    SiConnectConfig.NSD_SERVICE_TYPE,
                    NsdManager.PROTOCOL_DNS_SD,
                    listener
                )
            } catch (e: Exception) {
                Log.e(TAG, "discoverServices failed", e)
                complete(null)
            }
        }

    companion object {
        private const val TAG = "NsdDiscoveryHelper"
    }
}
