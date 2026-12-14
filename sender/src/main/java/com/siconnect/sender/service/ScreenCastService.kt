package com.siconnect.sender.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.IntentCompat
import com.siconnect.sender.BuildConfig
import com.siconnect.sender.MainActivity
import com.siconnect.sender.R
import com.siconnect.sender.accessibility.SiConnectAccessibilityService
import com.siconnect.sender.media.InternalAudioCapturer
import com.siconnect.sender.media.ScreenVideoEncoder
import com.siconnect.sender.model.CastConfig
import com.siconnect.sender.model.CastState
import com.siconnect.sender.model.CastStateHolder
import com.siconnect.sender.network.CastTransport
import com.siconnect.sender.network.LanTcpTransport
import com.siconnect.sender.network.WebSocketRelayTransport
import com.siconnect.shared.ControlMessage
import com.siconnect.shared.HandshakeRequest
import com.siconnect.shared.NetworkMode
import com.siconnect.shared.NetworkUtils
import com.siconnect.shared.Packet
import com.siconnect.shared.PacketType
import com.siconnect.shared.SiConnectConfig
import com.siconnect.shared.TouchEventPayload
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * ForegroundService owning the MediaProjection session, zero-latency video/audio pipelines,
 * network transport with automatic Wi-Fi reconnect, and reverse TV touch routing.
 */
class ScreenCastService : Service(), CastTransport.Callback, ScreenVideoEncoder.Listener {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val stopping = AtomicBoolean(false)
    private val reconnecting = AtomicBoolean(false)

    private var config: CastConfig? = null
    private var mediaProjection: MediaProjection? = null
    private var videoEncoder: ScreenVideoEncoder? = null
    private var audioCapturer: InternalAudioCapturer? = null
    private var transport: CastTransport? = null

    private var sessionJob: Job? = null
    private var heartbeatJob: Job? = null

    // Decoupled priority network sender: Audio & Control ALWAYS preempt Video so heavy
    // movie frames never stall AudioRecord or cause TCP head-of-line audio crackling.
    private data class OutboundPacket(
        val type: Byte,
        val timestampUs: Long,
        val payload: ByteArray,
        val isKeyFrame: Boolean = false
    )

    private val prioritySendQueue = ArrayBlockingQueue<OutboundPacket>(24)
    private val videoSendQueue = ArrayBlockingQueue<OutboundPacket>(6)
    private val sendSignalLock = ReentrantLock()
    private val sendSignalCond = sendSignalLock.newCondition()
    private val senderThreadRunning = AtomicBoolean(false)
    private var senderThread: Thread? = null

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            Log.i(TAG, "MediaProjection stopped by system")
            stopCastingAndSelf(errorMessage = null)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopCastingAndSelf(errorMessage = null)
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val dataIntent = IntentCompat.getParcelableExtra(intent, EXTRA_PROJECTION_DATA, Intent::class.java)
                val parsedConfig = extractConfig(intent)

                if (resultCode != Activity.RESULT_OK || dataIntent == null || parsedConfig == null) {
                    CastStateHolder.update(CastState.Error("Thiếu quyền chia sẻ màn hình hoặc thông số kết nối"))
                    stopSelf()
                    return START_NOT_STICKY
                }

                cleanupAllResources()
                stopping.set(false)
                config = parsedConfig

                // Mandatory on Android 14+: enter foreground BEFORE calling getMediaProjection()
                startCastForegroundNotification(getString(R.string.notif_casting_body))

                val projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                val projection = projectionManager.getMediaProjection(resultCode, dataIntent)
                if (projection == null) {
                    CastStateHolder.update(CastState.Error("Không thể khởi tạo MediaProjection"))
                    stopCastingAndSelf("Không thể khởi tạo MediaProjection")
                    return START_NOT_STICKY
                }

                mediaProjection = projection
                projection.registerCallback(projectionCallback, mainHandler)

