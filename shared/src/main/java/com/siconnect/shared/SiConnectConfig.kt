package com.siconnect.shared

/**
 * Shared protocol and streaming configuration constants for SiConnect.
 */
object SiConnectConfig {
    const val DEFAULT_TCP_PORT = 8888

    /** NSD / mDNS service type advertised by the TV receiver. */
    const val NSD_SERVICE_TYPE = "_lowlatencycast._tcp."
    const val NSD_SERVICE_TYPE_RAW = "_lowlatencycast._tcp"
    const val NSD_SERVICE_NAME_PREFIX = "SiConnect-"
    const val NSD_ATTR_PIN = "pin"
    const val NSD_ATTR_PORT = "tcpPort"

    /** Fallback WebSocket Relay endpoint for cross-network Internet streaming. */
    const val DEFAULT_RELAY_URL = "wss://relay.siconnect.dev/ws"

    /** Zero-latency H.264 video settings. */
    const val VIDEO_MIME_TYPE = "video/avc"
    const val LAN_BITRATE_BPS = 6_000_000
    const val LAN_FPS = 60
    const val LAN_MAX_DIMENSION = 1600

    const val INTERNET_BITRATE_BPS = 3_500_000
    const val INTERNET_FPS = 30
    const val INTERNET_MAX_DIMENSION = 1280

    const val VIDEO_I_FRAME_INTERVAL_SEC = 2

    /** Low-latency PCM 16-bit audio settings. */
    const val AUDIO_SAMPLE_RATE_LAN = 48_000
    const val AUDIO_CHANNELS_LAN = 2
    const val AUDIO_SAMPLE_RATE_INTERNET = 24_000
    const val AUDIO_CHANNELS_INTERNET = 1

    /** Socket and heartbeat settings. */
    const val SOCKET_CONNECT_TIMEOUT_MS = 5_000
    const val SOCKET_READ_TIMEOUT_MS = 6_000
    const val SOCKET_BUFFER_BYTES = 512 * 1024
    const val HEARTBEAT_INTERVAL_MS = 1_500L
    const val HEARTBEAT_TIMEOUT_MS = 5_000L
    const val MAX_RECONNECT_ATTEMPTS = 5
    const val RECONNECT_BASE_DELAY_MS = 1_000L

    /** Safety cap for single binary packet payload (8 MB). */
    const val MAX_PAYLOAD_SIZE = 8 * 1024 * 1024

    /** In-app OTA update metadata published automatically by GitHub Actions on every release. */
    const val UPDATE_MANIFEST_URL =
        "https://github.com/nguyennef/SiConnect/releases/download/latest/version.json"
}
