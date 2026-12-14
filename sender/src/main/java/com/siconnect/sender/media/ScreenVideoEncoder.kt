package com.siconnect.sender.media

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import com.siconnect.sender.model.CastConfig
import com.siconnect.shared.NetworkUtils
import com.siconnect.shared.SiConnectConfig
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Zero-latency hardware H.264 screen encoder using MediaProjection -> VirtualDisplay -> MediaCodec Surface.
 * Automatically reconfigures cleanly when the phone rotates between Portrait and Landscape.
 */
class ScreenVideoEncoder(
    private val context: Context,
    private val mediaProjection: MediaProjection,
    private val config: CastConfig,
    private val listener: Listener
) {
    interface Listener {
        fun onVideoFormatUpdated(width: Int, height: Int, rotation: Int)
        fun onVideoConfigEncoded(csdBytes: ByteArray, timestampUs: Long)
        fun onVideoFrameEncoded(frameBytes: ByteArray, timestampUs: Long, isKeyFrame: Boolean)
        fun onEncoderError(message: String)
    }

    private val lock = Any()
    private val running = AtomicBoolean(false)

    private var mediaCodec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var drainThread: Thread? = null

    @Volatile
    var currentWidth: Int = 720
        private set

    @Volatile
    var currentHeight: Int = 1280
        private set

    @Volatile
    var currentRotation: Int = 0
        private set

    @Volatile
    private var lastConfigBytes: ByteArray? = null

    private val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val resizeExecutor = Executors.newSingleThreadExecutor()
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (running.get()) {
                scheduleOrientationCheck()
            }
        }
    }

    fun onConfigurationChanged() {
        if (running.get()) {
            scheduleOrientationCheck()
        }
    }

    private fun scheduleOrientationCheck() {
        resizeExecutor.execute {
            checkAndHandleOrientationChange()
        }
    }

    fun computeInitialSize(): Pair<Int, Int> {
        val (rawW, rawH, _) = queryRealDisplayMetrics()
        val (alignedW, alignedH) = NetworkUtils.computeAlignedVideoSize(rawW, rawH, config.maxDimension)
        currentWidth = alignedW
        currentHeight = alignedH
        return alignedW to alignedH
    }

    fun start() {
        synchronized(lock) {
            if (running.getAndSet(true)) return
            displayManager.registerDisplayListener(displayListener, mainHandler)
            startPipelineLocked()
        }
    }

    fun requestKeyFrameAndResendConfig() {
        synchronized(lock) {
            lastConfigBytes?.let { csd ->
                listener.onVideoConfigEncoded(csd, NetworkUtils.nowMicros())
            }
            val codec = mediaCodec ?: return
            try {
                val params = Bundle().apply {
                    putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                }
                codec.setParameters(params)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to request sync frame: ${e.message}")
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            if (!running.getAndSet(false)) return
            try {
                displayManager.unregisterDisplayListener(displayListener)
            } catch (_: Exception) {
            }
            stopCodecLocked()
            virtualDisplay?.release()
            virtualDisplay = null
            resizeExecutor.shutdownNow()
        }
    }

    private fun checkAndHandleOrientationChange() {
        val (rawW, rawH, rotation) = queryRealDisplayMetrics()
        val (newW, newH) = NetworkUtils.computeAlignedVideoSize(rawW, rawH, config.maxDimension)
        if (newW == currentWidth && newH == currentHeight) return

        synchronized(lock) {
            if (!running.get()) return
            if (newW == currentWidth && newH == currentHeight) return

            Log.i(TAG, "Display rotated -> resizing encoder to ${newW}x${newH} (rot=$rotation)")
            currentWidth = newW
            currentHeight = newH
            currentRotation = rotation
            lastConfigBytes = null

            listener.onVideoFormatUpdated(newW, newH, rotation)

            stopCodecLocked()
            val newSurface = createAndStartCodecLocked(newW, newH)
            if (newSurface != null) {
                val dpi = context.resources.displayMetrics.densityDpi
                val vd = virtualDisplay
                if (vd != null) {
                    vd.surface = null
                    vd.resize(newW, newH, dpi)
                    vd.surface = newSurface
                } else {
                    virtualDisplay = createVirtualDisplay(newW, newH, dpi, newSurface)
                }
            }
        }
    }

    private fun startPipelineLocked() {
        val (rawW, rawH, rotation) = queryRealDisplayMetrics()
        val (alignedW, alignedH) = NetworkUtils.computeAlignedVideoSize(rawW, rawH, config.maxDimension)
        currentWidth = alignedW
        currentHeight = alignedH
        currentRotation = rotation

        val surface = createAndStartCodecLocked(alignedW, alignedH) ?: return
        val dpi = context.resources.displayMetrics.densityDpi
        virtualDisplay = createVirtualDisplay(alignedW, alignedH, dpi, surface)
    }

    private fun createVirtualDisplay(width: Int, height: Int, dpi: Int, surface: Surface): VirtualDisplay? {
        return mediaProjection.createVirtualDisplay(
            "SiConnect-Display",
            width,
            height,
            dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            surface,
            null,
            null
        )
    }

    private fun createAndStartCodecLocked(width: Int, height: Int): Surface? {
        return try {
            val codec = MediaCodec.createEncoderByType(SiConnectConfig.VIDEO_MIME_TYPE)
            val lowLatencyFormat = buildEncoderFormat(width, height, strictLowLatency = true)
            try {
                codec.configure(lowLatencyFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            } catch (e: Exception) {
                Log.w(TAG, "Strict low-latency encoder format rejected, applying fallback: ${e.message}")
                val fallbackFormat = buildEncoderFormat(width, height, strictLowLatency = false)
                codec.configure(fallbackFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }

            val surface = codec.createInputSurface()
            codec.start()

            mediaCodec = codec
            inputSurface = surface

            val thread = Thread({ drainOutputLoop(codec) }, "SiConnect-VideoEncoderOut").apply {
                priority = Thread.MAX_PRIORITY
                start()
            }
            drainThread = thread
            Log.i(TAG, "Hardware H.264 encoder started (${width}x${height} @ ${config.targetFps}fps, ${config.bitrateBps / 1_000_000}Mbps)")
            surface
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize H.264 encoder", e)
            listener.onEncoderError("Không thể khởi tạo bộ mã hóa phần cứng H.264: ${e.message}")
            stopCodecLocked()
            null
        }
    }

    private fun buildEncoderFormat(width: Int, height: Int, strictLowLatency: Boolean): MediaFormat {
        return MediaFormat.createVideoFormat(SiConnectConfig.VIDEO_MIME_TYPE, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, config.bitrateBps)
            setInteger(MediaFormat.KEY_FRAME_RATE, config.targetFps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, SiConnectConfig.VIDEO_I_FRAME_INTERVAL_SEC)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            if (strictLowLatency) {
                // VBR avoids harsh bitrate/quantization spikes on high-motion browser movies
                setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    setInteger(MediaFormat.KEY_LATENCY, 0)
                    setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                }
            }
        }
    }

    private fun drainOutputLoop(codec: MediaCodec) {
        val bufferInfo = MediaCodec.BufferInfo()
        while (running.get() && mediaCodec === codec) {
            try {
                val outIndex = codec.dequeueOutputBuffer(bufferInfo, OUTPUT_TIMEOUT_US)
                if (outIndex >= 0) {
                    val outBuffer = codec.getOutputBuffer(outIndex)
                    if (outBuffer != null && bufferInfo.size > 0) {
                        outBuffer.position(bufferInfo.offset)
                        outBuffer.limit(bufferInfo.offset + bufferInfo.size)
                        val bytes = ByteArray(bufferInfo.size)
                        outBuffer.get(bytes)

                        val timestampUs = NetworkUtils.nowMicros()
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                            lastConfigBytes = bytes
                            listener.onVideoConfigEncoded(bytes, timestampUs)
                        } else {
                            val isKeyFrame = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                            listener.onVideoFrameEncoded(bytes, timestampUs, isKeyFrame)
                        }
                    }
                    codec.releaseOutputBuffer(outIndex, false)
                }
            } catch (e: IllegalStateException) {
                if (running.get() && mediaCodec === codec) {
                    Log.w(TAG, "Encoder drain loop terminated: ${e.message}")
                }
                break
            } catch (e: Exception) {
                Log.w(TAG, "Encoder output error: ${e.message}")
                break
            }
        }
    }

    private fun stopCodecLocked() {
        val codec = mediaCodec
        val surface = inputSurface
        val thread = drainThread
        mediaCodec = null
        inputSurface = null
        drainThread = null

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
        surface?.release()
        if (thread != null && thread !== Thread.currentThread()) {
            try {
                thread.join(250)
            } catch (_: InterruptedException) {
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun queryRealDisplayMetrics(): Triple<Int, Int, Int> {
        val defaultDisplay = displayManager.getDisplay(Display.DEFAULT_DISPLAY)
        val rotation = defaultDisplay?.rotation ?: 0
        val isLandscape = rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270

        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val rawW: Int
        val rawH: Int
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // Service-context WindowManager.maximumWindowMetrics can stay locked in portrait bounds
            // even after the phone rotates to landscape; orient explicitly using display.rotation.
            val bounds = wm.maximumWindowMetrics.bounds
            rawW = bounds.width()
            rawH = bounds.height()
        } else {
            val metrics = DisplayMetrics()
            wm.defaultDisplay.getRealMetrics(metrics)
            rawW = metrics.widthPixels
            rawH = metrics.heightPixels
        }

        val shortEdge = minOf(rawW, rawH)
        val longEdge = maxOf(rawW, rawH)
        val orientedW = if (isLandscape) longEdge else shortEdge
        val orientedH = if (isLandscape) shortEdge else longEdge
        return Triple(orientedW, orientedH, rotation)
    }

    companion object {
        private const val TAG = "ScreenVideoEncoder"
        private const val OUTPUT_TIMEOUT_US = 10_000L
    }
}
