package com.siconnect.sender.remote

import android.os.Build
import android.util.Log
import com.siconnect.shared.ControlMessage
import com.siconnect.shared.HandshakeRequest
import com.siconnect.shared.HandshakeResponse
import com.siconnect.shared.NetworkMode
import com.siconnect.shared.NetworkUtils
import com.siconnect.shared.Packet
import com.siconnect.shared.PacketReader
import com.siconnect.shared.PacketType
import com.siconnect.shared.PacketWriter
import com.siconnect.shared.SiConnectConfig
import com.siconnect.shared.TouchEventPayload
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Persistent zero-latency LAN Wi-Fi Remote & Live TV Mirror client connecting directly to SiConnect TV (:receiver).
 * Requires NO Bluetooth and NO broken OEM 4-digit Android TV pairing popups.
 */
object SiConnectWifiRemoteClient {
    private const val TAG = "SiWifiRemoteClient"

    interface StateListener {
        fun onWifiRemoteStateChanged(
            connected: Boolean,
            tvName: String?,
            accessibilityEnabled: Boolean,
            mirroringActive: Boolean,
            statusText: String
        )
    }

    interface VideoListener {
        fun onVideoFormat(width: Int, height: Int)
        fun onVideoConfig(csdBytes: ByteArray, timestampUs: Long)
        fun onVideoFrame(frameBytes: ByteArray, timestampUs: Long)
        fun onMirrorStatus(active: Boolean, message: String)
    }

    private val stateListeners = CopyOnWriteArrayList<StateListener>()
    @Volatile
    var videoListener: VideoListener? = null
    @Volatile
    var bluetoothKeyFallback: ((keyName: String) -> Boolean)? = null
    @Volatile
    var bluetoothTextFallback: ((text: String) -> Boolean)? = null

    private val connectingOrConnected = AtomicBoolean(false)
    @Volatile
    private var connected = false
    @Volatile
    var tvName: String? = null
        private set
    @Volatile
    var hostIp: String = ""
        private set
    @Volatile
    var accessibilityEnabled: Boolean = false
        private set
    @Volatile
    var mirroringActive: Boolean = false
        private set
    @Volatile
    var lastStatusText: String = "Chưa kết nối SiConnect Wi-Fi"
        private set

    private var socket: Socket? = null
    private var readThread: Thread? = null
    private var writeThread: Thread? = null
    private val sendQueue = ArrayBlockingQueue<Packet>(128)

    fun addStateListener(listener: StateListener) {
        stateListeners.addIfAbsent(listener)
    }

    fun removeStateListener(listener: StateListener) {
        stateListeners.remove(listener)
    }

    fun isConnected(): Boolean = connected && socket?.isClosed == false

