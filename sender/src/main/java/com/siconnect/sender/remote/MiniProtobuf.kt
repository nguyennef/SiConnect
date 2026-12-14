package com.siconnect.sender.remote

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets

/**
 * Minimal, zero-dependency Protobuf wire-format encoder/decoder with varint length-delimited
 * stream framing used by Android TV Remote Protocol v2 (ports 6467 and 6466).
 */
internal object MiniProtobuf {
    const val WIRE_VARINT = 0
    const val WIRE_FIXED64 = 1
    const val WIRE_LENGTH_DELIMITED = 2
    const val WIRE_FIXED32 = 5

    class Writer {
        private val out = ByteArrayOutputStream()

        fun writeVarintField(fieldNumber: Int, value: Long) {
            writeTag(fieldNumber, WIRE_VARINT)
            writeRawVarint(value)
        }

        fun writeIntField(fieldNumber: Int, value: Int) {
            writeVarintField(fieldNumber, value.toLong() and 0xFFFFFFFFL)
        }

        fun writeBoolField(fieldNumber: Int, value: Boolean) {
            writeVarintField(fieldNumber, if (value) 1L else 0L)
        }

        fun writeBytesField(fieldNumber: Int, bytes: ByteArray) {
            writeTag(fieldNumber, WIRE_LENGTH_DELIMITED)
            writeRawVarint(bytes.size.toLong())
            out.write(bytes)
        }

        fun writeStringField(fieldNumber: Int, value: String) {
            writeBytesField(fieldNumber, value.toByteArray(StandardCharsets.UTF_8))
        }

        fun writeMessageField(fieldNumber: Int, block: Writer.() -> Unit) {
            val child = Writer().apply(block).toByteArray()
            writeBytesField(fieldNumber, child)
        }

        fun toByteArray(): ByteArray = out.toByteArray()

        private fun writeTag(fieldNumber: Int, wireType: Int) {
            writeRawVarint(((fieldNumber shl 3) or wireType).toLong())
        }

        private fun writeRawVarint(initial: Long) {
            var v = initial
            while (true) {
                if ((v and 0x7FL.inv()) == 0L) {
                    out.write(v.toInt())
                    return
                }
                out.write(((v and 0x7FL) or 0x80L).toInt())
                v = v ushr 7
            }
        }
    }

    data class Field(
        val number: Int,
        val wireType: Int,
        val varint: Long = 0L,
        val bytes: ByteArray = ByteArray(0)
    ) {
        fun asString(): String = String(bytes, StandardCharsets.UTF_8)
        fun asInt(): Int = varint.toInt()
        fun asBool(): Boolean = varint != 0L
    }

    fun parseFields(data: ByteArray): List<Field> {
        val fields = mutableListOf<Field>()
        var pos = 0
        while (pos < data.size) {
            val (tag, nextPos) = readVarint(data, pos)
            pos = nextPos
            val fieldNumber = (tag ushr 3).toInt()
            val wireType = (tag and 0x07L).toInt()
            when (wireType) {
                WIRE_VARINT -> {
                    val (v, p2) = readVarint(data, pos)
                    pos = p2
                    fields.add(Field(fieldNumber, wireType, varint = v))
                }
                WIRE_LENGTH_DELIMITED -> {
                    val (lenLong, p2) = readVarint(data, pos)
                    pos = p2
                    val len = lenLong.toInt()
                    if (len < 0 || pos + len > data.size) {
                        throw IOException("Corrupt protobuf length-delimited field #$fieldNumber: $len")
                    }
                    val slice = data.copyOfRange(pos, pos + len)
                    pos += len
                    fields.add(Field(fieldNumber, wireType, bytes = slice))
                }
                WIRE_FIXED64 -> {
                    if (pos + 8 > data.size) throw IOException("Truncated fixed64 field #$fieldNumber")
                    pos += 8
                }
                WIRE_FIXED32 -> {
                    if (pos + 4 > data.size) throw IOException("Truncated fixed32 field #$fieldNumber")
                    pos += 4
                }
                else -> throw IOException("Unsupported protobuf wireType=$wireType on field #$fieldNumber")
            }
        }
        return fields
    }

    private fun readVarint(data: ByteArray, startPos: Int): Pair<Long, Int> {
        var result = 0L
        var shift = 0
        var pos = startPos
        while (pos < data.size && shift < 64) {
            val b = data[pos++].toInt() and 0xFF
            result = result or ((b and 0x7F).toLong() shl shift)
            if ((b and 0x80) == 0) {
                return result to pos
            }
            shift += 7
        }
        throw IOException("Malformed varint in protobuf payload")
    }

    @Throws(IOException::class)
    fun writeDelimited(output: OutputStream, payload: ByteArray) {
        val header = ByteArrayOutputStream(5)
        var len = payload.size
        while (true) {
            if ((len and 0x7F.inv()) == 0) {
                header.write(len)
                break
            }
            header.write((len and 0x7F) or 0x80)
            len = len ushr 7
        }
        output.write(header.toByteArray())
        output.write(payload)
        output.flush()
    }

    @Throws(IOException::class)
    fun readDelimited(input: InputStream): ByteArray? {
        var length = 0
        var shift = 0
        while (shift < 32) {
            val b = input.read()
            if (b == -1) {
                if (shift == 0) return null
                throw EOFException("Unexpected EOF while reading varint length")
            }
            length = length or ((b and 0x7F) shl shift)
            if ((b and 0x80) == 0) {
                break
            }
            shift += 7
        }
        if (length < 0 || length > 2 * 1024 * 1024) {
            throw IOException("Invalid delimited protobuf frame size: $length")
        }
        val buf = ByteArray(length)
        var readTotal = 0
        while (readTotal < length) {
            val n = input.read(buf, readTotal, length - readTotal)
            if (n < 0) throw EOFException("Truncated protobuf message ($readTotal/$length)")
            readTotal += n
        }
        return buf
    }
}
