package com.siconnect.receiver

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.siconnect.receiver.databinding.ActivityMainBinding
import com.siconnect.receiver.media.AudioPlayer
import com.siconnect.receiver.media.VideoDecoder
import com.siconnect.receiver.network.NsdAdvertiser
import com.siconnect.receiver.network.ReceiverServer
import com.siconnect.receiver.remote.TvAccessibilityRemoteService
import com.siconnect.receiver.service.TvMirrorService
import com.siconnect.receiver.util.QrCodeGenerator
import com.siconnect.receiver.util.TvAppLauncher
import com.siconnect.shared.AppUpdater
import com.siconnect.shared.AppVariant
import com.siconnect.shared.ControlMessage
import com.siconnect.shared.HandshakeRequest
import com.siconnect.shared.NetworkUtils
import com.siconnect.shared.QrPayload
import com.siconnect.shared.SiConnectConfig
import com.siconnect.shared.TouchEventPayload
import com.siconnect.shared.UpdateInfo
import kotlinx.coroutines.launch
import kotlin.math.hypot

class MainActivity : AppCompatActivity(), ReceiverServer.Listener, SurfaceHolder.Callback {

    private lateinit var binding: ActivityMainBinding
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var videoDecoder: VideoDecoder
    private lateinit var audioPlayer: AudioPlayer
    private lateinit var nsdAdvertiser: NsdAdvertiser
    private lateinit var receiverServer: ReceiverServer
    private lateinit var connectivityManager: ConnectivityManager

    private var currentPin: String = ""
    private var currentIp: String? = null
    private var isCasting = false
    private var activeSessionId = -1L
    private var remoteControlActive = false
    private var relayActive = false
    private var relayUrl = SiConnectConfig.DEFAULT_RELAY_URL

    private var lastBackPressMs = 0L
    private var pendingUpdateToInstall: UpdateInfo? = null
    private var mirrorPromptPending = false