    fun connect(ip: String, port: Int, pin: String) {
        disconnect()
        connectingOrConnected.set(true)
        hostIp = ip
        notifyState(false, null, false, false, "Đang kết nối SiConnect Wi-Fi tới $ip:$port...")

        readThread = Thread({
            var sock: Socket? = null
            try {
                sock = Socket().apply {
                    tcpNoDelay = true
                    receiveBufferSize = 128 * 1024
                    sendBufferSize = 64 * 1024
                    try {
                        trafficClass = 0x10 // IPTOS_LOWDELAY
                    } catch (_: Exception) {
                    }
                    keepAlive = true
                    connect(InetSocketAddress(ip, port), 3_000)
                    soTimeout = 10_000
                }
                socket = sock
                val writer = PacketWriter(sock.getOutputStream())
                val reader = PacketReader(sock.getInputStream())

                val req = HandshakeRequest(
                    pin = pin,
                    deviceName = "${Build.MANUFACTURER} ${Build.MODEL}",
                    networkMode = NetworkMode.LAN,
                    videoEnabled = false,
                    audioEnabled = false,
                    remoteControlEnabled = true,
                    videoWidth = 0,
                    videoHeight = 0,
                    videoFps = 0,
                    audioSampleRate = 0,
                    audioChannels = 0,
                    sessionType = HandshakeRequest.SESSION_TV_REMOTE
                )
                writer.writePacket(PacketType.HANDSHAKE, NetworkUtils.nowMicros(), req.toBytes())
                val respPkt = reader.readPacketOrNull()
                if (respPkt == null || respPkt.type != PacketType.HANDSHAKE) {
                    notifyState(false, null, false, false, "TV Box không phản hồi SiConnect Wi-Fi")
                    return@Thread
                }
                val resp = HandshakeResponse.fromBytes(respPkt.payload)
                if (!resp.accepted) {
                    notifyState(false, null, false, false, "Từ chối kết nối: ${resp.reason}")
                    return@Thread
                }

                tvName = resp.receiverName
                connected = true
                sendQueue.clear()
                startWriterLoop(sock, writer)
                notifyState(
                    connected = true,
                    tvName = resp.receiverName,
                    accessibilityEnabled = accessibilityEnabled,
                    mirroringActive = mirroringActive,
                    statusText = "Đã kết nối SiConnect Wi-Fi với ${resp.receiverName} ($ip)"
                )

                while (connectingOrConnected.get() && !sock.isClosed) {
                    val pkt = try {
                        reader.readPacketOrNull() ?: break
                    } catch (_: SocketTimeoutException) {
                        Log.w(TAG, "Wi-Fi remote read timeout")
                        break
                    }
                    when (pkt.type) {
                        PacketType.VIDEO_CONFIG -> videoListener?.onVideoConfig(pkt.payload, pkt.timestampUs)
                        PacketType.VIDEO_FRAME -> videoListener?.onVideoFrame(pkt.payload, pkt.timestampUs)
                        PacketType.CONTROL -> handleControlPacket(pkt.payload)
                        PacketType.HEARTBEAT -> {
                            // Keepalive received
                        }
                    }
                }
            } catch (e: Exception) {
                if (connectingOrConnected.get()) {
                    Log.w(TAG, "Wi-Fi remote connection error: ${e.message}")
                    notifyState(
                        false,
                        null,
                        false,
                        false,
                        "Mất kết nối SiConnect Wi-Fi (${e.message ?: "hãy mở SiConnect TV trên TV Box"})"
                    )
                }
            } finally {
                val wasConnected = connected
                connected = false
                mirroringActive = false
                connectingOrConnected.set(false)
                writeThread?.interrupt()
                try {
                    sock?.close()
                } catch (_: Exception) {
                }
                if (socket === sock) {
                    socket = null
                }
                if (wasConnected) {
                    notifyState(false, null, false, false, "Đã ngắt kết nối SiConnect Wi-Fi")
                    videoListener?.onMirrorStatus(false, "Đã ngắt kết nối với TV Box")
                }
            }
        }, "SiConnect-WifiRemoteRead").apply {
            priority = Thread.NORM_PRIORITY + 1
            start()
        }
    }

    fun disconnect() {
        val wasActive = connectingOrConnected.getAndSet(false)
        if (connected) {
            enqueuePacket(
                Packet(
                    PacketType.CONTROL,
                    NetworkUtils.nowMicros(),
                    ControlMessage(action = ControlMessage.ACTION_DISCONNECT).toBytes()
                )
            )
        }
        connected = false
        mirroringActive = false
        writeThread?.interrupt()
        readThread?.interrupt()
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        socket = null
        sendQueue.clear()
        if (wasActive) {
            notifyState(false, null, false, false, "Đã ngắt kết nối SiConnect Wi-Fi")
        }
    }

    fun sendKey(keyName: String) {
        if (!isConnected()) return
        enqueuePacket(
            Packet(
                PacketType.CONTROL,
                NetworkUtils.nowMicros(),
                ControlMessage(action = ControlMessage.ACTION_TV_KEY, reason = keyName).toBytes()
            )
        )
    }

    fun sendText(text: String) {
        if (!isConnected() || text.isEmpty()) return
        enqueuePacket(
            Packet(
                PacketType.CONTROL,
                NetworkUtils.nowMicros(),
                ControlMessage(action = ControlMessage.ACTION_TV_TEXT, reason = text).toBytes()
            )
        )
    }

    fun sendTouch(event: TouchEventPayload) {
        if (!isConnected()) return
        enqueuePacket(
            Packet(
                PacketType.TOUCH_EVENT,
                NetworkUtils.nowMicros(),
                event.toBytes()
            )
        )
    }