                startStreamingPipeline(parsedConfig, projection)
            }
        }
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        videoEncoder?.onConfigurationChanged()
    }

    override fun onDestroy() {
        cleanupAllResources()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startStreamingPipeline(castConfig: CastConfig, projection: MediaProjection) {
        sessionJob?.cancel()
        sessionJob = serviceScope.launch {
            val encoder = if (castConfig.videoEnabled) {
                ScreenVideoEncoder(this@ScreenCastService, projection, castConfig, this@ScreenCastService)
            } else {
                null
            }
            videoEncoder = encoder

            val (initW, initH) = encoder?.computeInitialSize() ?: (720 to 1280)

            val connected = establishTransportWithRetry(castConfig, initW, initH, isInitial = true)
            if (!connected) {
                stopCastingAndSelf("Không thể kết nối tới TV — hãy kiểm tra Wi-Fi và mã PIN")
                return@launch
            }

            startNetworkSenderThread()
            encoder?.start()

            if (castConfig.audioEnabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val capturer = InternalAudioCapturer(
                    mediaProjection = projection,
                    sampleRate = castConfig.audioSampleRate,
                    channelCount = castConfig.audioChannels
                ) { pcmBytes, timestampUs ->
                    enqueuePriorityPacket(PacketType.AUDIO_FRAME, timestampUs, pcmBytes)
                }
                audioCapturer = capturer
                capturer.start()
            }

            startHeartbeatLoop()
        }
    }

    private suspend fun establishTransportWithRetry(
        castConfig: CastConfig,
        videoWidth: Int,
        videoHeight: Int,
        isInitial: Boolean
    ): Boolean {
        val maxAttempts = if (isInitial) 2 else SiConnectConfig.MAX_RECONNECT_ATTEMPTS

        for (attempt in 1..maxAttempts) {
            if (stopping.get()) return false

            if (isInitial) {
                CastStateHolder.update(
                    CastState.Connecting(
                        if (castConfig.networkMode == NetworkMode.LAN) {
                            "Đang kết nối LAN tới ${castConfig.hostIp}:${castConfig.port}..."
                        } else {
                            "Đang kết nối Internet Relay..."
                        }
                    )
                )
            } else {
                CastStateHolder.update(CastState.Reconnecting(attempt, maxAttempts))
                updateNotificationText("Đang kết nối lại TV ($attempt/$maxAttempts)...")
                delay(SiConnectConfig.RECONNECT_BASE_DELAY_MS * attempt)
            }

            if (stopping.get()) return false

            val candidate = createTransport(castConfig)
            val handshakeRequest = HandshakeRequest(
                pin = castConfig.pin,
                deviceName = "${Build.MANUFACTURER} ${Build.MODEL}",
                networkMode = castConfig.networkMode,
                videoEnabled = castConfig.videoEnabled,
                audioEnabled = castConfig.audioEnabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q,
                remoteControlEnabled = castConfig.remoteControlEnabled,
                videoWidth = videoWidth,
                videoHeight = videoHeight,
                videoFps = castConfig.targetFps,
                audioSampleRate = castConfig.audioSampleRate,
                audioChannels = castConfig.audioChannels
            )

            try {
                val response = candidate.connectAndHandshake(handshakeRequest)
                transport?.close()
                transport = candidate

                CastStateHolder.update(CastState.Streaming(response.receiverName, castConfig.networkMode))
                val modeTag = if (castConfig.networkMode == NetworkMode.LAN) "LAN" else "Internet"
                updateNotificationText("Đang chiếu sang ${response.receiverName} ($modeTag)")

                if (!isInitial) {
                    videoEncoder?.requestKeyFrameAndResendConfig()
                }
                return true
            } catch (e: Exception) {
                Log.w(TAG, "Connect attempt $attempt/$maxAttempts failed: ${e.message}")
                candidate.close()
                if (attempt == maxAttempts && isInitial) {
                    CastStateHolder.update(CastState.Error(e.message ?: "Kết nối thất bại"))
                }
            }
        }
        return false
    }

    private fun createTransport(castConfig: CastConfig): CastTransport {
        return when (castConfig.networkMode) {
            NetworkMode.LAN -> LanTcpTransport(castConfig.hostIp, castConfig.port, this)
            NetworkMode.INTERNET -> WebSocketRelayTransport(castConfig.relayUrl, castConfig.pin, this)
        }
    }

    private fun startNetworkSenderThread() {
        stopNetworkSenderThread()
        senderThreadRunning.set(true)
        senderThread = Thread({
            while (senderThreadRunning.get() && !stopping.get()) {
                val next = prioritySendQueue.poll() ?: videoSendQueue.poll()
                if (next == null) {
                    var interrupted = false
                    sendSignalLock.withLock {
                        if (prioritySendQueue.isEmpty() && videoSendQueue.isEmpty() &&
                            senderThreadRunning.get() && !stopping.get()
                        ) {
                            try {
                                sendSignalCond.awaitNanos(20_000_000L)
                            } catch (_: InterruptedException) {
                                interrupted = true
                            }
                        }
                    }
                    if (interrupted) break
                    continue
                }
                sendPacketSafe(next.type, next.timestampUs, next.payload)
            }
        }, "SiConnect-NetSender").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    private fun stopNetworkSenderThread() {
        senderThreadRunning.set(false)
        prioritySendQueue.clear()
        videoSendQueue.clear()
        val t = senderThread
        senderThread = null
        sendSignalLock.withLock { sendSignalCond.signalAll() }
        t?.interrupt()
        if (t != null && t !== Thread.currentThread()) {
            try {
                t.join(250)
            } catch (_: InterruptedException) {
            }
        }
    }

    private fun signalSenderThread() {
        if (sendSignalLock.tryLock()) {
            try {
                sendSignalCond.signal()
            } finally {
                sendSignalLock.unlock()
            }
        }
    }

    private fun enqueuePriorityPacket(type: Byte, timestampUs: Long, payload: ByteArray) {
        if (stopping.get() || transport?.isConnected() != true) return
        val pkt = OutboundPacket(type, timestampUs, payload)
        if (!prioritySendQueue.offer(pkt)) {
            prioritySendQueue.poll()
            prioritySendQueue.offer(pkt)
        }
        signalSenderThread()
    }

    private fun enqueueVideoFrame(frameBytes: ByteArray, timestampUs: Long, isKeyFrame: Boolean) {
        if (stopping.get() || transport?.isConnected() != true) return
        val pkt = OutboundPacket(PacketType.VIDEO_FRAME, timestampUs, frameBytes, isKeyFrame)
        if (!videoSendQueue.offer(pkt)) {
            if (isKeyFrame) {
                // Keep keyframes: flush stale buffered frames so decoder catches up cleanly
                videoSendQueue.clear()
                videoSendQueue.offer(pkt)
            } else {
                // Under temporary Wi-Fi congestion, drop oldest P-frame rather than stalling audio/encoder
                videoSendQueue.poll()
                videoSendQueue.offer(pkt)
            }
        }
        signalSenderThread()
    }

    private fun startHeartbeatLoop() {
        heartbeatJob?.cancel()
        heartbeatJob = serviceScope.launch {
            while (isActive && !stopping.get()) {
                delay(SiConnectConfig.HEARTBEAT_INTERVAL_MS)
                if (transport?.isConnected() == true) {
                    enqueuePriorityPacket(PacketType.HEARTBEAT, NetworkUtils.nowMicros(), ByteArray(0))
                }
            }
        }
    }

    private fun sendPacketSafe(type: Byte, timestampUs: Long, payload: ByteArray) {
        val activeTransport = transport ?: return
        if (!activeTransport.isConnected() || stopping.get()) return
        try {
            activeTransport.sendPacket(type, timestampUs, payload)
        } catch (_: Exception) {
            // Transport callback handles disconnect & auto-reconnect
        }
    }

    // --- CastTransport.Callback ---

    override fun onIncomingPacket(packet: Packet) {
        when (packet.type) {
            PacketType.TOUCH_EVENT -> {
                if (BuildConfig.REMOTE_CONTROL_SUPPORTED && config?.remoteControlEnabled == true) {
                    val event = TouchEventPayload.fromBytes(packet.payload) ?: return
                    SiConnectAccessibilityService.dispatchFromTv(event)
                }
            }
            PacketType.CONTROL -> {
                val msg = ControlMessage.fromBytes(packet.payload)
                when (msg.action) {
                    ControlMessage.ACTION_DISCONNECT -> {
                        Log.i(TAG, "TV requested disconnect: ${msg.reason}")
                        stopCastingAndSelf(errorMessage = null)
                    }
                    ControlMessage.ACTION_REQUEST_KEYFRAME -> {
                        videoEncoder?.requestKeyFrameAndResendConfig()
                    }
                }
            }
            PacketType.HEARTBEAT -> Unit
        }
    }

    override fun onDisconnected(reason: String) {
        if (stopping.get()) return
        if (!reconnecting.compareAndSet(false, true)) return

        val activeConfig = config ?: return
        Log.w(TAG, "Transport disconnected ($reason) — initiating auto-reconnect")

        serviceScope.launch {
            try {
                val w = videoEncoder?.currentWidth ?: 720
                val h = videoEncoder?.currentHeight ?: 1280
                val recovered = establishTransportWithRetry(activeConfig, w, h, isInitial = false)
                if (!recovered && !stopping.get()) {
                    stopCastingAndSelf("Mất kết nối mạng Wi-Fi với TV. Đã dừng trình chiếu.")
                }
            } finally {
                reconnecting.set(false)
            }
        }
    }

    // --- ScreenVideoEncoder.Listener ---

    override fun onVideoFormatUpdated(width: Int, height: Int, rotation: Int) {
        val msg = ControlMessage(
            action = ControlMessage.ACTION_VIDEO_FORMAT,
            width = width,
            height = height,
            rotation = rotation
        )
        enqueuePriorityPacket(PacketType.CONTROL, NetworkUtils.nowMicros(), msg.toBytes())
    }

    override fun onVideoConfigEncoded(csdBytes: ByteArray, timestampUs: Long) {
        enqueuePriorityPacket(PacketType.VIDEO_CONFIG, timestampUs, csdBytes)
    }

    override fun onVideoFrameEncoded(frameBytes: ByteArray, timestampUs: Long, isKeyFrame: Boolean) {
        enqueueVideoFrame(frameBytes, timestampUs, isKeyFrame)
    }

    override fun onEncoderError(message: String) {
        stopCastingAndSelf(message)
    }

    // --- Lifecycle & Notification ---

    private fun stopCastingAndSelf(errorMessage: String?) {
        if (!stopping.compareAndSet(false, true)) return

        val activeTransport = transport
        if (activeTransport != null && activeTransport.isConnected()) {
            try {
                activeTransport.sendPacket(
                    PacketType.CONTROL,
                    NetworkUtils.nowMicros(),
                    ControlMessage(action = ControlMessage.ACTION_DISCONNECT).toBytes()
                )
            } catch (_: Exception) {
            }
        }

        cleanupAllResources()

        if (errorMessage != null) {
            CastStateHolder.update(CastState.Error(errorMessage))
        } else {
            CastStateHolder.update(CastState.Idle)
        }

        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun cleanupAllResources() {
        heartbeatJob?.cancel()
        heartbeatJob = null
        sessionJob?.cancel()
        sessionJob = null

        audioCapturer?.stop()
        audioCapturer = null

        videoEncoder?.stop()
        videoEncoder = null

        stopNetworkSenderThread()

        transport?.close()
        transport = null

        val proj = mediaProjection
        mediaProjection = null
        if (proj != null) {
            try {
                proj.unregisterCallback(projectionCallback)
                proj.stop()
            } catch (_: Exception) {
            }
        }
    }

    private fun startCastForegroundNotification(bodyText: String) {
        createNotificationChannel()
        val notification = buildNotification(bodyText)
        val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, serviceType)
    }

    private fun updateNotificationText(bodyText: String) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification(bodyText))
    }

    private fun buildNotification(bodyText: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ScreenCastService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_cast_notification)
            .setContentTitle(getString(R.string.notif_casting_title))
            .setContentText(bodyText)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openIntent)
            .addAction(0, getString(R.string.notif_stop_action), stopIntent)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            )
            manager.createNotificationChannel(channel)
        }
    }

    private fun extractConfig(intent: Intent): CastConfig? {
        val pin = intent.getStringExtra(EXTRA_PIN) ?: return null
        val mode = NetworkMode.fromString(intent.getStringExtra(EXTRA_NETWORK_MODE))
        val hostIp = intent.getStringExtra(EXTRA_HOST_IP).orEmpty()
        if (mode == NetworkMode.LAN && hostIp.isBlank()) return null

        return CastConfig(
            hostIp = hostIp,
            port = intent.getIntExtra(EXTRA_PORT, SiConnectConfig.DEFAULT_TCP_PORT),
            pin = pin,
            networkMode = mode,
            relayUrl = intent.getStringExtra(EXTRA_RELAY_URL) ?: SiConnectConfig.DEFAULT_RELAY_URL,
            videoEnabled = intent.getBooleanExtra(EXTRA_VIDEO_ENABLED, true),
            audioEnabled = intent.getBooleanExtra(EXTRA_AUDIO_ENABLED, false),
            remoteControlEnabled = intent.getBooleanExtra(EXTRA_REMOTE_ENABLED, false)
        )
    }

    companion object {
        private const val TAG = "ScreenCastService"
        private const val CHANNEL_ID = "siconnect_cast_channel"
        private const val NOTIFICATION_ID = 2026

        const val ACTION_START = "com.siconnect.sender.action.START_CAST"
        const val ACTION_STOP = "com.siconnect.sender.action.STOP_CAST"

        private const val EXTRA_RESULT_CODE = "extra_result_code"
        private const val EXTRA_PROJECTION_DATA = "extra_projection_data"
        private const val EXTRA_HOST_IP = "extra_host_ip"
        private const val EXTRA_PORT = "extra_port"
        private const val EXTRA_PIN = "extra_pin"
        private const val EXTRA_NETWORK_MODE = "extra_network_mode"
        private const val EXTRA_RELAY_URL = "extra_relay_url"
        private const val EXTRA_VIDEO_ENABLED = "extra_video_enabled"
        private const val EXTRA_AUDIO_ENABLED = "extra_audio_enabled"
        private const val EXTRA_REMOTE_ENABLED = "extra_remote_enabled"

        fun createStartIntent(
            context: Context,
            resultCode: Int,
            projectionData: Intent,
            config: CastConfig
        ): Intent {
            return Intent(context, ScreenCastService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_PROJECTION_DATA, projectionData)
                putExtra(EXTRA_HOST_IP, config.hostIp)
                putExtra(EXTRA_PORT, config.port)
                putExtra(EXTRA_PIN, config.pin)
                putExtra(EXTRA_NETWORK_MODE, config.networkMode.name)
                putExtra(EXTRA_RELAY_URL, config.relayUrl)
                putExtra(EXTRA_VIDEO_ENABLED, config.videoEnabled)
                putExtra(EXTRA_AUDIO_ENABLED, config.audioEnabled)
                putExtra(EXTRA_REMOTE_ENABLED, config.remoteControlEnabled)
            }
        }

        fun createStopIntent(context: Context): Intent {
            return Intent(context, ScreenCastService::class.java).setAction(ACTION_STOP)
        }
    }
}
