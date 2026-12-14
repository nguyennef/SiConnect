package com.siconnect.shared

import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

enum class NetworkMode {
    LAN,
    INTERNET;

    companion object {
        fun fromString(value: String?): NetworkMode {
            return entries.firstOrNull { it.name.equals(value, ignoreCase = true) } ?: LAN
        }
    }
}

/**
 * QR code payload displayed on Android TV and scanned by the phone sender.
 * Format: {"ip":"<LAN_IP>","port":8888,"pin":"<6_DIGIT_PIN>"}
 */
data class QrPayload(
    val ip: String,
    val port: Int = SiConnectConfig.DEFAULT_TCP_PORT,
    val pin: String
) {
    fun toJson(): String {
        return JSONObject().apply {
            put("ip", ip)
            put("port", port)
            put("pin", pin)
        }.toString()
    }

    companion object {
        fun fromJson(raw: String): QrPayload? {
            return try {
                val obj = JSONObject(raw.trim())
                val ip = obj.optString("ip", "").trim()
                val port = obj.optInt("port", SiConnectConfig.DEFAULT_TCP_PORT)
                val pin = obj.optString("pin", "").trim()
                if (ip.isEmpty() || pin.length != 6 || !pin.all { it.isDigit() } || port !in 1..65535) {
                    null
                } else {
                    QrPayload(ip = ip, port = port, pin = pin)
                }
            } catch (_: Exception) {
                null
            }
        }
    }
}

data class HandshakeRequest(
    val pin: String,
    val deviceName: String,
    val networkMode: NetworkMode,
    val videoEnabled: Boolean,
    val audioEnabled: Boolean,
    val remoteControlEnabled: Boolean,
    val videoWidth: Int,
    val videoHeight: Int,
    val videoFps: Int,
    val audioSampleRate: Int,
    val audioChannels: Int,
    val sessionType: String = SESSION_CAST
) {
    fun toBytes(): ByteArray {
        val json = JSONObject().apply {
            put("pin", pin)
            put("deviceName", deviceName)
            put("networkMode", networkMode.name)
            put("videoEnabled", videoEnabled)
            put("audioEnabled", audioEnabled)
            put("remoteControlEnabled", remoteControlEnabled)
            put("videoWidth", videoWidth)
            put("videoHeight", videoHeight)
            put("videoFps", videoFps)
            put("audioSampleRate", audioSampleRate)
            put("audioChannels", audioChannels)
            put("sessionType", sessionType)
        }
        return json.toString().toByteArray(StandardCharsets.UTF_8)
    }

    companion object {
        const val SESSION_CAST = "cast"
        const val SESSION_QUICK_CONTROL = "quick_control"
        const val SESSION_TV_REMOTE = "tv_remote"

        fun fromBytes(bytes: ByteArray): HandshakeRequest {
            val json = JSONObject(String(bytes, StandardCharsets.UTF_8))
            return HandshakeRequest(
                pin = json.optString("pin", ""),
                deviceName = json.optString("deviceName", "Android"),
                networkMode = NetworkMode.fromString(json.optString("networkMode", "LAN")),
                videoEnabled = json.optBoolean("videoEnabled", true),
                audioEnabled = json.optBoolean("audioEnabled", false),
                remoteControlEnabled = json.optBoolean("remoteControlEnabled", false),
                videoWidth = json.optInt("videoWidth", 720),
                videoHeight = json.optInt("videoHeight", 1280),
                videoFps = json.optInt("videoFps", SiConnectConfig.LAN_FPS),
                audioSampleRate = json.optInt("audioSampleRate", SiConnectConfig.AUDIO_SAMPLE_RATE_LAN),
                audioChannels = json.optInt("audioChannels", SiConnectConfig.AUDIO_CHANNELS_LAN),
                sessionType = json.optString("sessionType", SESSION_CAST)
            )
        }
    }
}

