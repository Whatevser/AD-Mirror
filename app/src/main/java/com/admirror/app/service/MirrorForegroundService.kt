package com.admirror.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.util.Log
import android.view.Display
import androidx.core.app.NotificationCompat
import com.admirror.app.R
import com.admirror.app.model.AudioQualityPreset
import com.admirror.app.model.DebugLog
import com.admirror.app.model.DisplayMode
import com.admirror.app.model.MirrorStateHolder
import com.admirror.app.model.SettingsStore
import com.admirror.app.model.VideoSettings
import com.admirror.app.server.MirrorServer
import com.admirror.app.server.NetworkUtils
import com.admirror.app.shizuku.MediaProjectionVideoFallback
import com.admirror.app.shizuku.MirrorUserService
import com.admirror.app.shizuku.ShizukuBridge
import com.admirror.app.ui.MainActivity
import java.io.DataInputStream
import java.io.EOFException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class MirrorForegroundService : Service() {

    companion object {
        private const val TAG = "MirrorFgService"
        private const val CHANNEL_ID = "ad_mirror_server_channel"
        private const val NOTIFICATION_ID = 1001

        const val ACTION_START = "com.admirror.app.action.START"
        const val ACTION_STOP = "com.admirror.app.action.STOP"
        const val ACTION_TOGGLE_HTTPS = "com.admirror.app.action.TOGGLE_HTTPS"
        const val ACTION_UPDATE_VIDEO = "com.admirror.app.action.UPDATE_VIDEO"
        const val ACTION_UPDATE_AUDIO = "com.admirror.app.action.UPDATE_AUDIO"
        const val ACTION_UPDATE_CONTROL = "com.admirror.app.action.UPDATE_CONTROL"
        const val ACTION_LAUNCH_APP = "com.admirror.app.action.LAUNCH_APP"
        const val ACTION_MEDIA_PROJECTION_GRANT = "com.admirror.app.action.MEDIA_PROJECTION_GRANT"

        const val EXTRA_HTTPS_ENABLED = "extra_https_enabled"
        const val EXTRA_COMPONENT_NAME = "extra_component_name"
        const val EXTRA_MP_RESULT_CODE = "extra_mp_result_code"
        const val EXTRA_MP_RESULT_DATA = "extra_mp_result_data"

        @Volatile
        var instance: MirrorForegroundService? = null
            private set
    }

    private var server: MirrorServer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var mediaProjectionFallback: MediaProjectionVideoFallback? = null

    private val inputExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ADMirror-InputInject").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private var displayManager: DisplayManager? = null
    @Volatile
    private var lastDisplayRotation: Int = -1

    private val audioReading = AtomicBoolean(false)
    private var audioReadThread: Thread? = null
    private var audioReadFd: ParcelFileDescriptor? = null
    @Volatile
    private var audioUsingOpus: Boolean = false

    private val videoReading = AtomicBoolean(false)
    private var videoReadThread: Thread? = null
    private var videoReadFd: ParcelFileDescriptor? = null

    @Volatile
    private var cachedVideoConfigPacket: ByteArray? = null
    @Volatile
    private var activeCodecWireId: Byte = 0
    @Volatile
    private var activeVideoW: Int = 0
    @Volatile
    private var activeVideoH: Int = 0

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY) return
            val state = MirrorStateHolder.current()
            if (!state.videoStreaming || !state.autoRotateVideo || state.videoSettings.displayMode == DisplayMode.CUSTOM_VIRTUAL) return
            val rot = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: return
            if (lastDisplayRotation != -1 && rot != lastDisplayRotation) {
                lastDisplayRotation = rot
                DebugLog.log("Video", "Display rotated (rot=$rot) — reconfiguring video stream")
                Thread({
                    applyVideoConfig(MirrorStateHolder.current().videoSettings)
                }, "ADMirror-RotateReconfig").start()
            } else {
                lastDisplayRotation = rot
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        SettingsStore.loadIntoState(this)
        ShizukuBridge.init(this)
        mediaProjectionFallback = MediaProjectionVideoFallback(this)
        createNotificationChannel()

        displayManager = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        lastDisplayRotation = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: -1
        displayManager?.registerDisplayListener(displayListener, mainHandler)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopAllAndFinish()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_HTTPS -> {
                val enable = intent.getBooleanExtra(EXTRA_HTTPS_ENABLED, false)
                val lanIp = NetworkUtils.getLanIpv4Address()
                MirrorStateHolder.update { it.copy(httpsEnabled = enable, lanIp = lanIp) }
                SettingsStore.saveFromState(this)
                server?.setHttpsEnabled(enable, lanIp)
                updateNotification()
                return START_STICKY
            }
            ACTION_UPDATE_VIDEO -> {
                applyVideoConfig(MirrorStateHolder.current().videoSettings)
                return START_STICKY
            }
            ACTION_UPDATE_AUDIO -> {
                applyAudioConfig()
                return START_STICKY
            }
            ACTION_UPDATE_CONTROL -> {
                server?.broadcastState()
                return START_STICKY
            }
            ACTION_LAUNCH_APP -> {
                val comp = intent.getStringExtra(EXTRA_COMPONENT_NAME)
                if (!comp.isNullOrBlank()) {
                    inputExecutor.execute {
                        val targetDisplay = MirrorStateHolder.current().activeDisplayId
                        ShizukuBridge.launchApp(comp, targetDisplay)
                    }
                }
                return START_STICKY
            }
            ACTION_MEDIA_PROJECTION_GRANT -> {
                val code = intent.getIntExtra(EXTRA_MP_RESULT_CODE, 0)
                @Suppress("DEPRECATION")
                val data = intent.getParcelableExtra<Intent>(EXTRA_MP_RESULT_DATA)
                mediaProjectionFallback?.setProjectionGrant(code, data)
                MirrorStateHolder.update { it.copy(needsMediaProjectionFallback = false) }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    try {
                        startForeground(
                            NOTIFICATION_ID,
                            buildNotification(),
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or
                                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                        )
                    } catch (t: Throwable) {
                        Log.w(TAG, "Upgrade FGS type failed: ${t.message}")
                    }
                }
                if ((server?.clientCount() ?: 0) > 0 && MirrorStateHolder.current().videoSettings.enabled) {
                    startVideoCapture(MirrorStateHolder.current().videoSettings)
                }
                return START_STICKY
            }
            else -> {
                startServerIfNeeded()
                return START_STICKY
            }
        }
    }

    private fun startServerIfNeeded() {
        val lanIp = NetworkUtils.getLanIpv4Address()
        val state = MirrorStateHolder.current()
        MirrorStateHolder.update {
            it.copy(
                serverRunning = true,
                lanIp = lanIp,
                statusMessage = "Waiting for browser client..."
            )
        }

        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        if (server == null) {
            val srv = MirrorServer(
                context = this,
                onClientCountChanged = { count -> handleClientCountChanged(count) },
                onClientConnected = { client -> handleNewClient(client) },
                onStreamToggleCommand = { audioEn, videoEn -> handleStreamToggle(audioEn, videoEn) },
                onClientCapabilitiesChanged = { allSupportOpus -> handleClientCapabilities(allSupportOpus) },
                onKeyFrameRequested = { requestKeyFrame() },
                onTouchInput = { a, x, y ->
                    inputExecutor.execute {
                        try { ShizukuBridge.getService()?.injectTouch(a, x, y) } catch (_: Throwable) {}
                    }
                },
                onScrollInput = { x, y, dx, dy ->
                    inputExecutor.execute {
                        try { ShizukuBridge.getService()?.injectScroll(x, y, dx, dy) } catch (_: Throwable) {}
                    }
                },
                onKeyInput = { code, meta ->
                    inputExecutor.execute {
                        try { ShizukuBridge.getService()?.injectKey(code, meta) } catch (_: Throwable) {}
                    }
                },
                onTextInput = { text ->
                    inputExecutor.execute {
                        try { ShizukuBridge.getService()?.injectText(text) } catch (_: Throwable) {}
                    }
                },
                onGamepadInput = { lx, ly, rx, ry, l2, r2, b, h ->
                    inputExecutor.execute {
                        try { ShizukuBridge.getService()?.sendGamepadState(lx, ly, rx, ry, l2, r2, b, h) } catch (_: Throwable) {}
                    }
                },
                onGamepadDisconnect = {
                    inputExecutor.execute {
                        try { ShizukuBridge.getService()?.disconnectGamepad() } catch (_: Throwable) {}
                    }
                },
                onLaunchAppCommand = { comp ->
                    inputExecutor.execute {
                        val displayId = MirrorStateHolder.current().activeDisplayId
                        ShizukuBridge.launchApp(comp, displayId)
                    }
                }
            )
            server = srv
            try {
                srv.start(state.httpsEnabled, lanIp)
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to start MirrorServer", t)
                MirrorStateHolder.update {
                    it.copy(serverRunning = false, statusMessage = "Server error: ${t.message}")
                }
                stopAllAndFinish()
            }
        }
        updateNotification()
    }

    @Synchronized
    private fun handleClientCountChanged(count: Int) {
        val prev = MirrorStateHolder.current().activeClients
        val lanIp = NetworkUtils.getLanIpv4Address()
        DebugLog.log("Service", "Client count changed: $prev -> $count")
        MirrorStateHolder.update {
            it.copy(
                activeClients = count,
                lanIp = lanIp,
                statusMessage = if (count > 0) "Streaming to $count client(s)" else "Idle (0 clients — locks released)"
            )
        }

        if (prev == 0 && count > 0) {
            acquireActiveLocks()
            val cur = MirrorStateHolder.current()
            if (cur.audioEnabled) {
                startAudioCapture()
            }
            if (cur.videoSettings.enabled) {
                startVideoCapture(cur.videoSettings)
            }
        } else if (count == 0) {
            inputExecutor.execute {
                try { ShizukuBridge.getService()?.disconnectGamepad() } catch (_: Throwable) {}
            }
            stopVideoCapture()
            stopAudioCapture()
            releaseActiveLocks()
        }

        updateNotification()
        server?.broadcastState()
    }

    private fun handleNewClient(client: MirrorServer.WsClient) {
        val state = MirrorStateHolder.current()
        if (state.videoStreaming) {
            cachedVideoConfigPacket?.let { cfg ->
                server?.broadcastVideo(
                    flags = MirrorUserService.VIDEO_FLAG_CONFIG,
                    codecWireId = activeCodecWireId,
                    width = activeVideoW,
                    height = activeVideoH,
                    ptsUs = 0L,
                    payload = cfg,
                    targetClient = client
                )
            }
            requestKeyFrame()
        }
    }

    @Synchronized
    private fun handleStreamToggle(audioEnabled: Boolean?, videoEnabled: Boolean?) {
        var audioChanged = false
        var videoChanged = false
        MirrorStateHolder.update { cur ->
            val newAudio = audioEnabled ?: cur.audioEnabled
            val newVideo = videoEnabled ?: cur.videoSettings.enabled
            audioChanged = newAudio != cur.audioEnabled
            videoChanged = newVideo != cur.videoSettings.enabled
            cur.copy(
                audioEnabled = newAudio,
                videoSettings = cur.videoSettings.copy(enabled = newVideo)
            )
        }
        if (audioChanged || videoChanged) {
            SettingsStore.saveFromState(this)
        }
        if (audioChanged) applyAudioConfig()
        if (videoChanged) applyVideoConfig(MirrorStateHolder.current().videoSettings)
        server?.broadcastState()
        updateNotification()
    }

    @Synchronized
    private fun handleClientCapabilities(allSupportOpus: Boolean) {
        val cur = MirrorStateHolder.current()
        if (!allSupportOpus && audioUsingOpus && cur.audioStreaming) {
            DebugLog.log("Audio", "Plain-HTTP client without WebCodecs AudioDecoder connected — switching to PCM16")
            startAudioCapture()
        }
    }

    @Synchronized
    private fun applyAudioConfig() {
        val cur = MirrorStateHolder.current()
        val activeClients = server?.clientCount() ?: 0
        if (!cur.audioEnabled || activeClients == 0) {
            stopAudioCapture()
        } else {
            startAudioCapture()
        }
        server?.broadcastState()
        updateNotification()
    }

    @Synchronized
    fun applyVideoConfig(newSettings: VideoSettings) {
        MirrorStateHolder.update { it.copy(videoSettings = newSettings) }
        val activeClients = server?.clientCount() ?: 0
        if (!newSettings.enabled || activeClients == 0) {
            stopVideoCapture()
        } else {
            startVideoCapture(newSettings)
        }
        server?.broadcastState()
        updateNotification()
    }

    private fun requestKeyFrame() {
        try { ShizukuBridge.getService()?.requestKeyFrame() } catch (_: Throwable) {}
        mediaProjectionFallback?.requestKeyFrame()
    }

    // ==================== POWER & WI-FI LOCKS (ACTIVE CLIENTS ONLY) ====================

    @Synchronized
    private fun acquireActiveLocks() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ADMirror::StreamingWakeLock").apply {
                    setReferenceCounted(false)
                }
            }
            if (wakeLock?.isHeld == false) wakeLock?.acquire()
        } catch (t: Throwable) {
            Log.w(TAG, "WakeLock acquire failed: ${t.message}")
        }

        try {
            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "ADMirror::LowLatencyWifi").apply {
                    setReferenceCounted(false)
                }
            }
            if (wifiLock?.isHeld == false) wifiLock?.acquire()
        } catch (t: Throwable) {
            Log.w(TAG, "WifiLock acquire failed: ${t.message}")
        }
    }

    @Synchronized
    private fun releaseActiveLocks() {
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Throwable) {}
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (_: Throwable) {}
    }

    // ==================== AUDIO CAPTURE PIPE ====================

    @Synchronized
    private fun startAudioCapture() {
        stopAudioCapture()
        val cur = MirrorStateHolder.current()
        if (!cur.audioEnabled) return

        val userService = ShizukuBridge.getService()
        if (userService == null) {
            MirrorStateHolder.update {
                it.copy(audioStreaming = false, statusMessage = "Shizuku not bound — grant permission")
            }
            return
        }

        val pipe = try { ParcelFileDescriptor.createPipe() } catch (t: Throwable) {
            DebugLog.error("Audio", "createPipe failed", t)
            return
        }
        val readFd = pipe[0]
        val writeFd = pipe[1]

        // Automatic PCM fallback if Opus is selected on phone but connected browser cannot decode Opus (e.g. plain HTTP)
        val allowOpus = server?.allClientsSupportOpus() ?: true
        val effectivePreset = if (cur.audioQuality.isOpus && !allowOpus) {
            DebugLog.log("Audio", "Client lacks Opus WebCodecs — auto-falling back to PCM 48kHz 16-bit")
            AudioQualityPreset.PCM_48K_16B_STEREO
        } else {
            cur.audioQuality
        }
        audioUsingOpus = effectivePreset.isOpus

        DebugLog.log("Audio", "Starting audio capture (mode=${cur.audioMode.name}, preset=${effectivePreset.id})")
        val started = try {
            userService.startAudio(
                writeFd,
                cur.audioMode.code,
                effectivePreset.formatCode.toInt(),
                effectivePreset.sampleRate,
                effectivePreset.channels,
                effectivePreset.bitrateBps
            )
        } catch (t: Throwable) {
            DebugLog.error("Audio", "userService.startAudio threw", t)
            false
        } finally {
            try { writeFd.close() } catch (_: Throwable) {}
        }
        ShizukuBridge.syncRemoteDebugLogs()

        if (!started) {
            try { readFd.close() } catch (_: Throwable) {}
            val err = try { userService.lastError } catch (_: Throwable) { "" }
            DebugLog.error("Audio", "startAudio failed: $err")
            MirrorStateHolder.update {
                it.copy(
                    audioStreaming = false,
                    statusMessage = "Audio failed",
                    diagnosticInfo = err.ifEmpty { "Audio init failed (check Shizuku)" }
                )
            }
            server?.broadcastState()
            return
        }

        val audioDiag = try { userService.lastError } catch (_: Throwable) { "" }
        DebugLog.log("Audio", "Audio pipe active: $audioDiag")
        audioReadFd = readFd
        audioReading.set(true)
        MirrorStateHolder.update {
            it.copy(audioStreaming = true, diagnosticInfo = audioDiag.ifEmpty { "Audio active" })
        }
        server?.broadcastState()

        audioReadThread = Thread({
            val dis = DataInputStream(ParcelFileDescriptor.AutoCloseInputStream(readFd))
            var payloadBuf = ByteArray(16384)
            var rxPackets = 0L
            try {
                while (audioReading.get()) {
                    val fmtCode = dis.readByte()
                    val channels = dis.readByte()
                    val flags = dis.readByte()
                    dis.readByte() // pad
                    val sampleRate = dis.readInt()
                    val tsUs = dis.readLong()
                    val len = dis.readInt()
                    if (len <= 0 || len > 131_072) {
                        DebugLog.error("Audio", "Invalid audio packet len=$len")
                        break
                    }
                    if (payloadBuf.size < len) payloadBuf = ByteArray(len)
                    dis.readFully(payloadBuf, 0, len)
                    rxPackets++
                    if (rxPackets <= 2L) {
                        DebugLog.log("Audio", "Pipe rx #$rxPackets (fmt=$fmtCode sr=$sampleRate ch=$channels len=$len)")
                    }
                    server?.broadcastAudio(fmtCode, channels, flags, sampleRate, tsUs, payloadBuf, len)
                }
            } catch (_: EOFException) {
                DebugLog.log("Audio", "Audio pipe EOF after $rxPackets packets")
            } catch (t: Throwable) {
                if (audioReading.get()) DebugLog.error("Audio", "Audio pipe read ended after $rxPackets packets", t)
            } finally {
                audioReading.set(false)
                audioUsingOpus = false
                ShizukuBridge.syncRemoteDebugLogs()
                MirrorStateHolder.update { it.copy(audioStreaming = false) }
                server?.broadcastState()
            }
        }, "ADMirror-AudioPipeRead").also { it.start() }
    }

    @Synchronized
    private fun stopAudioCapture() {
        audioReading.set(false)
        audioUsingOpus = false
        try { ShizukuBridge.getService()?.stopAudio() } catch (_: Throwable) {}
        try { audioReadFd?.close() } catch (_: Throwable) {}
        audioReadFd = null
        audioReadThread?.let {
            if (it != Thread.currentThread()) {
                try { it.join(400) } catch (_: InterruptedException) {}
            }
        }
        audioReadThread = null
        MirrorStateHolder.update { it.copy(audioStreaming = false) }
    }

    // ==================== VIDEO CAPTURE PIPE + FALLBACK ====================

    @Synchronized
    private fun startVideoCapture(settings: VideoSettings) {
        stopVideoCapture()
        if (!settings.enabled) return

        val userService = ShizukuBridge.getService()
        val displayInfo = try { userService?.displayInfo } catch (_: Throwable) { null }
        val nativeW = displayInfo?.getOrNull(0) ?: resources.displayMetrics.widthPixels
        val nativeH = displayInfo?.getOrNull(1) ?: resources.displayMetrics.heightPixels
        lastDisplayRotation = displayInfo?.getOrNull(2) ?: (displayManager?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: 0)
        val isCustomVd = settings.displayMode == DisplayMode.CUSTOM_VIRTUAL
        val (_, _, vdDpi) = settings.resolveVirtualDisplayConfig()
        val (targetW, targetH) = settings.resolveTargetSize(nativeW, nativeH)
        val bitrateBps = settings.bitrateMbps.coerceIn(1, 40) * 1_000_000
        val fps = settings.fps.coerceIn(15, 120)

        activeCodecWireId = settings.codec.wireId
        activeVideoW = targetW
        activeVideoH = targetH
        cachedVideoConfigPacket = null

        if (userService != null) {
            val pipe = try { ParcelFileDescriptor.createPipe() } catch (_: Throwable) { null }
            if (pipe != null) {
                val readFd = pipe[0]
                val writeFd = pipe[1]
                val started = try {
                    DebugLog.log("Video", "Starting Shizuku video (${settings.codec.id} ${targetW}x${targetH}@${fps}fps ${settings.bitrateMbps}Mbps mode=${settings.displayMode.id})")
                    userService.startVideo(writeFd, settings.codec.mimeType, targetW, targetH, bitrateBps, fps, isCustomVd, vdDpi)
                } catch (t: Throwable) {
                    DebugLog.error("Video", "Shizuku startVideo threw", t)
                    false
                } finally {
                    try { writeFd.close() } catch (_: Throwable) {}
                }
                ShizukuBridge.syncRemoteDebugLogs()

                if (started) {
                    val vidDiag = try { userService.lastError } catch (_: Throwable) { "" }
                    val displayId = try { userService.activeVideoDisplayId } catch (_: Throwable) { 0 }
                    videoReadFd = readFd
                    videoReading.set(true)
                    MirrorStateHolder.update {
                        it.copy(
                            videoStreaming = true,
                            activeVideoWidth = targetW,
                            activeVideoHeight = targetH,
                            activeDisplayId = displayId,
                            needsMediaProjectionFallback = false,
                            diagnosticInfo = listOf(it.diagnosticInfo, vidDiag)
                                .filter { s -> s.isNotBlank() }
                                .distinct()
                                .takeLast(2)
                                .joinToString(" • ")
                        )
                    }
                    // Auto-launch selected app into custom virtual display if configured
                    val curState = MirrorStateHolder.current()
                    if (isCustomVd && displayId > 0 && curState.autoLaunchApp && curState.selectedLaunchApp.isNotBlank()) {
                        val comp = curState.selectedLaunchApp
                        mainHandler.postDelayed({
                            inputExecutor.execute {
                                ShizukuBridge.launchApp(comp, displayId)
                            }
                        }, 350L)
                    }
                    videoReadThread = Thread({
                        val dis = DataInputStream(ParcelFileDescriptor.AutoCloseInputStream(readFd))
                        try {
                            while (videoReading.get()) {
                                val flags = dis.readByte()
                                val ptsUs = dis.readLong()
                                val len = dis.readInt()
                                if (len <= 0 || len > 8_388_608) break
                                val payload = ByteArray(len)
                                dis.readFully(payload)
                                dispatchEncodedVideoFrame(flags, ptsUs, payload)
                            }
                        } catch (_: EOFException) {
                        } catch (t: Throwable) {
                            if (videoReading.get()) Log.w(TAG, "Video pipe read ended: ${t.message}")
                        } finally {
                            videoReading.set(false)
                            MirrorStateHolder.update {
                                it.copy(videoStreaming = false, activeVideoWidth = 0, activeVideoHeight = 0)
                            }
                            server?.broadcastState()
                        }
                    }, "ADMirror-VideoPipeRead").also { it.start() }
                    server?.broadcastState()
                    return
                } else {
                    try { readFd.close() } catch (_: Throwable) {}
                }
            }
        }

        val fallback = mediaProjectionFallback
        if (fallback != null && fallback.hasGrant()) {
            val ok = fallback.start(settings.codec.mimeType, targetW, targetH, bitrateBps, fps) { flags, ptsUs, payload ->
                dispatchEncodedVideoFrame(flags, ptsUs, payload)
            }
            if (ok) {
                MirrorStateHolder.update {
                    it.copy(
                        videoStreaming = true,
                        activeVideoWidth = targetW,
                        activeVideoHeight = targetH,
                        needsMediaProjectionFallback = false
                    )
                }
                server?.broadcastState()
                return
            }
        }

        val err = try { userService?.lastError.orEmpty() } catch (_: Throwable) { "" }
        MirrorStateHolder.update {
            it.copy(
                videoStreaming = false,
                needsMediaProjectionFallback = true,
                statusMessage = "Video needs MediaProjection fallback",
                diagnosticInfo = err.ifEmpty { "Shizuku virtual display unavailable" }
            )
        }
        server?.broadcastState()
    }

    private fun dispatchEncodedVideoFrame(flags: Byte, ptsUs: Long, payload: ByteArray) {
        if ((flags.toInt() and MirrorUserService.VIDEO_FLAG_CONFIG.toInt()) != 0) {
            cachedVideoConfigPacket = payload
        }
        server?.broadcastVideo(
            flags = flags,
            codecWireId = activeCodecWireId,
            width = activeVideoW,
            height = activeVideoH,
            ptsUs = ptsUs,
            payload = payload
        )
    }

    @Synchronized
    private fun stopVideoCapture() {
        videoReading.set(false)
        try { ShizukuBridge.getService()?.stopVideo() } catch (_: Throwable) {}
        mediaProjectionFallback?.stop()
        try { videoReadFd?.close() } catch (_: Throwable) {}
        videoReadFd = null
        videoReadThread?.let {
            if (it != Thread.currentThread()) {
                try { it.join(500) } catch (_: InterruptedException) {}
            }
        }
        videoReadThread = null
        cachedVideoConfigPacket = null
        MirrorStateHolder.update {
            it.copy(videoStreaming = false, activeVideoWidth = 0, activeVideoHeight = 0, activeDisplayId = 0)
        }
    }

    // ==================== NOTIFICATION & TEARDOWN ====================

    private fun createNotificationChannel() {
        val mgr = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_desc)
            setShowBadge(false)
        }
        mgr.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val state = MirrorStateHolder.current()
        val httpUrl = "http://${state.lanIp}:${state.httpPort}"
        val contentText = buildString {
            append(httpUrl)
            if (state.httpsEnabled) {
                append("  •  https://${state.lanIp}:${state.httpsPort}")
            }
        }
        val title = if (state.activeClients > 0) {
            val mode = when {
                state.audioStreaming && state.videoStreaming -> "Audio + Video"
                state.videoStreaming -> "Video Only"
                state.audioStreaming -> "Audio Only"
                else -> "Connected"
            }
            "AD-Mirror • ${state.activeClients} connected ($mode)"
        } else {
            "AD-Mirror • Idle (0 clients)"
        }

        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this, 1, Intent(this, MirrorForegroundService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(contentText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(contentText))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(0, getString(R.string.action_stop), stopIntent)
            .build()
    }

    private fun updateNotification() {
        if (!MirrorStateHolder.current().serverRunning) return
        val mgr = getSystemService(NotificationManager::class.java)
        mgr.notify(NOTIFICATION_ID, buildNotification())
    }

    private fun stopAllAndFinish() {
        stopVideoCapture()
        stopAudioCapture()
        releaseActiveLocks()
        server?.stop()
        server = null
        MirrorStateHolder.update {
            it.copy(
                serverRunning = false,
                activeClients = 0,
                audioStreaming = false,
                videoStreaming = false,
                activeVideoWidth = 0,
                activeVideoHeight = 0,
                statusMessage = "Server stopped"
            )
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        try { displayManager?.unregisterDisplayListener(displayListener) } catch (_: Throwable) {}
        try { ShizukuBridge.getService()?.disconnectGamepad() } catch (_: Throwable) {}
        inputExecutor.shutdownNow()
        stopVideoCapture()
        stopAudioCapture()
        releaseActiveLocks()
        server?.stop()
        server = null
        instance = null
        super.onDestroy()
    }
}
