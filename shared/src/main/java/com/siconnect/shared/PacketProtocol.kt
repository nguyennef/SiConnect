package com.siconnect.shared

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Binary packet framing protocol for zero-latency streaming over TCP or WebSocket.
 *
 * Wire layout (Big-Endian):
 * - [1 byte]  PacketType (0x01=VideoConfig, 0x02=VideoFrame, 0x03=AudioFrame, 0x04=TouchEvent, ...)
 * - [8 bytes] Timestamp in microseconds (Long)
 * - [4 bytes] PayloadLength in bytes (Int)
 * - [N bytes] Raw Payload
 */
object PacketType {
    const val VIDEO_CONFIG: Byte = 0x01
    const val VIDEO_FRAME: Byte = 0x02
    const val AUDIO_FRAME: Byte = 0x03
    const val TOUCH_EVENT: Byte = 0x04
    const val HANDSHAKE: Byte = 0x05
    const val CONTROL: Byte = 0x06
    const val HEARTBEAT: Byte = 0x07
}

data class Packet(
    val type: Byte,
    val timestampUs: Long,
    val payload: ByteArray
) {
    fun toFramedBytes(): ByteArray {
        val buffer = ByteBuffer.allocate(HEADER_SIZE + payload.size)
            .order(ByteOrder.BIG_ENDIAN)
        buffer.put(type)
        buffer.putLong(timestampUs)
        buffer.putInt(payload.size)
        buffer.put(payload)
        return buffer.array()
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Packet) return false
        return type == other.type &&
            timestampUs == other.timestampUs &&
            payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var result = type.hashCode()
        result = 31 * result + timestampUs.hashCode()
        result = 31 * result + payload.contentHashCode()
        return result
    }

    companion object {
        const val HEADER_SIZE = 1 + 8 + 4

        fun fromFramedBytes(bytes: ByteArray): Packet {
            if (bytes.size < HEADER_SIZE) {
                throw IOException("Packet too short: ${bytes.size} bytes")
            }
            val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
            val type = buffer.get()
            val timestampUs = buffer.getLong()
            val length = buffer.getInt()
            if (length < 0 || length > SiConnectConfig.MAX_PAYLOAD_SIZE) {
                throw IOException("Invalid payload length: $length")
            }
            if (bytes.size < HEADER_SIZE + length) {
                throw IOException("Truncated packet: expected $length payload bytes")
            }
            val payload = ByteArray(length)
            buffer.get(payload)
            return Packet(type, timestampUs, payload)
        }
    }
}

/**
 * Sequential binary packet reader backed by a buffered stream.
 */
class PacketReader(inputStream: InputStream) {
    private val dataInput = DataInputStream(BufferedInputStream(inputStream, 64 * 1024))

    @Throws(IOException::class)
    fun readPacket(): Packet {
        val type = dataInput.readByte()
        val timestampUs = dataInput.readLong()
        val length = dataInput.readInt()
        if (length < 0 || length > SiConnectConfig.MAX_PAYLOAD_SIZE) {
            throw IOException("Corrupt packet length: $length")
        }
        val payload = ByteArray(length)
        if (length > 0) {
            dataInput.readFully(payload)
        }
        return Packet(type, timestampUs, payload)
    }

    fun readPacketOrNull(): Packet? {
        return try {
            readPacket()
        } catch (_: EOFException) {
            null
        }
    }
}

/**
 * Thread-safe binary packet writer that flushes immediately for TCP_NODELAY delivery.
 */
class PacketWriter(outputStream: OutputStream) {
    private val dataOutput = DataOutputStream(BufferedOutputStream(outputStream, 64 * 1024))
    private val writeLock = Any()

    @Throws(IOException::class)
    fun writePacket(type: Byte, timestampUs: Long, payload: ByteArray, offset: Int = 0, length: Int = payload.size) {
        synchronized(writeLock) {
            dataOutput.writeByte(type.toInt())
            dataOutput.writeLong(timestampUs)
            dataOutput.writeInt(length)
            if (length > 0) {
                dataOutput.write(payload, offset, length)
            }
            dataOutput.flush()
        }
    }

    @Throws(IOException::class)
    fun writePacket(packet: Packet) {
        writePacket(packet.type, packet.timestampUs, packet.payload)
    }
}
