package com.siconnect.shared

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Low-latency hardware H.264 decoder reusable across both TV receiver and Phone TV-mirror viewer.
 */
class SharedVideoDecoder(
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
            try {
                codec.configure(
                    buildDecoderFormat(width, height, initialCsd, lowLatency = true, operatingRate = 120),
                    surface,
                    null,
                    0
                )
            } catch (e: Exception) {
                Log.w(TAG, "Decoder rejected operatingRate=120, retrying lowLatency-only: ${e.message}")
                try {
                    codec.configure(
                        buildDecoderFormat(width, height, initialCsd, lowLatency = true, operatingRate = 0),
                        surface,
                        null,
                        0
                    )
                } catch (e2: Exception) {
                    Log.w(TAG, "Low-latency decoder config rejected, retrying standard format: ${e2.message}")
                    codec.configure(
                        buildDecoderFormat(width, height, initialCsd, lowLatency = false, operatingRate = 0),
                        surface,
                        null,
                        0
                    )
                }
            }
            codec.start()
            mediaCodec = codec
            inputQueue.clear()
            running.set(true)

            if (initialCsd != null && initialCsd.isNotEmpty()) {
                inputQueue.offer(QueuedUnit(initialCsd.copyOf(), 0L, isConfig = true))
            }

            inputThread = Thread({ feedInputLoop(codec) }, "SiConnect-SharedDecIn").apply {
                priority = Thread.MAX_PRIORITY
                start()
            }
            outputThread = Thread({ drainOutputLoop(codec) }, "SiConnect-SharedDecOut").apply {
                priority = Thread.MAX_PRIORITY
                start()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start shared video decoder", e)
            stopCodecLocked()
        }
    }

    private fun buildDecoderFormat(
        width: Int,
        height: Int,
        initialCsd: ByteArray?,
        lowLatency: Boolean,
        operatingRate: Int
    ): MediaFormat {
        return MediaFormat.createVideoFormat(SiConnectConfig.VIDEO_MIME_TYPE, width, height).apply {
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxOf(width * height, 512 * 1024))
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            if (operatingRate > 0) {
                setInteger(MediaFormat.KEY_OPERATING_RATE, operatingRate)
            }
            if (lowLatency) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    setInteger(MediaFormat.KEY_LATENCY, 1)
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
                        codec.queueInputBuffer(inputIndex, 0, 0, unit.timestampUs, 0)
                    }
                }
            } catch (_: InterruptedException) {
                break
            } catch (_: IllegalStateException) {
                break
            } catch (_: Exception) {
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
                    outputIndex >= 0 -> codec.releaseOutputBuffer(outputIndex, true)
                    outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFormat = codec.outputFormat
                        val w = if (outFormat.containsKey("crop-left") && outFormat.containsKey("crop-right")) {
                            outFormat.getInteger("crop-right") - outFormat.getInteger("crop-left") + 1
                        } else if (outFormat.containsKey(MediaFormat.KEY_WIDTH)) {
                            outFormat.getInteger(MediaFormat.KEY_WIDTH)
                        } else {
                            configuredWidth
                        }
                        val h = if (outFormat.containsKey("crop-top") && outFormat.containsKey("crop-bottom")) {
                            outFormat.getInteger("crop-bottom") - outFormat.getInteger("crop-top") + 1
                        } else if (outFormat.containsKey(MediaFormat.KEY_HEIGHT)) {
                            outFormat.getInteger(MediaFormat.KEY_HEIGHT)
                        } else {
                            configuredHeight
                        }
                        if (w > 0 && h > 0) {
                            onVideoSizeChanged(w, h)
                        }
                    }
                }
            } catch (_: IllegalStateException) {
                break
            } catch (_: Exception) {
                break
            }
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
        private const val TAG = "SharedVideoDecoder"
        private const val MAX_INPUT_QUEUE = 12
        private const val INPUT_TIMEOUT_US = 4_000L
        private const val OUTPUT_TIMEOUT_US = 4_000L
    }
}
