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
import com.admirror.app.model.DisplayMode
import com.admirror.app.model.LaunchableApp
import com.admirror.app.model.MirrorStateHolder
import com.admirror.app.model.MirrorUiState
import com.admirror.app.model.ResolutionPreset
import com.admirror.app.model.SettingsStore
import com.admirror.app.model.ShizukuStatus
import com.admirror.app.model.VideoCodec
import com.admirror.app.model.VideoSettings
import com.admirror.app.model.VirtualDisplayPreset
import com.admirror.app.server.NetworkUtils
import com.admirror.app.service.MirrorForegroundService
import com.admirror.app.shizuku.ShizukuBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var suppressListeners = false
    private var displayedCodecs: List<VideoCodec> = emptyList()
    private var displayedApps: List<LaunchableApp> = emptyList()
    private val fpsOptions = listOf(30, 60, 90, 120)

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
            this, android.R.layout.simple_spinner_dropdown_item,
            AudioQualityPreset.entries.map { it.displayName }
        )
        binding.spinnerAudioBuffer.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item,
            AudioBufferPreset.entries.map { it.displayName }
        )
        binding.spinnerAudioMode.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item,
            AudioCaptureMode.entries.map { it.displayName }
        )
        binding.spinnerDisplayMode.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item,
            DisplayMode.entries.map { it.displayName }
        )
        binding.spinnerVdPreset.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item,
            VirtualDisplayPreset.entries.map { it.displayName }
        )
        binding.spinnerResolution.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item,
            ResolutionPreset.entries.map { it.displayName }
        )
        binding.spinnerFps.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item,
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

        binding.txtHttpUrl.setOnClickListener { copyToClipboard("AD-Mirror URL", binding.txtHttpUrl.text.toString()) }
        binding.txtHttpsUrl.setOnClickListener { copyToClipboard("AD-Mirror URL", binding.txtHttpsUrl.text.toString()) }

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

        binding.spinnerAudioQuality.onItemSelectedListener = simpleSelectListener { pos ->
            val preset = AudioQualityPreset.entries.getOrNull(pos) ?: return@simpleSelectListener
            DebugLog.log("UI", "Audio quality -> ${preset.id}")
            updateAudioState { it.copy(audioQuality = preset) }
        }

        binding.spinnerAudioBuffer.onItemSelectedListener = simpleSelectListener { pos ->
            val buf = AudioBufferPreset.entries.getOrNull(pos) ?: return@simpleSelectListener
            MirrorStateHolder.update { it.copy(audioBuffer = buf) }
            SettingsStore.saveFromState(this)
            notifyControlUpdated()
        }

        binding.spinnerAudioMode.onItemSelectedListener = simpleSelectListener { pos ->
            val mode = AudioCaptureMode.entries.getOrNull(pos) ?: AudioCaptureMode.AUTO
            DebugLog.log("UI", "Audio mode -> ${mode.name}")
            updateAudioState { it.copy(audioMode = mode) }
        }

        // Video & Virtual Display Settings
        binding.switchVideoDefault.setOnCheckedChangeListener { _, isChecked ->
            if (suppressListeners) return@setOnCheckedChangeListener
            updateVideoSettings { it.copy(enabled = isChecked) }
        }

        binding.spinnerDisplayMode.onItemSelectedListener = simpleSelectListener { pos ->
            val mode = DisplayMode.entries.getOrNull(pos) ?: return@simpleSelectListener
            updateVideoSettings { it.copy(displayMode = mode) }
        }

        binding.spinnerVdPreset.onItemSelectedListener = simpleSelectListener { pos ->
            val preset = VirtualDisplayPreset.entries.getOrNull(pos) ?: return@simpleSelectListener
            updateVideoSettings { it.copy(virtualDisplayPreset = preset) }
        }

        binding.editVdWidth.addTextChangedListener(numberWatcher(480..3840) { w ->
            updateVideoSettings { it.copy(virtualWidth = w) }
        })
        binding.editVdHeight.addTextChangedListener(numberWatcher(320..2160) { h ->
            updateVideoSettings { it.copy(virtualHeight = h) }
        })
        binding.editVdDpi.addTextChangedListener(numberWatcher(120..640) { dpi ->
            updateVideoSettings { it.copy(virtualDpi = dpi) }
        })

        binding.spinnerLaunchApp.onItemSelectedListener = simpleSelectListener { pos ->
            val app = displayedApps.getOrNull(pos) ?: return@simpleSelectListener
            MirrorStateHolder.update { it.copy(selectedLaunchApp = app.component) }
            SettingsStore.saveFromState(this)
        }

        binding.switchAutoLaunchApp.setOnCheckedChangeListener { _, isChecked ->
            if (suppressListeners) return@setOnCheckedChangeListener
            MirrorStateHolder.update { it.copy(autoLaunchApp = isChecked) }
            SettingsStore.saveFromState(this)
        }

        binding.btnLaunchAppNow.setOnClickListener {
            val state = MirrorStateHolder.current()
            val comp = state.selectedLaunchApp
            if (comp.isBlank()) {
                Toast.makeText(this, "No app selected yet (wait for Shizuku)", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (state.serverRunning) {
                startService(Intent(this, MirrorForegroundService::class.java).apply {
                    action = MirrorForegroundService.ACTION_LAUNCH_APP
                    putExtra(MirrorForegroundService.EXTRA_COMPONENT_NAME, comp)
                })
                Toast.makeText(this, "Launching on display #${state.activeDisplayId}...", Toast.LENGTH_SHORT).show()
            } else {
                lifecycleScope.launch(Dispatchers.IO) {
                    val ok = ShizukuBridge.launchApp(comp, state.activeDisplayId)
                    runOnUiThread {
                        Toast.makeText(
                            this@MainActivity,
                            if (ok) "Launched app on display #${state.activeDisplayId}" else "Launch failed (check Debug Console)",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        }

        binding.spinnerCodec.onItemSelectedListener = simpleSelectListener { pos ->
            val codec = displayedCodecs.getOrNull(pos) ?: return@simpleSelectListener
            updateVideoSettings { it.copy(codec = codec) }
        }

        binding.spinnerResolution.onItemSelectedListener = simpleSelectListener { pos ->
            val preset = ResolutionPreset.entries.getOrNull(pos) ?: return@simpleSelectListener
            binding.editCustomMaxDim.visibility = if (preset == ResolutionPreset.CUSTOM) View.VISIBLE else View.GONE
            updateVideoSettings { it.copy(resolutionPreset = preset) }
        }

        binding.editCustomMaxDim.addTextChangedListener(numberWatcher(320..4096) { dim ->
            updateVideoSettings { it.copy(customMaxDimension = dim) }
        })

        binding.seekBitrate.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                binding.txtBitrateLabel.text = "${progress + 1} Mbps"
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                if (suppressListeners) return
                val mbps = (seekBar?.progress ?: 3) + 1
                updateVideoSettings { it.copy(bitrateMbps = mbps) }
            }
        })

        binding.spinnerFps.onItemSelectedListener = simpleSelectListener { pos ->
            val fps = fpsOptions.getOrNull(pos) ?: 30
            updateVideoSettings { it.copy(fps = fps) }
        }

        binding.switchInteractiveControl.setOnCheckedChangeListener { _, isChecked ->
            if (suppressListeners) return@setOnCheckedChangeListener
            MirrorStateHolder.update { it.copy(interactiveControlEnabled = isChecked) }
            SettingsStore.saveFromState(this)
            notifyControlUpdated()
        }

        binding.switchGamepad.setOnCheckedChangeListener { _, isChecked ->
            if (suppressListeners) return@setOnCheckedChangeListener
            MirrorStateHolder.update { it.copy(gamepadEnabled = isChecked) }
            SettingsStore.saveFromState(this)
            notifyControlUpdated()
        }

        binding.switchAutoRotate.setOnCheckedChangeListener { _, isChecked ->
            if (suppressListeners) return@setOnCheckedChangeListener
            MirrorStateHolder.update { it.copy(autoRotateVideo = isChecked) }
            SettingsStore.saveFromState(this)
            notifyControlUpdated()
        }

        // Doze & MediaProjection
        binding.switchDozeWhitelist.setOnCheckedChangeListener { _, isChecked ->
            if (suppressListeners) return@setOnCheckedChangeListener
            toggleDozeWhitelist(isChecked)
        }

        binding.btnOpenAppSettings.setOnClickListener { openAppSettings() }

        binding.btnMediaProjectionFallback.setOnClickListener {
            val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mediaProjectionLauncher.launch(mgr.createScreenCaptureIntent())
        }

        // Debug Console buttons (all with guaranteed UI updates + Toast confirmation)
        binding.btnRefreshDebug.setOnClickListener {
            lifecycleScope.launch(Dispatchers.IO) {
                ShizukuBridge.syncRemoteDebugLogs()
                val text = DebugLog.buildFullReport()
                runOnUiThread {
                    binding.txtDebugLog.text = text.ifBlank { "(no logs yet)" }
                    Toast.makeText(this@MainActivity, "Debug log refreshed (${text.length} chars)", Toast.LENGTH_SHORT).show()
                }
            }
        }

        binding.btnRunProbe.setOnClickListener {
            lifecycleScope.launch(Dispatchers.IO) {
                val report = ShizukuBridge.runEnvironmentProbe()
                ShizukuBridge.refreshLaunchableApps()
                val full = DebugLog.buildFullReport()
                runOnUiThread {
                    binding.txtDebugLog.text = full
                    Toast.makeText(
                        this@MainActivity,
                        if (report.startsWith("Device:")) "Shizuku probe updated" else report,
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }

        binding.btnCopyDebug.setOnClickListener {
            lifecycleScope.launch(Dispatchers.IO) {
                ShizukuBridge.syncRemoteDebugLogs()
                val report = DebugLog.buildFullReport()
                runOnUiThread {
                    copyToClipboard("AD-Mirror Debug Log", report)
                }
            }
        }

        binding.btnClearDebug.setOnClickListener {
            lifecycleScope.launch(Dispatchers.IO) {
                ShizukuBridge.clearAllDebugLogs()
                runOnUiThread {
                    binding.txtDebugLog.text = "(cleared — tap Probe to re-run device probe)"
                    Toast.makeText(this@MainActivity, "Debug logs cleared", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun simpleSelectListener(onSelect: (Int) -> Unit) = object : AdapterView.OnItemSelectedListener {
        override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
            if (!suppressListeners) onSelect(position)
        }
        override fun onNothingSelected(parent: AdapterView<*>?) {}
    }

    private fun numberWatcher(range: IntRange, onValid: (Int) -> Unit) = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        override fun afterTextChanged(s: Editable?) {
            if (suppressListeners) return
            val v = s?.toString()?.toIntOrNull() ?: return
            if (v in range) onValid(v)
        }
    }

    private fun notifyControlUpdated() {
        if (MirrorStateHolder.current().serverRunning) {
            startService(Intent(this, MirrorForegroundService::class.java).apply {
                action = MirrorForegroundService.ACTION_UPDATE_CONTROL
            })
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

    private fun copyToClipboard(label: String, text: String) {
        val clean = text.replace("\u0000", "")
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, clean))
        Toast.makeText(this, "Copied $label (${clean.length} chars)", Toast.LENGTH_SHORT).show()
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    MirrorStateHolder.state.collect { state -> renderState(state) }
                }
                launch {
                    DebugLog.logText.collect { text ->
                        binding.txtDebugLog.text = text.ifBlank { "(empty — tap Probe to run device probe)" }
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
            val vdTag = if (state.videoSettings.displayMode == DisplayMode.CUSTOM_VIRTUAL && state.activeDisplayId > 0) {
                " [VD #${state.activeDisplayId}]"
            } else ""
            val streamTag = when {
                !state.serverRunning -> "Stopped"
                state.audioStreaming && state.videoStreaming -> "Audio + Video (${state.activeVideoWidth}x${state.activeVideoHeight}$vdTag)"
                state.videoStreaming -> "Video Only (${state.activeVideoWidth}x${state.activeVideoHeight}$vdTag)"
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
            if (binding.spinnerAudioQuality.selectedItemPosition != aqIdx) binding.spinnerAudioQuality.setSelection(aqIdx, false)
            val abIdx = AudioBufferPreset.entries.indexOf(state.audioBuffer).coerceAtLeast(0)
            if (binding.spinnerAudioBuffer.selectedItemPosition != abIdx) binding.spinnerAudioBuffer.setSelection(abIdx, false)
            val amIdx = AudioCaptureMode.entries.indexOf(state.audioMode).coerceAtLeast(0)
            if (binding.spinnerAudioMode.selectedItemPosition != amIdx) binding.spinnerAudioMode.setSelection(amIdx, false)

            // Video & Virtual Display settings
            val vs = state.videoSettings
            binding.switchVideoDefault.isChecked = vs.enabled

            val dmIdx = DisplayMode.entries.indexOf(vs.displayMode).coerceAtLeast(0)
            if (binding.spinnerDisplayMode.selectedItemPosition != dmIdx) binding.spinnerDisplayMode.setSelection(dmIdx, false)

            val isCustomVd = vs.displayMode == DisplayMode.CUSTOM_VIRTUAL
            binding.virtualDisplaySection.visibility = if (isCustomVd) View.VISIBLE else View.GONE
            binding.mirrorResSection.visibility = if (isCustomVd) View.GONE else View.VISIBLE
            binding.switchAutoRotate.visibility = if (isCustomVd) View.GONE else View.VISIBLE

            val vdpIdx = VirtualDisplayPreset.entries.indexOf(vs.virtualDisplayPreset).coerceAtLeast(0)
            if (binding.spinnerVdPreset.selectedItemPosition != vdpIdx) binding.spinnerVdPreset.setSelection(vdpIdx, false)
            binding.vdCustomInputsRow.visibility =
                if (vs.virtualDisplayPreset == VirtualDisplayPreset.CUSTOM) View.VISIBLE else View.GONE

            if (!binding.editVdWidth.hasFocus() && binding.editVdWidth.text.toString() != vs.virtualWidth.toString()) {
                binding.editVdWidth.setText(vs.virtualWidth.toString())
            }
            if (!binding.editVdHeight.hasFocus() && binding.editVdHeight.text.toString() != vs.virtualHeight.toString()) {
                binding.editVdHeight.setText(vs.virtualHeight.toString())
            }
            if (!binding.editVdDpi.hasFocus() && binding.editVdDpi.text.toString() != vs.virtualDpi.toString()) {
                binding.editVdDpi.setText(vs.virtualDpi.toString())
            }

            // Launchable apps list
            if (displayedApps != state.launchableApps) {
                displayedApps = state.launchableApps
                val labels = if (displayedApps.isEmpty()) listOf("(Loading installed apps...)") else displayedApps.map { it.label }
                binding.spinnerLaunchApp.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)
            }
            val appIdx = displayedApps.indexOfFirst { it.component == state.selectedLaunchApp }
            if (appIdx >= 0 && binding.spinnerLaunchApp.selectedItemPosition != appIdx) {
                binding.spinnerLaunchApp.setSelection(appIdx, false)
            }
            binding.switchAutoLaunchApp.isChecked = state.autoLaunchApp

            if (displayedCodecs != state.availableCodecs) {
                displayedCodecs = state.availableCodecs
                binding.spinnerCodec.adapter = ArrayAdapter(
                    this, android.R.layout.simple_spinner_dropdown_item,
                    displayedCodecs.map { it.displayName }
                )
            }
            val codecIdx = displayedCodecs.indexOf(vs.codec).coerceAtLeast(0)
            if (binding.spinnerCodec.selectedItemPosition != codecIdx) binding.spinnerCodec.setSelection(codecIdx, false)

            val resIdx = ResolutionPreset.entries.indexOf(vs.resolutionPreset).coerceAtLeast(0)
            if (binding.spinnerResolution.selectedItemPosition != resIdx) binding.spinnerResolution.setSelection(resIdx, false)
            binding.editCustomMaxDim.visibility = if (vs.resolutionPreset == ResolutionPreset.CUSTOM) View.VISIBLE else View.GONE
            if (!binding.editCustomMaxDim.hasFocus() && binding.editCustomMaxDim.text.toString() != vs.customMaxDimension.toString()) {
                binding.editCustomMaxDim.setText(vs.customMaxDimension.toString())
            }

            val bitrateProg = (vs.bitrateMbps - 1).coerceIn(0, 39)
            if (binding.seekBitrate.progress != bitrateProg) binding.seekBitrate.progress = bitrateProg
            binding.txtBitrateLabel.text = "${vs.bitrateMbps} Mbps"

            val fpsIdx = fpsOptions.indexOf(vs.fps).coerceAtLeast(0)
            if (binding.spinnerFps.selectedItemPosition != fpsIdx) binding.spinnerFps.setSelection(fpsIdx, false)

            binding.switchInteractiveControl.isChecked = state.interactiveControlEnabled
            binding.switchGamepad.isChecked = state.gamepadEnabled
            binding.switchAutoRotate.isChecked = state.autoRotateVideo
        } finally {
            suppressListeners = false
        }
    }
}
