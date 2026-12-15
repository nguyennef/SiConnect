package com.siconnect.sender.ui

import android.app.Activity
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.speech.RecognizerIntent
import android.text.InputType
import android.view.HapticFeedbackConstants
import android.view.Surface
import android.view.TextureView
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
import com.siconnect.sender.remote.RemoteHaptics
import com.siconnect.sender.remote.SiConnectWifiRemoteClient
import com.siconnect.sender.remote.VoiceCommandProcessor
import com.siconnect.shared.ControlMessage
import com.siconnect.shared.SharedVideoDecoder
import com.siconnect.shared.TouchEventPayload
import java.util.Locale

/**
 * Full-screen interactive live TV screen viewer on the phone.
 * - Real-time low-latency H.264 stream over local Wi-Fi (60fps Baseline zero-B-frame)
 * - Smooth 2-finger pinch-to-zoom (1x..4x) + pan via hardware TextureView
 * - Direct 1-finger tap-to-click & swipe mapped accurately to TV coordinates
 * - Physical-feel D-pad + quick controls with automatic Bluetooth HID fallback
 */
class TvMirrorViewerActivity : AppCompatActivity(), TextureView.SurfaceTextureListener {

    private lateinit var binding: ActivityTvMirrorViewerBinding
    private lateinit var videoDecoder: SharedVideoDecoder
    private var decoderSurface: Surface? = null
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

