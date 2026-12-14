package com.siconnect.sender.media

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import com.siconnect.shared.NetworkUtils
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Captures internal system/app playback audio on Android 10+ (API 29+) using
 * AudioPlaybackCaptureConfiguration without capturing microphone noise.
 */
@RequiresApi(Build.VERSION_CODES.Q)
class InternalAudioCapturer(
    private val mediaProjection: MediaProjection,
    private val sampleRate: Int,
    private val channelCount: Int,
    private val onAudioChunk: (pcmBytes: ByteArray, timestampUs: Long) -> Unit
) {
    private val running = AtomicBoolean(false)
    private var audioRecord: AudioRecord? = null
    private var captureThread: Thread? = null

    @SuppressLint("MissingPermission")
    fun start() {
        if (running.getAndSet(true)) return

        val channelMask = if (channelCount >= 2) {
            AudioFormat.CHANNEL_IN_STEREO
        } else {
            AudioFormat.CHANNEL_IN_MONO
        }
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            channelMask,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            Log.e(TAG, "Invalid AudioRecord minBufferSize: $minBuf")
            running.set(false)
            return
        }

        // 20ms chunk size with generous AudioRecord buffer so heavy browser video decoding
        // on the phone never causes capture underruns/crackles
        val chunkBytes = (sampleRate / 50) * channelCount * 2
        val recordBufferBytes = maxOf(minBuf * 4, chunkBytes * 8)

        try {
            val captureConfig = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()

            val audioFormat = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(channelMask)
                .build()

            val recorder = AudioRecord.Builder()
                .setAudioPlaybackCaptureConfig(captureConfig)
                .setAudioFormat(audioFormat)
                .setBufferSizeInBytes(recordBufferBytes)
                .build()

            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                Log.e(TAG, "AudioRecord failed to initialize")
                recorder.release()
                running.set(false)
                return
            }

            audioRecord = recorder
            recorder.startRecording()

            captureThread = Thread({
                val buffer = ByteArray(chunkBytes)
                while (running.get()) {
                    val read = recorder.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                    if (read > 0) {
                        onAudioChunk(buffer.copyOf(read), NetworkUtils.nowMicros())
                    } else if (read < 0) {
                        Log.w(TAG, "AudioRecord read returned error: $read")
                        break
                    }
                }
            }, "SiConnect-AudioCapture").apply {
                priority = Thread.MAX_PRIORITY
                start()
            }

            Log.i(TAG, "Internal audio capture started (${sampleRate}Hz, ${channelCount}ch)")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start internal audio capture", e)
            stop()
        }
    }

    fun stop() {
        running.set(false)
        val recorder = audioRecord
        audioRecord = null
        if (recorder != null) {
            try {
                recorder.stop()
            } catch (_: Exception) {
            }
            try {
                recorder.release()
            } catch (_: Exception) {
            }
        }
        val thread = captureThread
        captureThread = null
        if (thread != null && thread !== Thread.currentThread()) {
            try {
                thread.join(250)
            } catch (_: InterruptedException) {
            }
        }
    }

    companion object {
        private const val TAG = "InternalAudioCapturer"
    }
}