    private val tvMirrorProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        mirrorPromptPending = false
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            TvMirrorService.start(this, result.resultCode, data)
            Toast.makeText(this, "Đang chia sẻ màn hình TV về điện thoại", Toast.LENGTH_SHORT).show()
            // Move TV receiver to background so user immediately sees & controls the TV Home/apps
            moveTaskToBack(true)
        } else {
            receiverServer.sendRemoteStatus(
                accessibilityEnabled = TvAccessibilityRemoteService.isServiceEnabled(this),
                mirroringActive = false,
                message = "Đã từ chối chia sẻ màn hình trên TV Box"
            )
        }
    }

    // Reverse touch/mouse tracking on TV Box
    private var pointerDownX = 0f
    private var pointerDownY = 0f
    private var pointerDownTimeMs = 0L

    private val hideBannerRunnable = Runnable {
        binding.tvCastBanner.visibility = View.GONE
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            mainHandler.postDelayed({ refreshNetworkAndBroadcast() }, 500)
        }

        override fun onLost(network: Network) {
            mainHandler.postDelayed({ refreshNetworkAndBroadcast() }, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        enterImmersiveMode()

        binding.tvDeviceName.text = "${Build.MANUFACTURER} ${Build.MODEL} • v${BuildConfig.VERSION_NAME}"

        videoDecoder = VideoDecoder(
            onVideoSizeChanged = { width, height ->
                runOnUiThread {
                    binding.castSurfaceView.setVideoSize(width, height)
                }
            },
            onRequestKeyFrame = {
                if (::receiverServer.isInitialized) {
                    receiverServer.requestKeyFrame()
                }
            }
        )
        audioPlayer = AudioPlayer()
        nsdAdvertiser = NsdAdvertiser(this) { _, status ->
            runOnUiThread { binding.tvMdnsStatus.text = status }
        }
        receiverServer = ReceiverServer(SiConnectConfig.DEFAULT_TCP_PORT, this)
        connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

        binding.castSurfaceView.holder.addCallback(this)
        currentPin = loadOrCreatePersistentPin()
        setupStandbyButtons()
        setupReversePointerInput()
        setupBackNavigation()

        updatePinDisplay()
        attachTvMirrorSink()
        receiverServer.startLanServer(currentPin)
        refreshNetworkAndBroadcast()
        registerNetworkMonitor()
        checkForTvUpdate(manual = false)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(EXTRA_REQUEST_TV_MIRROR, false)) {
            promptTvMirrorPermission()
        }
    }

    private fun loadOrCreatePersistentPin(): String {
        val prefs = getSharedPreferences(TV_PREFS_NAME, MODE_PRIVATE)
        val saved = prefs.getString(KEY_TV_PIN, "").orEmpty()
        if (saved.length == 6 && saved.all { it.isDigit() }) {
            return saved
        }
        val fresh = NetworkUtils.generateSixDigitPin()
        prefs.edit().putString(KEY_TV_PIN, fresh).apply()
        return fresh
    }

    private fun savePersistentPin(pin: String) {
        getSharedPreferences(TV_PREFS_NAME, MODE_PRIVATE)
            .edit()
            .putString(KEY_TV_PIN, pin)
            .apply()
    }

    override fun onResume() {
        super.onResume()
        enterImmersiveMode()
        updateWifiRemoteButtonState()
        if (::receiverServer.isInitialized && receiverServer.hasActiveRemoteClient()) {
            receiverServer.sendRemoteStatus(
                accessibilityEnabled = TvAccessibilityRemoteService.isServiceEnabled(this),
                mirroringActive = TvMirrorService.isMirrorRunning
            )
        }
        val queuedUpdate = pendingUpdateToInstall
        if (queuedUpdate != null && AppUpdater.canInstallPackages(this)) {
            pendingUpdateToInstall = null
            downloadAndInstallTvUpdate(queuedUpdate)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacksAndMessages(null)
        unregisterNetworkMonitor()
        TvMirrorService.frameSink = null
        TvMirrorService.stop(this)
        nsdAdvertiser.stopAdvertising()
        receiverServer.stopAll()
        audioPlayer.stop()
        videoDecoder.release()
    }

    private fun attachTvMirrorSink() {
        TvMirrorService.frameSink = object : TvMirrorService.FrameSink {
            override fun onMirrorStateChanged(active: Boolean) {
                if (::receiverServer.isInitialized) {
                    receiverServer.sendRemoteStatus(
                        accessibilityEnabled = TvAccessibilityRemoteService.isServiceEnabled(this@MainActivity),
                        mirroringActive = active,
                        message = if (active) "Đang xem trực tiếp màn hình TV" else "Đã dừng chia sẻ màn hình TV"
                    )
                }
            }

            override fun onMirrorFormat(width: Int, height: Int) {
                if (::receiverServer.isInitialized) {
                    receiverServer.sendMirrorVideoFormat(width, height)
                }
            }

            override fun onMirrorConfig(csdBytes: ByteArray, timestampUs: Long) {
                if (::receiverServer.isInitialized) {
                    receiverServer.sendMirrorVideoConfig(csdBytes, timestampUs)
                }
            }

            override fun onMirrorFrame(frameBytes: ByteArray, timestampUs: Long) {
                if (::receiverServer.isInitialized) {
                    receiverServer.sendMirrorVideoFrame(frameBytes, timestampUs)
                }
            }

            override fun onMirrorError(message: String) {
                if (::receiverServer.isInitialized) {
                    receiverServer.sendRemoteStatus(
                        accessibilityEnabled = TvAccessibilityRemoteService.isServiceEnabled(this@MainActivity),
                        mirroringActive = false,
                        message = message
                    )
                }
            }
        }
    }

    private fun updateWifiRemoteButtonState() {
        val enabled = TvAccessibilityRemoteService.isServiceEnabled(this)
        binding.btnEnableWifiRemote.text = if (enabled) "Remote Wi-Fi: BẬT ✓" else "Bật Remote Wi-Fi"
    }

    private fun promptTvMirrorPermission() {
        if (TvMirrorService.isMirrorRunning) {
            TvMirrorService.requestKeyFrame(this)
            receiverServer.sendRemoteStatus(
                accessibilityEnabled = TvAccessibilityRemoteService.isServiceEnabled(this),
                mirroringActive = true,
                message = "Đang xem trực tiếp màn hình TV"
            )
            return
        }
        if (mirrorPromptPending) return
        mirrorPromptPending = true
        receiverServer.sendRemoteStatus(
            accessibilityEnabled = TvAccessibilityRemoteService.isServiceEnabled(this),
            mirroringActive = false,
            message = "Hãy bấm \"Bắt đầu ngay\" trên màn hình TV để xem & chạm TV trên điện thoại"
        )
        try {
            val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            tvMirrorProjectionLauncher.launch(mgr.createScreenCaptureIntent())
        } catch (e: Exception) {
            mirrorPromptPending = false
            receiverServer.sendRemoteStatus(
                accessibilityEnabled = TvAccessibilityRemoteService.isServiceEnabled(this),
                mirroringActive = false,
                message = "TV Box không hỗ trợ chia sẻ màn hình: ${e.message}"
            )
        }
    }

    private fun setupStandbyButtons() {
        updateWifiRemoteButtonState()
        binding.btnEnableWifiRemote.setOnClickListener {
            if (TvAccessibilityRemoteService.isServiceEnabled(this)) {
                Toast.makeText(
                    this,
                    "Điều khiển Wi-Fi qua điện thoại đã sẵn sàng (không cần bật lại)!",
                    Toast.LENGTH_SHORT
                ).show()
            } else {
                AlertDialog.Builder(this)
                    .setTitle("Bật điều khiển TV qua Wi-Fi")
                    .setMessage(
                        "Để dùng màn hình điện thoại vuốt/chạm điều khiển TV qua Wi-Fi (không cần Bluetooth):\n\n" +
                            "1. Bấm \"Mở Cài đặt Hỗ trợ tiếp cận\".\n" +
                            "2. Tìm \"SiConnect TV\" và chuyển sang BẬT (chỉ cần làm 1 lần)."
                    )
                    .setPositiveButton("Mở Cài đặt Hỗ trợ tiếp cận") { _, _ ->
                        try {
                            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                        } catch (_: Exception) {
                            Toast.makeText(this, "Vào Cài đặt TV → Tùy chọn thiết bị → Hỗ trợ tiếp cận → SiConnect TV", Toast.LENGTH_LONG).show()
                        }
                    }
                    .setNegativeButton("Để sau", null)
                    .show()
            }
        }

        binding.btnCheckUpdate.setOnClickListener {
            checkForTvUpdate(manual = true)
        }

        binding.btnRefreshPin.setOnClickListener {
            currentPin = NetworkUtils.generateSixDigitPin()
            savePersistentPin(currentPin)
            updatePinDisplay()
            receiverServer.updatePin(currentPin)
            refreshNetworkAndBroadcast()
        }

        binding.btnToggleRelay.setOnClickListener {
            if (relayActive) {
                relayActive = false
                receiverServer.disableRelay()
                binding.btnToggleRelay.text = getString(R.string.btn_relay_off)
                binding.tvRelayStatus.visibility = View.GONE
            } else {
                showRelayDialog()
            }
        }
    }

    private fun showRelayDialog() {
        val input = EditText(this).apply {
            setText(relayUrl)
            hint = getString(R.string.relay_dialog_hint)
            setSingleLine(true)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.relay_dialog_title)
            .setView(input)
            .setPositiveButton("Kết nối") { _, _ ->
                relayUrl = input.text.toString().trim().ifEmpty { SiConnectConfig.DEFAULT_RELAY_URL }
                relayActive = true
                binding.btnToggleRelay.text = getString(R.string.btn_relay_on)
                binding.tvRelayStatus.visibility = View.VISIBLE
                receiverServer.enableRelay(relayUrl)
            }
            .setNegativeButton("Hủy", null)
            .show()
    }

    // ==================== IN-APP OTA SELF-UPDATER (ANDROID TV) ====================

    private fun checkForTvUpdate(manual: Boolean) {
        if (manual) {
            binding.btnCheckUpdate.isEnabled = false
            Toast.makeText(this, "Đang kiểm tra bản cập nhật mới cho TV...", Toast.LENGTH_SHORT).show()
        }
        lifecycleScope.launch {
            try {
                val update = AppUpdater.checkForUpdate(BuildConfig.VERSION_CODE, AppVariant.RECEIVER)
                if (manual) binding.btnCheckUpdate.isEnabled = true
                if (update != null && !isCasting) {
                    showTvUpdateDialog(update)
                } else if (manual) {
                    Toast.makeText(
                        this@MainActivity,
                        "SiConnect TV đã là bản mới nhất (v${BuildConfig.VERSION_NAME})",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            } catch (e: Exception) {
                if (manual) {
                    binding.btnCheckUpdate.isEnabled = true
                    Toast.makeText(
                        this@MainActivity,
                        "Không kiểm tra được cập nhật: ${e.message ?: "lỗi mạng"}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun showTvUpdateDialog(update: UpdateInfo) {
        AlertDialog.Builder(this)
            .setTitle("Có bản cập nhật SiConnect TV (v${update.versionName})")
            .setMessage(
                "Bản hiện tại: v${BuildConfig.VERSION_NAME}\n" +
                    "Bản mới: v${update.versionName}\n\n" +
                    "Thay đổi: ${update.changelog}\n\n" +
                    "Bấm \"Cập nhật ngay\" để tự tải và cài đè ngay trên TV Box."
            )
            .setPositiveButton("Cập nhật ngay") { _, _ ->
                if (!AppUpdater.canInstallPackages(this)) {
                    pendingUpdateToInstall = update
                    AlertDialog.Builder(this)
                        .setTitle("Cấp quyền cài bản cập nhật trên TV")
                        .setMessage("Bật quyền \"Cài đặt ứng dụng không rõ nguồn gốc\" cho SiConnect TV (chỉ cần bật 1 lần), sau đó nhấn Back quay lại.")
                        .setPositiveButton("Mở Cài đặt") { _, _ ->
                            AppUpdater.createInstallPermissionIntent(this)?.let { startActivity(it) }
                        }
                        .setNegativeButton("Hủy") { _, _ ->
                            pendingUpdateToInstall = null
                        }
                        .show()
                } else {
                    downloadAndInstallTvUpdate(update)
                }
            }
            .setNegativeButton("Để sau", null)
            .show()
    }

    private fun downloadAndInstallTvUpdate(update: UpdateInfo) {
        val statusText = TextView(this).apply {
            text = "Đang tải SiConnect TV v${update.versionName}... 0%"
            setPadding(0, 0, 0, 20)
        }
        val progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(56, 36, 56, 24)
            addView(statusText)
            addView(progressBar)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Đang cập nhật SiConnect TV")
            .setView(container)
            .setCancelable(false)
            .create()
        dialog.show()

        lifecycleScope.launch {
            try {
                val apkFile = AppUpdater.downloadApk(
                    this@MainActivity,
                    update.apkUrl,
                    "tvbox-receiver-${update.versionCode}.apk"
                ) { pct ->
                    runOnUiThread {
                        progressBar.progress = pct
                        statusText.text = "Đang tải SiConnect TV v${update.versionName}... $pct%"
                    }
                }
                dialog.dismiss()
                AppUpdater.launchApkInstaller(this@MainActivity, apkFile)
            } catch (e: Exception) {
                dialog.dismiss()
                Toast.makeText(
                    this@MainActivity,
                    "Tải bản cập nhật TV thất bại: ${e.message ?: "lỗi mạng"}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupReversePointerInput() {
        binding.castSurfaceView.setOnTouchListener { _, event ->
            if (!isCasting || !remoteControlActive) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    pointerDownX = event.x
                    pointerDownY = event.y
                    pointerDownTimeMs = System.currentTimeMillis()
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val startNorm = binding.castSurfaceView.toNormalizedCoordinates(pointerDownX, pointerDownY)
                        ?: return@setOnTouchListener false
                    val endNorm = binding.castSurfaceView.toNormalizedCoordinates(event.x, event.y)
                        ?: return@setOnTouchListener false
                    val distance = hypot(event.x - pointerDownX, event.y - pointerDownY)
                    val duration = (System.currentTimeMillis() - pointerDownTimeMs).toInt().coerceIn(30, 1200)

                    val payload = if (distance < 18f) {
                        TouchEventPayload(
                            action = TouchEventPayload.ACTION_TAP,
                            startX = endNorm.first,
                            startY = endNorm.second,
                            durationMs = duration.coerceAtMost(120)
                        )
                    } else {
                        TouchEventPayload(
                            action = TouchEventPayload.ACTION_SWIPE,
                            startX = startNorm.first,
                            startY = startNorm.second,
                            endX = endNorm.first,
                            endY = endNorm.second,
                            durationMs = duration.coerceAtLeast(80)
                        )
                    }
                    receiverServer.sendTouchEvent(payload)
                    true
                }
                else -> true
            }
        }

        binding.castSurfaceView.setOnGenericMotionListener { _, event ->
            if (!isCasting || !remoteControlActive) return@setOnGenericMotionListener false
            if (event.action == MotionEvent.ACTION_SCROLL &&
                event.isFromSource(InputDevice.SOURCE_CLASS_POINTER)
            ) {
                val vScroll = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
                if (vScroll != 0f) {
                    val norm = binding.castSurfaceView.toNormalizedCoordinates(event.x, event.y)
                        ?: (0.5f to 0.5f)
                    receiverServer.sendTouchEvent(
                        TouchEventPayload(
                            action = TouchEventPayload.ACTION_SCROLL,
                            startX = norm.first,
                            startY = norm.second,
                            scrollDeltaY = vScroll,
                            durationMs = 180
                        )
                    )
                    return@setOnGenericMotionListener true
                }
            }
            false
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (isCasting) {
                    handleDoubleBackDuringCast()
                } else {
                    finish()
                }
            }
        })
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (isCasting && (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_ESCAPE)) {
            handleDoubleBackDuringCast()
            return true
        }
        if (isCasting && (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER)) {
            val filled = binding.castSurfaceView.toggleFillMode()
            showCastBanner(
                if (filled) "Chế độ: Phóng to đầy màn hình TV (Nhấn OK để về vừa khung)"
                else "Chế độ: Vừa khung tỷ lệ gốc (Nhấn OK để phóng to đầy TV)",
                2_400L
            )
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun handleDoubleBackDuringCast() {
        val now = System.currentTimeMillis()
        if (now - lastBackPressMs <= DOUBLE_BACK_WINDOW_MS) {
            lastBackPressMs = 0L
            receiverServer.disconnectActiveSession("Người dùng đã ngắt phiên bằng remote TV")
            exitCastingUi()
        } else {
            lastBackPressMs = now
            showCastBanner(getString(R.string.press_back_again), 2_200L)
        }
    }

    private fun updatePinDisplay() {
        binding.tvPinCode.text = NetworkUtils.formatPinForDisplay(currentPin)
        updateQrCode()
    }

    private fun refreshNetworkAndBroadcast() {
        val ip = NetworkUtils.getLocalIpv4Address()
        currentIp = ip

        if (ip != null) {
            binding.tvNetworkStatus.text = getString(R.string.status_ready, ip, SiConnectConfig.DEFAULT_TCP_PORT)
            setStatusDotColor(R.color.tv_status_ready)
            updateQrCode()
            nsdAdvertiser.startAdvertising(currentPin, SiConnectConfig.DEFAULT_TCP_PORT)
        } else {
            binding.tvNetworkStatus.text = getString(R.string.status_no_network)
            binding.tvMdnsStatus.text = getString(R.string.status_mdns_waiting)
            setStatusDotColor(R.color.tv_status_warn)
            nsdAdvertiser.stopAdvertising()
            binding.ivQrCode.setImageBitmap(null)
        }
    }

    private fun updateQrCode() {
        val ip = currentIp ?: return
        val json = QrPayload(ip = ip, port = SiConnectConfig.DEFAULT_TCP_PORT, pin = currentPin).toJson()
        val bitmap = QrCodeGenerator.generate(json, sizePx = 560)
        binding.ivQrCode.setImageBitmap(bitmap)
    }

    private fun setStatusDotColor(colorRes: Int) {
        val bg = binding.statusDot.background
        if (bg is GradientDrawable) {
            bg.setColor(ContextCompat.getColor(this, colorRes))
        }
    }

    private fun registerNetworkMonitor() {
        try {
            connectivityManager.registerDefaultNetworkCallback(networkCallback)
        } catch (_: Exception) {
        }
    }

    private fun unregisterNetworkMonitor() {
        try {
            connectivityManager.unregisterNetworkCallback(networkCallback)
        } catch (_: Exception) {
        }
    }

    private fun enterCastingUi(sessionId: Long, request: HandshakeRequest) {
        activeSessionId = sessionId
        isCasting = true
        remoteControlActive = request.remoteControlEnabled
        lastBackPressMs = 0L

        binding.standbyContainer.visibility = View.GONE
        binding.castContainer.visibility = View.VISIBLE

        if (request.videoEnabled) {
            binding.castSurfaceView.visibility = View.VISIBLE
            binding.audioOnlyOverlay.visibility = View.GONE
            binding.castSurfaceView.setVideoSize(request.videoWidth, request.videoHeight)
            val existingSurface = binding.castSurfaceView.holder.surface
            if (existingSurface != null && existingSurface.isValid) {
                videoDecoder.attachSurface(existingSurface)
            }
            receiverServer.requestKeyFrame()
        } else {
            binding.castSurfaceView.visibility = View.GONE
            binding.audioOnlyOverlay.visibility = View.VISIBLE
            binding.tvAudioOnlySender.text = getString(R.string.audio_only_casting, request.deviceName)
        }

        if (request.audioEnabled) {
            audioPlayer.start(request.audioSampleRate, request.audioChannels)
        } else {
            audioPlayer.stop()
        }

        enterImmersiveMode()
        val hintText = if (request.remoteControlEnabled) {
            getString(R.string.remote_hint)
        } else {
            "Đang trình chiếu từ ${request.deviceName} • Nhấn Back x2 để thoát"
        }
        showCastBanner(hintText, 3_500L)
    }

    private fun exitCastingUi() {
        isCasting = false
        activeSessionId = -1L
        remoteControlActive = false
        audioPlayer.stop()
        videoDecoder.resetSession()
        binding.castSurfaceView.resetFillMode()

        binding.castContainer.visibility = View.GONE
        binding.standbyContainer.visibility = View.VISIBLE
        binding.tvCastBanner.visibility = View.GONE
        enterImmersiveMode()
    }

    private fun showCastBanner(message: String, durationMs: Long) {
        mainHandler.removeCallbacks(hideBannerRunnable)
        binding.tvCastBanner.text = message
        binding.tvCastBanner.visibility = View.VISIBLE
        mainHandler.postDelayed(hideBannerRunnable, durationMs)
    }

    private fun enterImmersiveMode() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, binding.root)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    // --- SurfaceHolder.Callback ---

    override fun surfaceCreated(holder: SurfaceHolder) {
        videoDecoder.attachSurface(holder.surface)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        videoDecoder.attachSurface(holder.surface)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        videoDecoder.detachSurface()
    }

    // --- ReceiverServer.Listener ---

    override fun onServerListening(port: Int) {
        runOnUiThread {
            if (currentIp != null) {
                binding.tvNetworkStatus.text = getString(R.string.status_ready, currentIp, port)
                setStatusDotColor(R.color.tv_status_ready)
            }
        }
    }

    override fun onServerError(message: String) {
        runOnUiThread {
            binding.tvNetworkStatus.text = message
            setStatusDotColor(R.color.tv_status_error)
        }
    }

    override fun onRelayStateChanged(connected: Boolean, statusText: String) {
        runOnUiThread {
            if (statusText.isBlank()) {
                binding.tvRelayStatus.visibility = View.GONE
            } else {
                binding.tvRelayStatus.visibility = View.VISIBLE
                binding.tvRelayStatus.text = statusText
            }
        }
    }

    override fun onSessionStarted(sessionId: Long, request: HandshakeRequest) {
        // Configure decoder dimensions synchronously BEFORE video packets arrive on the IO thread
        if (request.videoEnabled) {
            videoDecoder.resetSession()
            videoDecoder.configureFormat(request.videoWidth, request.videoHeight)
        }
        runOnUiThread { enterCastingUi(sessionId, request) }
    }

    override fun onVideoFormatChanged(width: Int, height: Int, rotation: Int) {
        videoDecoder.configureFormat(width, height)
        runOnUiThread {
            binding.castSurfaceView.setVideoSize(width, height)
        }
    }

    override fun onVideoConfig(csdBytes: ByteArray, timestampUs: Long) {
        videoDecoder.submitVideoConfig(csdBytes, timestampUs)
    }

    override fun onVideoFrame(frameBytes: ByteArray, timestampUs: Long) {
        videoDecoder.submitVideoFrame(frameBytes, timestampUs)
    }

    override fun onAudioFrame(pcmBytes: ByteArray, timestampUs: Long) {
        audioPlayer.writePcm(pcmBytes)
    }

    override fun onQuickLaunchCommand(action: String, query: String) {
        runOnUiThread {
            when (action) {
                ControlMessage.ACTION_OPEN_YOUTUBE -> TvAppLauncher.openYouTube(this, query)
                ControlMessage.ACTION_LAUNCH_APP -> TvAppLauncher.launchAppByName(this, query)
            }
        }
    }

    override fun onTvRemoteConnected(deviceName: String) {
        val accEnabled = TvAccessibilityRemoteService.isServiceEnabled(this)
        receiverServer.sendRemoteStatus(
            accessibilityEnabled = accEnabled,
            mirroringActive = TvMirrorService.isMirrorRunning,
            message = if (accEnabled) {
                "Đã kết nối SiConnect Wi-Fi ($deviceName)"
            } else {
                "Đã kết nối Wi-Fi — Hãy bấm \"Bật Remote Wi-Fi\" trên TV (1 lần) để dùng vuốt/chạm & bàn phím"
            }
        )
    }

    override fun onTvRemoteDisconnected() {
        runOnUiThread {
            TvMirrorService.stop(this)
        }
    }

    override fun onTvRemoteKey(keyName: String) {
        runOnUiThread {
            val handled = TvAccessibilityRemoteService.executeKey(this, keyName)
            if (!handled && !TvAccessibilityRemoteService.isServiceEnabled(this)) {
                receiverServer.sendRemoteStatus(
                    accessibilityEnabled = false,
                    mirroringActive = TvMirrorService.isMirrorRunning,
                    message = "Trên TV Box: mở SiConnect TV → bấm \"Bật Remote Wi-Fi\" (Hỗ trợ tiếp cận) 1 lần để dùng phím điều hướng"
                )
            }
        }
    }

    override fun onTvRemoteText(text: String) {
        runOnUiThread {
            TvAccessibilityRemoteService.injectText(text)
        }
    }

    override fun onTvRemoteTouch(event: TouchEventPayload) {
        runOnUiThread {
            TvAccessibilityRemoteService.dispatchTouch(event)
        }
    }

    override fun onTvMirrorRequested() {
        runOnUiThread {
            if (TvMirrorService.isMirrorRunning) {
                TvMirrorService.requestKeyFrame(this)
                receiverServer.sendRemoteStatus(
                    accessibilityEnabled = TvAccessibilityRemoteService.isServiceEnabled(this),
                    mirroringActive = true,
                    message = "Đang xem trực tiếp màn hình TV"
                )
            } else {
                try {
                    val bringFront = Intent(this, MainActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        putExtra(EXTRA_REQUEST_TV_MIRROR, true)
                    }
                    startActivity(bringFront)
                } catch (_: Exception) {
                    promptTvMirrorPermission()
                }
            }
        }
    }

    override fun onTvMirrorStopped() {
        runOnUiThread {
            TvMirrorService.stop(this)
        }
    }

    override fun onTvMirrorKeyFrameRequested() {
        runOnUiThread {
            TvMirrorService.requestKeyFrame(this)
        }
    }

    override fun onSessionEnded(sessionId: Long, reason: String) {
        runOnUiThread {
            if (isCasting && sessionId == activeSessionId) {
                exitCastingUi()
            }
        }
    }

    companion object {
        private const val DOUBLE_BACK_WINDOW_MS = 2_000L
        private const val TV_PREFS_NAME = "siconnect_tv_prefs"
        private const val KEY_TV_PIN = "persistent_pin"
        private const val EXTRA_REQUEST_TV_MIRROR = "extra_request_tv_mirror"
    }
}
