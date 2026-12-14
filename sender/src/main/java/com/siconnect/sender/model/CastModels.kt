package com.siconnect.sender.model

import com.siconnect.shared.NetworkMode
import com.siconnect.shared.SiConnectConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class CastConfig(
    val hostIp: String,
    val port: Int = SiConnectConfig.DEFAULT_TCP_PORT,
    val pin: String,
    val networkMode: NetworkMode = NetworkMode.LAN,
    val relayUrl: String = SiConnectConfig.DEFAULT_RELAY_URL,
    val videoEnabled: Boolean = true,
    val audioEnabled: Boolean = false,
    val remoteControlEnabled: Boolean = false
) {
    val bitrateBps: Int
        get() = if (networkMode == NetworkMode.LAN) {
            SiConnectConfig.LAN_BITRATE_BPS
        } else {
            SiConnectConfig.INTERNET_BITRATE_BPS
        }

    val targetFps: Int
        get() = if (networkMode == NetworkMode.LAN) {
            SiConnectConfig.LAN_FPS
        } else {
            SiConnectConfig.INTERNET_FPS
        }

    val maxDimension: Int
        get() = if (networkMode == NetworkMode.LAN) {
            SiConnectConfig.LAN_MAX_DIMENSION
        } else {
            SiConnectConfig.INTERNET_MAX_DIMENSION
        }

    val audioSampleRate: Int
        get() = if (networkMode == NetworkMode.LAN) {
            SiConnectConfig.AUDIO_SAMPLE_RATE_LAN
        } else {
            SiConnectConfig.AUDIO_SAMPLE_RATE_INTERNET
        }

    val audioChannels: Int
        get() = if (networkMode == NetworkMode.LAN) {
            SiConnectConfig.AUDIO_CHANNELS_LAN
        } else {
            SiConnectConfig.AUDIO_CHANNELS_INTERNET
        }
}

sealed class CastState {
    data object Idle : CastState()
    data class Connecting(val detail: String) : CastState()
    data class Streaming(val receiverName: String, val mode: NetworkMode) : CastState()
    data class Reconnecting(val attempt: Int, val maxAttempts: Int) : CastState()
    data class Error(val message: String) : CastState()
}

object CastStateHolder {
    private val _state = MutableStateFlow<CastState>(CastState.Idle)
    val state: StateFlow<CastState> = _state.asStateFlow()

    fun update(newState: CastState) {
        _state.value = newState
    }

    val isActive: Boolean
        get() = when (_state.value) {
            is CastState.Connecting,
            is CastState.Streaming,
            is CastState.Reconnecting -> true
            else -> false
        }
}
