package com.siconnect.receiver.media

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Bundle
import android.util.DisplayMetrics
import android.util.Log
import android.view.Surface
import android.view.WindowManager
import com.siconnect.shared.NetworkUtils
import com.siconnect.shared.SiConnectConfig
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight hardware H.264 screen encoder on the TV Box for streaming the TV screen
 * back to the phone over LAN so the user can view & directly touch-control the TV.
 */
class TvScreenEncoder(
    private val context: Context,
    private val mediaProjection: MediaProjection,
    private val listener: Listener
) {
    interface Listener {
        fun onVideoFormat(width: Int, height: Int)
        fun onVideoConfig(csdBytes: ByteArray, timestampUs: Long)
        fun onVideoFrame(frameBytes: ByteArray, timestampUs: Long)
        fun onEncoderError(message: String)
    }

    private val lock = Any()
    private val running = AtomicBoolean(false)

    private var mediaCodec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var drainThread: Thread? = null

    @Volatile
    private var lastConfigBytes: ByteArray? = null

    @Volatile
    var width: Int = 1280
        private set

    @Volatile
    var height: Int = 720
        private set

    fun start() {
        synchronized(lock) {
            if (running.getAndSet(true)) return
            val (rawW, rawH) = queryTvDisplaySize()
            val (alignedW, alignedH) = NetworkUtils.computeAlignedVideoSize(rawW, rawH, MAX_MIRROR_DIM)
            width = alignedW
            height = alignedH
            listener.onVideoFormat(width, height)

            val surface = createAndStartCodecLocked(width, height)
            if (surface == null) {
                running.set(false)
                return
            }

            val dpi = context.resources.displayMetrics.densityDpi.coerceIn(120, 480)
            virtualDisplay = mediaProjection.createVirtualDisplay(
                "SiConnect-TvMirror",
                width,
                height,
                dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface,
                null,
                null
            )
            Log.i(TAG, "TV screen mirror encoder started (${width}x${height} @ ${MIRROR_FPS}fps)")
        }
    }

    fun requestKeyFrameAndResendConfig() {
        synchronized(lock) {
            listener.onVideoFormat(width, height)
            lastConfigBytes?.let { csd ->
                listener.onVideoConfig(csd, NetworkUtils.nowMicros())
            }
            val codec = mediaCodec ?: return
            try {
                val params = Bundle().apply {
                    putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                }
                codec.setParameters(params)
            } catch (_: Exception) {
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            if (!running.getAndSet(false)) return
            stopCodecLocked()
            try {
                virtualDisplay?.release()
            } catch (_: Exception) {
            }
            virtualDisplay = null
        }
    }

    private fun createAndStartCodecLocked(w: Int, h: Int): Surface? {
        return try {
            val codec = MediaCodec.createEncoderByType(SiConnectConfig.VIDEO_MIME_TYPE)
            val format = buildFormat(w, h, lowLatency = true, forceBaseline = true)
            try {
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            } catch (_: Exception) {
                try {
                    codec.configure(
                        buildFormat(w, h, lowLatency = true, forceBaseline = false),
                        null,
                        null,
                        MediaCodec.CONFIGURE_FLAG_ENCODE
                    )
                } catch (_: Exception) {
                    codec.configure(
                        buildFormat(w, h, lowLatency = false, forceBaseline = false),
                        null,
                        null,
                        MediaCodec.CONFIGURE_FLAG_ENCODE
                    )
                }
            }
            val surface = codec.createInputSurface()
            codec.start()
            mediaCodec = codec
            inputSurface = surface
            drainThread = Thread({ drainLoop(codec) }, "SiConnect-TvMirrorEnc").apply {
                priority = Thread.MAX_PRIORITY
                start()
            }
            surface
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start TV screen encoder", e)
            listener.onEncoderError("TV Box không hỗ trợ mã hóa H.264: ${e.message}")
            stopCodecLocked()
            null
        }
    }

    private fun buildFormat(w: Int, h: Int, lowLatency: Boolean, forceBaseline: Boolean): MediaFormat {
        return MediaFormat.createVideoFormat(SiConnectConfig.VIDEO_MIME_TYPE, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, MIRROR_BITRATE_BPS)
            setInteger(
                MediaFormat.KEY_BITRATE_MODE,
                if (lowLatency) {
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                } else {
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
                }
            )
            setInteger(MediaFormat.KEY_FRAME_RATE, MIRROR_FPS)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            setInteger(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000)
            if (forceBaseline) {
                setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
                setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel31)
            }
            if (lowLatency) {
                setInteger(MediaFormat.KEY_PRIORITY, 0)
                setInteger(MediaFormat.KEY_OPERATING_RATE, MIRROR_FPS)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    setInteger(MediaFormat.KEY_LATENCY, 1)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                }
            }
        }
    }

    private fun drainLoop(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (running.get() && mediaCodec === codec) {
            try {
                val outIndex = codec.dequeueOutputBuffer(info, 5_000L)
                if (outIndex >= 0) {
                    val buf = codec.getOutputBuffer(outIndex)
                    if (buf != null && info.size > 0) {
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        val data = ByteArray(info.size)
                        buf.get(data)
                        val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        if (isConfig) {
                            lastConfigBytes = data.copyOf()
                            listener.onVideoConfig(data, NetworkUtils.nowMicros())
                        } else {
                            listener.onVideoFrame(data, NetworkUtils.nowMicros())
                        }
                    }
                    codec.releaseOutputBuffer(outIndex, false)
                }
            } catch (_: IllegalStateException) {
                break
            } catch (e: Exception) {
                if (running.get()) {
                    Log.w(TAG, "TV encoder drain error: ${e.message}")
                }
                break
            }
        }
    }

    private fun stopCodecLocked() {
        val thread = drainThread
        drainThread = null
        val codec = mediaCodec
        mediaCodec = null
        val surface = inputSurface
        inputSurface = null

        if (codec != null) {
            try {
                codec.signalEndOfInputStream()
            } catch (_: Exception) {
            }
            try {
                codec.stop()
            } catch (_: Exception) {
            }
            try {
                codec.release()
            } catch (_: Exception) {
            }
        }
        try {
            surface?.release()
        } catch (_: Exception) {
        }
        if (thread != null && thread !== Thread.currentThread()) {
            try {
                thread.join(250)
            } catch (_: InterruptedException) {
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun queryTvDisplaySize(): Pair<Int, Int> {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = wm.maximumWindowMetrics.bounds
            b.width() to b.height()
        } else {
            val dm = DisplayMetrics()
            wm.defaultDisplay.getRealMetrics(dm)
            dm.widthPixels to dm.heightPixels
        }
    }

    companion object {
        private const val TAG = "TvScreenEncoder"
        private const val MAX_MIRROR_DIM = 1024
        private const val MIRROR_FPS = 60
        private const val MIRROR_BITRATE_BPS = 2_500_000
    }
}
