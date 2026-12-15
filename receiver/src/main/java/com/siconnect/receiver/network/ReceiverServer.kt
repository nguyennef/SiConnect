package com.siconnect.receiver.network

import android.os.Build
import android.util.Log
import com.siconnect.shared.ControlMessage
import com.siconnect.shared.HandshakeRequest
import com.siconnect.shared.HandshakeResponse
import com.siconnect.shared.NetworkUtils
import com.siconnect.shared.Packet
import com.siconnect.shared.PacketReader
import com.siconnect.shared.PacketType
import com.siconnect.shared.PacketWriter
import com.siconnect.shared.SiConnectConfig
import com.siconnect.shared.TouchEventPayload
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Dual-transport receiver server:
 * 1. Always-on LAN TCP ServerSocket (TCP_NODELAY = true, zero-latency direct socket).
 * 2. Optional Internet Relay WebSocket client using the exact same binary Packet protocol.
 */
class ReceiverServer(
    private val port: Int = SiConnectConfig.DEFAULT_TCP_PORT,
    private val listener: Listener
) {
    interface Listener {
        fun onServerListening(port: Int)
        fun onServerError(message: String)
        fun onRelayStateChanged(connected: Boolean, statusText: String)
        fun onSessionStarted(sessionId: Long, request: HandshakeRequest)
        fun onVideoFormatChanged(width: Int, height: Int, rotation: Int)
        fun onVideoConfig(csdBytes: ByteArray, timestampUs: Long)
        fun onVideoFrame(frameBytes: ByteArray, timestampUs: Long)
        fun onAudioFrame(pcmBytes: ByteArray, timestampUs: Long)
        fun onQuickLaunchCommand(action: String, query: String)
        fun onTvRemoteConnected(deviceName: String)
        fun onTvRemoteDisconnected()
        fun onTvRemoteKey(keyName: String)
        fun onTvRemoteText(text: String)
        fun onTvRemoteTouch(event: TouchEventPayload)
        fun onTvMirrorRequested()
        fun onTvMirrorStopped()
        fun onTvMirrorKeyFrameRequested()
        fun onSessionEnded(sessionId: Long, reason: String)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val running = AtomicBoolean(false)
    private val sessionLock = Any()
    private val sessionIdGen = AtomicLong(0L)

    @Volatile
    private var currentPin: String = ""

    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null

    private var activeSession: ActiveSession? = null
    private val remoteLock = Any()
    private var activeRemoteSession: RemoteTcpSession? = null

    // Optional Internet Relay state
    private val okHttpClient = OkHttpClient.Builder()
        .pingInterval(15, TimeUnit.SECONDS)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    @Volatile
    private var relayEnabled = false
    @Volatile
    private var relayUrl: String = SiConnectConfig.DEFAULT_RELAY_URL
    private var relayWebSocket: WebSocket? = null
    private var relayReconnectJob: Job? = null

    private interface ActiveSession {
        val id: Long
        val remoteControlEnabled: Boolean
        fun sendPacket(type: Byte, payload: ByteArray)
        fun close(reason: String)
    }

    fun updatePin(newPin: String) {
        currentPin = newPin
        if (relayEnabled) {
            reconnectRelay()
        }
    }

    fun startLanServer(pin: String) {
        currentPin = pin
        if (running.getAndSet(true)) return

        acceptJob = scope.launch {
            while (running.get() && isActive) {
                try {
                    val ss = ServerSocket().apply {
                        reuseAddress = true
                        bind(InetSocketAddress(port))
                    }
                    serverSocket = ss
                    listener.onServerListening(port)
                    Log.i(TAG, "LAN TCP Receiver listening on port $port")

                    while (running.get() && !ss.isClosed) {
                        val clientSocket = ss.accept()
                        launch { handleTcpClient(clientSocket) }
                    }
                } catch (e: IOException) {
                    if (running.get()) {
                        Log.w(TAG, "ServerSocket error: ${e.message}")
                        listener.onServerError("Lỗi mở cổng LAN $port — đang thử lại...")
                        delay(1_500)
                    }
                } finally {
                    closeQuietly(serverSocket)
                    serverSocket = null
                }
            }
        }
    }

    fun enableRelay(url: String) {
        relayUrl = url.trim().ifEmpty { SiConnectConfig.DEFAULT_RELAY_URL }
        relayEnabled = true
        reconnectRelay()
    }

    fun disableRelay() {
        relayEnabled = false
        relayReconnectJob?.cancel()
        relayReconnectJob = null
        relayWebSocket?.close(1000, "Relay disabled")
        relayWebSocket = null
        listener.onRelayStateChanged(false, "")
    }

    fun sendTouchEvent(event: TouchEventPayload) {
        val session = synchronized(sessionLock) { activeSession } ?: return
        if (!session.remoteControlEnabled) return
        scope.launch {
            try {
                session.sendPacket(PacketType.TOUCH_EVENT, event.toBytes())
            } catch (e: Exception) {
                Log.w(TAG, "Failed to send touch event: ${e.message}")
            }
        }
    }

    fun requestKeyFrame() {
        val session = synchronized(sessionLock) { activeSession } ?: return
        scope.launch {
            try {
                session.sendPacket(
                    PacketType.CONTROL,
                    ControlMessage(action = ControlMessage.ACTION_REQUEST_KEYFRAME).toBytes()
                )
            } catch (e: Exception) {
                Log.w(TAG, "Failed to request keyframe: ${e.message}")
            }
        }
    }

    fun disconnectActiveSession(reason: String = "Người dùng đã ngắt kết nối trên TV") {
        val session = synchronized(sessionLock) {
            val s = activeSession
            activeSession = null
            s
        }
        if (session != null) {
            scope.launch {
                try {
                    session.sendPacket(
                        PacketType.CONTROL,
                        ControlMessage(action = ControlMessage.ACTION_DISCONNECT, reason = reason).toBytes()
                    )
                } catch (_: Exception) {
                }
                session.close(reason)
            }
        }
    }

    fun stopAll() {
        running.set(false)
        disableRelay()
        disconnectActiveSession("Ứng dụng TV đã đóng")
        synchronized(remoteLock) {
            activeRemoteSession?.close()
            activeRemoteSession = null
        }
        closeQuietly(serverSocket)
        serverSocket = null
        acceptJob?.cancel()
        scope.cancel()
    }

    fun hasActiveRemoteClient(): Boolean = synchronized(remoteLock) { activeRemoteSession != null }

    fun sendRemoteStatus(accessibilityEnabled: Boolean, mirroringActive: Boolean, message: String = "") {
        val remote = synchronized(remoteLock) { activeRemoteSession } ?: return
        val statusJson = JSONObject().apply {
            put("accessibility", accessibilityEnabled)
            put("mirroring", mirroringActive)
            put("message", message)
        }.toString()
        remote.enqueueControl(
            ControlMessage(action = ControlMessage.ACTION_TV_STATUS, reason = statusJson).toBytes()
        )
    }

    fun sendMirrorVideoFormat(width: Int, height: Int) {
        val remote = synchronized(remoteLock) { activeRemoteSession } ?: return
        remote.enqueueControl(
            ControlMessage(
                action = ControlMessage.ACTION_VIDEO_FORMAT,
                width = width,
                height = height
            ).toBytes()
        )
    }

    fun sendMirrorVideoConfig(csdBytes: ByteArray, timestampUs: Long) {
        val remote = synchronized(remoteLock) { activeRemoteSession } ?: return
        remote.enqueueVideo(PacketType.VIDEO_CONFIG, timestampUs, csdBytes, isConfig = true)
    }

    fun sendMirrorVideoFrame(frameBytes: ByteArray, timestampUs: Long) {
        val remote = synchronized(remoteLock) { activeRemoteSession } ?: return
        remote.enqueueVideo(PacketType.VIDEO_FRAME, timestampUs, frameBytes, isConfig = false)
    }

    private suspend fun handleTcpClient(socket: Socket) {
        var session: TcpSession? = null
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = SiConnectConfig.SOCKET_READ_TIMEOUT_MS
            socket.receiveBufferSize = SiConnectConfig.SOCKET_BUFFER_BYTES
            socket.sendBufferSize = SiConnectConfig.SOCKET_BUFFER_BYTES
            socket.keepAlive = true

            val reader = PacketReader(socket.getInputStream())
            val writer = PacketWriter(socket.getOutputStream())

            val firstPacket = reader.readPacketOrNull() ?: return
            if (firstPacket.type != PacketType.HANDSHAKE) {
                Log.w(TAG, "Unexpected initial packet type: ${firstPacket.type}")
                return
            }

            val request = HandshakeRequest.fromBytes(firstPacket.payload)
            if (request.pin != currentPin) {
                Log.w(TAG, "Rejected client due to invalid PIN")
                writer.writePacket(
                    PacketType.HANDSHAKE,
                    NetworkUtils.nowMicros(),
                    HandshakeResponse(
                        accepted = false,
                        reason = "Mã PIN 6 số không chính xác",
                        receiverName = Build.MODEL
                    ).toBytes()
                )
                return
            }

            writer.writePacket(
                PacketType.HANDSHAKE,
                NetworkUtils.nowMicros(),
                HandshakeResponse(
                    accepted = true,
                    reason = "OK",
                    receiverName = Build.MODEL
                ).toBytes()
            )

            // Persistent Wi-Fi Remote & Live TV Mirror session (does not interrupt casting)
            if (request.sessionType == HandshakeRequest.SESSION_TV_REMOTE) {
                handleTvRemoteSession(socket, reader, writer, request.deviceName)
                return
            }

            // Control-only quick command session (e.g. voice open YouTube / launch TV app)
            // Does not replace or interrupt an active casting session.
            if (!request.videoEnabled && !request.audioEnabled) {
                val cmdPacket = reader.readPacketOrNull()
                if (cmdPacket != null && cmdPacket.type == PacketType.CONTROL) {
                    val msg = ControlMessage.fromBytes(cmdPacket.payload)
                    if (msg.action == ControlMessage.ACTION_OPEN_YOUTUBE ||
                        msg.action == ControlMessage.ACTION_LAUNCH_APP
                    ) {
                        listener.onQuickLaunchCommand(msg.action, msg.reason)
                    }
                }
                return
            }

            val newSessionId = sessionIdGen.incrementAndGet()
            session = TcpSession(newSessionId, socket, writer, request.remoteControlEnabled)
            replaceActiveSession(session)
            listener.onSessionStarted(newSessionId, request)

            val heartbeatJob = scope.launch {
                while (isActive && !socket.isClosed) {
                    delay(SiConnectConfig.HEARTBEAT_INTERVAL_MS)
                    try {
                        writer.writePacket(PacketType.HEARTBEAT, NetworkUtils.nowMicros(), ByteArray(0))
                    } catch (_: Exception) {
                        break
                    }
                }
            }

            try {
                while (running.get() && !socket.isClosed) {
                    val packet = try {
                        reader.readPacketOrNull() ?: break
                    } catch (_: SocketTimeoutException) {
                        Log.w(TAG, "Client heartbeat read timeout")
                        break
                    }
                    if (!dispatchIncomingPacket(packet)) {
                        break
                    }
                }
            } finally {
                heartbeatJob.cancel()
            }
        } catch (e: Exception) {
            Log.w(TAG, "TCP session ended with exception: ${e.message}")
        } finally {
            closeQuietly(socket)
            if (session != null) {
                clearActiveSessionIfMatches(session, "Mất kết nối từ điện thoại")
            }
        }
    }

    private fun reconnectRelay() {
        relayReconnectJob?.cancel()
        relayWebSocket?.close(1000, "Reconnecting")
        relayWebSocket = null

        if (!relayEnabled || currentPin.isBlank()) return

        relayReconnectJob = scope.launch {
            val encodedPin = URLEncoder.encode(currentPin, "UTF-8")
            val separator = if (relayUrl.contains("?")) "&" else "?"
            val fullUrl = "${relayUrl}${separator}room=$encodedPin&role=receiver"
            listener.onRelayStateChanged(false, "Đang kết nối Internet Relay...")

            val wsRequest = Request.Builder().url(fullUrl).build()
            var relaySession: WebSocketSession? = null

            relayWebSocket = okHttpClient.newWebSocket(wsRequest, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    listener.onRelayStateChanged(true, "Internet Relay sẵn sàng (Phòng $currentPin)")
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    try {
                        val packet = Packet.fromFramedBytes(bytes.toByteArray())
                        if (packet.type == PacketType.HANDSHAKE) {
                            val req = HandshakeRequest.fromBytes(packet.payload)
                            val accepted = req.pin == currentPin
                            val resp = HandshakeResponse(
                                accepted = accepted,
                                reason = if (accepted) "OK" else "Sai mã PIN",
                                receiverName = Build.MODEL
                            )
                            val respPacket = Packet(PacketType.HANDSHAKE, NetworkUtils.nowMicros(), resp.toBytes())
                            webSocket.send(respPacket.toFramedBytes().toByteString())
                            if (accepted) {
                                val newSessionId = sessionIdGen.incrementAndGet()
                                val newSession = WebSocketSession(newSessionId, webSocket, req.remoteControlEnabled)
                                relaySession = newSession
                                replaceActiveSession(newSession)
                                listener.onSessionStarted(newSessionId, req)
                            }
                            return
                        }
                        if (!dispatchIncomingPacket(packet)) {
                            relaySession?.let { clearActiveSessionIfMatches(it, "Điện thoại đã dừng trình chiếu") }
                            relaySession = null
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "Malformed relay packet: ${e.message}")
                    }
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    relaySession?.let { clearActiveSessionIfMatches(it, "Ngắt kết nối Internet Relay") }
                    relaySession = null
                    if (relayEnabled) {
                        scheduleRelayRetry("Mất kết nối Relay — đang thử lại...")
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    relaySession?.let { clearActiveSessionIfMatches(it, "Lỗi kết nối Internet Relay") }
                    relaySession = null
                    if (relayEnabled) {
                        scheduleRelayRetry("Không kết nối được Relay (${t.message ?: "lỗi mạng"})")
                    }
                }
            })
        }
    }

    private fun scheduleRelayRetry(message: String) {
        listener.onRelayStateChanged(false, message)
        relayReconnectJob?.cancel()
        relayReconnectJob = scope.launch {
            delay(4_000)
            if (relayEnabled) {
                reconnectRelay()
            }
        }
    }

    /**
     * Dispatches a decoded packet. Returns false if the sender requested disconnect.
     */
    private fun dispatchIncomingPacket(packet: Packet): Boolean {
        when (packet.type) {
            PacketType.VIDEO_CONFIG -> listener.onVideoConfig(packet.payload, packet.timestampUs)
            PacketType.VIDEO_FRAME -> listener.onVideoFrame(packet.payload, packet.timestampUs)
            PacketType.AUDIO_FRAME -> listener.onAudioFrame(packet.payload, packet.timestampUs)
            PacketType.CONTROL -> {
                val msg = ControlMessage.fromBytes(packet.payload)
                when (msg.action) {
                    ControlMessage.ACTION_VIDEO_FORMAT -> {
                        if (msg.width > 0 && msg.height > 0) {
                            listener.onVideoFormatChanged(msg.width, msg.height, msg.rotation)
                        }
                    }
                    ControlMessage.ACTION_DISCONNECT -> {
                        return false
                    }
                }
            }
            PacketType.HEARTBEAT -> {
                // Keepalive acknowledged by read activity
            }
        }
        return true
    }

    private fun replaceActiveSession(newSession: ActiveSession) {
        val previous = synchronized(sessionLock) {
            val prev = activeSession
            activeSession = newSession
            prev
        }
        if (previous != null && previous !== newSession) {
            previous.close("Phiên mới đã kết nối")
        }
    }

    private fun clearActiveSessionIfMatches(session: ActiveSession, reason: String) {
        val cleared = synchronized(sessionLock) {
            if (activeSession === session) {
                activeSession = null
                true
            } else {
                false
            }
        }
        if (cleared) {
            listener.onSessionEnded(session.id, reason)
        }
    }

    private fun handleTvRemoteSession(
        socket: Socket,
        reader: PacketReader,
        writer: PacketWriter,
        deviceName: String
    ) {
        val remoteSession = RemoteTcpSession(socket, writer)
        val previous = synchronized(remoteLock) {
            val prev = activeRemoteSession
            activeRemoteSession = remoteSession
            prev
        }
        previous?.close()
        remoteSession.startWriter()

        try {
            socket.soTimeout = 10_000
            try {
                socket.sendBufferSize = 128 * 1024
                socket.trafficClass = 0x10 // IPTOS_LOWDELAY
            } catch (_: Exception) {
            }
            listener.onTvRemoteConnected(deviceName)

            val heartbeatJob = scope.launch {
                while (isActive && !socket.isClosed && remoteSession.isOpen()) {
                    delay(2_000)
                    remoteSession.enqueueHeartbeat()
                }
            }

            try {
                while (running.get() && !socket.isClosed && remoteSession.isOpen()) {
                    val packet = try {
                        reader.readPacketOrNull() ?: break
                    } catch (_: SocketTimeoutException) {
                        Log.w(TAG, "TV remote client heartbeat timeout")
                        break
                    }
                    when (packet.type) {
                        PacketType.TOUCH_EVENT -> {
                            TouchEventPayload.fromBytes(packet.payload)?.let {
                                listener.onTvRemoteTouch(it)
                            }
                        }
                        PacketType.CONTROL -> {
                            val msg = ControlMessage.fromBytes(packet.payload)
                            when (msg.action) {
                                ControlMessage.ACTION_TV_KEY -> listener.onTvRemoteKey(msg.reason)
                                ControlMessage.ACTION_TV_TEXT -> listener.onTvRemoteText(msg.reason)
                                ControlMessage.ACTION_OPEN_YOUTUBE,
                                ControlMessage.ACTION_LAUNCH_APP -> listener.onQuickLaunchCommand(msg.action, msg.reason)
                                ControlMessage.ACTION_TV_START_MIRROR -> listener.onTvMirrorRequested()
                                ControlMessage.ACTION_TV_STOP_MIRROR -> listener.onTvMirrorStopped()
                                ControlMessage.ACTION_REQUEST_KEYFRAME -> listener.onTvMirrorKeyFrameRequested()
                                ControlMessage.ACTION_DISCONNECT -> break
                            }
                        }
                        PacketType.HEARTBEAT -> {
                            // Keepalive received
                        }
                    }
                }
            } finally {
                heartbeatJob.cancel()
            }
        } catch (e: Exception) {
            Log.w(TAG, "TV remote session ended: ${e.message}")
        } finally {
            remoteSession.close()
            val cleared = synchronized(remoteLock) {
                if (activeRemoteSession === remoteSession) {
                    activeRemoteSession = null
                    true
                } else {
                    false
                }
            }
            if (cleared) {
                listener.onTvRemoteDisconnected()
            }
        }
    }

    private inner class RemoteTcpSession(
        private val socket: Socket,
        private val writer: PacketWriter
    ) {
        private val open = AtomicBoolean(true)
        private val controlQueue = ArrayBlockingQueue<Packet>(64)
        private val videoQueue = ArrayBlockingQueue<Packet>(16)
        private val queueSignal = Object()
        private var writerThread: Thread? = null

        fun isOpen(): Boolean = open.get()

        fun startWriter() {
            writerThread = Thread({
                while (open.get() && !socket.isClosed) {
                    try {
                        val pkt = controlQueue.poll() ?: videoQueue.poll() ?: run {
                            synchronized(queueSignal) {
                                if (controlQueue.isEmpty() && videoQueue.isEmpty() && open.get()) {
                                    queueSignal.wait(25)
                                }
                            }
                            controlQueue.poll() ?: videoQueue.poll()
                        } ?: continue
                        writer.writePacket(pkt)
                    } catch (_: InterruptedException) {
                        break
                    } catch (e: Exception) {
                        if (open.get()) {
                            Log.w(TAG, "Remote writer error: ${e.message}")
                        }
                        break
                    }
                }
                open.set(false)
            }, "SiConnect-TvRemoteWriter").apply {
                priority = Thread.MAX_PRIORITY
                start()
            }
        }

        private fun wakeWriter() {
            synchronized(queueSignal) {
                queueSignal.notifyAll()
            }
        }

        fun enqueueControl(payload: ByteArray) {
            if (!open.get()) return
            val pkt = Packet(PacketType.CONTROL, NetworkUtils.nowMicros(), payload)
            if (!controlQueue.offer(pkt)) {
                controlQueue.poll()
                controlQueue.offer(pkt)
            }
            wakeWriter()
        }

        fun enqueueHeartbeat() {
            if (!open.get()) return
            controlQueue.offer(Packet(PacketType.HEARTBEAT, NetworkUtils.nowMicros(), ByteArray(0)))
            wakeWriter()
        }

        fun enqueueVideo(type: Byte, timestampUs: Long, payload: ByteArray, isConfig: Boolean) {
            if (!open.get()) return
            val pkt = Packet(type, timestampUs, payload)
            if (!videoQueue.offer(pkt)) {
                if (isConfig) {
                    videoQueue.clear()
                    videoQueue.offer(pkt)
                } else {
                    // Genuine network stall: flush stale frames and immediately request a fresh IDR keyframe
                    videoQueue.clear()
                    videoQueue.offer(pkt)
                    listener.onTvMirrorKeyFrameRequested()
                }
            }
            wakeWriter()
        }

        fun close() {
            if (!open.getAndSet(false)) return
            controlQueue.clear()
            videoQueue.clear()
            wakeWriter()
            writerThread?.interrupt()
            closeQuietly(socket)
        }
    }

    private inner class TcpSession(
        override val id: Long,
        private val socket: Socket,
        private val writer: PacketWriter,
        override val remoteControlEnabled: Boolean
    ) : ActiveSession {
        override fun sendPacket(type: Byte, payload: ByteArray) {
            writer.writePacket(type, NetworkUtils.nowMicros(), payload)
        }

        override fun close(reason: String) {
            closeQuietly(socket)
            clearActiveSessionIfMatches(this, reason)
        }
    }

    private inner class WebSocketSession(
        override val id: Long,
        private val webSocket: WebSocket,
        override val remoteControlEnabled: Boolean
    ) : ActiveSession {
        override fun sendPacket(type: Byte, payload: ByteArray) {
            val bytes = Packet(type, NetworkUtils.nowMicros(), payload).toFramedBytes()
            webSocket.send(bytes.toByteString())
        }

        override fun close(reason: String) {
            clearActiveSessionIfMatches(this, reason)
        }
    }

    private fun closeQuietly(socket: Socket?) {
        try {
            socket?.close()
        } catch (_: Exception) {
        }
    }

    private fun closeQuietly(socket: ServerSocket?) {
        try {
            socket?.close()
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val TAG = "ReceiverServer"
    }
}
