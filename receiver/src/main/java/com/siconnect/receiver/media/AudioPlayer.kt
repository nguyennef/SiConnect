package com.siconnect.receiver.media

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Smooth, crackle-free PCM 16-bit AudioTrack player with a dedicated playback thread
 * and a small adaptive jitter buffer (~40ms pre-buffer) so Wi-Fi packet jitter never
 * tears PCM samples or causes AudioTrack underruns on Android TV Boxes.
 */
class AudioPlayer {
    private val lock = Any()
    private val running = AtomicBoolean(false)
    private val pcmQueue = ArrayBlockingQueue<ByteArray>(MAX_QUEUED_CHUNKS)

    private var audioTrack: AudioTrack? = null
    private var playThread: Thread? = null

    fun start(sampleRate: Int, channelCount: Int) {
        synchronized(lock) {
            stopLocked()
            val safeChannels = if (channelCount >= 2) 2 else 1
            val channelMask = if (safeChannels == 2) {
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

            // Frame size in bytes (16-bit PCM = 2 bytes per sample per channel)
            val frameSize = safeChannels * 2
            val target120msBytes = (sampleRate * frameSize * 120) / 1000
            val rawBufferSize = maxOf(minBuffer * 4, target120msBytes)
            val alignedBufferSize = ((rawBufferSize + frameSize - 1) / frameSize) * frameSize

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

                val track = AudioTrack.Builder()
                    .setAudioAttributes(attributes)
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(alignedBufferSize)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()

                pcmQueue.clear()
                audioTrack = track
                running.set(true)

                val thread = Thread({ playbackLoop(track, frameSize) }, "SiConnect-AudioPlay").apply {
                    priority = Thread.MAX_PRIORITY
                    start()
                }
                playThread = thread
                Log.i(TAG, "AudioTrack ready (${sampleRate}Hz, ${safeChannels}ch, buf=${alignedBufferSize}B)")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to initialize AudioTrack", e)
                stopLocked()
            }
        }
    }

    /**
     * Non-blocking enqueue from the network IO thread so audio never stalls video decoding.
     * Drops whole oldest chunks only if latency exceeds ~200ms, preserving exact PCM alignment.
     */
    fun writePcm(data: ByteArray) {
        if (data.isEmpty() || !running.get()) return
        if (pcmQueue.size >= DROP_THRESHOLD_CHUNKS) {
            pcmQueue.poll()
        }
        pcmQueue.offer(data)
    }

    fun stop() {
        synchronized(lock) {
            stopLocked()
        }
    }

    private fun playbackLoop(track: AudioTrack, frameSize: Int) {
        var started = false
        var dryPolls = 0
        val prebuffer = ArrayList<ByteArray>(PREBUFFER_CHUNKS)

        try {
            while (running.get()) {
                val chunk = pcmQueue.poll(40, TimeUnit.MILLISECONDS)
                if (chunk == null) {
                    if (started) {
                        dryPolls++
                        // After a network stall (> 120ms empty), gently pause and re-prebuffer 2 chunks
                        // instead of clicking through single starved frames
                        if (dryPolls >= 3) {
                            dryPolls = 0
                            started = false
                            prebuffer.clear()
                            try {
                                track.pause()
                                track.flush()
                            } catch (_: Exception) {
                            }
                        }
                    }
                    continue
                }
                dryPolls = 0
                val alignedLen = (chunk.size / frameSize) * frameSize
                if (alignedLen <= 0) continue

                if (!started) {
                    prebuffer.add(chunk)
                    if (prebuffer.size < PREBUFFER_CHUNKS) continue
                    track.play()
                    started = true
                    for (buffered in prebuffer) {
                        val bLen = (buffered.size / frameSize) * frameSize
                        if (bLen > 0) {
                            writeFully(track, buffered, bLen)
                        }
                    }
                    prebuffer.clear()
                } else {
                    writeFully(track, chunk, alignedLen)
                }
            }
        } catch (_: InterruptedException) {
        } catch (e: Exception) {
            if (running.get()) {
                Log.w(TAG, "Audio playback loop error: ${e.message}")
            }
        }
    }

    private fun writeFully(track: AudioTrack, data: ByteArray, length: Int) {
        var offset = 0
        while (offset < length && running.get()) {
            val written = track.write(data, offset, length - offset, AudioTrack.WRITE_BLOCKING)
            if (written <= 0) break
            offset += written
        }
    }

    private fun stopLocked() {
        running.set(false)
        pcmQueue.clear()
        val thread = playThread
        playThread = null
        val track = audioTrack
        audioTrack = null

        thread?.interrupt()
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
        if (thread != null && thread !== Thread.currentThread()) {
            try {
                thread.join(250)
            } catch (_: InterruptedException) {
            }
        }
    }

    companion object {
        private const val TAG = "AudioPlayer"
        private const val PREBUFFER_CHUNKS = 3
        private const val DROP_THRESHOLD_CHUNKS = 14
        private const val MAX_QUEUED_CHUNKS = 16
    }
}
