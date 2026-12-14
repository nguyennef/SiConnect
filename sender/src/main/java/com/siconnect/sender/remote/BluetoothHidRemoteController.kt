package com.siconnect.sender.remote

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Turns the Android phone (Android 9+ / API 28+) into a real composite Bluetooth HID peripheral
 * (Keyboard + Relative Mouse Touchpad + Consumer Control Media/Nav Remote) that works on ANY
 * TV Box (Android TV / ROM ATV / AOSP Android Box) without installing anything extra on the TV.
 */
@RequiresApi(Build.VERSION_CODES.P)
class BluetoothHidRemoteController(
    context: Context,
    private val listener: Listener
) {
    interface Listener {
        fun onBluetoothStateChanged(connected: Boolean, deviceName: String?, statusText: String)
    }

    private val appContext = context.applicationContext
    private val bluetoothManager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter? get() = bluetoothManager?.adapter
    private val executor = Executors.newSingleThreadExecutor()

    private val registered = AtomicBoolean(false)
    @Volatile
    private var hidDevice: BluetoothHidDevice? = null
    @Volatile
    private var connectedHost: BluetoothDevice? = null

    private val hidCallback = object : BluetoothHidDevice.Callback() {
        @SuppressLint("MissingPermission")
        override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, registeredNow: Boolean) {
            registered.set(registeredNow)
            Log.i(TAG, "HID app registered=$registeredNow, plugged=${pluggedDevice?.name}")
            if (registeredNow) {
                if (pluggedDevice != null) {
                    hidDevice?.connect(pluggedDevice)
                } else {
                    listener.onBluetoothStateChanged(
                        connected = false,
                        deviceName = null,
                        statusText = "Bluetooth HID đã sẵn sàng — chọn TV Box đã ghép đôi để kết nối"
                    )
                }
            } else {
                connectedHost = null
                listener.onBluetoothStateChanged(
                    connected = false,
                    deviceName = null,
                    statusText = "Bluetooth HID chưa đăng ký"
                )
            }
        }

        @SuppressLint("MissingPermission")
        override fun onConnectionStateChanged(device: BluetoothDevice?, state: Int) {
            val name = device?.name ?: device?.address ?: "TV Box"
            when (state) {
                BluetoothProfile.STATE_CONNECTED -> {
                    connectedHost = device
                    listener.onBluetoothStateChanged(
                        connected = true,
                        deviceName = name,
                        statusText = "Đã kết nối Bluetooth HID với $name (Remote + Chuột + Phím)"
                    )
                }
                BluetoothProfile.STATE_CONNECTING -> {
                    listener.onBluetoothStateChanged(
                        connected = false,
                        deviceName = name,
                        statusText = "Đang kết nối Bluetooth tới $name..."
                    )
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    if (connectedHost?.address == device?.address) {
                        connectedHost = null
                    }
                    listener.onBluetoothStateChanged(
                        connected = false,
                        deviceName = null,
                        statusText = "Đã ngắt kết nối Bluetooth ($name)"
                    )
                }
            }
        }
    }

    private val serviceListener = object : BluetoothProfile.ServiceListener {
        @SuppressLint("MissingPermission")
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            if (profile != BluetoothProfile.HID_DEVICE) return
            val deviceProxy = proxy as? BluetoothHidDevice ?: return
            hidDevice = deviceProxy

            val sdp = BluetoothHidDeviceAppSdpSettings(
                "SiConnect Remote",
                "SiConnect TV Remote, Mouse & Keyboard",
                "SiConnect",
                BluetoothHidDevice.SUBCLASS1_COMBO,
                HID_REPORT_DESCRIPTOR
            )
            try {
                val ok = deviceProxy.registerApp(sdp, null, null, executor, hidCallback)
                if (!ok) {
                    listener.onBluetoothStateChanged(
                        connected = false,
                        deviceName = null,
                        statusText = "Không thể đăng ký Bluetooth HID (hãy đảm bảo Bluetooth đang bật)"
                    )
                }
            } catch (e: Exception) {
                Log.e(TAG, "registerApp failed", e)
                listener.onBluetoothStateChanged(
                    connected = false,
                    deviceName = null,
                    statusText = "Lỗi khởi tạo Bluetooth HID: ${e.message}"
                )
            }
        }

        override fun onServiceDisconnected(profile: Int) {
            if (profile == BluetoothProfile.HID_DEVICE) {
                hidDevice = null
                connectedHost = null
                registered.set(false)
                listener.onBluetoothStateChanged(false, null, "Dịch vụ Bluetooth HID đã ngắt")
            }
        }
    }

    fun isBluetoothEnabled(): Boolean = bluetoothAdapter?.isEnabled == true

    fun isConnected(): Boolean = connectedHost != null && hidDevice != null

    @SuppressLint("MissingPermission")
    fun startProfile() {
        val adapter = bluetoothAdapter
        if (adapter == null) {
            listener.onBluetoothStateChanged(false, null, "Thiết bị không hỗ trợ Bluetooth")
            return
        }
        if (!adapter.isEnabled) {
            listener.onBluetoothStateChanged(false, null, "Vui lòng bật Bluetooth trên điện thoại")
            return
        }
        if (hidDevice != null && registered.get()) {
            val host = connectedHost
            if (host != null) {
                listener.onBluetoothStateChanged(
                    true,
                    host.name ?: host.address,
                    "Đã kết nối Bluetooth HID với ${host.name ?: host.address}"
                )
            } else {
                listener.onBluetoothStateChanged(
                    false,
                    null,
                    "Bluetooth HID đã sẵn sàng — chọn TV Box đã ghép đôi để kết nối"
                )
            }
            return
        }
        adapter.getProfileProxy(appContext, serviceListener, BluetoothProfile.HID_DEVICE)
    }

    @SuppressLint("MissingPermission")
    fun getBondedDevices(): List<BluetoothDevice> {
        return bluetoothAdapter?.bondedDevices
            ?.sortedBy { (it.name ?: it.address).lowercase() }
            ?: emptyList()
    }

    @SuppressLint("MissingPermission")
    fun connectToDevice(device: BluetoothDevice) {
        val proxy = hidDevice
        if (proxy == null || !registered.get()) {
            startProfile()
            listener.onBluetoothStateChanged(
                false,
                null,
                "Đang khởi tạo Bluetooth HID — hãy bấm kết nối lại sau 1 giây"
            )
            return
        }
        try {
            proxy.connect(device)
        } catch (e: Exception) {
            Log.w(TAG, "HID connect error", e)
            listener.onBluetoothStateChanged(false, null, "Không kết nối được: ${e.message}")
        }
    }

    @SuppressLint("MissingPermission")
    fun disconnectHost() {
        val host = connectedHost ?: return
        try {
            hidDevice?.disconnect(host)
        } catch (_: Exception) {
        }
        connectedHost = null
    }

    @SuppressLint("MissingPermission")
    fun release() {
        val proxy = hidDevice
        hidDevice = null
        connectedHost = null
        registered.set(false)
        if (proxy != null) {
            try {
                proxy.unregisterApp()
            } catch (_: Exception) {
            }
            try {
                bluetoothAdapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, proxy)
            } catch (_: Exception) {
            }
        }
        executor.shutdownNow()
    }

    // --- Input Sending Methods ---

    @SuppressLint("MissingPermission")
    fun sendKeyboardKey(usageId: Int, modifier: Int = 0) {
        val host = connectedHost ?: return
        val proxy = hidDevice ?: return
        executor.execute {
            try {
                val down = byteArrayOf(
                    modifier.toByte(),
                    0,
                    usageId.toByte(),
                    0, 0, 0, 0, 0
                )
                val up = ByteArray(8)
                proxy.sendReport(host, REPORT_ID_KEYBOARD, down)
                Thread.sleep(18)
                proxy.sendReport(host, REPORT_ID_KEYBOARD, up)
            } catch (e: Exception) {
                Log.w(TAG, "sendKeyboardKey failed: ${e.message}")
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun sendConsumerKey(usage16: Int) {
        val host = connectedHost ?: return
        val proxy = hidDevice ?: return
        executor.execute {
            try {
                val down = byteArrayOf(
                    (usage16 and 0xFF).toByte(),
                    ((usage16 ushr 8) and 0xFF).toByte()
                )
                val up = byteArrayOf(0, 0)
                proxy.sendReport(host, REPORT_ID_CONSUMER, down)
                Thread.sleep(24)
                proxy.sendReport(host, REPORT_ID_CONSUMER, up)
            } catch (e: Exception) {
                Log.w(TAG, "sendConsumerKey failed: ${e.message}")
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun sendMouseMove(dx: Int, dy: Int, wheel: Int = 0, buttons: Int = 0) {
        val host = connectedHost ?: return
        val proxy = hidDevice ?: return
        val report = byteArrayOf(
            buttons.toByte(),
            dx.coerceIn(-127, 127).toByte(),
            dy.coerceIn(-127, 127).toByte(),
            wheel.coerceIn(-127, 127).toByte()
        )
        executor.execute {
            try {
                proxy.sendReport(host, REPORT_ID_MOUSE, report)
            } catch (e: Exception) {
                Log.w(TAG, "sendMouseMove failed: ${e.message}")
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun sendMouseClick(rightButton: Boolean = false) {
        val host = connectedHost ?: return
        val proxy = hidDevice ?: return
        val btn = if (rightButton) 0x02 else 0x01
        executor.execute {
            try {
                proxy.sendReport(host, REPORT_ID_MOUSE, byteArrayOf(btn.toByte(), 0, 0, 0))
                Thread.sleep(25)
                proxy.sendReport(host, REPORT_ID_MOUSE, byteArrayOf(0, 0, 0, 0))
            } catch (e: Exception) {
                Log.w(TAG, "sendMouseClick failed: ${e.message}")
            }
        }
    }

    /**
     * Sends numeric channel digits (e.g. "5", "12") followed by Enter directly to the active TV app.
     */
    @SuppressLint("MissingPermission")
    fun sendChannelDigits(digits: String) {
        val clean = digits.filter { it.isDigit() }
        if (clean.isEmpty()) return
        sendAsciiText(clean, pressEnterAfter = true)
    }

    /**
     * Triggers Android TV Search (AC Search 0x0221), waits briefly for the search box to open,
     * types the ASCII query, and presses Enter — works on any TV Box over Bluetooth HID!
     */
    @SuppressLint("MissingPermission")
    fun sendSearchAndSubmit(asciiQuery: String) {
        val host = connectedHost ?: return
        val proxy = hidDevice ?: return
        executor.execute {
            try {
                // 1. Open TV Search (Consumer AC Search = 0x0221)
                val down = byteArrayOf(
                    (CONSUMER_SEARCH and 0xFF).toByte(),
                    ((CONSUMER_SEARCH ushr 8) and 0xFF).toByte()
                )
                proxy.sendReport(host, REPORT_ID_CONSUMER, down)
                Thread.sleep(28)
                proxy.sendReport(host, REPORT_ID_CONSUMER, byteArrayOf(0, 0))
                if (asciiQuery.isBlank()) return@execute

                // 2. Wait for Android TV search input bar to gain focus
                Thread.sleep(550)

                // 3. Type query characters
                for (ch in asciiQuery) {
                    val mapping = charToHidUsage(ch) ?: continue
                    val kDown = byteArrayOf(mapping.first.toByte(), 0, mapping.second.toByte(), 0, 0, 0, 0, 0)
                    proxy.sendReport(host, REPORT_ID_KEYBOARD, kDown)
                    Thread.sleep(16)
                    proxy.sendReport(host, REPORT_ID_KEYBOARD, ByteArray(8))
                    Thread.sleep(16)
                }

                // 4. Press Enter to launch / search
                Thread.sleep(120)
                proxy.sendReport(host, REPORT_ID_KEYBOARD, byteArrayOf(0, 0, KEY_ENTER.toByte(), 0, 0, 0, 0, 0))
                Thread.sleep(24)
                proxy.sendReport(host, REPORT_ID_KEYBOARD, ByteArray(8))
            } catch (e: Exception) {
                Log.w(TAG, "sendSearchAndSubmit failed: ${e.message}")
            }
        }
    }

    /**
     * Types an ASCII string via USB HID keyboard keystrokes and optionally presses Enter.
     */
    @SuppressLint("MissingPermission")
    fun sendAsciiText(text: String, pressEnterAfter: Boolean = false) {
        val host = connectedHost ?: return
        val proxy = hidDevice ?: return
        if (text.isEmpty()) return

        executor.execute {
            for (ch in text) {
                val mapping = charToHidUsage(ch) ?: continue
                try {
                    val down = byteArrayOf(mapping.first.toByte(), 0, mapping.second.toByte(), 0, 0, 0, 0, 0)
                    val up = ByteArray(8)
                    proxy.sendReport(host, REPORT_ID_KEYBOARD, down)
                    Thread.sleep(14)
                    proxy.sendReport(host, REPORT_ID_KEYBOARD, up)
                    Thread.sleep(14)
                } catch (_: Exception) {
                    break
                }
            }
            if (pressEnterAfter) {
                try {
                    Thread.sleep(80)
                    proxy.sendReport(host, REPORT_ID_KEYBOARD, byteArrayOf(0, 0, KEY_ENTER.toByte(), 0, 0, 0, 0, 0))
                    Thread.sleep(20)
                    proxy.sendReport(host, REPORT_ID_KEYBOARD, ByteArray(8))
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun charToHidUsage(c: Char): Pair<Int, Int>? {
        val shift = 0x02
        return when (c) {
            in 'a'..'z' -> 0 to (0x04 + (c - 'a'))
            in 'A'..'Z' -> shift to (0x04 + (c - 'A'))
            in '1'..'9' -> 0 to (0x1E + (c - '1'))
            '0' -> 0 to 0x27
            '\n' -> 0 to KEY_ENTER
            ' ' -> 0 to 0x2C
            '-' -> 0 to 0x2D
            '_' -> shift to 0x2D
            '=' -> 0 to 0x2E
            '+' -> shift to 0x2E
            '[' -> 0 to 0x2F
            '{' -> shift to 0x2F
            ']' -> 0 to 0x30
            '}' -> shift to 0x30
            '\\' -> 0 to 0x31
            '|' -> shift to 0x31
            ';' -> 0 to 0x33
            ':' -> shift to 0x33
            '\'' -> 0 to 0x34
            '"' -> shift to 0x34
            ',' -> 0 to 0x36
            '<' -> shift to 0x36
            '.' -> 0 to 0x37
            '>' -> shift to 0x37
            '/' -> 0 to 0x38
            '?' -> shift to 0x38
            '!' -> shift to 0x1E
            '@' -> shift to 0x1F
            '#' -> shift to 0x20
            '$' -> shift to 0x21
            '%' -> shift to 0x22
            '^' -> shift to 0x23
            '&' -> shift to 0x24
            '*' -> shift to 0x25
            '(' -> shift to 0x26
            ')' -> shift to 0x27
            else -> null
        }
    }

    companion object {
        private const val TAG = "BtHidRemote"

        private const val REPORT_ID_KEYBOARD = 1
        private const val REPORT_ID_MOUSE = 2
        private const val REPORT_ID_CONSUMER = 3

        // USB HID Keyboard Usage IDs (Page 0x07)
        const val KEY_ENTER = 0x28
        const val KEY_ESCAPE = 0x29
        const val KEY_BACKSPACE = 0x2A
        const val KEY_RIGHT = 0x4F
        const val KEY_LEFT = 0x50
        const val KEY_DOWN = 0x51
        const val KEY_UP = 0x52

        // USB HID Consumer Control Usage IDs (Page 0x0C)
        const val CONSUMER_POWER = 0x0030
        const val CONSUMER_MENU = 0x0040
        const val CONSUMER_PLAY_PAUSE = 0x00CD
        const val CONSUMER_VOICE_COMMAND = 0x00CF
        const val CONSUMER_MUTE = 0x00E2
        const val CONSUMER_VOL_UP = 0x00E9
        const val CONSUMER_VOL_DOWN = 0x00EA
        const val CONSUMER_SEARCH = 0x0221
        const val CONSUMER_HOME = 0x0223
        const val CONSUMER_BACK = 0x0224

        // Composite USB HID Descriptor: Report 1 = Keyboard, Report 2 = Mouse, Report 3 = Consumer Control
        private val HID_REPORT_DESCRIPTOR = byteArrayOf(
            // Report ID 1: Keyboard
            0x05, 0x01,
            0x09, 0x06,
            0xA1.toByte(), 0x01,
            0x85.toByte(), 0x01,
            0x05, 0x07,
            0x19, 0xE0.toByte(),
            0x29, 0xE7.toByte(),
            0x15, 0x00,
            0x25, 0x01,
            0x75, 0x01,
            0x95.toByte(), 0x08,
            0x81.toByte(), 0x02,
            0x95.toByte(), 0x01,
            0x75, 0x08,
            0x81.toByte(), 0x01,
            0x95.toByte(), 0x06,
            0x75, 0x08,
            0x15, 0x00,
            0x25, 0x65,
            0x05, 0x07,
            0x19, 0x00,
            0x29, 0x65,
            0x81.toByte(), 0x00,
            0xC0.toByte(),

            // Report ID 2: Relative Mouse + Wheel
            0x05, 0x01,
            0x09, 0x02,
            0xA1.toByte(), 0x01,
            0x85.toByte(), 0x02,
            0x09, 0x01,
            0xA1.toByte(), 0x00,
            0x05, 0x09,
            0x19, 0x01,
            0x29, 0x03,
            0x15, 0x00,
            0x25, 0x01,
            0x95.toByte(), 0x03,
            0x75, 0x01,
            0x81.toByte(), 0x02,
            0x95.toByte(), 0x01,
            0x75, 0x05,
            0x81.toByte(), 0x01,
            0x05, 0x01,
            0x09, 0x30,
            0x09, 0x31,
            0x09, 0x38,
            0x15, 0x81.toByte(),
            0x25, 0x7F,
            0x75, 0x08,
            0x95.toByte(), 0x03,
            0x81.toByte(), 0x06,
            0xC0.toByte(),
            0xC0.toByte(),

            // Report ID 3: Consumer Control (Home, Back, Volume, Mute, Play/Pause, Power, Menu)
            0x05, 0x0C,
            0x09, 0x01,
            0xA1.toByte(), 0x01,
            0x85.toByte(), 0x03,
            0x15, 0x00,
            0x26, 0xFF.toByte(), 0x03,
            0x19, 0x00,
            0x2A, 0xFF.toByte(), 0x03,
            0x75, 0x10,
            0x95.toByte(), 0x01,
            0x81.toByte(), 0x00,
            0xC0.toByte()
        )
    }
}