        binding.tvMirrorSurface.surfaceTextureListener = this
        setupZoomAndTouchInput()
        setupControls()
        refreshAccessibilityBanner()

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
                        refreshAccessibilityBanner()
                        binding.tvMirrorStatus.text = if (SiConnectWifiRemoteClient.accessibilityEnabled) {
                            "Chạm để chọn • 2 ngón phóng to/thu nhỏ"
                        } else {
                            "Đang xem TV • Bật 'Bật Remote Wi-Fi' trên TV để chạm"
                        }
                    }
                }
            }

            override fun onMirrorStatus(active: Boolean, message: String) {
                runOnUiThread {
                    refreshAccessibilityBanner()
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
        decoderSurface?.release()
        decoderSurface = null
        super.onDestroy()
    }

    private fun refreshAccessibilityBanner() {
        val accEnabled = SiConnectWifiRemoteClient.accessibilityEnabled
        binding.bannerAccWarning.visibility = if (accEnabled) View.GONE else View.VISIBLE
    }

    private fun showTouchRipple(viewX: Float, viewY: Float) {
        val dot = binding.vTouchIndicator
        val halfDot = 21f * resources.displayMetrics.density
        val targetX = binding.tvMirrorSurface.x + viewX - halfDot
        val targetY = binding.tvMirrorSurface.y + viewY - halfDot
        dot.animate().cancel()
        dot.x = targetX
        dot.y = targetY
        dot.scaleX = 0.5f
        dot.scaleY = 0.5f
        dot.alpha = 1f
        dot.visibility = View.VISIBLE
        dot.animate()
            .scaleX(1.35f)
            .scaleY(1.35f)
            .alpha(0f)
            .setDuration(240L)
            .withEndAction { dot.visibility = View.GONE }
            .start()
    }

    private fun sendMirrorKey(keyName: String) {
        val isVolumeOrMedia = keyName == "VOL_UP" || keyName == "VOL_DOWN" ||
            keyName == "MUTE" || keyName == "PLAY_PAUSE"

        if (SiConnectWifiRemoteClient.accessibilityEnabled || isVolumeOrMedia) {
            SiConnectWifiRemoteClient.sendKey(keyName)
            return
        }

        val sentViaBt = SiConnectWifiRemoteClient.bluetoothKeyFallback?.invoke(keyName) == true
        if (!sentViaBt) {
            SiConnectWifiRemoteClient.sendKey(keyName)
            Toast.makeText(
                this,
                "Cần bật 'Bật Remote Wi-Fi' trên TV Box (hoặc kết nối Bluetooth) để bấm nút",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun setupZoomAndTouchInput() {
        binding.tvMirrorSurface.interactionListener = object : ZoomableTvTextureView.InteractionListener {
            override fun onTapTv(normX: Float, normY: Float, viewX: Float, viewY: Float) {
                binding.tvMirrorSurface.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                RemoteHaptics.vibrateClick(this@TvMirrorViewerActivity, strong = false)
                showTouchRipple(viewX, viewY)

                if (!SiConnectWifiRemoteClient.accessibilityEnabled) {
                    Toast.makeText(
                        this@TvMirrorViewerActivity,
                        "Trên TV Box: mở SiConnect TV → bấm \"Bật Remote Wi-Fi\" (1 lần) để chạm điều khiển TV",
                        Toast.LENGTH_LONG
                    ).show()
                }

                SiConnectWifiRemoteClient.sendTouch(
                    TouchEventPayload(
                        action = TouchEventPayload.ACTION_TAP,
                        startX = normX,
                        startY = normY,
                        durationMs = 45
                    )
                )
            }

            override fun onSwipeTv(
                startNx: Float,
                startNy: Float,
                endNx: Float,
                endNy: Float,
                durationMs: Int
            ) {
                RemoteHaptics.vibrateClick(this@TvMirrorViewerActivity, strong = false)
                SiConnectWifiRemoteClient.sendTouch(
                    TouchEventPayload(
                        action = TouchEventPayload.ACTION_SWIPE,
                        startX = startNx,
                        startY = startNy,
                        endX = endNx,
                        endY = endNy,
                        durationMs = durationMs
                    )
                )
            }

            override fun onZoomChanged(zoomScale: Float) {
                if (zoomScale > 1.05f) {
                    binding.btnMirrorResetZoom.visibility = View.VISIBLE
                    binding.btnMirrorResetZoom.text = String.format(Locale.US, "%.1fx ↺", zoomScale)
                } else {
                    binding.btnMirrorResetZoom.visibility = View.GONE
                }
            }
        }
    }

    private fun setupControls() {
        binding.btnMirrorResetZoom.setOnClickListener {
            binding.tvMirrorSurface.resetZoom()
        }

        binding.bannerAccWarning.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Cách bật chạm & điều khiển Wi-Fi (làm 1 lần)")
                .setMessage(
                    "Android TV cần cấp quyền Hỗ trợ tiếp cận 1 lần để điện thoại có thể chạm trực tiếp vào màn hình TV:\n\n" +
                        "1. Mở app SiConnect TV trên TV Box.\n" +
                        "2. Bấm nút \"Bật Remote Wi-Fi\" ở góc trên bên phải.\n" +
                        "3. Chọn SiConnect TV và chuyển sang BẬT.\n\n" +
                        "Mẹo: Trong lúc chưa bật, nếu bạn đã ghép đôi Bluetooth với TV Box, các nút D-Pad (◀ ▲ OK ▼ ▶) bên dưới vẫn tự động hoạt động qua Bluetooth!"
                )
                .setPositiveButton("Đã hiểu", null)
                .show()
        }

        val lightButtons = listOf(
            binding.btnMirrorLeft, binding.btnMirrorUp, binding.btnMirrorDown, binding.btnMirrorRight,
            binding.btnMirrorBack, binding.btnMirrorHome, binding.btnMirrorType,
            binding.btnMirrorVolDown, binding.btnMirrorVolUp, binding.btnMirrorRotate,
            binding.btnMirrorClose, binding.btnMirrorResetZoom
        )
        lightButtons.forEach { RemoteHaptics.attachPhysicalButtonFeel(it, strong = false) }
        RemoteHaptics.attachPhysicalButtonFeel(binding.btnMirrorOk, strong = true)
        RemoteHaptics.attachPhysicalButtonFeel(binding.btnMirrorVoice, strong = true)

        binding.btnMirrorClose.setOnClickListener { finish() }

        binding.btnMirrorRotate.setOnClickListener {
            val isLand = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            requestedOrientation = if (isLand) {
                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            } else {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            }
        }

        binding.btnMirrorLeft.setOnClickListener { sendMirrorKey("LEFT") }
        binding.btnMirrorUp.setOnClickListener { sendMirrorKey("UP") }
        binding.btnMirrorOk.setOnClickListener { sendMirrorKey("OK") }
        binding.btnMirrorDown.setOnClickListener { sendMirrorKey("DOWN") }
        binding.btnMirrorRight.setOnClickListener { sendMirrorKey("RIGHT") }

        binding.btnMirrorBack.setOnClickListener { sendMirrorKey("BACK") }
        binding.btnMirrorHome.setOnClickListener { sendMirrorKey("HOME") }
        binding.btnMirrorVolDown.setOnClickListener { sendMirrorKey("VOL_DOWN") }
        binding.btnMirrorVolUp.setOnClickListener { sendMirrorKey("VOL_UP") }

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
                        if (SiConnectWifiRemoteClient.accessibilityEnabled) {
                            SiConnectWifiRemoteClient.sendText(text + "\n")
                        } else if (SiConnectWifiRemoteClient.bluetoothTextFallback?.invoke(text) != true) {
                            SiConnectWifiRemoteClient.sendText(text + "\n")
                        }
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
                repeat(cmd.repeat) { sendMirrorKey(keyName) }
            }
            is ParsedVoiceCommand.SwitchTvChannel -> {
                val text = cmd.channelDigits ?: cmd.channelName
                if (SiConnectWifiRemoteClient.accessibilityEnabled) {
                    SiConnectWifiRemoteClient.sendText(text + "\n")
                } else {
                    SiConnectWifiRemoteClient.bluetoothTextFallback?.invoke(text)
                }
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

    // --- TextureView.SurfaceTextureListener ---

    override fun onSurfaceTextureAvailable(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
        decoderSurface?.release()
        val surf = Surface(surfaceTexture)
        decoderSurface = surf
        videoDecoder.attachSurface(surf)
    }

    override fun onSurfaceTextureSizeChanged(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
        // Transform automatically updates inside ZoomableTvTextureView.onSizeChanged
    }

    override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
        videoDecoder.detachSurface()
        decoderSurface?.release()
        decoderSurface = null
        return true
    }

    override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) {
        // Rendered frame
    }
}