data class HandshakeResponse(
    val accepted: Boolean,
    val reason: String = "",
    val receiverName: String = "SiConnect TV"
) {
    fun toBytes(): ByteArray {
        val json = JSONObject().apply {
            put("accepted", accepted)
            put("reason", reason)
            put("receiverName", receiverName)
        }
        return json.toString().toByteArray(StandardCharsets.UTF_8)
    }

    companion object {
        fun fromBytes(bytes: ByteArray): HandshakeResponse {
            val json = JSONObject(String(bytes, StandardCharsets.UTF_8))
            return HandshakeResponse(
                accepted = json.optBoolean("accepted", false),
                reason = json.optString("reason", ""),
                receiverName = json.optString("receiverName", "SiConnect TV")
            )
        }
    }
}

data class ControlMessage(
    val action: String,
    val width: Int = 0,
    val height: Int = 0,
    val rotation: Int = 0,
    val reason: String = ""
) {
    fun toBytes(): ByteArray {
        val json = JSONObject().apply {
            put("action", action)
            if (width > 0) put("width", width)
            if (height > 0) put("height", height)
            put("rotation", rotation)
            if (reason.isNotEmpty()) put("reason", reason)
        }
        return json.toString().toByteArray(StandardCharsets.UTF_8)
    }

    companion object {
        const val ACTION_VIDEO_FORMAT = "video_format"
        const val ACTION_REQUEST_KEYFRAME = "request_keyframe"
        const val ACTION_DISCONNECT = "disconnect"
        const val ACTION_LAUNCH_APP = "launch_app"
        const val ACTION_OPEN_YOUTUBE = "open_youtube"
        const val ACTION_TV_KEY = "tv_key"
        const val ACTION_TV_TEXT = "tv_text"
        const val ACTION_TV_START_MIRROR = "tv_start_mirror"
        const val ACTION_TV_STOP_MIRROR = "tv_stop_mirror"
        const val ACTION_TV_STATUS = "tv_status"

        fun fromBytes(bytes: ByteArray): ControlMessage {
            val json = JSONObject(String(bytes, StandardCharsets.UTF_8))
            return ControlMessage(
                action = json.optString("action", ""),
                width = json.optInt("width", 0),
                height = json.optInt("height", 0),
                rotation = json.optInt("rotation", 0),
                reason = json.optString("reason", "")
            )
        }
    }
}

/**
 * Compact 25-byte binary touch/gesture event sent from TV receiver to phone sender.
 * All coordinates are normalized in [0f, 1f] relative to the active phone display area.
 */
data class TouchEventPayload(
    val action: Byte,
    val startX: Float,
    val startY: Float,
    val endX: Float = startX,
    val endY: Float = startY,
    val scrollDeltaY: Float = 0f,
    val durationMs: Int = 60
) {
    fun toBytes(): ByteArray {
        return ByteBuffer.allocate(PAYLOAD_BYTES)
            .order(ByteOrder.BIG_ENDIAN)
            .put(action)
            .putFloat(startX.coerceIn(0f, 1f))
            .putFloat(startY.coerceIn(0f, 1f))
            .putFloat(endX.coerceIn(0f, 1f))
            .putFloat(endY.coerceIn(0f, 1f))
            .putFloat(scrollDeltaY)
            .putInt(durationMs.coerceIn(10, 2_000))
            .array()
    }

    companion object {
        const val PAYLOAD_BYTES = 1 + 4 * 5 + 4

        const val ACTION_TAP: Byte = 1
        const val ACTION_SWIPE: Byte = 2
        const val ACTION_SCROLL: Byte = 3
        const val ACTION_BACK: Byte = 4
        const val ACTION_HOME: Byte = 5

        fun fromBytes(bytes: ByteArray): TouchEventPayload? {
            if (bytes.size < PAYLOAD_BYTES) return null
            val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
            return TouchEventPayload(
                action = buffer.get(),
                startX = buffer.getFloat(),
                startY = buffer.getFloat(),
                endX = buffer.getFloat(),
                endY = buffer.getFloat(),
                scrollDeltaY = buffer.getFloat(),
                durationMs = buffer.getInt()
            )
        }
    }
}
