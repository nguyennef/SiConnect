package com.siconnect.sender.remote

import android.content.Context
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.IOException
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLSocket

/**
 * Pure-Kotlin Android TV Remote Protocol v2 client:
 * - TLS Pairing handshake on TCP port 6467 (6-character hex code displayed on TV)
 * - TLS Remote Control session on TCP port 6466 (D-Pad, Home, Back, Volume, Power, Media, Text/IME)
 */
class AndroidTvRemoteClient(
    context: Context,
    private val listener: Listener
) {
    private val appContext = context.applicationContext
    interface Listener {
        fun onStatusChanged(connected: Boolean, message: String)
        fun onPairingCodeRequested(tvHost: String)
        fun onPairingCompleted(tvHost: String)
        fun onError(message: String)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writeLock = Any()

    @Volatile
    private var pairingSocket: SSLSocket? = null

    @Volatile
    private var remoteSocket: SSLSocket? = null

    @Volatile
    private var connectedHost: String? = null

    private val remoteConnected = AtomicBoolean(false)
    private val activeFeatures = AtomicInteger(DEFAULT_FEATURES)
    private val imeCounter = AtomicInteger(0)
    private val imeFieldCounter = AtomicInteger(0)

    fun isConnected(): Boolean = remoteConnected.get() && remoteSocket?.isClosed == false

    /**
     * Step 1 of pairing: connect to TV port 6467 so the TV displays a 6-character hex PIN.
     */
    fun startPairing(host: String) {
        val cleanHost = host.trim()
        if (cleanHost.isBlank()) {
            listener.onError("Vui lòng nhập địa chỉ IP của TV Box")
            return
        }

        scope.launch {
            disconnectRemote()
            closePairingSocket()
            listener.onStatusChanged(false, "Đang gửi yêu cầu ghép đôi tới $cleanHost...")

            try {
                val sslContext = AndroidTvCertManager.createSslContext(appContext)
                val sock = (sslContext.socketFactory.createSocket() as SSLSocket).apply {
                    connect(InetSocketAddress(cleanHost, PAIRING_PORT), CONNECT_TIMEOUT_MS)
                    soTimeout = PAIRING_READ_TIMEOUT_MS
                    tcpNoDelay = true
                    startHandshake()
                }
                pairingSocket = sock
                val input = sock.inputStream
                val output = sock.outputStream

                // 1. Send PairingRequest (field 10)
                val reqBytes = MiniProtobuf.Writer().apply {
                    writeIntField(1, 2) // protocol_version = 2
                    writeIntField(2, STATUS_OK)
                    writeMessageField(10) {
                        writeStringField(1, "atvremote") // service_name
                        writeStringField(2, "SiConnect") // clean ASCII client_name
                    }
                }.toByteArray()
                MiniProtobuf.writeDelimited(output, reqBytes)

                // Loop through PairingRequestAck(11) -> Options(20) -> ConfigurationAck(31)
                var readyForPin = false
                var lastStep = "PairingRequest"
                while (!readyForPin) {
                    val raw = MiniProtobuf.readDelimited(input)
                        ?: throw IOException("TV đã đóng kết nối ở bước $lastStep")
                    val fields = MiniProtobuf.parseFields(raw)
                    val tvProto = fields.firstOrNull { it.number == 1 }?.asInt() ?: -1
                    val status = fields.firstOrNull { it.number == 2 }?.asInt() ?: STATUS_ERROR
                    if (status != STATUS_OK) {
                        throw IOException(
                            "TV từ chối ở bước $lastStep (mã $status, proto=$tvProto). " +
                                "Thử vào Cài đặt TV → Ứng dụng hệ thống → Android TV Remote Service → Xóa dữ liệu, hoặc dùng tab Bluetooth (Chuột)."
                        )
                    }

                    when {
                        fields.any { it.number == 11 } -> {
                            lastStep = "Options"
                            // PairingRequestAck -> send Options (field 20)
                            val optBytes = MiniProtobuf.Writer().apply {
                                writeIntField(1, 2)
                                writeIntField(2, STATUS_OK)
                                writeMessageField(20) {
                                    writeMessageField(1) { // input_encodings
                                        writeIntField(1, ENCODING_HEXADECIMAL)
                                        writeIntField(2, 6)
                                    }
                                    writeIntField(3, ROLE_INPUT) // preferred_role
                                }
                            }.toByteArray()
                            MiniProtobuf.writeDelimited(output, optBytes)
                        }
                        fields.any { it.number == 20 } -> {
                            lastStep = "Configuration"
                            // Respect TV's advertised encoding if present, defaulting to HEX / 6
                            var encType = ENCODING_HEXADECIMAL
                            var symLen = 6
                            fields.firstOrNull { it.number == 20 }?.let { optField ->
                                val optSub = MiniProtobuf.parseFields(optField.bytes)
                                val outEnc = optSub.firstOrNull { it.number == 2 } ?: optSub.firstOrNull { it.number == 1 }
                                if (outEnc != null) {
                                    val encSub = MiniProtobuf.parseFields(outEnc.bytes)
                                    encSub.firstOrNull { it.number == 1 }?.asInt()?.let { if (it > 0) encType = it }
                                    encSub.firstOrNull { it.number == 2 }?.asInt()?.let { if (it in 4..8) symLen = it }
                                }
                            }
                            // Options -> send Configuration (field 30)
                            val cfgBytes = MiniProtobuf.Writer().apply {
                                writeIntField(1, 2)
                                writeIntField(2, STATUS_OK)
                                writeMessageField(30) {
                                    writeMessageField(1) { // encoding
                                        writeIntField(1, encType)
                                        writeIntField(2, symLen)
                                    }
                                    writeIntField(2, ROLE_INPUT) // client_role
                                }
                            }.toByteArray()
                            MiniProtobuf.writeDelimited(output, cfgBytes)
                        }
                        fields.any { it.number == 31 } -> {
                            // ConfigurationAck -> TV is now showing the 6-char hex code!
                            readyForPin = true
                        }
                    }
                }

                connectedHost = cleanHost
                listener.onStatusChanged(false, "TV đang hiện mã ghép đôi 6 ký tự — hãy nhập mã trên điện thoại")
                listener.onPairingCodeRequested(cleanHost)
            } catch (e: Exception) {
                Log.w(TAG, "Pairing start failed", e)
                closePairingSocket()
                listener.onError("Không thể ghép đôi với TV ($cleanHost:6467): ${e.message ?: "kiểm tra TV có hỗ trợ Android TV Remote"}")
            }
        }
    }

    /**
     * Step 2 of pairing: verify the 6-character hex code shown on TV and complete certificate pinning.
     */
    fun finishPairing(rawHexCode: String) {
        val code = rawHexCode.trim().uppercase()
        if (code.length != 6 || !code.all { it in '0'..'9' || it in 'A'..'F' }) {
            listener.onError("Mã ghép đôi phải gồm đúng 6 ký tự Hex (0-9, A-F)")
            return
        }

        scope.launch {
            val sock = pairingSocket
            val host = connectedHost
            if (sock == null || sock.isClosed || host.isNullOrBlank()) {
                listener.onError("Phiên ghép đôi đã hết hạn — hãy bấm Ghép đôi lại")
                return@launch
            }

            try {
                val clientCert = AndroidTvCertManager.ensureCertificate(appContext)
                val (clientMod, clientExp) = AndroidTvCertManager.extractRsaUnsignedBytes(clientCert)

                val peerCert = sock.session.peerCertificates.firstOrNull() as? X509Certificate
                    ?: throw IOException("Không đọc được chứng chỉ TLS của TV")
                val (serverMod, serverExp) = AndroidTvCertManager.extractRsaUnsignedBytes(peerCert)

                val codeTailBytes = hexToBytes(code.substring(2))
                val expectedFirstByte = code.substring(0, 2).toInt(16).toByte()

                val sha256 = MessageDigest.getInstance("SHA-256").apply {
                    update(clientMod)
                    update(clientExp)
                    update(serverMod)
                    update(serverExp)
                    update(codeTailBytes)
                }.digest()

                if (sha256[0] != expectedFirstByte) {
                    listener.onError("Mã ghép đôi không khớp — hãy kiểm tra lại 6 ký tự trên màn hình TV")
                    return@launch
                }

                // Send Secret (field 40)
                val secretMsg = MiniProtobuf.Writer().apply {
                    writeIntField(1, 2)
                    writeIntField(2, STATUS_OK)
                    writeMessageField(40) {
                        writeBytesField(1, sha256)
                    }
                }.toByteArray()
                MiniProtobuf.writeDelimited(sock.outputStream, secretMsg)

                val ackRaw = MiniProtobuf.readDelimited(sock.inputStream)
                    ?: throw IOException("TV đã đóng kết nối khi xác nhận mã")
                val ackFields = MiniProtobuf.parseFields(ackRaw)
                val status = ackFields.firstOrNull { it.number == 2 }?.asInt() ?: STATUS_ERROR
                if (status != STATUS_OK || ackFields.none { it.number == 41 }) {
                    throw IOException("Ghép đôi thất bại (mã $status)")
                }

                closePairingSocket()
                listener.onPairingCompleted(host)
                // Automatically connect to Remote Control session on port 6466
                connectRemoteInternal(host)
            } catch (e: Exception) {
                Log.w(TAG, "Finish pairing failed", e)
                closePairingSocket()
                listener.onError("Lỗi xác nhận mã ghép đôi: ${e.message}")
            }
        }
    }

    /**
     * Connects directly to an already-paired Android TV on port 6466.
     */
    fun connectRemote(host: String) {
        val cleanHost = host.trim()
        if (cleanHost.isBlank()) {
            listener.onError("Vui lòng nhập địa chỉ IP của TV Box")
            return
        }
        scope.launch {
            connectRemoteInternal(cleanHost)
        }
    }

    private suspend fun connectRemoteInternal(host: String) {
        disconnectRemote()
        listener.onStatusChanged(false, "Đang kết nối Android TV Remote tới $host...")

        try {
            val sslContext = AndroidTvCertManager.createSslContext(appContext)
            val sock = (sslContext.socketFactory.createSocket() as SSLSocket).apply {
                connect(InetSocketAddress(host, REMOTE_PORT), CONNECT_TIMEOUT_MS)
                soTimeout = REMOTE_READ_TIMEOUT_MS
                tcpNoDelay = true
                keepAlive = true
                startHandshake()
            }

            remoteSocket = sock
            connectedHost = host
            remoteConnected.set(true)
            activeFeatures.set(DEFAULT_FEATURES)

            val input = sock.inputStream
            while (remoteConnected.get() && !sock.isClosed) {
                val raw = MiniProtobuf.readDelimited(input) ?: break
                handleRemoteMessage(raw, host)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Remote connection ended: ${e.message}")
            if (!remoteConnected.get()) return
            val hint = if (e.message?.contains("certificate", ignoreCase = true) == true ||
                e.message?.contains("handshake", ignoreCase = true) == true ||
                e.message?.contains("alert", ignoreCase = true) == true
            ) {
                "TV chưa ghép đôi với điện thoại này — hãy bấm nút \"Ghép đôi TV\" trước!"
            } else {
                "Mất kết nối Remote Wi-Fi ($host): ${e.message ?: "lỗi mạng"}"
            }
            listener.onError(hint)
        } finally {
            val wasConnected = remoteConnected.getAndSet(false)
            closeRemoteSocketQuietly()
            if (wasConnected) {
                listener.onStatusChanged(false, "Đã ngắt kết nối Remote Wi-Fi")
            }
        }
    }

    private fun handleRemoteMessage(raw: ByteArray, host: String) {
        val fields = try {
            MiniProtobuf.parseFields(raw)
        } catch (e: Exception) {
            Log.w(TAG, "Malformed RemoteMessage: ${e.message}")
            return
        }

        // Field 1: RemoteConfigure -> reply with our RemoteConfigure
        fields.firstOrNull { it.number == 1 }?.let { cfgField ->
            val cfgSub = MiniProtobuf.parseFields(cfgField.bytes)
            val serverFeatures = cfgSub.firstOrNull { it.number == 1 }?.asInt() ?: DEFAULT_FEATURES
            val negotiated = DEFAULT_FEATURES and serverFeatures
            activeFeatures.set(if (negotiated != 0) negotiated else (FEATURE_PING or FEATURE_KEY))

            val reply = MiniProtobuf.Writer().apply {
                writeMessageField(1) {
                    writeIntField(1, activeFeatures.get())
                    writeMessageField(2) {
                        writeStringField(1, Build.MODEL)
                        writeStringField(2, Build.MANUFACTURER)
                        writeIntField(3, 1)
                        writeStringField(4, "1")
                        writeStringField(5, "atvremote")
                        writeStringField(6, "1.0.0")
                    }
                }
            }.toByteArray()
            sendRawRemoteMessage(reply)
            return
        }

        // Field 2: RemoteSetActive -> echo active feature mask
        if (fields.any { it.number == 2 }) {
            val reply = MiniProtobuf.Writer().apply {
                writeMessageField(2) {
                    writeIntField(1, activeFeatures.get())
                }
            }.toByteArray()
            sendRawRemoteMessage(reply)
            return
        }

        // Field 8: RemotePingRequest -> reply RemotePingResponse (field 9) immediately!
        fields.firstOrNull { it.number == 8 }?.let { pingField ->
            val pingSub = MiniProtobuf.parseFields(pingField.bytes)
            val val1 = pingSub.firstOrNull { it.number == 1 }?.asInt() ?: 0
            val pong = MiniProtobuf.Writer().apply {
                writeMessageField(9) {
                    writeIntField(1, val1)
                }
            }.toByteArray()
            sendRawRemoteMessage(pong)
            return
        }

        // Field 40: RemoteStart -> session ready!
        if (fields.any { it.number == 40 }) {
            listener.onStatusChanged(true, "Đã kết nối Android TV Remote ($host) — Sẵn sàng điều khiển")
            return
        }

        // Field 20: RemoteImeKeyInject -> capture ime_counter & field_counter
        fields.firstOrNull { it.number == 20 }?.let { imeInject ->
            val sub = MiniProtobuf.parseFields(imeInject.bytes)
            sub.firstOrNull { it.number == 1 }?.let { appInfo ->
                val appSub = MiniProtobuf.parseFields(appInfo.bytes)
                appSub.firstOrNull { it.number == 1 }?.let { imeCounter.set(it.asInt()) }
            }
            sub.firstOrNull { it.number == 2 }?.let { tf ->
                val tfSub = MiniProtobuf.parseFields(tf.bytes)
                tfSub.firstOrNull { it.number == 1 }?.let { imeFieldCounter.set(it.asInt()) }
            }
            return
        }

        // Field 22: RemoteImeShowRequest -> update field_counter
        fields.firstOrNull { it.number == 22 }?.let { imeShow ->
            val sub = MiniProtobuf.parseFields(imeShow.bytes)
            sub.firstOrNull { it.number == 2 }?.let { tf ->
                val tfSub = MiniProtobuf.parseFields(tf.bytes)
                tfSub.firstOrNull { it.number == 1 }?.let { imeFieldCounter.set(it.asInt()) }
            }
            return
        }

        // Field 21: RemoteImeBatchEdit -> capture counters if present
        fields.firstOrNull { it.number == 21 }?.let { batch ->
            val sub = MiniProtobuf.parseFields(batch.bytes)
            sub.firstOrNull { it.number == 1 }?.let { imeCounter.set(it.asInt()) }
            sub.firstOrNull { it.number == 2 }?.let { imeFieldCounter.set(it.asInt()) }
        }
    }

    fun sendKey(keyCode: Int, direction: Int = DIRECTION_SHORT) {
        if (!isConnected()) return
        scope.launch {
            val msg = MiniProtobuf.Writer().apply {
                writeMessageField(10) { // remote_key_inject
                    writeIntField(1, keyCode)
                    writeIntField(2, direction)
                }
            }.toByteArray()
            sendRawRemoteMessage(msg)
        }
    }

    /**
     * Injects text directly into the focused text field on Android TV via RemoteImeBatchEdit.
     */
    fun sendText(text: String) {
        if (text.isEmpty() || !isConnected()) return
        scope.launch {
            val msg = MiniProtobuf.Writer().apply {
                writeMessageField(21) { // remote_ime_batch_edit
                    val c1 = imeCounter.get()
                    val c2 = imeFieldCounter.get()
                    if (c1 != 0) writeIntField(1, c1)
                    if (c2 != 0) writeIntField(2, c2)
                    writeMessageField(3) { // edit_info
                        writeIntField(1, 1) // insert = 1
                        writeMessageField(2) { // text_field_status (RemoteImeObject)
                            writeIntField(1, text.length) // start
                            writeIntField(2, text.length) // end
                            writeStringField(3, text) // value
                        }
                    }
                }
            }.toByteArray()
            sendRawRemoteMessage(msg)
        }
    }

    fun disconnect() {
        closePairingSocket()
        disconnectRemote()
    }

    fun release() {
        disconnect()
        scope.cancel()
    }

    private fun disconnectRemote() {
        remoteConnected.set(false)
        closeRemoteSocketQuietly()
    }

    private fun sendRawRemoteMessage(bytes: ByteArray) {
        val sock = remoteSocket ?: return
        if (sock.isClosed) return
        synchronized(writeLock) {
            try {
                MiniProtobuf.writeDelimited(sock.outputStream, bytes)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to write remote message: ${e.message}")
                disconnectRemote()
            }
        }
    }

    private fun closePairingSocket() {
        val s = pairingSocket
        pairingSocket = null
        try {
            s?.close()
        } catch (_: Exception) {
        }
    }

    private fun closeRemoteSocketQuietly() {
        val s = remoteSocket
        remoteSocket = null
        try {
            s?.close()
        } catch (_: Exception) {
        }
    }

    private fun hexToBytes(hex: String): ByteArray {
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            out[i] = hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return out
    }

    companion object {
        private const val TAG = "AndroidTvRemoteClient"
        const val REMOTE_PORT = 6466
        const val PAIRING_PORT = 6467

        private const val CONNECT_TIMEOUT_MS = 6_000
        private const val PAIRING_READ_TIMEOUT_MS = 60_000
        private const val REMOTE_READ_TIMEOUT_MS = 20_000

        private const val STATUS_OK = 200
        private const val STATUS_ERROR = 400
        private const val ENCODING_HEXADECIMAL = 3
        private const val ROLE_INPUT = 1

        private const val FEATURE_PING = 1 shl 0
        private const val FEATURE_KEY = 1 shl 1
        private const val FEATURE_IME = 1 shl 2
        private const val FEATURE_POWER = 1 shl 5
        private const val FEATURE_VOLUME = 1 shl 6
        private const val FEATURE_APP_LINK = 1 shl 9
        private const val DEFAULT_FEATURES =
            FEATURE_PING or FEATURE_KEY or FEATURE_IME or FEATURE_POWER or FEATURE_VOLUME or FEATURE_APP_LINK

        const val DIRECTION_START_LONG = 1
        const val DIRECTION_END_LONG = 2
        const val DIRECTION_SHORT = 3

        // Android KeyEvent keycodes matching RemoteKeyCode in remotemessage.proto
        const val KEYCODE_HOME = 3
        const val KEYCODE_BACK = 4
        const val KEYCODE_DPAD_UP = 19
        const val KEYCODE_DPAD_DOWN = 20
        const val KEYCODE_DPAD_LEFT = 21
        const val KEYCODE_DPAD_RIGHT = 22
        const val KEYCODE_DPAD_CENTER = 23
        const val KEYCODE_VOLUME_UP = 24
        const val KEYCODE_VOLUME_DOWN = 25
        const val KEYCODE_POWER = 26
        const val KEYCODE_ENTER = 66
        const val KEYCODE_DEL = 67
        const val KEYCODE_MENU = 82
        const val KEYCODE_MEDIA_PLAY_PAUSE = 85
        const val KEYCODE_MEDIA_NEXT = 87
        const val KEYCODE_MEDIA_PREVIOUS = 88
        const val KEYCODE_VOLUME_MUTE = 164
    }
}
