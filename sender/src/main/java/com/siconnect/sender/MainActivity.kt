package com.siconnect.sender

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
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
import com.siconnect.sender.service.ScreenCastService
import com.siconnect.sender.ui.QrScannerActivity
import com.siconnect.shared.NetworkMode
import com.siconnect.shared.SiConnectConfig
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var nsdDiscoveryHelper: NsdDiscoveryHelper

    private var resolvedHostIp: String = ""
    private var resolvedPort: Int = SiConnectConfig.DEFAULT_TCP_PORT
    private var resolvedPin: String = ""
    private var selectedNetworkMode: NetworkMode = NetworkMode.LAN
    private var awaitingAccessibilityEnable = false
    private var pendingCastConfig: CastConfig? = null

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

        nsdDiscoveryHelper = NsdDiscoveryHelper(this)
        binding.etRelayUrl.setText(SiConnectConfig.DEFAULT_RELAY_URL)

        setupConnectionSection()
        setupConfigurationSwitches()
        setupPrimaryActionButton()
        observeCastState()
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
}
