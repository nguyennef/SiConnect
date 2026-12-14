package com.siconnect.receiver.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import com.siconnect.receiver.R
import com.siconnect.receiver.media.TvScreenEncoder

/**
 * Foreground service on Android TV that captures the TV Box screen and streams H.264 frames
 * to a connected SiConnect phone over LAN so the user can view & touch-control the TV live.
 */
class TvMirrorService : Service() {

    private var mediaProjection: MediaProjection? = null
    private var encoder: TvScreenEncoder? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            Log.i(TAG, "TV MediaProjection stopped by system")
            stopMirrorInternal()
            stopSelf()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                if (resultCode != Activity.RESULT_OK || resultData == null) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                startAsForeground()
                startMirroring(resultCode, resultData)
            }
            ACTION_REQUEST_KEYFRAME -> {
                encoder?.requestKeyFrameAndResendConfig()
            }
            ACTION_STOP -> {
                stopMirrorInternal()
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopMirrorInternal()
        super.onDestroy()
    }

    private fun startAsForeground() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(
                CHANNEL_ID,
                "SiConnect TV Mirror",
                NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(ch)
        }
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_tv)
            .setContentTitle("SiConnect TV")
            .setContentText("Đang chia sẻ màn hình TV tới điện thoại để điều khiển")
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun startMirroring(resultCode: Int, resultData: Intent) {
        stopMirrorInternal()
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = try {
            mgr.getMediaProjection(resultCode, resultData)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to obtain TV MediaProjection", e)
            frameSink?.onMirrorError("Không thể khởi động ghi màn hình TV: ${e.message}")
            stopSelf()
            return
        }
        if (projection == null) {
            frameSink?.onMirrorError("TV Box từ chối quyền ghi màn hình")
            stopSelf()
            return
        }

        mediaProjection = projection
        projection.registerCallback(projectionCallback, mainHandler)

        val enc = TvScreenEncoder(
            context = this,
            mediaProjection = projection,
            listener = object : TvScreenEncoder.Listener {
                override fun onVideoFormat(width: Int, height: Int) {
                    frameSink?.onMirrorFormat(width, height)
                }

                override fun onVideoConfig(csdBytes: ByteArray, timestampUs: Long) {
                    frameSink?.onMirrorConfig(csdBytes, timestampUs)
                }

                override fun onVideoFrame(frameBytes: ByteArray, timestampUs: Long) {
                    frameSink?.onMirrorFrame(frameBytes, timestampUs)
                }

                override fun onEncoderError(message: String) {
                    frameSink?.onMirrorError(message)
                    stopMirrorInternal()
                    stopSelf()
                }
            }
        )
        encoder = enc
        isMirrorRunning = true
        frameSink?.onMirrorStateChanged(true)
        enc.start()
    }

    private fun stopMirrorInternal() {
        val wasRunning = isMirrorRunning
        isMirrorRunning = false
        try {
            encoder?.stop()
        } catch (_: Exception) {
        }
        encoder = null
        try {
            mediaProjection?.unregisterCallback(projectionCallback)
            mediaProjection?.stop()
        } catch (_: Exception) {
        }
        mediaProjection = null
        if (wasRunning) {
            frameSink?.onMirrorStateChanged(false)
        }
    }

    interface FrameSink {
        fun onMirrorStateChanged(active: Boolean)
        fun onMirrorFormat(width: Int, height: Int)
        fun onMirrorConfig(csdBytes: ByteArray, timestampUs: Long)
        fun onMirrorFrame(frameBytes: ByteArray, timestampUs: Long)
        fun onMirrorError(message: String)
    }

    companion object {
        private const val TAG = "TvMirrorService"
        private const val CHANNEL_ID = "siconnect_tv_mirror"
        private const val NOTIFICATION_ID = 4102

        const val ACTION_START = "com.siconnect.receiver.TV_MIRROR_START"
        const val ACTION_STOP = "com.siconnect.receiver.TV_MIRROR_STOP"
        const val ACTION_REQUEST_KEYFRAME = "com.siconnect.receiver.TV_MIRROR_KEYFRAME"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"

        @Volatile
        var isMirrorRunning: Boolean = false
            private set

        @Volatile
        var frameSink: FrameSink? = null

        fun start(context: Context, resultCode: Int, data: Intent) {
            val intent = Intent(context, TvMirrorService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun requestKeyFrame(context: Context) {
            if (!isMirrorRunning) return
            try {
                context.startService(Intent(context, TvMirrorService::class.java).apply {
                    action = ACTION_REQUEST_KEYFRAME
                })
            } catch (_: Exception) {
            }
        }

        fun stop(context: Context) {
            if (!isMirrorRunning) return
            try {
                context.startService(Intent(context, TvMirrorService::class.java).apply {
                    action = ACTION_STOP
                })
            } catch (_: Exception) {
            }
        }
    }
}
