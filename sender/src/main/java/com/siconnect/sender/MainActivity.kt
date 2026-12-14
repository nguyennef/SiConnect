package com.siconnect.sender

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognizerIntent
import android.text.InputFilter
import android.text.InputType
import android.view.MotionEvent
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.siconnect.sender.accessibility.SiConnectAccessibilityService
import com.siconnect.sender.databinding.ActivityMainBinding
import com.siconnect.sender.model.CastConfig
import com.siconnect.sender.model.CastState
import com.siconnect.sender.model.CastStateHolder
import com.siconnect.sender.network.NsdDiscoveryHelper
import com.siconnect.sender.remote.AndroidTvDiscoveryHelper
import com.siconnect.sender.remote.AndroidTvRemoteClient
import com.siconnect.sender.remote.BluetoothHidRemoteController
import com.siconnect.sender.remote.ParsedVoiceCommand
import com.siconnect.sender.remote.RemoteHaptics
import com.siconnect.sender.remote.SiConnectWifiRemoteClient
import com.siconnect.sender.remote.TouchpadView
import com.siconnect.sender.remote.VoiceCommandProcessor
import com.siconnect.sender.remote.WifiSwipePadView
import com.siconnect.sender.service.ScreenCastService
import com.siconnect.sender.ui.QrScannerActivity
import com.siconnect.sender.ui.TvMirrorViewerActivity
import com.siconnect.shared.AppUpdater
import com.siconnect.shared.AppVariant
import com.siconnect.shared.ControlMessage
import com.siconnect.shared.HandshakeRequest
import com.siconnect.shared.HandshakeResponse
import com.siconnect.shared.NetworkMode
import com.siconnect.shared.NetworkUtils
import com.siconnect.shared.PacketReader
import com.siconnect.shared.PacketType
import com.siconnect.shared.PacketWriter
import com.siconnect.shared.SiConnectConfig
import com.siconnect.shared.UpdateInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var nsdDiscoveryHelper: NsdDiscoveryHelper
    private lateinit var atvDiscoveryHelper: AndroidTvDiscoveryHelper
    private lateinit var atvRemoteClient: AndroidTvRemoteClient
    private var btHidController: BluetoothHidRemoteController? = null

    private var remoteTransport = RemoteTransport.SICONNECT_WIFI
    private var useSwipePadInWifi = true
    private var openTvMirrorAfterConnect = false
    private var pendingBtAction: (() -> Unit)? = null
    private var pendingUpdateToInstall: UpdateInfo? = null
    private var voiceDictationOnly = false
    private var wifiRemoteStateListener: SiConnectWifiRemoteClient.StateListener? = null

    private var resolvedHostIp: String = ""
    private var resolvedPort: Int = SiConnectConfig.DEFAULT_TCP_PORT
    private var resolvedPin: String = ""
    private var selectedNetworkMode: NetworkMode = NetworkMode.LAN
    private var awaitingAccessibilityEnable = false
    private var pendingCastConfig: CastConfig? = null

    private val bluetoothPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val allGranted = results.values.all { it }
        if (allGranted) {
            pendingBtAction?.invoke()
        } else {
            Toast.makeText(this, "Cần quyền Bluetooth để dùng chế độ Remote/Chuột Bluetooth", Toast.LENGTH_LONG).show()
        }
        pendingBtAction = null
    }

    private val voiceRecognitionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val dictateOnly = voiceDictationOnly
        voiceDictationOnly = false
        if (result.resultCode == Activity.RESULT_OK) {
            val matches = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            val spoken = matches?.firstOrNull()?.trim().orEmpty()
            if (spoken.isNotEmpty()) {
                if (dictateOnly) {
                    Toast.makeText(this, "Đã nhập vào TV: \"$spoken\"", Toast.LENGTH_SHORT).show()
                    sendTextToTv(spoken)
                } else {
                    handleSpokenVoiceCommand(spoken)
                }
            }
        }
    }

    private val qrScanLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val ip = result.data?.getStringExtra(QrScannerActivity.EXTRA_QR_IP).orEmpty()
            val port = result.data?.getIntExtra(QrScannerActivity.EXTRA_QR_PORT, SiConnectConfig.DEFAULT_TCP_PORT)
                ?: SiConnectConfig.DEFAULT_TCP_PORT
            val pin = result.data?.getStringExtra(QrScannerActivity.EXTRA_QR_PIN).orEmpty()

            if (ip.isNotBlank() && pin.length == 6) {
                resolvedHostIp = ip
                resolvedPort = port
                resolvedPin = pin
                binding.etPin.setText(pin)
                binding.tvTargetInfo.text = "Đã quét TV thành công: $ip:$port (PIN $pin)"
                binding.tvTargetInfo.setTextColor(ContextCompat.getColor(this, R.color.sender_status_ok))
                saveLastTvPairing(ip, port, pin)
                if (binding.etRemoteTvIp.text.isNullOrBlank()) {
                    binding.etRemoteTvIp.setText(ip)
                }
            }
        }
    }

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            qrScanLauncher.launch(Intent(this, QrScannerActivity::class.java))
        } else {
            Toast.makeText(this, "Cần quyền Camera để quét mã QR trên TV", Toast.LENGTH_LONG).show()
        }
    }

    private val audioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            binding.switchAudio.isChecked = false
            Toast.makeText(this, "Cần quyền âm thanh để thu âm nội bộ Android 10+", Toast.LENGTH_LONG).show()
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        // Proceed with MediaProjection regardless; notification permission is optional on older builds
        pendingCastConfig?.let { launchMediaProjectionPrompt() }
    }

    private val mediaProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val cfg = pendingCastConfig
        pendingCastConfig = null

        if (result.resultCode == Activity.RESULT_OK && result.data != null && cfg != null) {
            val serviceIntent = ScreenCastService.createStartIntent(
                context = this,
                resultCode = result.resultCode,
                projectionData = result.data!!,
                config = cfg
            )
            ContextCompat.startForegroundService(this, serviceIntent)
        } else {
            Toast.makeText(this, "Bạn đã hủy quyền quay màn hình", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // Prevent status bar / camera cutout / navigation bar overlap on Android 15+ edge-to-edge
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        nsdDiscoveryHelper = NsdDiscoveryHelper(this)
        atvDiscoveryHelper = AndroidTvDiscoveryHelper(this)
        initRemoteControllers()

        binding.etRelayUrl.setText(SiConnectConfig.DEFAULT_RELAY_URL)
        val savedTvIp = getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getString(KEY_LAST_TV_IP, "").orEmpty()
        if (savedTvIp.isNotBlank()) {
            binding.etRemoteTvIp.setText(savedTvIp)
        }

        setupMainTabs()
        setupConnectionSection()
        setupConfigurationSwitches()
        setupPrimaryActionButton()
        setupRemoteTvSection()
        setupInAppUpdater()
        observeCastState()
    }

    override fun onDestroy() {
        super.onDestroy()
        SiConnectWifiRemoteClient.bluetoothKeyFallback = null
        SiConnectWifiRemoteClient.bluetoothTextFallback = null
        wifiRemoteStateListener?.let { SiConnectWifiRemoteClient.removeStateListener(it) }
        SiConnectWifiRemoteClient.disconnect()
        atvRemoteClient.release()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            btHidController?.release()
        }
    }

    override fun onResume() {
        super.onResume()
        if (awaitingAccessibilityEnable) {
            awaitingAccessibilityEnable = false
            val enabled = SiConnectAccessibilityService.isServiceEnabled(this)
            binding.switchRemoteControl.isChecked = enabled
            if (enabled) {
                Toast.makeText(this, "Đã bật Tương tác ngược từ TV", Toast.LENGTH_SHORT).show()
            }
        }
        val queuedUpdate = pendingUpdateToInstall
        if (queuedUpdate != null && AppUpdater.canInstallPackages(this)) {
            pendingUpdateToInstall = null
            downloadAndInstallUpdate(queuedUpdate)
        }
    }

    private fun setupConnectionSection() {
        binding.etPin.doAfterTextChanged { editable ->
            val current = editable?.toString()?.trim().orEmpty()
            if (current != resolvedPin && resolvedHostIp.isNotEmpty()) {
                resolvedHostIp = ""
                resolvedPin = ""
            }
        }

        binding.btnScanQr.setOnClickListener {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
            ) {
                qrScanLauncher.launch(Intent(this, QrScannerActivity::class.java))
            } else {
                cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            }
        }

        binding.btnResolvePin.setOnClickListener {
            val pin = binding.etPin.text?.toString()?.trim().orEmpty()
            if (pin.length != 6 || !pin.all { it.isDigit() }) {
                Toast.makeText(this, "Vui lòng nhập đủ 6 chữ số hiển thị trên TV", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            if (selectedNetworkMode == NetworkMode.INTERNET) {
                binding.tvTargetInfo.text = "Sẵn sàng kết nối qua Internet Relay (Phòng $pin)"
                binding.tvTargetInfo.setTextColor(ContextCompat.getColor(this, R.color.sender_status_ok))
                return@setOnClickListener
            }

            resolveTvOverLan(pin)
        }
    }

    private fun resolveTvOverLan(pin: String) {
        binding.btnResolvePin.isEnabled = false
        binding.tvTargetInfo.text = "Đang tìm TV có mã $pin trong mạng LAN (mDNS)..."
        binding.tvTargetInfo.setTextColor(ContextCompat.getColor(this, R.color.sender_status_warn))

        lifecycleScope.launch {
            val found = nsdDiscoveryHelper.findTvByPin(pin, timeoutMs = 6_000L)
            binding.btnResolvePin.isEnabled = true

            if (found != null) {
                resolvedHostIp = found.hostIp
                resolvedPort = found.port
                resolvedPin = found.pin
                saveLastTvPairing(found.hostIp, found.port, found.pin)
                binding.tvTargetInfo.text = "Đã tìm thấy TV: ${found.hostIp}:${found.port} (PIN ${found.pin})"
                binding.tvTargetInfo.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.sender_status_ok))
            } else {
                resolvedHostIp = ""
                binding.tvTargetInfo.text =
                    "Không tìm thấy TV có mã $pin qua LAN. Hãy kiểm tra cùng Wi-Fi hoặc quét mã QR."
                binding.tvTargetInfo.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.sender_status_warn))
            }
        }
    }

    private fun setupConfigurationSwitches() {
        binding.toggleNetworkMode.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            selectedNetworkMode = if (checkedId == R.id.btnModeInternet) {
                NetworkMode.INTERNET
            } else {
                NetworkMode.LAN
            }

            if (selectedNetworkMode == NetworkMode.INTERNET) {
                binding.tvNetworkModeDesc.setText(R.string.mode_internet_desc)
                binding.tilRelayUrl.visibility = View.VISIBLE
            } else {
                binding.tvNetworkModeDesc.setText(R.string.mode_lan_desc)
                binding.tilRelayUrl.visibility = View.GONE
            }
        }

        // Video defaults ON; Audio defaults OFF
        binding.switchAudio.setOnCheckedChangeListener { _, isChecked ->
            if (!isChecked) return@setOnCheckedChangeListener
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                binding.switchAudio.isChecked = false
                Toast.makeText(
                    this,
                    "Thu âm thanh nội bộ yêu cầu Android 10 trở lên",
                    Toast.LENGTH_LONG
                ).show()
                return@setOnCheckedChangeListener
            }

            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }

        // Smart Accessibility permission flow: ONLY available in the 'remote' edition
        if (!BuildConfig.REMOTE_CONTROL_SUPPORTED) {
            binding.rowRemoteControl.visibility = View.GONE
            binding.switchRemoteControl.isChecked = false
        } else {
            binding.switchRemoteControl.setOnCheckedChangeListener { _, isChecked ->
                if (!isChecked) return@setOnCheckedChangeListener
                if (!SiConnectAccessibilityService.isServiceEnabled(this)) {
                    binding.switchRemoteControl.isChecked = false
                    showAccessibilityPermissionDialog()
                }
            }
        }
    }

    private fun showAccessibilityPermissionDialog() {
        AlertDialog.Builder(this)
            .setTitle(R.string.accessibility_dialog_title)
            .setMessage(R.string.accessibility_dialog_message)
            .setPositiveButton(R.string.accessibility_dialog_open) { _, _ ->
                awaitingAccessibilityEnable = true
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun setupPrimaryActionButton() {
        binding.btnCastAction.setOnClickListener {
            if (CastStateHolder.isActive) {
                startService(ScreenCastService.createStopIntent(this))
            } else {
                prepareAndStartCast()
            }
        }
    }

    private fun prepareAndStartCast() {
        val pin = binding.etPin.text?.toString()?.trim().orEmpty()
        if (pin.length != 6 || !pin.all { it.isDigit() }) {
            Toast.makeText(this, "Vui lòng quét mã QR hoặc nhập mã 6 số trên TV", Toast.LENGTH_SHORT).show()
            return
        }

        val videoOn = binding.switchVideo.isChecked
        val audioOn = binding.switchAudio.isChecked
        if (!videoOn && !audioOn) {
            Toast.makeText(this, "Cần bật ít nhất Truyền Hình ảnh hoặc Truyền Âm thanh", Toast.LENGTH_SHORT).show()
            return
        }

        val remoteOn = BuildConfig.REMOTE_CONTROL_SUPPORTED &&
            binding.switchRemoteControl.isChecked &&
            SiConnectAccessibilityService.isServiceEnabled(this)

        val relayUrl = binding.etRelayUrl.text?.toString()?.trim()
            .orEmpty()
            .ifEmpty { SiConnectConfig.DEFAULT_RELAY_URL }

        if (selectedNetworkMode == NetworkMode.LAN && resolvedHostIp.isBlank()) {
            // Auto-resolve PIN over mDNS before prompting MediaProjection
            binding.btnCastAction.isEnabled = false
            binding.tvCastStatus.text = "Đang tự động phân giải mã $pin qua LAN..."
            lifecycleScope.launch {
                val found = nsdDiscoveryHelper.findTvByPin(pin, timeoutMs = 5_000L)
                binding.btnCastAction.isEnabled = true
                if (found != null) {
                    resolvedHostIp = found.hostIp
                    resolvedPort = found.port
                    resolvedPin = found.pin
                    binding.tvTargetInfo.text = "Đã tìm thấy TV: ${found.hostIp}:${found.port} (PIN ${found.pin})"
                    binding.tvTargetInfo.setTextColor(
                        ContextCompat.getColor(this@MainActivity, R.color.sender_status_ok)
                    )
                    beginCastFlow(
                        CastConfig(
                            hostIp = found.hostIp,
                            port = found.port,
                            pin = pin,
                            networkMode = NetworkMode.LAN,
                            relayUrl = relayUrl,
                            videoEnabled = videoOn,
                            audioEnabled = audioOn,
                            remoteControlEnabled = remoteOn
                        )
                    )
                } else {
                    binding.tvCastStatus.text = "Không tìm thấy TV trên LAN — hãy quét mã QR trên TV"
                }
            }
            return
        }

        beginCastFlow(
            CastConfig(
                hostIp = resolvedHostIp,
                port = resolvedPort,
                pin = pin,
                networkMode = selectedNetworkMode,
                relayUrl = relayUrl,
                videoEnabled = videoOn,
                audioEnabled = audioOn,
                remoteControlEnabled = remoteOn
            )
        )
    }

    private fun beginCastFlow(config: CastConfig) {
        pendingCastConfig = config
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            launchMediaProjectionPrompt()
        }
    }

    private fun launchMediaProjectionPrompt() {
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjectionLauncher.launch(manager.createScreenCaptureIntent())
    }

    private fun observeCastState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                CastStateHolder.state.collect { state ->
                    when (state) {
                        is CastState.Idle -> {
                            binding.tvCastStatus.text = "Sẵn sàng trình chiếu"
                            binding.tvCastStatus.setTextColor(
                                ContextCompat.getColor(this@MainActivity, R.color.sender_text_secondary)
                            )
                            setCastingUiState(active = false)
                        }
                        is CastState.Connecting -> {
                            binding.tvCastStatus.text = state.detail
                            binding.tvCastStatus.setTextColor(
                                ContextCompat.getColor(this@MainActivity, R.color.sender_status_warn)
                            )
                            setCastingUiState(active = true)
                        }
                        is CastState.Streaming -> {
                            val modeLabel = if (state.mode == NetworkMode.LAN) {
                                "LAN 8Mbps • 60FPS"
                            } else {
                                "Internet 3.5Mbps • 30FPS"
                            }
                            binding.tvCastStatus.text = "Đang trình chiếu sang ${state.receiverName} ($modeLabel)"
                            binding.tvCastStatus.setTextColor(
                                ContextCompat.getColor(this@MainActivity, R.color.sender_status_ok)
                            )
                            setCastingUiState(active = true)
                        }
                        is CastState.Reconnecting -> {
                            binding.tvCastStatus.text =
                                "Mất mạng tạm thời — Đang kết nối lại (${state.attempt}/${state.maxAttempts})..."
                            binding.tvCastStatus.setTextColor(
                                ContextCompat.getColor(this@MainActivity, R.color.sender_status_warn)
                            )
                            setCastingUiState(active = true)
                        }
                        is CastState.Error -> {
                            binding.tvCastStatus.text = state.message
                            binding.tvCastStatus.setTextColor(
                                ContextCompat.getColor(this@MainActivity, R.color.sender_danger_btn)
                            )
                            setCastingUiState(active = false)
                        }
                    }
                }
            }
        }
    }

    private fun setCastingUiState(active: Boolean) {
        if (active) {
            binding.btnCastAction.setText(R.string.btn_stop_cast)
            binding.btnCastAction.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.sender_danger_btn))
        } else {
            binding.btnCastAction.setText(R.string.btn_start_cast)
            binding.btnCastAction.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.sender_primary_btn))
        }

        val editable = !active
        binding.btnScanQr.isEnabled = editable
        binding.etPin.isEnabled = editable
        binding.btnResolvePin.isEnabled = editable
        binding.btnModeLan.isEnabled = editable
        binding.btnModeInternet.isEnabled = editable
        binding.etRelayUrl.isEnabled = editable
        binding.switchVideo.isEnabled = editable
        binding.switchAudio.isEnabled = editable
        binding.switchRemoteControl.isEnabled = editable
    }

    // ==================== REMOTE TV (WI-FI ATV v2 + BLUETOOTH HID) ====================

    private fun initRemoteControllers() {
        val siWifiListener = object : SiConnectWifiRemoteClient.StateListener {
            override fun onWifiRemoteStateChanged(
                connected: Boolean,
                tvName: String?,
                accessibilityEnabled: Boolean,
                mirroringActive: Boolean,
                statusText: String
            ) {
                runOnUiThread {
                    if (remoteTransport == RemoteTransport.SICONNECT_WIFI) {
                        updateRemoteStatus(connected, statusText)
                        if (connected) {
                            setRemoteDrawerExpanded(false)
                        }
                    }
                    binding.btnConnectSiWifi.text = if (connected) "Ngắt Wi-Fi TV" else "Kết nối Wi-Fi TV"
                    if (connected && openTvMirrorAfterConnect) {
                        openTvMirrorAfterConnect = false
                        startActivity(Intent(this@MainActivity, TvMirrorViewerActivity::class.java))
                    } else if (!connected) {
                        openTvMirrorAfterConnect = false
                    }
                }
            }
        }
        wifiRemoteStateListener = siWifiListener
        SiConnectWifiRemoteClient.addStateListener(siWifiListener)
        SiConnectWifiRemoteClient.bluetoothKeyFallback = { keyName ->
            sendKeyViaBluetoothIfConnected(keyName)
        }
        SiConnectWifiRemoteClient.bluetoothTextFallback = { text ->
            sendTextViaBluetoothIfConnected(text)
        }

        atvRemoteClient = AndroidTvRemoteClient(this, object : AndroidTvRemoteClient.Listener {
            override fun onStatusChanged(connected: Boolean, message: String) {
                runOnUiThread {
                    if (remoteTransport == RemoteTransport.ATV_WIFI) {
                        updateRemoteStatus(connected, message)
                        if (connected) setRemoteDrawerExpanded(false)
                    }
                    binding.btnConnectAtv.setText(
                        if (connected) R.string.btn_disconnect_remote else R.string.btn_connect_remote
                    )
                }
            }

            override fun onPairingCodeRequested(tvHost: String, pinLength: Int) {
                runOnUiThread { showAtvPairingPinDialog(tvHost, pinLength) }
            }

            override fun onPairingCompleted(tvHost: String) {
                runOnUiThread {
                    Toast.makeText(
                        this@MainActivity,
                        "Ghép đôi TV thành công! Đang kết nối Remote...",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }

            override fun onError(message: String) {
                runOnUiThread {
                    if (remoteTransport == RemoteTransport.ATV_WIFI) {
                        updateRemoteStatus(false, message, isError = true)
                    }
                    Toast.makeText(this@MainActivity, message, Toast.LENGTH_LONG).show()
                }
            }
        })

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            btHidController = BluetoothHidRemoteController(
                this,
                object : BluetoothHidRemoteController.Listener {
                    override fun onBluetoothStateChanged(
                        connected: Boolean,
                        deviceName: String?,
                        statusText: String
                    ) {
                        runOnUiThread {
                            if (remoteTransport == RemoteTransport.BLUETOOTH) {
                                updateRemoteStatus(connected, statusText)
                                if (connected) setRemoteDrawerExpanded(false)
                            }
                        }
                    }
                }
            )
        }
    }

    private fun setupMainTabs() {
        binding.toggleMainTab.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val showRemote = checkedId == R.id.btnTabRemote
            binding.tvSenderSubtitle.visibility = if (showRemote) View.GONE else View.VISIBLE
            binding.castSection.visibility = if (showRemote) View.GONE else View.VISIBLE
            binding.remoteSection.visibility = if (showRemote) View.VISIBLE else View.GONE

            if (showRemote) {
                if (binding.etRemoteTvIp.text.isNullOrBlank() && resolvedHostIp.isNotBlank()) {
                    binding.etRemoteTvIp.setText(resolvedHostIp)
                }
                binding.remoteStage.post { applySavedRemotePosition(animate = false) }
                if (remoteTransport == RemoteTransport.SICONNECT_WIFI && !SiConnectWifiRemoteClient.isConnected()) {
                    connectSiConnectWifi(openMirrorAfter = false, silentIfNotFound = true)
                }
            }
        }
    }

    private fun setRemoteDrawerExpanded(expanded: Boolean) {
        binding.remoteConnectDrawer.visibility = if (expanded) View.VISIBLE else View.GONE
        binding.btnToggleRemoteConnect.text = if (expanded) "Thu gọn ▴" else "Đổi TV ▾"
    }

    private fun updateRemoteControlSurfaceVisibility() {
        val isSiWifi = remoteTransport == RemoteTransport.SICONNECT_WIFI
        val isBt = remoteTransport == RemoteTransport.BLUETOOTH
        val isAtv = remoteTransport == RemoteTransport.ATV_WIFI

        binding.panelSiWifiRemote.visibility = if (isSiWifi) View.VISIBLE else View.GONE
        binding.panelBtRemote.visibility = if (isBt) View.VISIBLE else View.GONE
        binding.panelWifiRemote.visibility = if (isAtv) View.VISIBLE else View.GONE

        binding.panelTouchpad.visibility = if (isBt) View.VISIBLE else View.GONE
        binding.rowSiWifiControls.visibility = if (isSiWifi) View.VISIBLE else View.GONE

        val showSwipePad = isSiWifi && useSwipePadInWifi
        binding.wifiSwipePad.visibility = if (showSwipePad) View.VISIBLE else View.GONE
        binding.dpadCircleContainer.visibility = if (showSwipePad) View.GONE else View.VISIBLE
        binding.btnToggleSwipeMode.text = if (useSwipePadInWifi) "Đổi sang D-Pad" else "Đổi Bàn vuốt"
    }

    private fun connectSiConnectWifi(openMirrorAfter: Boolean = false, silentIfNotFound: Boolean = false) {
        openTvMirrorAfterConnect = openMirrorAfter
        if (SiConnectWifiRemoteClient.isConnected()) {
            if (openMirrorAfter) {
                openTvMirrorAfterConnect = false
                startActivity(Intent(this, TvMirrorViewerActivity::class.java))
            }
            return
        }

        binding.btnConnectSiWifi.isEnabled = false
        updateRemoteStatus(false, "Đang tìm SiConnect TV trong mạng Wi-Fi...")

        val uiIp = binding.etRemoteTvIp.text?.toString()?.trim().orEmpty()
        val uiPin = binding.etPin.text?.toString()?.trim().orEmpty()
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val cachedIp = resolvedHostIp.ifBlank { uiIp }.ifBlank { prefs.getString(KEY_LAST_TV_IP, "").orEmpty() }
        val cachedPin = resolvedPin.ifBlank { uiPin }.ifBlank { prefs.getString(KEY_LAST_TV_PIN, "").orEmpty() }
        val cachedPort = if (resolvedPort in 1..65535) resolvedPort else prefs.getInt(KEY_LAST_TV_PORT, SiConnectConfig.DEFAULT_TCP_PORT)

        lifecycleScope.launch {
            // Prefer live mDNS discovery so current IP & PIN are always fresh
            val discovered = try {
                nsdDiscoveryHelper.findAnyTv(timeoutMs = 2_200L)
            } catch (_: Exception) {
                null
            }
            binding.btnConnectSiWifi.isEnabled = true

            val targetIp: String
            val targetPort: Int
            val targetPin: String
            if (discovered != null) {
                targetIp = discovered.hostIp
                targetPort = discovered.port
                targetPin = discovered.pin
                resolvedHostIp = targetIp
                resolvedPort = targetPort
                resolvedPin = targetPin
                saveLastTvPairing(targetIp, targetPort, targetPin)
            } else if (cachedIp.isNotBlank() && cachedPin.length == 6) {
                targetIp = cachedIp
                targetPort = cachedPort
                targetPin = cachedPin
            } else {
                openTvMirrorAfterConnect = false
                if (!silentIfNotFound) {
                    updateRemoteStatus(
                        false,
                        "Không tìm thấy SiConnect TV trong Wi-Fi — hãy mở app SiConnect TV trên TV Box",
                        isError = true
                    )
                } else {
                    updateRemoteStatus(
                        false,
                        "Mở app SiConnect TV trên TV Box rồi bấm Kết nối Wi-Fi TV"
                    )
                }
                return@launch
            }

            SiConnectWifiRemoteClient.connect(targetIp, targetPort, targetPin)
        }
    }

    @SuppressLint("MissingPermission")
    private fun setupRemoteTvSection() {
        updateRemoteControlSurfaceVisibility()

        binding.btnToggleRemoteConnect.setOnClickListener {
            val isExpanded = binding.remoteConnectDrawer.visibility == View.VISIBLE
            setRemoteDrawerExpanded(!isExpanded)
        }

        binding.btnConnectSiWifi.setOnClickListener {
            if (SiConnectWifiRemoteClient.isConnected()) {
                SiConnectWifiRemoteClient.disconnect()
            } else {
                connectSiConnectWifi(openMirrorAfter = false)
            }
        }

        binding.btnOpenTvMirror.setOnClickListener {
            connectSiConnectWifi(openMirrorAfter = true)
        }

        binding.btnCapsuleTvMirror.setOnClickListener {
            connectSiConnectWifi(openMirrorAfter = true)
        }

        binding.btnToggleSwipeMode.setOnClickListener {
            useSwipePadInWifi = !useSwipePadInWifi
            updateRemoteControlSurfaceVisibility()
        }

        binding.wifiSwipePad.listener = object : WifiSwipePadView.Listener {
            override fun onSwipeDirection(directionKey: String) {
                if (!SiConnectWifiRemoteClient.isConnected()) {
                    connectSiConnectWifi(openMirrorAfter = false)
                    return
                }
                SiConnectWifiRemoteClient.sendKey(directionKey)
            }

            override fun onTapOk() {
                if (!SiConnectWifiRemoteClient.isConnected()) {
                    connectSiConnectWifi(openMirrorAfter = false)
                    return
                }
                SiConnectWifiRemoteClient.sendKey("OK")
            }

            override fun onLongPressMenu() {
                if (SiConnectWifiRemoteClient.isConnected()) {
                    SiConnectWifiRemoteClient.sendKey("MENU")
                }
            }
        }

        binding.toggleRemoteTransport.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            remoteTransport = when (checkedId) {
                R.id.btnRemoteBluetooth -> RemoteTransport.BLUETOOTH
                R.id.btnRemoteWifi -> RemoteTransport.ATV_WIFI
                else -> RemoteTransport.SICONNECT_WIFI
            }
            updateRemoteControlSurfaceVisibility()

            when (remoteTransport) {
                RemoteTransport.SICONNECT_WIFI -> {
                    val connected = SiConnectWifiRemoteClient.isConnected()
                    updateRemoteStatus(connected, SiConnectWifiRemoteClient.lastStatusText)
                    if (!connected) {
                        connectSiConnectWifi(openMirrorAfter = false, silentIfNotFound = true)
                    }
                }
                RemoteTransport.BLUETOOTH -> {
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
                        updateRemoteStatus(
                            false,
                            "Chế độ Bluetooth HID yêu cầu điện thoại Android 9 trở lên",
                            isError = true
                        )
                    } else {
                        ensureBluetoothPermissions {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                                btHidController?.startProfile()
                            }
                        }
                    }
                }
                RemoteTransport.ATV_WIFI -> {
                    val connected = atvRemoteClient.isConnected()
                    updateRemoteStatus(
                        connected,
                        if (connected) "Đã kết nối Android TV Remote Wi-Fi" else getString(R.string.remote_status_idle)
                    )
                }
            }
        }

        // --- Wi-Fi Android TV Remote v2 actions ---
        binding.btnDiscoverAtv.setOnClickListener {
            binding.btnDiscoverAtv.isEnabled = false
            updateRemoteStatus(false, "Đang quét tìm Android TV trong mạng Wi-Fi...")
            lifecycleScope.launch {
                val devices = atvDiscoveryHelper.discoverDevices()
                binding.btnDiscoverAtv.isEnabled = true
                if (devices.isEmpty()) {
                    updateRemoteStatus(
                        false,
                        "Không tìm thấy Android TV qua mDNS — hãy nhập IP TV Box thủ công hoặc quét QR bên tab Trình chiếu"
                    )
                } else if (devices.size == 1) {
                    val tv = devices.first()
                    binding.etRemoteTvIp.setText(tv.hostIp)
                    saveLastRemoteIp(tv.hostIp)
                    updateRemoteStatus(false, "Tìm thấy TV: ${tv.name} (${tv.hostIp}) — Bấm Ghép đôi TV hoặc Kết nối")
                } else {
                    val labels = devices.map { "${it.name} (${it.hostIp})" }.toTypedArray()
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("Chọn Android TV")
                        .setItems(labels) { _, which ->
                            val tv = devices[which]
                            binding.etRemoteTvIp.setText(tv.hostIp)
                            saveLastRemoteIp(tv.hostIp)
                            updateRemoteStatus(false, "Đã chọn ${tv.name} (${tv.hostIp}) — Bấm Ghép đôi TV hoặc Kết nối")
                        }
                        .show()
                }
            }
        }

        binding.btnPairAtv.setOnClickListener {
            val ip = binding.etRemoteTvIp.text?.toString()?.trim().orEmpty()
            if (ip.isBlank()) {
                Toast.makeText(this, "Vui lòng nhập IP TV Box hoặc bấm Tìm TV", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            saveLastRemoteIp(ip)
            atvRemoteClient.startPairing(ip)
        }

        binding.btnConnectAtv.setOnClickListener {
            if (atvRemoteClient.isConnected()) {
                atvRemoteClient.disconnect()
                return@setOnClickListener
            }
            val ip = binding.etRemoteTvIp.text?.toString()?.trim().orEmpty()
            if (ip.isBlank()) {
                Toast.makeText(this, "Vui lòng nhập IP TV Box hoặc bấm Tìm TV", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            saveLastRemoteIp(ip)
            atvRemoteClient.connectRemote(ip)
        }

        // --- Bluetooth HID actions ---
        binding.btnBtSelectDevice.setOnClickListener {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
                Toast.makeText(this, "Bluetooth HID yêu cầu Android 9+", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            ensureBluetoothPermissions {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return@ensureBluetoothPermissions
                val ctrl = btHidController ?: return@ensureBluetoothPermissions
                if (!ctrl.isBluetoothEnabled()) {
                    startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                    return@ensureBluetoothPermissions
                }
                ctrl.startProfile()
                showBondedBluetoothDevicesDialog()
            }
        }

        binding.btnBtDiscoverable.setOnClickListener {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
                Toast.makeText(this, "Bluetooth HID yêu cầu Android 9+", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            ensureBluetoothPermissions {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return@ensureBluetoothPermissions
                btHidController?.startProfile()
                val intent = Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE).apply {
                    putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 180)
                }
                startActivity(intent)
                Toast.makeText(
                    this,
                    "Trên TV Box: vào Cài đặt → Bluetooth → Ghép đôi với điện thoại này",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        // --- Bluetooth Touchpad Mouse ---
        binding.touchpadView.listener = object : TouchpadView.Listener {
            override fun onMove(dx: Int, dy: Int) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    btHidController?.sendMouseMove(dx, dy)
                }
            }

            override fun onScroll(wheelDelta: Int) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    btHidController?.sendMouseMove(0, 0, wheel = wheelDelta)
                }
            }

            override fun onLeftClick() {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    btHidController?.sendMouseClick(rightButton = false)
                }
            }

            override fun onRightClick() {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    btHidController?.sendMouseClick(rightButton = true)
                }
            }
        }

        binding.btnMouseLeft.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                btHidController?.sendMouseClick(rightButton = false)
            }
        }

        binding.btnMouseRight.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                btHidController?.sendMouseClick(rightButton = true)
            }
        }

        // --- Universal D-Pad, Media & Navigation Keys (works in BOTH Wi-Fi & Bluetooth modes!) ---
        binding.btnDpadUp.setOnClickListener { sendRemoteNavKey(RemoteAction.UP) }
        binding.btnDpadDown.setOnClickListener { sendRemoteNavKey(RemoteAction.DOWN) }
        binding.btnDpadLeft.setOnClickListener { sendRemoteNavKey(RemoteAction.LEFT) }
        binding.btnDpadRight.setOnClickListener { sendRemoteNavKey(RemoteAction.RIGHT) }
        binding.btnDpadOk.setOnClickListener { sendRemoteNavKey(RemoteAction.OK) }
        binding.btnKeyBack.setOnClickListener { sendRemoteNavKey(RemoteAction.BACK) }
        binding.btnKeyHome.setOnClickListener { sendRemoteNavKey(RemoteAction.HOME) }
        binding.btnKeyMenu.setOnClickListener { sendRemoteNavKey(RemoteAction.MENU) }
        binding.btnKeyPlayPause.setOnClickListener { sendRemoteNavKey(RemoteAction.PLAY_PAUSE) }
        binding.btnKeyPower.setOnClickListener { sendRemoteNavKey(RemoteAction.POWER) }
        binding.btnKeyMute.setOnClickListener { sendRemoteNavKey(RemoteAction.MUTE) }
        binding.btnKeyVolUp.setOnClickListener { sendRemoteNavKey(RemoteAction.VOL_UP) }
        binding.btnKeyVolDown.setOnClickListener { sendRemoteNavKey(RemoteAction.VOL_DOWN) }
        binding.btnOpenKeyboard.setOnClickListener { showRemoteKeyboardDialog() }
        binding.btnVoiceCommand.setOnClickListener { launchVoiceCommandRecognition() }
        binding.btnVoiceCommand.setOnLongClickListener {
            triggerDirectTvVoiceAssist()
            true
        }

        // Real physical TV remote feel: crisp micro-vibration + press-down spring animation on every button
        val lightRemoteButtons = listOf(
            binding.btnDpadUp, binding.btnDpadDown, binding.btnDpadLeft, binding.btnDpadRight,
            binding.btnKeyBack, binding.btnKeyHome, binding.btnKeyMenu, binding.btnKeyPlayPause,
            binding.btnKeyMute, binding.btnKeyVolUp, binding.btnKeyVolDown,
            binding.btnOpenKeyboard, binding.btnMouseLeft, binding.btnMouseRight,
            binding.btnToggleSwipeMode, binding.btnCapsuleTvMirror
        )
        lightRemoteButtons.forEach { RemoteHaptics.attachPhysicalButtonFeel(it, strong = false) }
        RemoteHaptics.attachPhysicalButtonFeel(binding.btnDpadOk, strong = true)
        RemoteHaptics.attachPhysicalButtonFeel(binding.btnKeyPower, strong = true)
        RemoteHaptics.attachPhysicalButtonFeel(binding.btnVoiceCommand, strong = true)

        setupDraggableRemoteCapsule()
    }

    private fun sendKeyViaBluetoothIfConnected(keyName: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false
        val ctrl = btHidController ?: return false
        if (!ctrl.isConnected()) return false
        when (keyName.uppercase()) {
            "UP" -> ctrl.sendKeyboardKey(BluetoothHidRemoteController.KEY_UP)
            "DOWN" -> ctrl.sendKeyboardKey(BluetoothHidRemoteController.KEY_DOWN)
            "LEFT" -> ctrl.sendKeyboardKey(BluetoothHidRemoteController.KEY_LEFT)
            "RIGHT" -> ctrl.sendKeyboardKey(BluetoothHidRemoteController.KEY_RIGHT)
            "OK", "ENTER" -> ctrl.sendKeyboardKey(BluetoothHidRemoteController.KEY_ENTER)
            "BACK" -> ctrl.sendConsumerKey(BluetoothHidRemoteController.CONSUMER_BACK)
            "HOME" -> ctrl.sendConsumerKey(BluetoothHidRemoteController.CONSUMER_HOME)
            "MENU" -> ctrl.sendConsumerKey(BluetoothHidRemoteController.CONSUMER_MENU)
            "PLAY_PAUSE" -> ctrl.sendConsumerKey(BluetoothHidRemoteController.CONSUMER_PLAY_PAUSE)
            "POWER" -> ctrl.sendConsumerKey(BluetoothHidRemoteController.CONSUMER_POWER)
            "MUTE" -> ctrl.sendConsumerKey(BluetoothHidRemoteController.CONSUMER_MUTE)
            "VOL_UP" -> ctrl.sendConsumerKey(BluetoothHidRemoteController.CONSUMER_VOL_UP)
            "VOL_DOWN" -> ctrl.sendConsumerKey(BluetoothHidRemoteController.CONSUMER_VOL_DOWN)
            "BACKSPACE" -> ctrl.sendKeyboardKey(BluetoothHidRemoteController.KEY_BACKSPACE)
            else -> return false
        }
        return true
    }

    private fun sendTextViaBluetoothIfConnected(text: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false
        val ctrl = btHidController ?: return false
        if (!ctrl.isConnected()) return false
        ctrl.sendAsciiText(VoiceCommandProcessor.toAsciiSearchText(text), pressEnterAfter = true)
        return true
    }

    private fun launchVoiceCommandRecognition() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "vi-VN")
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Nói: Mở YouTube, Mở TV360, Tìm phim, Kênh 5, Tăng âm lượng...")
        }
        try {
            voiceRecognitionLauncher.launch(intent)
        } catch (_: Exception) {
            Toast.makeText(
                this,
                "Điện thoại chưa bật Google Speech Recognition — nhấn giữ nút Giọng nói để bật Mic của TV",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun triggerDirectTvVoiceAssist() {
        when (remoteTransport) {
            RemoteTransport.BLUETOOTH -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    val ctrl = btHidController
                    if (ctrl == null || !ctrl.isConnected()) {
                        Toast.makeText(this, "Chưa kết nối Bluetooth tới TV Box", Toast.LENGTH_SHORT).show()
                        return
                    }
                    ctrl.sendConsumerKey(BluetoothHidRemoteController.CONSUMER_VOICE_COMMAND)
                    Toast.makeText(this, "Đã bật Mic của TV Box — hãy nói vào remote/mic TV", Toast.LENGTH_SHORT).show()
                }
            }
            RemoteTransport.ATV_WIFI -> {
                if (!atvRemoteClient.isConnected()) {
                    Toast.makeText(this, "Chưa kết nối Wi-Fi Android TV Remote", Toast.LENGTH_SHORT).show()
                    return
                }
                atvRemoteClient.sendKey(AndroidTvRemoteClient.KEYCODE_VOICE_ASSIST)
                Toast.makeText(this, "Đã bật Mic của TV Box — hãy nói vào remote/mic TV", Toast.LENGTH_SHORT).show()
            }
            RemoteTransport.SICONNECT_WIFI -> {
                launchVoiceCommandRecognition()
            }
        }
    }

    private fun isRemoteConnected(): Boolean {
        return when (remoteTransport) {
            RemoteTransport.SICONNECT_WIFI -> SiConnectWifiRemoteClient.isConnected()
            RemoteTransport.BLUETOOTH -> Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && btHidController?.isConnected() == true
            RemoteTransport.ATV_WIFI -> atvRemoteClient.isConnected()
        }
    }

    private fun handleSpokenVoiceCommand(spoken: String) {
        when (val cmd = VoiceCommandProcessor.parse(spoken)) {
            is ParsedVoiceCommand.NavKey -> {
                if (!isRemoteConnected()) {
                    Toast.makeText(this, "Hãy kết nối Wi-Fi TV hoặc Bluetooth với TV Box để điều khiển phím", Toast.LENGTH_SHORT).show()
                    return
                }
                val action = when (cmd.key) {
                    ParsedVoiceCommand.KeyType.HOME -> RemoteAction.HOME
                    ParsedVoiceCommand.KeyType.BACK -> RemoteAction.BACK
                    ParsedVoiceCommand.KeyType.POWER -> RemoteAction.POWER
                    ParsedVoiceCommand.KeyType.MUTE -> RemoteAction.MUTE
                    ParsedVoiceCommand.KeyType.VOL_UP -> RemoteAction.VOL_UP
                    ParsedVoiceCommand.KeyType.VOL_DOWN -> RemoteAction.VOL_DOWN
                    ParsedVoiceCommand.KeyType.PLAY_PAUSE -> RemoteAction.PLAY_PAUSE
                    ParsedVoiceCommand.KeyType.MENU -> RemoteAction.MENU
                }
                Toast.makeText(this, "Giọng nói: \"$spoken\"", Toast.LENGTH_SHORT).show()
                repeat(cmd.repeat) { sendRemoteNavKey(action) }
            }
            is ParsedVoiceCommand.SwitchTvChannel -> {
                if (!isRemoteConnected()) {
                    Toast.makeText(this, "Hãy kết nối Wi-Fi TV hoặc Bluetooth với TV Box để chuyển kênh", Toast.LENGTH_SHORT).show()
                    return
                }
                Toast.makeText(this, "Trong app TV: ${cmd.displayLabel}", Toast.LENGTH_SHORT).show()
                when (remoteTransport) {
                    RemoteTransport.SICONNECT_WIFI -> {
                        SiConnectWifiRemoteClient.sendText((cmd.channelDigits ?: cmd.channelName) + "\n")
                    }
                    RemoteTransport.BLUETOOTH -> {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            if (cmd.channelDigits != null) {
                                btHidController?.sendChannelDigits(cmd.channelDigits)
                            } else {
                                btHidController?.sendAsciiText(cmd.channelName, pressEnterAfter = true)
                            }
                        }
                    }
                    RemoteTransport.ATV_WIFI -> {
                        atvRemoteClient.sendText(cmd.channelDigits ?: cmd.channelName)
                        atvRemoteClient.sendKey(AndroidTvRemoteClient.KEYCODE_ENTER)
                    }
                }
            }
            is ParsedVoiceCommand.LaunchApp -> {
                if (remoteTransport == RemoteTransport.ATV_WIFI && !cmd.appLinkUrl.isNullOrBlank() && atvRemoteClient.isConnected()) {
                    Toast.makeText(this, cmd.displayLabel, Toast.LENGTH_SHORT).show()
                    atvRemoteClient.launchAppLink(cmd.appLinkUrl)
                    return
                }
                val action = if (cmd.appKeyword == "youtube") {
                    ControlMessage.ACTION_OPEN_YOUTUBE
                } else {
                    ControlMessage.ACTION_LAUNCH_APP
                }
                val query = if (cmd.appKeyword == "youtube") "" else cmd.appKeyword
                if (SiConnectWifiRemoteClient.sendVoiceLaunch(action, query)) {
                    Toast.makeText(this, "${cmd.displayLabel} trên TV", Toast.LENGTH_SHORT).show()
                    return
                }
                lifecycleScope.launch {
                    val launchedViaLan = trySendQuickLanCommand(action, query)
                    if (launchedViaLan) {
                        Toast.makeText(this@MainActivity, "${cmd.displayLabel} trên TV", Toast.LENGTH_SHORT).show()
                    } else {
                        if (remoteTransport == RemoteTransport.BLUETOOTH && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && btHidController?.isConnected() == true) {
                            btHidController?.sendAsciiText(cmd.appKeyword, pressEnterAfter = true)
                        }
                        Toast.makeText(
                            this@MainActivity,
                            "Không tìm thấy SiConnect TV trong mạng LAN — mở app SiConnect TV trên TV Box để tự động mở ${cmd.displayLabel}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
            is ParsedVoiceCommand.YouTubeSearch -> {
                if (remoteTransport == RemoteTransport.ATV_WIFI && atvRemoteClient.isConnected()) {
                    Toast.makeText(this, "Mở YouTube tìm: \"${cmd.originalQuery}\"", Toast.LENGTH_SHORT).show()
                    atvRemoteClient.launchAppLink(cmd.youtubeUrl)
                    return
                }
                if (SiConnectWifiRemoteClient.sendVoiceLaunch(ControlMessage.ACTION_OPEN_YOUTUBE, cmd.originalQuery)) {
                    Toast.makeText(this, "Đã mở YouTube tìm: \"${cmd.originalQuery}\"", Toast.LENGTH_SHORT).show()
                    return
                }
                lifecycleScope.launch {
                    val launchedViaLan = trySendQuickLanCommand(
                        ControlMessage.ACTION_OPEN_YOUTUBE,
                        cmd.originalQuery
                    )
                    if (launchedViaLan) {
                        Toast.makeText(
                            this@MainActivity,
                            "Đã mở YouTube tìm: \"${cmd.originalQuery}\"",
                            Toast.LENGTH_SHORT
                        ).show()
                    } else {
                        if (remoteTransport == RemoteTransport.BLUETOOTH && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && btHidController?.isConnected() == true) {
                            btHidController?.sendAsciiText(cmd.asciiQuery, pressEnterAfter = true)
                        }
                        Toast.makeText(
                            this@MainActivity,
                            "Đã nhập \"${cmd.originalQuery}\" (mở app SiConnect TV trên TV Box để tự động mở YouTube trực tiếp)",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }
    }

    /**
     * Sends a fast PIN-authenticated control-only command over LAN to SiConnect TV (:receiver)
     * so the TV Box can directly open YouTube search or any installed TV app without leaving Bluetooth mode.
     * Automatically discovers the TV's current IP/PIN via mDNS if the saved PIN is missing or outdated.
     */
    private suspend fun trySendQuickLanCommand(action: String, query: String): Boolean {
        val uiIp = binding.etRemoteTvIp.text?.toString()?.trim().orEmpty()
        val uiPin = binding.etPin.text?.toString()?.trim().orEmpty()
        val cachedIp = resolvedHostIp
        val cachedPin = resolvedPin
        val cachedPort = resolvedPort

        val result = withContext(Dispatchers.IO) {
            val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            val savedIp = cachedIp.ifBlank { uiIp }.ifBlank {
                prefs.getString(KEY_LAST_TV_IP, "").orEmpty()
            }
            val savedPin = cachedPin.ifBlank { uiPin }.ifBlank {
                prefs.getString(KEY_LAST_TV_PIN, "").orEmpty()
            }
            val savedPort = if (cachedPort in 1..65535) {
                cachedPort
            } else {
                prefs.getInt(KEY_LAST_TV_PORT, SiConnectConfig.DEFAULT_TCP_PORT)
            }

            // 1. Fast path: use cached/known TV IP + PIN directly
            if (savedIp.isNotBlank() && savedPin.length == 6) {
                if (sendLanQuickControlPacket(savedIp, savedPort, savedPin, action, query)) {
                    return@withContext Triple(true, null as String?, null as Pair<Int, String>?)
                }
            }

            // 2. Auto-discover SiConnect TV on LAN via mDNS (_lowlatencycast._tcp) to pick up current IP & PIN
            val discovered = try {
                nsdDiscoveryHelper.findAnyTv(timeoutMs = 2_500L)
            } catch (_: Exception) {
                null
            } ?: return@withContext Triple(false, null as String?, null as Pair<Int, String>?)

            val sent = sendLanQuickControlPacket(
                discovered.hostIp,
                discovered.port,
                discovered.pin,
                action,
                query
            )
            Triple(sent, discovered.hostIp, discovered.port to discovered.pin)
        }

        val discoveredIp = result.second
        val discoveredPortPin = result.third
        if (discoveredIp != null && discoveredPortPin != null) {
            resolvedHostIp = discoveredIp
            resolvedPort = discoveredPortPin.first
            resolvedPin = discoveredPortPin.second
            saveLastTvPairing(discoveredIp, discoveredPortPin.first, discoveredPortPin.second)
        }
        return result.first
    }

    private fun sendLanQuickControlPacket(
        ip: String,
        port: Int,
        pin: String,
        action: String,
        query: String
    ): Boolean {
        val sock = Socket()
        return try {
            sock.tcpNoDelay = true
            sock.connect(InetSocketAddress(ip, port), 1_200)
            sock.soTimeout = 1_500
            val writer = PacketWriter(sock.getOutputStream())
            val reader = PacketReader(sock.getInputStream())

            val req = HandshakeRequest(
                pin = pin,
                deviceName = "${Build.MANUFACTURER} ${Build.MODEL}",
                networkMode = NetworkMode.LAN,
                videoEnabled = false,
                audioEnabled = false,
                remoteControlEnabled = false,
                videoWidth = 0,
                videoHeight = 0,
                videoFps = 0,
                audioSampleRate = 0,
                audioChannels = 0
            )
            writer.writePacket(PacketType.HANDSHAKE, NetworkUtils.nowMicros(), req.toBytes())
            val respPkt = reader.readPacketOrNull() ?: return false
            if (respPkt.type != PacketType.HANDSHAKE) return false
            val resp = HandshakeResponse.fromBytes(respPkt.payload)
            if (!resp.accepted) return false

            val cmd = ControlMessage(action = action, reason = query)
            writer.writePacket(PacketType.CONTROL, NetworkUtils.nowMicros(), cmd.toBytes())
            try {
                sock.shutdownOutput()
                reader.readPacketOrNull()
            } catch (_: Exception) {
            }
            true
        } catch (_: Exception) {
            false
        } finally {
            try {
                sock.close()
            } catch (_: Exception) {
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupDraggableRemoteCapsule() {
        var dragStartRawX = 0f
        var startTranslationX = 0f

        binding.remoteDragHandle.setOnTouchListener { v, event ->
            val maxSlide = (binding.remoteStage.width - binding.remoteBody.width).coerceAtLeast(0).toFloat()
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                    dragStartRawX = event.rawX
                    startTranslationX = binding.remoteBody.translationX
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val delta = event.rawX - dragStartRawX
                    val targetX = (startTranslationX + delta).coerceIn(0f, maxSlide)
                    binding.remoteBody.translationX = targetX
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.parent?.requestDisallowInterceptTouchEvent(false)
                    if (maxSlide > 0f) {
                        val ratio = binding.remoteBody.translationX / maxSlide
                        val snappedRatio = when {
                            ratio < 0.25f -> 0f // Dock Left (left-handed thumb)
                            ratio > 0.75f -> 1f // Dock Right (right-handed thumb)
                            else -> ratio // Keep exact comfortable thumb offset
                        }
                        binding.remoteBody.animate()
                            .translationX(snappedRatio * maxSlide)
                            .setDuration(140)
                            .start()
                        saveRemotePositionRatio(snappedRatio)
                    }
                    true
                }
                else -> false
            }
        }

        binding.btnDockLeft.setOnClickListener {
            val current = getSavedRemotePositionRatio()
            val target = if (current > 0.6f) 0.5f else 0f
            saveRemotePositionRatio(target)
            applySavedRemotePosition(animate = true)
        }

        binding.btnDockRight.setOnClickListener {
            val current = getSavedRemotePositionRatio()
            val target = if (current < 0.4f) 0.5f else 1f
            saveRemotePositionRatio(target)
            applySavedRemotePosition(animate = true)
        }
    }

    private fun applySavedRemotePosition(animate: Boolean) {
        val maxSlide = (binding.remoteStage.width - binding.remoteBody.width).coerceAtLeast(0).toFloat()
        val ratio = getSavedRemotePositionRatio().coerceIn(0f, 1f)
        val targetX = ratio * maxSlide
        if (animate) {
            binding.remoteBody.animate().translationX(targetX).setDuration(160).start()
        } else {
            binding.remoteBody.translationX = targetX
        }
    }

    private fun saveRemotePositionRatio(ratio: Float) {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .edit()
            .putFloat(KEY_REMOTE_POS_RATIO, ratio.coerceIn(0f, 1f))
            .apply()
    }

    private fun getSavedRemotePositionRatio(): Float {
        // Default to Right edge (1.0f) for instant right-handed thumb ergonomics
        return getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getFloat(KEY_REMOTE_POS_RATIO, 1f)
    }

    private fun showRemoteKeyboardDialog() {
        val input = EditText(this).apply {
            hint = getString(R.string.hint_remote_text)
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine(true)
        }
        AlertDialog.Builder(this)
            .setTitle("Gõ chữ / Nói nhập vào ô đang mở")
            .setView(input)
            .setPositiveButton("Gửi") { _, _ ->
                sendTextToTv(input.text?.toString().orEmpty())
            }
            .setNeutralButton("Nói nhập chữ") { _, _ ->
                voiceDictationOnly = true
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "vi-VN")
                    putExtra(RecognizerIntent.EXTRA_PROMPT, "Nói nội dung cần nhập vào ô tìm kiếm trên TV...")
                }
                try {
                    voiceRecognitionLauncher.launch(intent)
                } catch (_: Exception) {
                    voiceDictationOnly = false
                    Toast.makeText(this, "Thiết bị không hỗ trợ nhận diện giọng nói", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("⌫ Xóa 1 ký tự") { _, _ ->
                sendRemoteNavKey(RemoteAction.BACKSPACE)
            }
            .show()
    }

    private fun sendRemoteNavKey(action: RemoteAction) {
        when (remoteTransport) {
            RemoteTransport.SICONNECT_WIFI -> {
                if (!SiConnectWifiRemoteClient.isConnected()) {
                    if (sendKeyViaBluetoothIfConnected(action.name)) return
                    connectSiConnectWifi(openMirrorAfter = false)
                    return
                }
                val isVolOrMedia = action == RemoteAction.VOL_UP || action == RemoteAction.VOL_DOWN ||
                    action == RemoteAction.MUTE || action == RemoteAction.PLAY_PAUSE
                if (!SiConnectWifiRemoteClient.accessibilityEnabled && !isVolOrMedia) {
                    if (sendKeyViaBluetoothIfConnected(action.name)) return
                }
                SiConnectWifiRemoteClient.sendKey(action.name)
            }
            RemoteTransport.BLUETOOTH -> {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
                val ctrl = btHidController ?: return
                if (!ctrl.isConnected()) {
                    Toast.makeText(this, "Chưa kết nối Bluetooth tới TV Box", Toast.LENGTH_SHORT).show()
                    return
                }
                when (action) {
                    RemoteAction.UP -> ctrl.sendKeyboardKey(BluetoothHidRemoteController.KEY_UP)
                    RemoteAction.DOWN -> ctrl.sendKeyboardKey(BluetoothHidRemoteController.KEY_DOWN)
                    RemoteAction.LEFT -> ctrl.sendKeyboardKey(BluetoothHidRemoteController.KEY_LEFT)
                    RemoteAction.RIGHT -> ctrl.sendKeyboardKey(BluetoothHidRemoteController.KEY_RIGHT)
                    RemoteAction.OK, RemoteAction.ENTER -> ctrl.sendKeyboardKey(BluetoothHidRemoteController.KEY_ENTER)
                    RemoteAction.BACK -> ctrl.sendConsumerKey(BluetoothHidRemoteController.CONSUMER_BACK)
                    RemoteAction.HOME -> ctrl.sendConsumerKey(BluetoothHidRemoteController.CONSUMER_HOME)
                    RemoteAction.MENU -> ctrl.sendConsumerKey(BluetoothHidRemoteController.CONSUMER_MENU)
                    RemoteAction.PLAY_PAUSE -> ctrl.sendConsumerKey(BluetoothHidRemoteController.CONSUMER_PLAY_PAUSE)
                    RemoteAction.POWER -> ctrl.sendConsumerKey(BluetoothHidRemoteController.CONSUMER_POWER)
                    RemoteAction.MUTE -> ctrl.sendConsumerKey(BluetoothHidRemoteController.CONSUMER_MUTE)
                    RemoteAction.VOL_UP -> ctrl.sendConsumerKey(BluetoothHidRemoteController.CONSUMER_VOL_UP)
                    RemoteAction.VOL_DOWN -> ctrl.sendConsumerKey(BluetoothHidRemoteController.CONSUMER_VOL_DOWN)
                    RemoteAction.BACKSPACE -> ctrl.sendKeyboardKey(BluetoothHidRemoteController.KEY_BACKSPACE)
                }
            }
            RemoteTransport.ATV_WIFI -> {
                if (!atvRemoteClient.isConnected()) {
                    Toast.makeText(this, "Chưa kết nối Wi-Fi Android TV Remote", Toast.LENGTH_SHORT).show()
                    return
                }
                val code = when (action) {
                    RemoteAction.UP -> AndroidTvRemoteClient.KEYCODE_DPAD_UP
                    RemoteAction.DOWN -> AndroidTvRemoteClient.KEYCODE_DPAD_DOWN
                    RemoteAction.LEFT -> AndroidTvRemoteClient.KEYCODE_DPAD_LEFT
                    RemoteAction.RIGHT -> AndroidTvRemoteClient.KEYCODE_DPAD_RIGHT
                    RemoteAction.OK -> AndroidTvRemoteClient.KEYCODE_DPAD_CENTER
                    RemoteAction.ENTER -> AndroidTvRemoteClient.KEYCODE_ENTER
                    RemoteAction.BACK -> AndroidTvRemoteClient.KEYCODE_BACK
                    RemoteAction.HOME -> AndroidTvRemoteClient.KEYCODE_HOME
                    RemoteAction.MENU -> AndroidTvRemoteClient.KEYCODE_MENU
                    RemoteAction.PLAY_PAUSE -> AndroidTvRemoteClient.KEYCODE_MEDIA_PLAY_PAUSE
                    RemoteAction.POWER -> AndroidTvRemoteClient.KEYCODE_POWER
                    RemoteAction.MUTE -> AndroidTvRemoteClient.KEYCODE_VOLUME_MUTE
                    RemoteAction.VOL_UP -> AndroidTvRemoteClient.KEYCODE_VOLUME_UP
                    RemoteAction.VOL_DOWN -> AndroidTvRemoteClient.KEYCODE_VOLUME_DOWN
                    RemoteAction.BACKSPACE -> AndroidTvRemoteClient.KEYCODE_DEL
                }
                atvRemoteClient.sendKey(code)
            }
        }
    }

    private fun sendTextToTv(text: String) {
        if (text.isEmpty()) return

        when (remoteTransport) {
            RemoteTransport.SICONNECT_WIFI -> {
                if (!SiConnectWifiRemoteClient.isConnected()) {
                    Toast.makeText(this, "Chưa kết nối Wi-Fi TV — bấm Kết nối Wi-Fi TV trước", Toast.LENGTH_SHORT).show()
                    return
                }
                SiConnectWifiRemoteClient.sendText(text + "\n")
            }
            RemoteTransport.BLUETOOTH -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    val ctrl = btHidController
                    if (ctrl == null || !ctrl.isConnected()) {
                        Toast.makeText(this, "Chưa kết nối Bluetooth tới TV Box", Toast.LENGTH_SHORT).show()
                        return
                    }
                    ctrl.sendAsciiText(VoiceCommandProcessor.toAsciiSearchText(text), pressEnterAfter = true)
                }
            }
            RemoteTransport.ATV_WIFI -> {
                if (!atvRemoteClient.isConnected()) {
                    Toast.makeText(this, "Chưa kết nối Wi-Fi Android TV Remote", Toast.LENGTH_SHORT).show()
                    return
                }
                atvRemoteClient.sendText(text)
            }
        }
    }

    private fun showAtvPairingPinDialog(tvHost: String, pinLength: Int) {
        val sample = if (pinLength == 4) "A3F9" else "A3F912"
        val input = EditText(this).apply {
            hint = "VD: $sample"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
            filters = arrayOf(InputFilter.LengthFilter(pinLength))
            setSingleLine(true)
        }
        AlertDialog.Builder(this)
            .setTitle("Nhập mã ghép đôi trên TV ($tvHost)")
            .setMessage(
                "Nhập đúng $pinLength ký tự (0-9, A-F) đang hiện trên màn hình TV.\n\n" +
                    "Lưu ý: Nếu ROM TV Box (như TV360) không hiện bảng mã PIN trên màn hình, hãy bấm Hủy và chuyển sang chế độ Bluetooth (Chuột) — hoạt động ổn định 100% không cần mã PIN trên TV."
            )
            .setView(input)
            .setPositiveButton("Xác nhận") { _, _ ->
                atvRemoteClient.finishPairing(input.text?.toString().orEmpty())
            }
            .setNegativeButton(R.string.btn_cancel) { _, _ ->
                atvRemoteClient.disconnect()
            }
            .setCancelable(false)
            .show()
    }

    @SuppressLint("MissingPermission")
    private fun showBondedBluetoothDevicesDialog() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        val ctrl = btHidController ?: return
        val devices = ctrl.getBondedDevices()
        if (devices.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("Chưa có thiết bị Bluetooth đã ghép đôi")
                .setMessage("Hãy bấm \"Cho phép TV tìm thấy\", sau đó trên TV Box vào Cài đặt → Bluetooth để ghép đôi với điện thoại này.")
                .setPositiveButton("Mở Cài đặt Bluetooth") { _, _ ->
                    startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                }
                .setNegativeButton(R.string.btn_cancel, null)
                .show()
            return
        }
        val names = devices.map { "${it.name ?: "Thiết bị không tên"} (${it.address})" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Chọn TV Box để kết nối Bluetooth HID")
            .setItems(names) { _, which ->
                ctrl.connectToDevice(devices[which])
            }
            .setNeutralButton("Ngắt kết nối") { _, _ ->
                ctrl.disconnectHost()
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun ensureBluetoothPermissions(onReady: () -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            onReady()
            return
        }
        val needed = arrayOf(
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_ADVERTISE
        ).filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (needed.isEmpty()) {
            onReady()
        } else {
            pendingBtAction = onReady
            bluetoothPermissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun updateRemoteStatus(connected: Boolean, message: String, isError: Boolean = false) {
        binding.tvRemoteStatus.text = message
        val colorRes = when {
            isError -> R.color.sender_danger_btn
            connected -> R.color.sender_status_ok
            else -> R.color.sender_text_secondary
        }
        binding.tvRemoteStatus.setTextColor(ContextCompat.getColor(this, colorRes))
    }

    private fun saveLastRemoteIp(ip: String) {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_TV_IP, ip)
            .apply()
    }

    private fun saveLastTvPairing(ip: String, port: Int, pin: String) {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_TV_IP, ip)
            .putInt(KEY_LAST_TV_PORT, port)
            .putString(KEY_LAST_TV_PIN, pin)
            .apply()
    }

    // ==================== IN-APP OTA SELF-UPDATER ====================

    private fun setupInAppUpdater() {
        binding.btnCheckUpdate.text = "v${BuildConfig.VERSION_NAME} • Cập nhật"
        binding.btnCheckUpdate.setOnClickListener {
            checkForAppUpdate(manual = true)
        }
        checkForAppUpdate(manual = false)
    }

    private fun checkForAppUpdate(manual: Boolean) {
        val variant = if (BuildConfig.REMOTE_CONTROL_SUPPORTED) {
            AppVariant.SENDER_REMOTE
        } else {
            AppVariant.SENDER_STANDARD
        }
        if (manual) {
            binding.btnCheckUpdate.isEnabled = false
            Toast.makeText(this, "Đang kiểm tra bản cập nhật mới...", Toast.LENGTH_SHORT).show()
        }
        lifecycleScope.launch {
            try {
                val update = AppUpdater.checkForUpdate(BuildConfig.VERSION_CODE, variant)
                if (manual) binding.btnCheckUpdate.isEnabled = true
                if (update != null) {
                    showUpdateAvailableDialog(update)
                } else if (manual) {
                    Toast.makeText(
                        this@MainActivity,
                        "Bạn đang dùng phiên bản mới nhất (v${BuildConfig.VERSION_NAME})",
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

    private fun showUpdateAvailableDialog(update: UpdateInfo) {
        AlertDialog.Builder(this)
            .setTitle("Có bản cập nhật mới (v${update.versionName})")
            .setMessage(
                "Phiên bản hiện tại: v${BuildConfig.VERSION_NAME}\n" +
                    "Phiên bản mới: v${update.versionName}\n\n" +
                    "Thay đổi: ${update.changelog}\n\n" +
                    "Bấm \"Cập nhật ngay\" để tự động tải và cài đè giữ nguyên cài đặt."
            )
            .setPositiveButton("Cập nhật ngay") { _, _ ->
                if (!AppUpdater.canInstallPackages(this)) {
                    pendingUpdateToInstall = update
                    AlertDialog.Builder(this)
                        .setTitle("Cấp quyền cài bản cập nhật")
                        .setMessage("Bật \"Cho phép từ nguồn này\" cho SiConnect (chỉ cần bật 1 lần), sau đó quay lại để app tự động tải và cập nhật.")
                        .setPositiveButton("Mở Cài đặt") { _, _ ->
                            AppUpdater.createInstallPermissionIntent(this)?.let { startActivity(it) }
                        }
                        .setNegativeButton(R.string.btn_cancel) { _, _ ->
                            pendingUpdateToInstall = null
                        }
                        .show()
                } else {
                    downloadAndInstallUpdate(update)
                }
            }
            .setNegativeButton("Để sau", null)
            .show()
    }

    private fun downloadAndInstallUpdate(update: UpdateInfo) {
        val statusText = TextView(this).apply {
            text = "Đang tải bản v${update.versionName}... 0%"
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
            .setTitle("Đang cập nhật SiConnect")
            .setView(container)
            .setCancelable(false)
            .create()
        dialog.show()

        val fileName = if (BuildConfig.REMOTE_CONTROL_SUPPORTED) {
            "mobile-sender-remote-${update.versionCode}.apk"
        } else {
            "mobile-sender-${update.versionCode}.apk"
        }

        lifecycleScope.launch {
            try {
                val apkFile = AppUpdater.downloadApk(this@MainActivity, update.apkUrl, fileName) { pct ->
                    runOnUiThread {
                        progressBar.progress = pct
                        statusText.text = "Đang tải bản v${update.versionName}... $pct%"
                    }
                }
                dialog.dismiss()
                AppUpdater.launchApkInstaller(this@MainActivity, apkFile)
            } catch (e: Exception) {
                dialog.dismiss()
                Toast.makeText(
                    this@MainActivity,
                    "Tải bản cập nhật thất bại: ${e.message ?: "lỗi mạng"}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private enum class RemoteTransport {
        SICONNECT_WIFI, BLUETOOTH, ATV_WIFI
    }

    private enum class RemoteAction {
        UP, DOWN, LEFT, RIGHT, OK, ENTER, BACK, HOME, MENU, PLAY_PAUSE, POWER, MUTE, VOL_UP, VOL_DOWN, BACKSPACE
    }

    companion object {
        private const val PREFS_NAME = "siconnect_prefs"
        private const val KEY_LAST_TV_IP = "last_remote_tv_ip"
        private const val KEY_LAST_TV_PORT = "last_remote_tv_port"
        private const val KEY_LAST_TV_PIN = "last_remote_tv_pin"
        private const val KEY_REMOTE_POS_RATIO = "remote_capsule_pos_ratio"
    }
}