    fun sendVoiceLaunch(action: String, query: String): Boolean {
        if (!isConnected()) return false
        enqueuePacket(
            Packet(
                PacketType.CONTROL,
                NetworkUtils.nowMicros(),
                ControlMessage(action = action, reason = query).toBytes()
            )
        )
        return true
    }

    fun requestTvMirrorStart() {
        if (!isConnected()) return
        enqueuePacket(
            Packet(
                PacketType.CONTROL,
                NetworkUtils.nowMicros(),
                ControlMessage(action = ControlMessage.ACTION_TV_START_MIRROR).toBytes()
            )
        )
    }

    fun requestTvMirrorStop() {
        if (!isConnected()) return
        enqueuePacket(
            Packet(
                PacketType.CONTROL,
                NetworkUtils.nowMicros(),
                ControlMessage(action = ControlMessage.ACTION_TV_STOP_MIRROR).toBytes()
            )
        )
    }

    fun requestKeyFrame() {
        if (!isConnected()) return
        enqueuePacket(
            Packet(
                PacketType.CONTROL,
                NetworkUtils.nowMicros(),
                ControlMessage(action = ControlMessage.ACTION_REQUEST_KEYFRAME).toBytes()
            )
        )
    }

    private fun startWriterLoop(sock: Socket, writer: PacketWriter) {
        writeThread = Thread({
            var lastHeartbeatMs = System.currentTimeMillis()
            while (connectingOrConnected.get() && !sock.isClosed) {
                try {
                    val pkt = sendQueue.poll(500, TimeUnit.MILLISECONDS)
                    if (pkt != null) {
                        writer.writePacket(pkt)
                        lastHeartbeatMs = System.currentTimeMillis()
                    } else if (System.currentTimeMillis() - lastHeartbeatMs >= 2_000L) {
                        writer.writePacket(PacketType.HEARTBEAT, NetworkUtils.nowMicros(), ByteArray(0))
                        lastHeartbeatMs = System.currentTimeMillis()
                    }
                } catch (_: InterruptedException) {
                    break
                } catch (e: Exception) {
                    if (connectingOrConnected.get()) {
                        Log.w(TAG, "Wi-Fi remote write error: ${e.message}")
                    }
                    break
                }
            }
        }, "SiConnect-WifiRemoteWrite").apply {
            start()
        }
    }

    private fun enqueuePacket(packet: Packet) {
        if (!sendQueue.offer(packet)) {
            sendQueue.poll()
            sendQueue.offer(packet)
        }
    }

    private fun handleControlPacket(payload: ByteArray) {
        val msg = ControlMessage.fromBytes(payload)
        when (msg.action) {
            ControlMessage.ACTION_VIDEO_FORMAT -> {
                if (msg.width > 0 && msg.height > 0) {
                    videoListener?.onVideoFormat(msg.width, msg.height)
                }
            }
            ControlMessage.ACTION_TV_STATUS -> {
                try {
                    val json = JSONObject(msg.reason)
                    val acc = json.optBoolean("accessibility", accessibilityEnabled)
                    val mir = json.optBoolean("mirroring", mirroringActive)
                    val text = json.optString("message", "").ifBlank {
                        if (acc) {
                            "Đã kết nối SiConnect Wi-Fi (${tvName ?: hostIp})"
                        } else {
                            "Đã kết nối Wi-Fi — Hãy bấm \"Bật Remote Wi-Fi\" trên TV (1 lần) để vuốt/chạm"
                        }
                    }
                    notifyState(true, tvName, acc, mir, text)
                    videoListener?.onMirrorStatus(mir, text)
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun notifyState(
        connected: Boolean,
        tvName: String?,
        accessibilityEnabled: Boolean,
        mirroringActive: Boolean,
        statusText: String
    ) {
        this.accessibilityEnabled = accessibilityEnabled
        this.mirroringActive = mirroringActive
        this.lastStatusText = statusText
        for (l in stateListeners) {
            l.onWifiRemoteStateChanged(connected, tvName, accessibilityEnabled, mirroringActive, statusText)
        }
    }
}
