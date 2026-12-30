package com.admirror.app.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.admirror.app.R
import com.admirror.app.databinding.ActivityMainBinding
import com.admirror.app.model.AudioBufferPreset
import com.admirror.app.model.AudioCaptureMode
import com.admirror.app.model.AudioQualityPreset
import com.admirror.app.model.DebugLog
import com.admirror.app.model.MirrorStateHolder
import com.admirror.app.model.MirrorUiState
import com.admirror.app.model.ResolutionPreset
import com.admirror.app.model.SettingsStore
import com.admirror.app.model.ShizukuStatus
import com.admirror.app.model.VideoCodec
import com.admirror.app.model.VideoSettings
import com.admirror.app.server.NetworkUtils
import com.admirror.app.service.MirrorForegroundService
import com.admirror.app.shizuku.ShizukuBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var suppressListeners = false
    private var displayedCodecs: List<VideoCodec> = emptyList()
    private val fpsOptions = listOf(30, 60)

    private val notificationPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* optional */ }

    private val mediaProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK && result.data != null) {
            val intent = Intent(this, MirrorForegroundService::class.java).apply {
                action = MirrorForegroundService.ACTION_MEDIA_PROJECTION_GRANT
                putExtra(MirrorForegroundService.EXTRA_MP_RESULT_CODE, result.resultCode)
                putExtra(MirrorForegroundService.EXTRA_MP_RESULT_DATA, result.data)
            }
            ContextCompat.startForegroundService(this, intent)
        } else {
            Toast.makeText(this, "MediaProjection denied", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applySystemBarInsets()
        ShizukuBridge.init(this)
        // Load persisted settings AFTER ShizukuBridge.init populates availableCodecs
        SettingsStore.loadIntoState(this)
        refreshLanIpAndDoze()
        requestNotificationPermissionIfNeeded()
        setupStaticSpinners()
        setupListeners()
        observeState()
    }

    private fun applySystemBarInsets() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        val basePad = (16 * resources.displayMetrics.density).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(binding.mainContentContainer) { view, windowInsets ->
            val bars = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(
                basePad + bars.left,
                basePad + bars.top,
                basePad + bars.right,
                basePad + bars.bottom
            )
            windowInsets
        }
        ViewCompat.requestApplyInsets(binding.mainContentContainer)
    }

    override fun onResume() {
        super.onResume()
        ShizukuBridge.refreshStatus()
        refreshLanIpAndDoze()
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun refreshLanIpAndDoze() {
        val lanIp = NetworkUtils.getLanIpv4Address()
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val ignoringDoze = pm.isIgnoringBatteryOptimizations(packageName)
        MirrorStateHolder.update {
            it.copy(lanIp = lanIp, dozeWhitelisted = ignoringDoze)
        }
    }

    private fun setupStaticSpinners() {
        binding.spinnerAudioQuality.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            AudioQualityPreset.entries.map { it.displayName }
        )
        binding.spinnerAudioBuffer.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            AudioBufferPreset.entries.map { it.displayName }
        )
        binding.spinnerAudioMode.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            AudioCaptureMode.entries.map { it.displayName }
        )
        binding.spinnerResolution.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            ResolutionPreset.entries.map { it.displayName }
        )
        binding.spinnerFps.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            fpsOptions.map { "$it fps" }
        )
    }

    private fun setupListeners() {
        binding.btnShizukuPermission.setOnClickListener {
            ShizukuBridge.requestPermission()
        }

        binding.btnToggleServer.setOnClickListener {
            val running = MirrorStateHolder.current().serverRunning
            if (running) {
                startService(Intent(this, MirrorForegroundService::class.java).apply {
                    action = MirrorForegroundService.ACTION_STOP
                })
            } else {
                if (MirrorStateHolder.current().shizukuStatus != ShizukuStatus.READY) {
                    ShizukuBridge.refreshStatus()
                }
                ContextCompat.startForegroundService(
                    this,
                    Intent(this, MirrorForegroundService::class.java).apply {
                        action = MirrorForegroundService.ACTION_START
                    }
                )
            }
        }

        binding.txtHttpUrl.setOnClickListener { copyToClipboard(binding.txtHttpUrl.text.toString()) }
        binding.txtHttpsUrl.setOnClickListener { copyToClipboard(binding.txtHttpsUrl.text.toString()) }

        binding.switchHttps.setOnCheckedChangeListener { _, isChecked ->
            if (suppressListeners) return@setOnCheckedChangeListener
            MirrorStateHolder.update { it.copy(httpsEnabled = isChecked) }
            SettingsStore.saveFromState(this)
            if (MirrorStateHolder.current().serverRunning) {
                startService(Intent(this, MirrorForegroundService::class.java).apply {
                    action = MirrorForegroundService.ACTION_TOGGLE_HTTPS
                    putExtra(MirrorForegroundService.EXTRA_HTTPS_ENABLED, isChecked)
                })
            }
        }

        // Audio Settings
        binding.switchAudioDefault.setOnCheckedChangeListener { _, isChecked ->
            if (suppressListeners) return@setOnCheckedChangeListener
            updateAudioState { it.copy(audioEnabled = isChecked) }
        }

        binding.spinnerAudioQuality.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (suppressListeners) return
                val preset = AudioQualityPreset.entries.getOrNull(position) ?: return
                DebugLog.log("UI", "Audio quality -> ${preset.id}")
                updateAudioState { it.copy(audioQuality = preset) }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        binding.spinnerAudioBuffer.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (suppressListeners) return
                val buf = AudioBufferPreset.entries.getOrNull(position) ?: return
                MirrorStateHolder.update { it.copy(audioBuffer = buf) }
                SettingsStore.saveFromState(this@MainActivity)
                if (MirrorStateHolder.current().serverRunning) {
                    startService(Intent(this@MainActivity, MirrorForegroundService::class.java).apply {
                        action = MirrorForegroundService.ACTION_UPDATE_CONTROL
                    })
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        binding.spinnerAudioMode.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (suppressListeners) return
                val mode = AudioCaptureMode.entries.getOrNull(position) ?: AudioCaptureMode.AUTO
                DebugLog.log("UI", "Audio mode -> ${mode.name}")
                updateAudioState { it.copy(audioMode = mode) }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        // Video & Control Settings
        binding.switchVideoDefault.setOnCheckedChangeListener { _, isChecked ->
            if (suppressListeners) return@setOnCheckedChangeListener
            updateVideoSettings { it.copy(enabled = isChecked) }
        }

        binding.spinnerCodec.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (suppressListeners) return
                val codec = displayedCodecs.getOrNull(position) ?: return
                updateVideoSettings { it.copy(codec = codec) }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        binding.spinnerResolution.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (suppressListeners) return
                val preset = ResolutionPreset.entries.getOrNull(position) ?: return
                binding.editCustomMaxDim.visibility =
                    if (preset == ResolutionPreset.CUSTOM) View.VISIBLE else View.GONE
                updateVideoSettings { it.copy(resolutionPreset = preset) }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        binding.editCustomMaxDim.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (suppressListeners) return
                val dim = s?.toString()?.toIntOrNull() ?: return
                if (dim in 320..4096) {
                    updateVideoSettings { it.copy(customMaxDimension = dim) }
                }
            }
        })

        binding.seekBitrate.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val mbps = progress + 1
                binding.txtBitrateLabel.text = "$mbps Mbps"
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                if (suppressListeners) return
                val mbps = (seekBar?.progress ?: 3) + 1
                updateVideoSettings { it.copy(bitrateMbps = mbps) }
            }
        })

        binding.spinnerFps.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (suppressListeners) return
                val fps = fpsOptions.getOrNull(position) ?: 30
                updateVideoSettings { it.copy(fps = fps) }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        binding.switchInteractiveControl.setOnCheckedChangeListener { _, isChecked ->
            if (suppressListeners) return@setOnCheckedChangeListener
            MirrorStateHolder.update { it.copy(interactiveControlEnabled = isChecked) }
            SettingsStore.saveFromState(this)
            if (MirrorStateHolder.current().serverRunning) {
                startService(Intent(this, MirrorForegroundService::class.java).apply {
                    action = MirrorForegroundService.ACTION_UPDATE_CONTROL
                })
            }
        }

        binding.switchAutoRotate.setOnCheckedChangeListener { _, isChecked ->
            if (suppressListeners) return@setOnCheckedChangeListener
            MirrorStateHolder.update { it.copy(autoRotateVideo = isChecked) }
            SettingsStore.saveFromState(this)
            if (MirrorStateHolder.current().serverRunning) {
                startService(Intent(this, MirrorForegroundService::class.java).apply {
                    action = MirrorForegroundService.ACTION_UPDATE_CONTROL
                })
            }
        }

        // Doze & MediaProjection
        binding.switchDozeWhitelist.setOnCheckedChangeListener { _, isChecked ->
            if (suppressListeners) return@setOnCheckedChangeListener
            toggleDozeWhitelist(isChecked)
        }

        binding.btnOpenAppSettings.setOnClickListener {
            openAppSettings()
        }

        binding.btnMediaProjectionFallback.setOnClickListener {
            val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mediaProjectionLauncher.launch(mgr.createScreenCaptureIntent())
        }

        // Debug Console
        binding.btnRefreshDebug.setOnClickListener {
            lifecycleScope.launch(Dispatchers.IO) { ShizukuBridge.syncRemoteDebugLogs() }
        }

        binding.btnRunProbe.setOnClickListener {
            lifecycleScope.launch(Dispatchers.IO) { ShizukuBridge.runEnvironmentProbe() }
        }

        binding.btnCopyDebug.setOnClickListener {
            lifecycleScope.launch(Dispatchers.IO) {
                ShizukuBridge.syncRemoteDebugLogs()
                val report = DebugLog.buildFullReport()
                runOnUiThread {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("AD-Mirror Debug Log", report))
                    Toast.makeText(this@MainActivity, "Copied debug log (${report.length} chars)", Toast.LENGTH_SHORT).show()
                }
            }
        }

        binding.btnClearDebug.setOnClickListener {
            lifecycleScope.launch(Dispatchers.IO) { ShizukuBridge.clearAllDebugLogs() }
        }
    }

    private fun updateAudioState(transform: (MirrorUiState) -> MirrorUiState) {
        MirrorStateHolder.update(transform)
        SettingsStore.saveFromState(this)
        if (MirrorStateHolder.current().serverRunning) {
            startService(Intent(this, MirrorForegroundService::class.java).apply {
                action = MirrorForegroundService.ACTION_UPDATE_AUDIO
            })
        }
    }

    private fun updateVideoSettings(transform: (VideoSettings) -> VideoSettings) {
        MirrorStateHolder.update { it.copy(videoSettings = transform(it.videoSettings)) }
        SettingsStore.saveFromState(this)
        if (MirrorStateHolder.current().serverRunning) {
            startService(Intent(this, MirrorForegroundService::class.java).apply {
                action = MirrorForegroundService.ACTION_UPDATE_VIDEO
            })
        }
    }

    @SuppressLint("BatteryLife")
    private fun toggleDozeWhitelist(enable: Boolean) {
        if (ShizukuBridge.getService() != null) {
            lifecycleScope.launch(Dispatchers.IO) {
                val ok = ShizukuBridge.setDozeWhitelist(packageName, enable)
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                val actual = pm.isIgnoringBatteryOptimizations(packageName)
                MirrorStateHolder.update { it.copy(dozeWhitelisted = actual) }
                runOnUiThread {
                    val msg = if (ok && actual == enable) {
                        if (enable) "Added to Doze whitelist via Shizuku" else "Removed from Doze whitelist via Shizuku"
                    } else if (!enable && actual) {
                        "Could not remove via Shizuku — use App Settings -> Battery"
                    } else {
                        "Failed to update Doze whitelist"
                    }
                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                }
            }
        } else if (enable) {
            try {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                })
            } catch (_: Throwable) {
                Toast.makeText(this, "Grant Shizuku or use App Settings -> Battery", Toast.LENGTH_SHORT).show()
                refreshLanIpAndDoze()
            }
        } else {
            Toast.makeText(this, "Without Shizuku, disable Unrestricted Battery in App Settings", Toast.LENGTH_LONG).show()
            openAppSettings()
            refreshLanIpAndDoze()
        }
    }

    private fun openAppSettings() {
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
            })
        } catch (_: Throwable) {
            Toast.makeText(this, "Unable to open App Settings", Toast.LENGTH_SHORT).show()
        }
    }

    private fun copyToClipboard(url: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("AD-Mirror URL", url))
        Toast.makeText(this, "Copied $url", Toast.LENGTH_SHORT).show()
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    MirrorStateHolder.state.collect { state -> renderState(state) }
                }
                launch {
                    DebugLog.logText.collect { text ->
                        binding.txtDebugLog.text = text.ifBlank { "Waiting for Shizuku probe..." }
                    }
                }
            }
        }
    }

    private fun renderState(state: MirrorUiState) {
        suppressListeners = true
        try {
            when (state.shizukuStatus) {
                ShizukuStatus.READY -> {
                    binding.txtShizukuStatus.text = "Connected & Authorized"
                    binding.txtShizukuStatus.setTextColor(getColor(R.color.accent_green))
                    binding.btnShizukuPermission.visibility = View.GONE
                }
                ShizukuStatus.BINDING -> {
                    binding.txtShizukuStatus.text = "Binding UserService..."
                    binding.txtShizukuStatus.setTextColor(getColor(R.color.accent_amber))
                    binding.btnShizukuPermission.visibility = View.GONE
                }
                ShizukuStatus.PERMISSION_REQUIRED -> {
                    binding.txtShizukuStatus.text = "Permission Required"
                    binding.txtShizukuStatus.setTextColor(getColor(R.color.accent_amber))
                    binding.btnShizukuPermission.visibility = View.VISIBLE
                    binding.btnShizukuPermission.text = "Grant"
                }
                ShizukuStatus.NOT_RUNNING -> {
                    binding.txtShizukuStatus.text = "Shizuku Not Running"
                    binding.txtShizukuStatus.setTextColor(getColor(R.color.accent_red))
                    binding.btnShizukuPermission.visibility = View.VISIBLE
                    binding.btnShizukuPermission.text = "Retry"
                }
            }

            binding.btnToggleServer.text = if (state.serverRunning) "Stop Server" else "Start Server"
            binding.btnToggleServer.setBackgroundColor(
                getColor(if (state.serverRunning) R.color.accent_red else R.color.accent_primary)
            )

            binding.txtClientCount.text = "${state.activeClients} client${if (state.activeClients == 1) "" else "s"}"
            val streamTag = when {
                !state.serverRunning -> "Stopped"
                state.audioStreaming && state.videoStreaming -> "Audio + Video (${state.activeVideoWidth}x${state.activeVideoHeight})"
                state.videoStreaming -> "Video Only (${state.activeVideoWidth}x${state.activeVideoHeight})"
                state.audioStreaming -> "Audio Only (${state.audioQuality.displayName})"
                else -> state.statusMessage
            }
            binding.txtStatusDetail.text = if (state.diagnosticInfo.isNotBlank()) {
                "$streamTag\n${state.diagnosticInfo}"
            } else {
                streamTag
            }

            binding.txtHttpUrl.text = "http://${state.lanIp}:${state.httpPort}"
            binding.txtHttpsUrl.text = "https://${state.lanIp}:${state.httpsPort}"
            binding.txtHttpsUrl.visibility = if (state.httpsEnabled) View.VISIBLE else View.GONE

            binding.switchHttps.isChecked = state.httpsEnabled
            binding.switchDozeWhitelist.isChecked = state.dozeWhitelisted
            binding.btnMediaProjectionFallback.visibility =
                if (state.needsMediaProjectionFallback) View.VISIBLE else View.GONE

            // Audio settings
            binding.switchAudioDefault.isChecked = state.audioEnabled
            val aqIdx = AudioQualityPreset.entries.indexOf(state.audioQuality).coerceAtLeast(0)
            if (binding.spinnerAudioQuality.selectedItemPosition != aqIdx) {
                binding.spinnerAudioQuality.setSelection(aqIdx, false)
            }
            val abIdx = AudioBufferPreset.entries.indexOf(state.audioBuffer).coerceAtLeast(0)
            if (binding.spinnerAudioBuffer.selectedItemPosition != abIdx) {
                binding.spinnerAudioBuffer.setSelection(abIdx, false)
            }
            val amIdx = AudioCaptureMode.entries.indexOf(state.audioMode).coerceAtLeast(0)
            if (binding.spinnerAudioMode.selectedItemPosition != amIdx) {
                binding.spinnerAudioMode.setSelection(amIdx, false)
            }

            // Video & control settings
            val vs = state.videoSettings
            binding.switchVideoDefault.isChecked = vs.enabled

            if (displayedCodecs != state.availableCodecs) {
                displayedCodecs = state.availableCodecs
                binding.spinnerCodec.adapter = ArrayAdapter(
                    this,
                    android.R.layout.simple_spinner_dropdown_item,
                    displayedCodecs.map { it.displayName }
                )
            }
            val codecIdx = displayedCodecs.indexOf(vs.codec).coerceAtLeast(0)
            if (binding.spinnerCodec.selectedItemPosition != codecIdx) {
                binding.spinnerCodec.setSelection(codecIdx, false)
            }

            val resIdx = ResolutionPreset.entries.indexOf(vs.resolutionPreset).coerceAtLeast(0)
            if (binding.spinnerResolution.selectedItemPosition != resIdx) {
                binding.spinnerResolution.setSelection(resIdx, false)
            }
            binding.editCustomMaxDim.visibility =
                if (vs.resolutionPreset == ResolutionPreset.CUSTOM) View.VISIBLE else View.GONE
            if (binding.editCustomMaxDim.text.toString() != vs.customMaxDimension.toString() && !binding.editCustomMaxDim.hasFocus()) {
                binding.editCustomMaxDim.setText(vs.customMaxDimension.toString())
            }

            val bitrateProg = (vs.bitrateMbps - 1).coerceIn(0, 19)
            if (binding.seekBitrate.progress != bitrateProg) {
                binding.seekBitrate.progress = bitrateProg
            }
            binding.txtBitrateLabel.text = "${vs.bitrateMbps} Mbps"

            val fpsIdx = fpsOptions.indexOf(vs.fps).coerceAtLeast(0)
            if (binding.spinnerFps.selectedItemPosition != fpsIdx) {
                binding.spinnerFps.setSelection(fpsIdx, false)
            }

            binding.switchInteractiveControl.isChecked = state.interactiveControlEnabled
            binding.switchAutoRotate.isChecked = state.autoRotateVideo
        } finally {
            suppressListeners = false
        }
    }
}
