package com.siconnect.sender.network

import android.util.Log
import com.siconnect.shared.HandshakeRequest
import com.siconnect.shared.HandshakeResponse
import com.siconnect.shared.NetworkUtils
import com.siconnect.shared.Packet
import com.siconnect.shared.PacketReader
import com.siconnect.shared.PacketType
import com.siconnect.shared.PacketWriter
import com.siconnect.shared.SiConnectConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Abstraction for zero-latency packet transport supporting both:
 * - LAN direct TCP socket (TCP_NODELAY = true)
 * - Internet Relay WebSocket (OkHttp binary frames)
 */
interface CastTransport {
    interface Callback {
        fun onIncomingPacket(packet: Packet)
        fun onDisconnected(reason: String)
    }

    @Throws(IOException::class)
    suspend fun connectAndHandshake(request: HandshakeRequest): HandshakeResponse

    @Throws(IOException::class)
    fun sendPacket(type: Byte, timestampUs: Long, payload: ByteArray, offset: Int = 0, length: Int = payload.size)

    fun isConnected(): Boolean
    fun close()
}

/**
 * Direct LAN TCP socket transport with TCP_NODELAY enabled (Nagle algorithm disabled).
 */
class LanTcpTransport(
    private val hostIp: String,
    private val port: Int,
    private val callback: CastTransport.Callback
) : CastTransport {

    private var socket: Socket? = null
    private var writer: PacketWriter? = null
    private var readerThread: Thread? = null
    private val connected = AtomicBoolean(false)

    override suspend fun connectAndHandshake(request: HandshakeRequest): HandshakeResponse {
        val sock = Socket()
        try {
            sock.tcpNoDelay = true
            sock.sendBufferSize = SiConnectConfig.SOCKET_BUFFER_BYTES
            sock.receiveBufferSize = SiConnectConfig.SOCKET_BUFFER_BYTES
            sock.keepAlive = true
            sock.connect(InetSocketAddress(hostIp, port), SiConnectConfig.SOCKET_CONNECT_TIMEOUT_MS)
            sock.soTimeout = SiConnectConfig.SOCKET_READ_TIMEOUT_MS

            val packetWriter = PacketWriter(sock.getOutputStream())
            val packetReader = PacketReader(sock.getInputStream())

            packetWriter.writePacket(PacketType.HANDSHAKE, NetworkUtils.nowMicros(), request.toBytes())
            val responsePacket = packetReader.readPacketOrNull()
                ?: throw IOException("TV đã đóng kết nối khi bắt tay")
            if (responsePacket.type != PacketType.HANDSHAKE) {
                throw IOException("Phản hồi bắt tay không hợp lệ từ TV")
            }

            val response = HandshakeResponse.fromBytes(responsePacket.payload)
            if (!response.accepted) {
                throw IOException(response.reason.ifBlank { "TV từ chối kết nối (sai mã PIN)" })
            }

            socket = sock
            writer = packetWriter
            connected.set(true)

            readerThread = Thread({
                try {
                    while (connected.get() && !sock.isClosed) {
                        val incoming = packetReader.readPacketOrNull() ?: break
                        callback.onIncomingPacket(incoming)
                    }
                } catch (e: Exception) {
                    if (connected.get()) {
                        Log.w(TAG, "LAN socket read error: ${e.message}")
                    }
                } finally {
                    if (connected.compareAndSet(true, false)) {
                        closeSocketQuietly(sock)
                        callback.onDisconnected("Mất kết nối LAN với TV")
                    }
                }
            }, "SiConnect-LanReader").apply { start() }

            return response
        } catch (e: Exception) {
            closeSocketQuietly(sock)
            throw if (e is IOException) e else IOException(e.message ?: "Lỗi kết nối LAN", e)
        }
    }

    override fun sendPacket(type: Byte, timestampUs: Long, payload: ByteArray, offset: Int, length: Int) {
        val w = writer ?: throw IOException("Socket chưa kết nối")
        if (!connected.get()) throw IOException("Socket đã ngắt")
        try {
            w.writePacket(type, timestampUs, payload, offset, length)
        } catch (e: IOException) {
            if (connected.compareAndSet(true, false)) {
                closeSocketQuietly(socket)
                callback.onDisconnected("Lỗi gửi dữ liệu qua LAN: ${e.message}")
            }
            throw e
        }
    }

    override fun isConnected(): Boolean = connected.get()

    override fun close() {
        connected.set(false)
        closeSocketQuietly(socket)
        socket = null
        writer = null
    }

    private fun closeSocketQuietly(s: Socket?) {
        try {
            s?.close()
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val TAG = "LanTcpTransport"
    }
}

/**
 * Internet Relay WebSocket transport using OkHttp binary messages with the shared Packet framing.
 */
class WebSocketRelayTransport(
    private val relayUrl: String,
    private val pin: String,
    private val callback: CastTransport.Callback
) : CastTransport {

    private val client = OkHttpClient.Builder()
        .pingInterval(15, TimeUnit.SECONDS)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    @Volatile
    private var webSocket: WebSocket? = null
    private val connected = AtomicBoolean(false)

    override suspend fun connectAndHandshake(request: HandshakeRequest): HandshakeResponse {
        val encodedPin = URLEncoder.encode(pin, "UTF-8")
        val separator = if (relayUrl.contains("?")) "&" else "?"
        val fullUrl = "${relayUrl.trim()}${separator}room=$encodedPin&role=sender"

        val handshakeDeferred = CompletableDeferred<HandshakeResponse>()
        val wsRequest = Request.Builder().url(fullUrl).build()

        webSocket = client.newWebSocket(wsRequest, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                val packet = Packet(PacketType.HANDSHAKE, NetworkUtils.nowMicros(), request.toBytes())
                ws.send(packet.toFramedBytes().toByteString())
            }

            override fun onMessage(ws: WebSocket, bytes: ByteString) {
                try {
                    val packet = Packet.fromFramedBytes(bytes.toByteArray())
                    if (packet.type == PacketType.HANDSHAKE && !handshakeDeferred.isCompleted) {
                        val resp = HandshakeResponse.fromBytes(packet.payload)
                        if (resp.accepted) {
                            connected.set(true)
                        }
                        handshakeDeferred.complete(resp)
                    } else if (connected.get()) {
                        callback.onIncomingPacket(packet)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Malformed relay message: ${e.message}")
                }
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                if (!handshakeDeferred.isCompleted) {
                    handshakeDeferred.completeExceptionally(IOException("Relay đã đóng kết nối ($reason)"))
                }
                if (connected.compareAndSet(true, false)) {
                    callback.onDisconnected("Ngắt kết nối Internet Relay")
                }
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                val err = IOException("Không thể kết nối Relay Server: ${t.message ?: "lỗi mạng"}", t)
                if (!handshakeDeferred.isCompleted) {
                    handshakeDeferred.completeExceptionally(err)
                }
                if (connected.compareAndSet(true, false)) {
                    callback.onDisconnected(err.message ?: "Lỗi kết nối Relay")
                }
            }
        })

        val response = try {
            withTimeout(8_000L) { handshakeDeferred.await() }
        } catch (e: Exception) {
            close()
            throw IOException("Hết thời gian chờ phản hồi từ TV qua Internet Relay", e)
        }

        if (!response.accepted) {
            close()
            throw IOException(response.reason.ifBlank { "TV từ chối kết nối qua Relay" })
        }
        return response
    }

    override fun sendPacket(type: Byte, timestampUs: Long, payload: ByteArray, offset: Int, length: Int) {
        val ws = webSocket ?: throw IOException("WebSocket chưa sẵn sàng")
        if (!connected.get()) throw IOException("WebSocket đã đóng")
        val slice = if (offset == 0 && length == payload.size) {
            payload
        } else {
            payload.copyOfRange(offset, offset + length)
        }
        val framed = Packet(type, timestampUs, slice).toFramedBytes()
        if (!ws.send(framed.toByteString())) {
            if (connected.compareAndSet(true, false)) {
                callback.onDisconnected("Hàng đợi WebSocket bị ngắt")
            }
            throw IOException("Không thể gửi gói tin qua WebSocket")
        }
    }

    override fun isConnected(): Boolean = connected.get()

    override fun close() {
        connected.set(false)
        webSocket?.close(1000, "Client closed")
        webSocket = null
    }

    companion object {
        private const val TAG = "WebSocketRelayTransport"
    }
}
