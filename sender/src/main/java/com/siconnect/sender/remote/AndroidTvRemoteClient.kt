package com.siconnect.sender.remote

import android.content.Context
import android.os.Build
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.PushbackInputStream
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLSocket

/**
 * Pure-Kotlin Android TV Remote client supporting BOTH:
 * - Android TV Remote Protocol v2 (modern Google TV / Android TV 11+, varint framing, 6-char hex PIN)
 * - Android TV Remote Protocol v1 (legacy Android TV / custom ATV ROMs like TV360, 4-byte Polo framing, 4-char hex PIN)
 */
class AndroidTvRemoteClient(
    context: Context,
    private val listener: Listener
) {
    interface Listener {
        fun onStatusChanged(connected: Boolean, message: String)
        fun onPairingCodeRequested(tvHost: String, pinLength: Int)
        fun onPairingCompleted(tvHost: String)
        fun onError(message: String)
    }

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("siconnect_atv_proto", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writeLock = Any()

    @Volatile
    private var pairingSocket: SSLSocket? = null
    @Volatile
    private var pairingProtocolVersion: Int = 2
    @Volatile
    private var pairingPinLength: Int = 6

    @Volatile
    private var remoteSocket: SSLSocket? = null
    @Volatile
    private var remoteProtocolVersion: Int = 2
    @Volatile
    private var connectedHost: String? = null

    private val remoteConnected = AtomicBoolean(false)
    private val activeFeatures = AtomicInteger(DEFAULT_FEATURES)
    private val imeCounter = AtomicInteger(0)
    private val imeFieldCounter = AtomicInteger(0)
    private val v1KeyCounter = AtomicLong(1L)

    fun isConnected(): Boolean = remoteConnected.get() && remoteSocket?.isClosed == false

    /**
     * Step 1 of pairing on TCP port 6467.
     * Automatically tries v2 (varint framing) first; if the TV responds with a 4-byte Big-Endian
     * length prefix (leading 0x00 byte) or rejects v2, automatically falls back to Polo v1!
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

            val v2Outcome = tryStartPairingV2(cleanHost)
            when (v2Outcome) {
                is PairStartResult.Ready -> {
                    pairingProtocolVersion = 2
                    pairingPinLength = v2Outcome.pinLength
                    connectedHost = cleanHost
                    saveProtocolVersion(cleanHost, 2)
                    listener.onStatusChanged(false, "TV đang hiện mã ghép đôi ${v2Outcome.pinLength} ký tự (v2)")
                    listener.onPairingCodeRequested(cleanHost, v2Outcome.pinLength)
                    return@launch
                }
                is PairStartResult.FallbackToV1 -> {
                    Log.i(TAG, "TV uses 4-byte Polo v1 framing (${v2Outcome.reason}), retrying with Polo v1...")
                    closePairingSocket()
                    listener.onStatusChanged(false, "Đang thử ghép đôi chế độ Android TV v1 tới $cleanHost...")
                    val v1Outcome = tryStartPairingV1(cleanHost)
                    when (v1Outcome) {
                        is PairStartResult.Ready -> {
                            pairingProtocolVersion = 1
                            pairingPinLength = v1Outcome.pinLength
                            connectedHost = cleanHost
                            saveProtocolVersion(cleanHost, 1)
                            listener.onStatusChanged(false, "TV đang hiện mã ghép đôi ${v1Outcome.pinLength} ký tự (v1)")
                            listener.onPairingCodeRequested(cleanHost, v1Outcome.pinLength)
                        }
                        is PairStartResult.Error -> {
                            closePairingSocket()
                            listener.onError(v1Outcome.message)
                        }
                        is PairStartResult.FallbackToV1 -> {
                            closePairingSocket()
                            listener.onError("TV từ chối ghép đôi cả v2 và v1 — hãy dùng tab Bluetooth (Chuột)")
                        }
                    }
                }
                is PairStartResult.Error -> {
                    closePairingSocket()
                    listener.onError(v2Outcome.message)
                }
            }
        }
    }

    private sealed class PairStartResult {
        data class Ready(val pinLength: Int) : PairStartResult()
        data class FallbackToV1(val reason: String) : PairStartResult()
        data class Error(val message: String) : PairStartResult()
    }

    private fun tryStartPairingV2(host: String): PairStartResult {
        try {
            val sslContext = AndroidTvCertManager.createSslContext(appContext)
            val sock = (sslContext.socketFactory.createSocket() as SSLSocket).apply {
                connect(InetSocketAddress(host, PAIRING_PORT), CONNECT_TIMEOUT_MS)
                soTimeout = PAIRING_READ_TIMEOUT_MS
                tcpNoDelay = true
                startHandshake()
            }
            pairingSocket = sock
            val input = PushbackInputStream(sock.inputStream, 4)
            val output = sock.outputStream

            // 1. Send PairingRequest (v2, field 10)
            val reqBytes = MiniProtobuf.Writer().apply {
                writeIntField(1, 2)
                writeIntField(2, STATUS_OK)
                writeMessageField(10) {
                    writeStringField(1, "atvremote")
                    writeStringField(2, "SiConnect")
                }
            }.toByteArray()
            MiniProtobuf.writeDelimited(output, reqBytes)

            var negotiatedLen = 6
            var lastStep = "PairingRequest"
            while (true) {
                val firstByte = input.read()
                if (firstByte == -1) {
                    return if (lastStep == "PairingRequest") {
                        PairStartResult.FallbackToV1("TV closed on v2 PairingRequest")
                    } else {
                        PairStartResult.Error("TV đã đóng kết nối ở bước $lastStep")
                    }
                }
                // A leading 0x00 byte means the TV sent a 4-byte Big-Endian Polo v1 length header!
                if (firstByte == 0) {
                    return PairStartResult.FallbackToV1("Leading 0x00 4-byte Polo v1 length header")
                }
                input.unread(firstByte)

                val raw = MiniProtobuf.readDelimited(input)
                    ?: return PairStartResult.Error("TV đã đóng kết nối ở bước $lastStep")
                val fields = MiniProtobuf.parseFields(raw)
                val tvProto = fields.firstOrNull { it.number == 1 }?.asInt() ?: -1
                val status = fields.firstOrNull { it.number == 2 }?.asInt() ?: STATUS_ERROR
                if (tvProto == 1) {
                    return PairStartResult.FallbackToV1("TV replied protocol_version=1")
                }
                if (status != STATUS_OK) {
                    return if (lastStep == "PairingRequest") {
                        PairStartResult.FallbackToV1("TV rejected v2 PairingRequest with status=$status")
                    } else {
                        PairStartResult.Error("TV từ chối v2 ở bước $lastStep (mã $status, proto=$tvProto)")
                    }
                }

                when {
                    fields.any { it.number == 11 } -> {
                        lastStep = "Options"
                        val optBytes = MiniProtobuf.Writer().apply {
                            writeIntField(1, 2)
                            writeIntField(2, STATUS_OK)
                            writeMessageField(20) {
                                writeMessageField(1) {
                                    writeIntField(1, ENCODING_HEXADECIMAL)
                                    writeIntField(2, 6)
                                }
                                writeIntField(3, ROLE_INPUT)
                            }
                        }.toByteArray()
                        MiniProtobuf.writeDelimited(output, optBytes)
                    }
                    fields.any { it.number == 20 } -> {
                        lastStep = "Configuration"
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
                        negotiatedLen = symLen
                        val cfgBytes = MiniProtobuf.Writer().apply {
                            writeIntField(1, 2)
                            writeIntField(2, STATUS_OK)
                            writeMessageField(30) {
                                writeMessageField(1) {
                                    writeIntField(1, encType)
                                    writeIntField(2, symLen)
                                }
                                writeIntField(2, ROLE_INPUT)
                            }
                        }.toByteArray()
                        MiniProtobuf.writeDelimited(output, cfgBytes)
                    }
                    fields.any { it.number == 31 } -> {
                        return PairStartResult.Ready(negotiatedLen)
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "v2 pairing exception: ${e.message}")
            return PairStartResult.Error("Không thể kết nối cổng ghép đôi ($host:6467): ${e.message}")
        }
    }

    /**
     * Legacy Polo v1 pairing over port 6467:
     * Uses 4-byte Big-Endian length prefix with UTF-8 JSON payloads (`com.google.polo.wire.json`):
     * {"protocol_version":1,"type":10|11|20|30|31|40|41,"status":200,"payload":{...}}
     */
    private fun tryStartPairingV1(host: String): PairStartResult {
        try {
            val sslContext = AndroidTvCertManager.createSslContext(appContext)
            val sock = (sslContext.socketFactory.createSocket() as SSLSocket).apply {
                connect(InetSocketAddress(host, PAIRING_PORT), CONNECT_TIMEOUT_MS)
                soTimeout = PAIRING_READ_TIMEOUT_MS
                tcpNoDelay = true
                startHandshake()
            }
            pairingSocket = sock
            val input = sock.inputStream
            val output = sock.outputStream

            fun sendJsonV1(msgType: Int, payload: JSONObject) {
                val obj = JSONObject().apply {
                    put("protocol_version", 1)
                    put("type", msgType)
                    put("status", STATUS_OK)
                    put("payload", payload)
                }
                val bytes = obj.toString().toByteArray(StandardCharsets.UTF_8)
                MiniProtobuf.writeInt32Delimited(output, bytes)
            }

            // 1. PAIRING_REQUEST (type = 10)
            sendJsonV1(
                10,
                JSONObject().apply {
                    put("service_name", "androidtvremote")
                    put("client_name", "SiConnect")
                }
            )

            var negotiatedLen = 4
            var lastStep = "PairingRequest(v1-JSON)"
            while (true) {
                val raw = MiniProtobuf.readInt32Delimited(input)
                    ?: return PairStartResult.Error("TV đã đóng kết nối ở bước $lastStep")
                val text = String(raw, StandardCharsets.UTF_8).trim()
                val json = JSONObject(text)
                val status = json.optInt("status", STATUS_ERROR)
                val msgType = json.optInt("type", -1)
                val payload = json.optJSONObject("payload")

                if (status != STATUS_OK) {
                    return PairStartResult.Error(
                        "TV từ chối ghép đôi v1 ở bước $lastStep (mã $status). Hãy dùng tab Bluetooth (Chuột)."
                    )
                }

                when (msgType) {
                    11 -> { // PAIRING_REQUEST_ACK -> send OPTIONS (20)
                        lastStep = "Options(v1-JSON)"
                        val enc = JSONObject().apply {
                            put("type", ENCODING_HEXADECIMAL)
                            put("symbol_length", 4)
                        }
                        val optPayload = JSONObject().apply {
                            put("preferred_role", ROLE_INPUT)
                            put("input_encodings", JSONArray().put(enc))
                            put("output_encodings", JSONArray().put(enc))
                        }
                        sendJsonV1(20, optPayload)
                    }
                    20 -> { // OPTIONS -> send CONFIGURATION (30)
                        lastStep = "Configuration(v1-JSON)"
                        var encType = ENCODING_HEXADECIMAL
                        var symLen = 4
                        val outEncs = payload?.optJSONArray("output_encodings")
                            ?: payload?.optJSONArray("input_encodings")
                        if (outEncs != null && outEncs.length() > 0) {
                            val first = outEncs.optJSONObject(0)
                            if (first != null) {
                                val t = first.optInt("type", ENCODING_HEXADECIMAL)
                                val s = first.optInt("symbol_length", 4)
                                if (t > 0) encType = t
                                if (s in 4..8) symLen = s
                            }
                        }
                        negotiatedLen = symLen
                        val cfgPayload = JSONObject().apply {
                            put(
                                "encoding",
                                JSONObject().apply {
                                    put("type", encType)
                                    put("symbol_length", symLen)
                                }
                            )
                            put("client_role", ROLE_INPUT)
                        }
                        sendJsonV1(30, cfgPayload)
                    }
                    31 -> { // CONFIGURATION_ACK -> TV is now showing the 4-char hex PIN!
                        return PairStartResult.Ready(negotiatedLen)
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "v1 JSON pairing exception", e)
            return PairStartResult.Error("Ghép đôi Wi-Fi v1 thất bại ($host:6467): ${e.message}. Hãy dùng tab Bluetooth (Chuột)!")
        }
    }

    /**
     * Step 2 of pairing: verifies the 4-char (v1) or 6-char (v2) hex PIN shown on TV.
     */
    fun finishPairing(rawHexCode: String) {
        val expectedLen = pairingPinLength
        val code = rawHexCode.trim().uppercase()
        if (code.length != expectedLen || !code.all { it in '0'..'9' || it in 'A'..'F' }) {
            listener.onError("Mã ghép đôi phải gồm đúng $expectedLen ký tự Hex (0-9, A-F)")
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
                    listener.onError("Mã ghép đôi không khớp — hãy kiểm tra lại $expectedLen ký tự trên TV")
                    return@launch
                }

                if (pairingProtocolVersion == 1) {
                    val secretB64 = Base64.encodeToString(sha256, Base64.NO_WRAP)
                    val secretJson = JSONObject().apply {
                        put("protocol_version", 1)
                        put("type", 40) // SECRET
                        put("status", STATUS_OK)
                        put("payload", JSONObject().apply { put("secret", secretB64) })
                    }
                    MiniProtobuf.writeInt32Delimited(
                        sock.outputStream,
                        secretJson.toString().toByteArray(StandardCharsets.UTF_8)
                    )

                    val ackRaw = MiniProtobuf.readInt32Delimited(sock.inputStream)
                        ?: throw IOException("TV đã đóng kết nối khi xác nhận mã v1")
                    val ackJson = JSONObject(String(ackRaw, StandardCharsets.UTF_8).trim())
                    val status = ackJson.optInt("status", STATUS_ERROR)
                    val type = ackJson.optInt("type", -1)
                    if (status != STATUS_OK || type != 41) {
                        throw IOException("Ghép đôi v1 thất bại (mã $status, type=$type)")
                    }
                } else {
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
                }

                val version = pairingProtocolVersion
                closePairingSocket()
                saveProtocolVersion(host, version)
                listener.onPairingCompleted(host)
                connectRemoteInternal(host, version)
            } catch (e: Exception) {
                Log.w(TAG, "Finish pairing failed", e)
                closePairingSocket()
                listener.onError("Lỗi xác nhận mã ghép đôi: ${e.message}")
            }
        }
    }

    /**
     * Connects to an already-paired Android TV on port 6466 using its saved protocol version (v1 or v2).
     */
    fun connectRemote(host: String) {
        val cleanHost = host.trim()
        if (cleanHost.isBlank()) {
            listener.onError("Vui lòng nhập địa chỉ IP của TV Box")
            return
        }
        val savedVer = getSavedProtocolVersion(cleanHost)
        scope.launch {
            connectRemoteInternal(cleanHost, savedVer)
        }
    }

    private suspend fun connectRemoteInternal(host: String, version: Int) {
        disconnectRemote()
        remoteProtocolVersion = version
        listener.onStatusChanged(false, "Đang kết nối Android TV Remote (v$version) tới $host...")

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

            if (version == 1) {
                runRemoteLoopV1(sock, host)
            } else {
                runRemoteLoopV2(sock, host)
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

    private fun runRemoteLoopV2(sock: SSLSocket, host: String) {
        activeFeatures.set(DEFAULT_FEATURES)
        val input = sock.inputStream
        while (remoteConnected.get() && !sock.isClosed) {
            val raw = MiniProtobuf.readDelimited(input) ?: break
            handleRemoteMessageV2(raw, host)
        }
    }

    /**
     * Legacy Android TV Remote v1 binary session loop on port 6466.
     * Packet layout: [version(1B)=1, msgType(1B), payloadLen(2B big-endian), payload...]
     */
    private fun runRemoteLoopV1(sock: SSLSocket, host: String) {
        val input = sock.inputStream
        // Send initial v1 CONFIGURE packet (msgType=0, 6 zero bytes: version/capabilities)
        sendRawBytes(byteArrayOf(1, 0, 0, 6, 0, 0, 0, 0, 0, 0))
        listener.onStatusChanged(true, "Đã kết nối Android TV Remote v1 ($host)")

        val header = ByteArray(4)
        while (remoteConnected.get() && !sock.isClosed) {
            readFully(input, header)
            val msgType = header[1].toInt() and 0xFF
            val len = ((header[2].toInt() and 0xFF) shl 8) or (header[3].toInt() and 0xFF)
            val payload = if (len > 0 && len < 65536) {
                ByteArray(len).also { readFully(input, it) }
            } else {
                ByteArray(0)
            }
            when (msgType) {
                0 -> {
                    // Server configure ack -> confirm ready
                    listener.onStatusChanged(true, "Đã kết nối Android TV Remote v1 ($host) — Sẵn sàng")
                }
                10 -> {
                    // Server PING -> reply PONG (msgType = 11)
                    sendRawBytes(byteArrayOf(1, 11, 0, 0))
                }
                11 -> {
                    // Keepalive ping variant -> echo
                    val reply = ByteArray(4 + payload.size)
                    reply[0] = 1
                    reply[1] = 11
                    reply[2] = header[2]
                    reply[3] = header[3]
                    System.arraycopy(payload, 0, reply, 4, payload.size)
                    sendRawBytes(reply)
                }
            }
        }
    }

    private fun readFully(input: InputStream, dest: ByteArray) {
        var offset = 0
        while (offset < dest.size) {
            val n = input.read(dest, offset, dest.size - offset)
            if (n < 0) throw EOFException("Stream closed")
            offset += n
        }
    }

    private fun handleRemoteMessageV2(raw: ByteArray, host: String) {
        val fields = try {
            MiniProtobuf.parseFields(raw)
        } catch (e: Exception) {
            Log.w(TAG, "Malformed RemoteMessage: ${e.message}")
            return
        }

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
            sendRawRemoteMessageV2(reply)
            return
        }

        if (fields.any { it.number == 2 }) {
            val reply = MiniProtobuf.Writer().apply {
                writeMessageField(2) {
                    writeIntField(1, activeFeatures.get())
                }
            }.toByteArray()
            sendRawRemoteMessageV2(reply)
            return
        }

        fields.firstOrNull { it.number == 8 }?.let { pingField ->
            val pingSub = MiniProtobuf.parseFields(pingField.bytes)
            val val1 = pingSub.firstOrNull { it.number == 1 }?.asInt() ?: 0
            val pong = MiniProtobuf.Writer().apply {
                writeMessageField(9) {
                    writeIntField(1, val1)
                }
            }.toByteArray()
            sendRawRemoteMessageV2(pong)
            return
        }

        if (fields.any { it.number == 40 }) {
            listener.onStatusChanged(true, "Đã kết nối Android TV Remote ($host) — Sẵn sàng điều khiển")
            return
        }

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

        fields.firstOrNull { it.number == 22 }?.let { imeShow ->
            val sub = MiniProtobuf.parseFields(imeShow.bytes)
            sub.firstOrNull { it.number == 2 }?.let { tf ->
                val tfSub = MiniProtobuf.parseFields(tf.bytes)
                tfSub.firstOrNull { it.number == 1 }?.let { imeFieldCounter.set(it.asInt()) }
            }
            return
        }

        fields.firstOrNull { it.number == 21 }?.let { batch ->
            val sub = MiniProtobuf.parseFields(batch.bytes)
            sub.firstOrNull { it.number == 1 }?.let { imeCounter.set(it.asInt()) }
            sub.firstOrNull { it.number == 2 }?.let { imeFieldCounter.set(it.asInt()) }
        }
    }

    fun sendKey(keyCode: Int, direction: Int = DIRECTION_SHORT) {
        if (!isConnected()) return
        scope.launch {
            if (remoteProtocolVersion == 1) {
                val down = buildV1KeyPacket(v1KeyCounter.getAndIncrement(), action = 0, keyCode = keyCode)
                val up = buildV1KeyPacket(v1KeyCounter.getAndIncrement(), action = 1, keyCode = keyCode)
                sendRawBytes(down)
                sendRawBytes(up)
            } else {
                val msg = MiniProtobuf.Writer().apply {
                    writeMessageField(10) {
                        writeIntField(1, keyCode)
                        writeIntField(2, direction)
                    }
                }.toByteArray()
                sendRawRemoteMessageV2(msg)
            }
        }
    }

    private fun buildV1KeyPacket(counter: Long, action: Int, keyCode: Int): ByteArray {
        return ByteBuffer.allocate(20)
            .order(ByteOrder.BIG_ENDIAN)
            .put(1.toByte()) // version = 1
            .put(2.toByte()) // msgType = KEY_EVENT
            .putShort(16.toShort()) // payload size = 16 bytes
            .putLong(counter)
            .putInt(action) // 0 = DOWN, 1 = UP
            .putInt(keyCode)
            .array()
    }

    fun launchAppLink(appLinkUrl: String) {
        if (appLinkUrl.isBlank() || !isConnected()) return
        scope.launch {
            if (remoteProtocolVersion == 2) {
                val msg = MiniProtobuf.Writer().apply {
                    writeMessageField(90) { // remote_app_link_launch_request
                        writeStringField(1, appLinkUrl)
                    }
                }.toByteArray()
                sendRawRemoteMessageV2(msg)
            } else {
                sendKey(KEYCODE_SEARCH)
            }
        }
    }

    fun sendText(text: String) {
        if (text.isEmpty() || !isConnected()) return
        scope.launch {
            if (remoteProtocolVersion == 1) {
                // On v1, send ASCII characters as key events
                for (ch in text) {
                    val code = charToAndroidKeyCode(ch) ?: continue
                    sendRawBytes(buildV1KeyPacket(v1KeyCounter.getAndIncrement(), 0, code))
                    sendRawBytes(buildV1KeyPacket(v1KeyCounter.getAndIncrement(), 1, code))
                }
            } else {
                val msg = MiniProtobuf.Writer().apply {
                    writeMessageField(21) {
                        val c1 = imeCounter.get()
                        val c2 = imeFieldCounter.get()
                        if (c1 != 0) writeIntField(1, c1)
                        if (c2 != 0) writeIntField(2, c2)
                        writeMessageField(3) {
                            writeIntField(1, 1)
                            writeMessageField(2) {
                                writeIntField(1, text.length)
                                writeIntField(2, text.length)
                                writeStringField(3, text)
                            }
                        }
                    }
                }.toByteArray()
                sendRawRemoteMessageV2(msg)
            }
        }
    }

    private fun charToAndroidKeyCode(c: Char): Int? {
        return when (c.lowercaseChar()) {
            in 'a'..'z' -> 29 + (c.lowercaseChar() - 'a')
            in '0'..'9' -> 7 + (c - '0')
            ' ' -> 62
            '.' -> 56
            '/' -> 76
            '-' -> 69
            ',' -> 55
            else -> null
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

    private fun sendRawRemoteMessageV2(bytes: ByteArray) {
        val sock = remoteSocket ?: return
        if (sock.isClosed) return
        synchronized(writeLock) {
            try {
                MiniProtobuf.writeDelimited(sock.outputStream, bytes)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to write v2 remote message: ${e.message}")
                disconnectRemote()
            }
        }
    }

    private fun sendRawBytes(bytes: ByteArray) {
        val sock = remoteSocket ?: return
        if (sock.isClosed) return
        synchronized(writeLock) {
            try {
                sock.outputStream.write(bytes)
                sock.outputStream.flush()
            } catch (e: Exception) {
                Log.w(TAG, "Failed to write v1 remote message: ${e.message}")
                disconnectRemote()
            }
        }
    }

    private fun saveProtocolVersion(host: String, version: Int) {
        prefs.edit().putInt("proto_$host", version).apply()
    }

    private fun getSavedProtocolVersion(host: String): Int {
        return prefs.getInt("proto_$host", 2)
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
        const val KEYCODE_SEARCH = 84
        const val KEYCODE_MEDIA_PLAY_PAUSE = 85
        const val KEYCODE_VOLUME_MUTE = 164
        const val KEYCODE_VOICE_ASSIST = 231
    }
}
