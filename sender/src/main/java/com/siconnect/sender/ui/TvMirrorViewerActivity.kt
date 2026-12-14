package com.siconnect.sender.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.Bundle
import android.speech.RecognizerIntent
import android.text.InputType
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.siconnect.sender.databinding.ActivityTvMirrorViewerBinding
import com.siconnect.sender.remote.ParsedVoiceCommand
import com.siconnect.sender.remote.SiConnectWifiRemoteClient
import com.siconnect.sender.remote.VoiceCommandProcessor
import com.siconnect.shared.ControlMessage
import com.siconnect.shared.SharedVideoDecoder
import com.siconnect.shared.TouchEventPayload
import kotlin.math.hypot

/**
 * Full-screen interactive live TV screen viewer on the phone.
 * Displays real-time H.264 video from the Android TV Box over LAN and maps finger taps/swipes
 * directly onto the TV screen via SiConnect TV's Accessibility remote service.
 */
class TvMirrorViewerActivity : AppCompatActivity(), SurfaceHolder.Callback {

    private lateinit var binding: ActivityTvMirrorViewerBinding
    private lateinit var videoDecoder: SharedVideoDecoder

    private var downX = 0f
    private var downY = 0f
    private var downTimeMs = 0L
    private var hasRenderedFrame = false

    private val voiceLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val spoken = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()?.trim().orEmpty()
            if (spoken.isNotEmpty()) {
                handleVoiceInMirror(spoken)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityTvMirrorViewerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        ViewCompat.setOnApplyWindowInsetsListener(binding.mirrorRoot) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        if (!SiConnectWifiRemoteClient.isConnected()) {
            Toast.makeText(this, "Chưa kết nối SiConnect Wi-Fi với TV Box", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        videoDecoder = SharedVideoDecoder(
            onVideoSizeChanged = { w, h ->
                runOnUiThread {
                    binding.tvMirrorSurface.setVideoSize(w, h)
                }
            },
            onRequestKeyFrame = {
                SiConnectWifiRemoteClient.requestKeyFrame()
            }
        )

        binding.tvMirrorSurface.holder.addCallback(this)
        setupTouchInput()
        setupControls()

        SiConnectWifiRemoteClient.videoListener = object : SiConnectWifiRemoteClient.VideoListener {
            override fun onVideoFormat(width: Int, height: Int) {
                videoDecoder.configureFormat(width, height)
            }

            override fun onVideoConfig(csdBytes: ByteArray, timestampUs: Long) {
                videoDecoder.submitVideoConfig(csdBytes, timestampUs)
            }

            override fun onVideoFrame(frameBytes: ByteArray, timestampUs: Long) {
                videoDecoder.submitVideoFrame(frameBytes, timestampUs)
                if (!hasRenderedFrame) {
                    hasRenderedFrame = true
                    runOnUiThread {
                        binding.mirrorLoadingOverlay.visibility = View.GONE
                        val accOk = SiConnectWifiRemoteClient.accessibilityEnabled
                        binding.tvMirrorStatus.text = if (accOk) {
                            "Đang xem TV • Chạm / vuốt trực tiếp để điều khiển"
                        } else {
                            "Đang xem TV • Bật \"Remote Wi-Fi\" trên TV để chạm điều khiển"
                        }
                    }
                }
            }

            override fun onMirrorStatus(active: Boolean, message: String) {
                runOnUiThread {
                    if (message.isNotBlank()) {
                        binding.tvMirrorStatus.text = message
                        if (!hasRenderedFrame) {
                            binding.tvMirrorWaitingHint.text = message
                        }
                    }
                    if (!SiConnectWifiRemoteClient.isConnected()) {
                        Toast.makeText(this@TvMirrorViewerActivity, "Đã mất kết nối với TV Box", Toast.LENGTH_SHORT).show()
                        finish()
                    }
                }
            }
        }

        SiConnectWifiRemoteClient.requestTvMirrorStart()
    }

    override fun onDestroy() {
        SiConnectWifiRemoteClient.videoListener = null
        SiConnectWifiRemoteClient.requestTvMirrorStop()
        if (::videoDecoder.isInitialized) {
            videoDecoder.release()
        }
        super.onDestroy()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTouchInput() {
        binding.tvMirrorSurface.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    downTimeMs = System.currentTimeMillis()
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val startNorm = binding.tvMirrorSurface.toNormalizedCoordinates(downX, downY) ?: return@setOnTouchListener true
                    val endNorm = binding.tvMirrorSurface.toNormalizedCoordinates(event.x, event.y) ?: return@setOnTouchListener true
                    val distPx = hypot((event.x - downX).toDouble(), (event.y - downY).toDouble())
                    val duration = (System.currentTimeMillis() - downTimeMs).toInt().coerceIn(40, 1_200)

                    if (!SiConnectWifiRemoteClient.accessibilityEnabled) {
                        Toast.makeText(
                            this,
                            "Trên TV Box: mở SiConnect TV → bấm \"Bật Remote Wi-Fi\" (1 lần) để chạm điều khiển TV",
                            Toast.LENGTH_LONG
                        ).show()
                    }

                    v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    if (distPx < 24.0) {
                        SiConnectWifiRemoteClient.sendTouch(
                            TouchEventPayload(
                                action = TouchEventPayload.ACTION_TAP,
                                startX = endNorm.first,
                                startY = endNorm.second,
                                durationMs = 50
                            )
                        )
                    } else {
                        SiConnectWifiRemoteClient.sendTouch(
                            TouchEventPayload(
                                action = TouchEventPayload.ACTION_SWIPE,
                                startX = startNorm.first,
                                startY = startNorm.second,
                                endX = endNorm.first,
                                endY = endNorm.second,
                                durationMs = duration.coerceIn(90, 900)
                            )
                        )
                    }
                    true
                }
                else -> true
            }
        }
    }

