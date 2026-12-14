package com.siconnect.receiver.media

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import android.view.Surface
import com.siconnect.shared.SiConnectConfig
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Zero-buffer hardware H.264 decoder rendering directly to a SurfaceView's Surface.
 * Output frames are released immediately with render=true to eliminate buffering latency.
 */
class VideoDecoder(
    private val onVideoSizeChanged: (width: Int, height: Int) -> Unit,
    private val onRequestKeyFrame: () -> Unit = {}
) {
    private val lock = Any()
    private val running = AtomicBoolean(false)

    private var mediaCodec: MediaCodec? = null
    private var outputThread: Thread? = null

    @Volatile
    private var activeSurface: Surface? = null
    private var configuredWidth = 1280
    private var configuredHeight = 720
    private var pendingConfigData: ByteArray? = null

    fun attachSurface(surface: Surface) {
        var shouldRequestKeyFrame = false
        synchronized(lock) {
            val changed = activeSurface !== surface
            activeSurface = surface
            if (mediaCodec == null && pendingConfigData != null) {
                startCodecLocked(configuredWidth, configuredHeight, pendingConfigData)
                shouldRequestKeyFrame = true
            } else if (changed && mediaCodec != null) {
                // Surface was recreated while codec was active -> restart decoder on the new Surface
                startCodecLocked(configuredWidth, configuredHeight, pendingConfigData)
                shouldRequestKeyFrame = true
            } else if (mediaCodec == null) {
                shouldRequestKeyFrame = true
            }
        }
        if (shouldRequestKeyFrame) {
            onRequestKeyFrame()
        }
    }

    fun detachSurface() {
        synchronized(lock) {
            activeSurface = null
            stopCodecLocked()
        }
    }

    /**
     * Updates target video dimensions (e.g., on handshake or Portrait/Landscape phone rotation).
     */
    fun configureFormat(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        var restarted = false
        synchronized(lock) {
            val sizeChanged = configuredWidth != width || configuredHeight != height
            configuredWidth = width
            configuredHeight = height
            onVideoSizeChanged(width, height)
            if (sizeChanged && mediaCodec != null) {
                stopCodecLocked()
                pendingConfigData = null
                restarted = true
            }
        }
        if (restarted) {
            onRequestKeyFrame()
        }
    }

    /**
     * Feeds H.264 SPS/PPS codec configuration data (PacketType.VIDEO_CONFIG).
     */
    fun submitVideoConfig(csdBytes: ByteArray, timestampUs: Long) {
        if (csdBytes.isEmpty()) return
        synchronized(lock) {
            pendingConfigData = csdBytes.copyOf()
            val surface = activeSurface ?: return
            if (mediaCodec == null) {
                startCodecLocked(configuredWidth, configuredHeight, pendingConfigData)
            } else {
                queueInputBufferLocked(csdBytes, timestampUs, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
            }
        }
    }

    /**
     * Feeds an encoded H.264 video frame directly into MediaCodec input buffer.
     */
    fun submitVideoFrame(frameBytes: ByteArray, timestampUs: Long) {
        if (frameBytes.isEmpty()) return
        synchronized(lock) {
            if (mediaCodec == null) {
                if (activeSurface == null) return
                startCodecLocked(configuredWidth, configuredHeight, pendingConfigData)
            }
            queueInputBufferLocked(frameBytes, timestampUs, 0)
        }
    }

    /**
     * Stops the current MediaCodec session without detaching the SurfaceView's Surface,
     * so subsequent reconnections render immediately without waiting for surfaceCreated().
     */
    fun resetSession() {
        synchronized(lock) {
            pendingConfigData = null
            stopCodecLocked()
        }
    }

    fun release() {
        synchronized(lock) {
            pendingConfigData = null
            activeSurface = null
            stopCodecLocked()
        }
    }

    private fun startCodecLocked(width: Int, height: Int, initialCsd: ByteArray?) {
        val surface = activeSurface ?: return
        if (!surface.isValid) return

        stopCodecLocked()

        try {
            val codec = MediaCodec.createDecoderByType(SiConnectConfig.VIDEO_MIME_TYPE)
            val format = buildDecoderFormat(width, height, initialCsd, enableLowLatency = true)
            try {
                codec.configure(format, surface, null, 0)
            } catch (e: Exception) {
                Log.w(TAG, "Low-latency decoder config rejected, retrying standard format: ${e.message}")
                val fallback = buildDecoderFormat(width, height, initialCsd, enableLowLatency = false)
                codec.configure(fallback, surface, null, 0)
            }
            codec.start()
            mediaCodec = codec
            running.set(true)

            val drainThread = Thread({ drainOutputLoop(codec) }, "SiConnect-VideoDecoderOut").apply {
                priority = Thread.MAX_PRIORITY
                start()
            }
            outputThread = drainThread

            if (initialCsd != null) {
                queueInputBufferLocked(initialCsd, 0L, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
            }
            Log.i(TAG, "Hardware H.264 decoder started (${width}x${height})")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start hardware video decoder", e)
            stopCodecLocked()
        }
    }

    private fun buildDecoderFormat(
        width: Int,
        height: Int,
        initialCsd: ByteArray?,
        enableLowLatency: Boolean
    ): MediaFormat {
        return MediaFormat.createVideoFormat(SiConnectConfig.VIDEO_MIME_TYPE, width, height).apply {
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, width * height)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            if (enableLowLatency) {
                setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE.toInt())
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                }
            }
            if (initialCsd != null && initialCsd.isNotEmpty()) {
                setByteBuffer("csd-0", ByteBuffer.wrap(initialCsd))
            }
        }
    }

    private fun queueInputBufferLocked(data: ByteArray, timestampUs: Long, flags: Int) {
        val codec = mediaCodec ?: return
        try {
            val inputIndex = codec.dequeueInputBuffer(INPUT_TIMEOUT_US)
            if (inputIndex >= 0) {
                val inputBuffer = codec.getInputBuffer(inputIndex) ?: return
                inputBuffer.clear()
                if (data.size <= inputBuffer.capacity()) {
                    inputBuffer.put(data)
                    codec.queueInputBuffer(inputIndex, 0, data.size, timestampUs, flags)
                } else {
                    Log.w(TAG, "Dropping oversized H.264 frame: ${data.size} > ${inputBuffer.capacity()}")
                    codec.queueInputBuffer(inputIndex, 0, 0, timestampUs, 0)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Decoder input error, resetting codec: ${e.message}")
            stopCodecLocked()
        }
    }

    private fun drainOutputLoop(codec: MediaCodec) {
        val bufferInfo = MediaCodec.BufferInfo()
        while (running.get()) {
            try {
                val outputIndex = codec.dequeueOutputBuffer(bufferInfo, OUTPUT_TIMEOUT_US)
                when {
                    outputIndex >= 0 -> {
                        // Zero-buffer immediate render to SurfaceView
                        codec.releaseOutputBuffer(outputIndex, true)
                    }
                    outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFormat = codec.outputFormat
                        val w = extractActualWidth(outFormat)
                        val h = extractActualHeight(outFormat)
                        if (w > 0 && h > 0) {
                            onVideoSizeChanged(w, h)
                        }
                    }
                }
            } catch (e: IllegalStateException) {
                if (running.get()) {
                    Log.w(TAG, "Decoder output loop stopped: ${e.message}")
                }
                break
            } catch (e: Exception) {
                Log.w(TAG, "Unexpected decoder output error: ${e.message}")
                break
            }
        }
    }

    private fun extractActualWidth(format: MediaFormat): Int {
        return if (format.containsKey("crop-left") && format.containsKey("crop-right")) {
            format.getInteger("crop-right") - format.getInteger("crop-left") + 1
        } else if (format.containsKey(MediaFormat.KEY_WIDTH)) {
            format.getInteger(MediaFormat.KEY_WIDTH)
        } else {
            configuredWidth
        }
    }

    private fun extractActualHeight(format: MediaFormat): Int {
        return if (format.containsKey("crop-top") && format.containsKey("crop-bottom")) {
            format.getInteger("crop-bottom") - format.getInteger("crop-top") + 1
        } else if (format.containsKey(MediaFormat.KEY_HEIGHT)) {
            format.getInteger(MediaFormat.KEY_HEIGHT)
        } else {
            configuredHeight
        }
    }

    private fun stopCodecLocked() {
        running.set(false)
        val thread = outputThread
        outputThread = null
        val codec = mediaCodec
        mediaCodec = null
        if (codec != null) {
            try {
                codec.stop()
            } catch (_: Exception) {
            }
            try {
                codec.release()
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
        private const val TAG = "VideoDecoder"
        private const val INPUT_TIMEOUT_US = 8_000L
        private const val OUTPUT_TIMEOUT_US = 10_000L
    }
}
