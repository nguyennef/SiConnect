package com.siconnect.receiver.media

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.util.Log

/**
 * Ultra-low-latency PCM 16-bit AudioTrack player for incoming audio frames.
 */
class AudioPlayer {
    private val lock = Any()
    private var audioTrack: AudioTrack? = null

    fun start(sampleRate: Int, channelCount: Int) {
        synchronized(lock) {
            stopLocked()
            val channelMask = if (channelCount >= 2) {
                AudioFormat.CHANNEL_OUT_STEREO
            } else {
                AudioFormat.CHANNEL_OUT_MONO
            }
            val minBuffer = AudioTrack.getMinBufferSize(
                sampleRate,
                channelMask,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuffer <= 0) {
                Log.e(TAG, "Invalid AudioTrack minBufferSize: $minBuffer")
                return
            }

            try {
                val attributes = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build()

                val format = AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setChannelMask(channelMask)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build()

                val builder = AudioTrack.Builder()
                    .setAudioAttributes(attributes)
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(minBuffer)
                    .setTransferMode(AudioTrack.MODE_STREAM)

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                }

                audioTrack = builder.build().apply {
                    play()
                }
                Log.i(TAG, "AudioTrack started (${sampleRate}Hz, ${channelCount}ch, buf=${minBuffer}B)")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to initialize AudioTrack", e)
                stopLocked()
            }
        }
    }

    fun writePcm(data: ByteArray) {
        if (data.isEmpty()) return
        synchronized(lock) {
            val track = audioTrack ?: return
            try {
                track.write(data, 0, data.size, AudioTrack.WRITE_NON_BLOCKING)
            } catch (e: Exception) {
                Log.w(TAG, "AudioTrack write error: ${e.message}")
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            stopLocked()
        }
    }

    private fun stopLocked() {
        val track = audioTrack
        audioTrack = null
        if (track != null) {
            try {
                track.pause()
                track.flush()
                track.stop()
            } catch (_: Exception) {
            }
            try {
                track.release()
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        private const val TAG = "AudioPlayer"
    }
}