    private fun setupControls() {
        binding.btnMirrorClose.setOnClickListener { finish() }

        binding.btnMirrorRotate.setOnClickListener {
            val isLand = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            requestedOrientation = if (isLand) {
                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            } else {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            }
        }

        binding.btnMirrorBack.setOnClickListener { SiConnectWifiRemoteClient.sendKey("BACK") }
        binding.btnMirrorHome.setOnClickListener { SiConnectWifiRemoteClient.sendKey("HOME") }
        binding.btnMirrorVolDown.setOnClickListener { SiConnectWifiRemoteClient.sendKey("VOL_DOWN") }
        binding.btnMirrorVolUp.setOnClickListener { SiConnectWifiRemoteClient.sendKey("VOL_UP") }

        binding.btnMirrorType.setOnClickListener {
            val input = EditText(this).apply {
                hint = "Nhập tiếng Việt có dấu gửi lên ô tìm kiếm TV..."
                inputType = InputType.TYPE_CLASS_TEXT
                setSingleLine(true)
            }
            AlertDialog.Builder(this)
                .setTitle("Gõ tiếng Việt lên TV")
                .setView(input)
                .setPositiveButton("Gửi") { _, _ ->
                    val text = input.text?.toString().orEmpty()
                    if (text.isNotEmpty()) {
                        SiConnectWifiRemoteClient.sendText(text + "\n")
                    }
                }
                .setNegativeButton("Hủy", null)
                .show()
        }

        binding.btnMirrorVoice.setOnClickListener {
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "vi-VN")
                putExtra(RecognizerIntent.EXTRA_PROMPT, "Nói: Mở YouTube, Tìm phim, Mở TV360, Tăng âm lượng...")
            }
            try {
                voiceLauncher.launch(intent)
            } catch (_: Exception) {
                Toast.makeText(this, "Điện thoại chưa hỗ trợ nhận diện giọng nói", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun handleVoiceInMirror(spoken: String) {
        when (val cmd = VoiceCommandProcessor.parse(spoken)) {
            is ParsedVoiceCommand.NavKey -> {
                val keyName = when (cmd.key) {
                    ParsedVoiceCommand.KeyType.HOME -> "HOME"
                    ParsedVoiceCommand.KeyType.BACK -> "BACK"
                    ParsedVoiceCommand.KeyType.POWER -> "POWER"
                    ParsedVoiceCommand.KeyType.MUTE -> "MUTE"
                    ParsedVoiceCommand.KeyType.VOL_UP -> "VOL_UP"
                    ParsedVoiceCommand.KeyType.VOL_DOWN -> "VOL_DOWN"
                    ParsedVoiceCommand.KeyType.PLAY_PAUSE -> "PLAY_PAUSE"
                    ParsedVoiceCommand.KeyType.MENU -> "MENU"
                }
                repeat(cmd.repeat) { SiConnectWifiRemoteClient.sendKey(keyName) }
            }
            is ParsedVoiceCommand.SwitchTvChannel -> {
                SiConnectWifiRemoteClient.sendText((cmd.channelDigits ?: cmd.channelName) + "\n")
            }
            is ParsedVoiceCommand.LaunchApp -> {
                val action = if (cmd.appKeyword == "youtube") ControlMessage.ACTION_OPEN_YOUTUBE else ControlMessage.ACTION_LAUNCH_APP
                val query = if (cmd.appKeyword == "youtube") "" else cmd.appKeyword
                SiConnectWifiRemoteClient.sendVoiceLaunch(action, query)
            }
            is ParsedVoiceCommand.YouTubeSearch -> {
                SiConnectWifiRemoteClient.sendVoiceLaunch(ControlMessage.ACTION_OPEN_YOUTUBE, cmd.originalQuery)
            }
        }
        Toast.makeText(this, "Đã gửi: \"$spoken\"", Toast.LENGTH_SHORT).show()
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        videoDecoder.attachSurface(holder.surface)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        videoDecoder.attachSurface(holder.surface)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        videoDecoder.detachSurface()
    }
}
