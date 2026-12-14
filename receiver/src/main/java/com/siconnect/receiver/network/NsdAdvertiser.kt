package com.siconnect.receiver.network

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.util.Log
import com.siconnect.shared.SiConnectConfig

/**
 * Broadcasts the TV receiver over LAN via mDNS / NSD (_lowlatencycast._tcp)
 * carrying both TXT attributes {pin, tcpPort} and a PIN-suffixed service name
 * for maximum compatibility across Android TV / TV Box vendors.
 */
class NsdAdvertiser(
    context: Context,
    private val onStateChanged: (registered: Boolean, infoText: String) -> Unit
) {
    private val appContext = context.applicationContext
    private val nsdManager = appContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager

    private var multicastLock: WifiManager.MulticastLock? = null
    private var registrationListener: NsdManager.RegistrationListener? = null
    @Volatile
    private var isRegistered = false

    @Synchronized
    fun startAdvertising(pin: String, tcpPort: Int) {
        stopAdvertising()

        acquireMulticastLock()

        val serviceInfo = NsdServiceInfo().apply {
            serviceName = "${SiConnectConfig.NSD_SERVICE_NAME_PREFIX}$pin"
            serviceType = SiConnectConfig.NSD_SERVICE_TYPE
            port = tcpPort
            setAttribute(SiConnectConfig.NSD_ATTR_PIN, pin)
            setAttribute(SiConnectConfig.NSD_ATTR_PORT, tcpPort.toString())
        }

        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                isRegistered = true
                Log.i(TAG, "NSD registered: ${info.serviceName} on port $tcpPort")
                onStateChanged(true, "mDNS đang hoạt động (${SiConnectConfig.NSD_SERVICE_TYPE_RAW})")
            }

            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                isRegistered = false
                Log.e(TAG, "NSD registration failed: code=$errorCode")
                onStateChanged(false, "Lỗi phát sóng mDNS (mã $errorCode) — vẫn dùng được mã QR")
            }

            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {
                isRegistered = false
                Log.i(TAG, "NSD unregistered: ${serviceInfo.serviceName}")
            }

            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "NSD unregistration failed: code=$errorCode")
            }
        }

        registrationListener = listener
        try {
            nsdManager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to register NSD service", e)
            registrationListener = null
            onStateChanged(false, "Không thể bật mDNS — hãy quét mã QR")
        }
    }

    @Synchronized
    fun stopAdvertising() {
        val listener = registrationListener
        registrationListener = null
        if (listener != null) {
            try {
                nsdManager.unregisterService(listener)
            } catch (e: Exception) {
                Log.w(TAG, "Ignored NSD unregister error: ${e.message}")
            }
        }
        isRegistered = false
        releaseMulticastLock()
    }

    private fun acquireMulticastLock() {
        try {
            if (multicastLock == null) {
                multicastLock = wifiManager?.createMulticastLock("SiConnectNsdAdvertiser")?.apply {
                    setReferenceCounted(false)
                }
            }
            if (multicastLock?.isHeld == false) {
                multicastLock?.acquire()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not acquire multicast lock: ${e.message}")
        }
    }

    private fun releaseMulticastLock() {
        try {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
            }
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val TAG = "NsdAdvertiser"
    }
}
