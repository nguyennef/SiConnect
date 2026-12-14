package com.siconnect.receiver.media

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import android.view.Surface
import com.siconnect.shared.SiConnectConfig
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Zero-buffer hardware H.264 decoder rendering directly to a SurfaceView's Surface.
 *
 * Uses a dedicated input-feeder thread so ReceiverServer's TCP read loop never blocks
 * on MediaCodec.dequeueInputBuffer() — keeping incoming audio frames completely isolated
 * from heavy movie video frame bursts.
 */
class VideoDecoder(
    private val onVideoSizeChanged: (width: Int, height: Int) -> Unit,
    private val onRequestKeyFrame: () -> Unit = {}
) {
    private data class QueuedUnit(
        val data: ByteArray,
        val timestampUs: Long,
        val isConfig: Boolean
    )

    private val lock = Any()
    private val running = AtomicBoolean(false)
    private val inputQueue = ArrayBlockingQueue<QueuedUnit>(MAX_INPUT_QUEUE)

    private var mediaCodec: MediaCodec? = null
    private var inputThread: Thread? = null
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
     * Non-blocking submit of H.264 SPS/PPS config data from the TCP IO thread.
     */
    fun submitVideoConfig(csdBytes: ByteArray, timestampUs: Long) {
        if (csdBytes.isEmpty()) return
        synchronized(lock) {
            pendingConfigData = csdBytes.copyOf()
            if (activeSurface == null) return
            if (mediaCodec == null) {
                startCodecLocked(configuredWidth, configuredHeight, pendingConfigData)
                return
            }
        }
        enqueueUnit(QueuedUnit(csdBytes, timestampUs, isConfig = true))
    }

    /**
     * Non-blocking submit of an encoded H.264 frame from the TCP IO thread.
     */
    fun submitVideoFrame(frameBytes: ByteArray, timestampUs: Long) {
        if (frameBytes.isEmpty()) return
        if (mediaCodec == null) {
            synchronized(lock) {
                if (mediaCodec == null) {
                    if (activeSurface == null) return
                    startCodecLocked(configuredWidth, configuredHeight, pendingConfigData)
                }
            }
        }
        enqueueUnit(QueuedUnit(frameBytes, timestampUs, isConfig = false))
    }

    private fun enqueueUnit(unit: QueuedUnit) {
        if (!running.get()) return
        if (!inputQueue.offer(unit)) {
            if (unit.isConfig) {
                inputQueue.clear()
                inputQueue.offer(unit)
            } else {
                // Drop oldest non-config frame if hardware decoder lags behind a heavy movie burst
                inputQueue.poll()
                inputQueue.offer(unit)
            }
        }
    }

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
            inputQueue.clear()
            running.set(true)

            if (initialCsd != null && initialCsd.isNotEmpty()) {
                inputQueue.offer(QueuedUnit(initialCsd.copyOf(), 0L, isConfig = true))
            }

            inputThread = Thread({ feedInputLoop(codec) }, "SiConnect-VideoDecoderIn").apply {
                priority = Thread.MAX_PRIORITY
                start()
            }
            outputThread = Thread({ drainOutputLoop(codec) }, "SiConnect-VideoDecoderOut").apply {
                priority = Thread.MAX_PRIORITY
                start()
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
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxOf(width * height, 512 * 1024))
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

    private fun feedInputLoop(codec: MediaCodec) {
        while (running.get() && mediaCodec === codec) {
            try {
                val unit = inputQueue.poll(25, TimeUnit.MILLISECONDS) ?: continue
                val inputIndex = codec.dequeueInputBuffer(INPUT_TIMEOUT_US)
                if (inputIndex >= 0) {
                    val inputBuffer = codec.getInputBuffer(inputIndex) ?: continue
                    inputBuffer.clear()
                    if (unit.data.size <= inputBuffer.capacity()) {
                        inputBuffer.put(unit.data)
                        val flags = if (unit.isConfig) MediaCodec.BUFFER_FLAG_CODEC_CONFIG else 0
                        codec.queueInputBuffer(inputIndex, 0, unit.data.size, unit.timestampUs, flags)
                    } else {
                        Log.w(TAG, "Dropping oversized H.264 frame: ${unit.data.size} > ${inputBuffer.capacity()}")
                        codec.queueInputBuffer(inputIndex, 0, 0, unit.timestampUs, 0)
                    }
                }
            } catch (_: InterruptedException) {
                break
            } catch (e: IllegalStateException) {
                if (running.get() && mediaCodec === codec) {
                    Log.w(TAG, "Decoder input loop stopped: ${e.message}")
                }
                break
            } catch (e: Exception) {
                Log.w(TAG, "Unexpected decoder input error: ${e.message}")
                break
            }
        }
    }

    private fun drainOutputLoop(codec: MediaCodec) {
        val bufferInfo = MediaCodec.BufferInfo()
        while (running.get() && mediaCodec === codec) {
            try {
                val outputIndex = codec.dequeueOutputBuffer(bufferInfo, OUTPUT_TIMEOUT_US)
                when {
                    outputIndex >= 0 -> {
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
                if (running.get() && mediaCodec === codec) {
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
        inputQueue.clear()
        val inThread = inputThread
        val outThread = outputThread
        inputThread = null
        outputThread = null
        val codec = mediaCodec
        mediaCodec = null

        inThread?.interrupt()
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
        if (inThread != null && inThread !== Thread.currentThread()) {
            try {
                inThread.join(250)
            } catch (_: InterruptedException) {
            }
        }
        if (outThread != null && outThread !== Thread.currentThread()) {
            try {
                outThread.join(250)
            } catch (_: InterruptedException) {
            }
        }
    }

    companion object {
        private const val TAG = "VideoDecoder"
        private const val MAX_INPUT_QUEUE = 8
        private const val INPUT_TIMEOUT_US = 10_000L
        private const val OUTPUT_TIMEOUT_US = 10_000L
    }
}
