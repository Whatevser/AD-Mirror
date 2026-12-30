package com.admirror.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.admirror.app.R
import com.admirror.app.model.DebugLog
import com.admirror.app.model.MirrorStateHolder
import com.admirror.app.model.VideoSettings
import com.admirror.app.server.MirrorServer
import com.admirror.app.server.NetworkUtils
import com.admirror.app.shizuku.MediaProjectionVideoFallback
import com.admirror.app.shizuku.MirrorUserService
import com.admirror.app.shizuku.ShizukuBridge
import com.admirror.app.ui.MainActivity
import java.io.DataInputStream
import java.io.EOFException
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
        const val ACTION_UPDATE_AUDIO_MODE = "com.admirror.app.action.UPDATE_AUDIO_MODE"
        const val ACTION_MEDIA_PROJECTION_GRANT = "com.admirror.app.action.MEDIA_PROJECTION_GRANT"

        const val EXTRA_HTTPS_ENABLED = "extra_https_enabled"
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

    private val audioReading = AtomicBoolean(false)
    private var audioReadThread: Thread? = null
    private var audioReadFd: ParcelFileDescriptor? = null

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

    override fun onCreate() {
        super.onCreate()
        instance = this
        ShizukuBridge.init(this)
        mediaProjectionFallback = MediaProjectionVideoFallback(this)
        createNotificationChannel()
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
                server?.setHttpsEnabled(enable, lanIp)
                updateNotification()
                return START_STICKY
            }
            ACTION_UPDATE_VIDEO -> {
                applyVideoConfig(MirrorStateHolder.current().videoSettings)
                return START_STICKY
            }
            ACTION_UPDATE_AUDIO_MODE -> {
                if ((server?.clientCount() ?: 0) > 0) {
                    startAudioCapture()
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
                onVideoConfigCommand = { settings -> applyVideoConfig(settings) },
                onKeyFrameRequested = { requestKeyFrame() }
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
            // Transition 0 -> 1: acquire WakeLock + WiFi Low-Latency lock and start capture
            acquireActiveLocks()
            startAudioCapture()
            val videoSettings = MirrorStateHolder.current().videoSettings
            if (videoSettings.enabled) {
                startVideoCapture(videoSettings)
            }
        } else if (count == 0) {
            // Transition N -> 0: immediately stop AudioRecord + MediaCodec and release locks for near-zero idle drain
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
    fun applyVideoConfig(newSettings: VideoSettings) {
        MirrorStateHolder.update { it.copy(videoSettings = newSettings) }
        val activeClients = server?.clientCount() ?: 0
        if (!newSettings.enabled || activeClients == 0) {
            // Video must stay completely stopped when OFF or when no clients are connected
            stopVideoCapture()
        } else {
            startVideoCapture(newSettings)
        }
        server?.broadcastState()
        updateNotification()
    }

    private fun requestKeyFrame() {
        try {
            ShizukuBridge.getService()?.requestKeyFrame()
        } catch (_: Throwable) {
        }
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
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire()
            }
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
            if (wifiLock?.isHeld == false) {
                wifiLock?.acquire()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "WifiLock acquire failed: ${t.message}")
        }
        Log.i(TAG, "Acquired PARTIAL_WAKE_LOCK + WIFI_MODE_FULL_LOW_LATENCY")
    }

    @Synchronized
    private fun releaseActiveLocks() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Throwable) {
        }
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Throwable) {
        }
        Log.i(TAG, "Released WakeLock + WifiLock (idle)")
    }

    // ==================== AUDIO CAPTURE PIPE ====================

    @Synchronized
    private fun startAudioCapture() {
        stopAudioCapture()
        val userService = ShizukuBridge.getService()
        if (userService == null) {
            MirrorStateHolder.update {
                it.copy(audioStreaming = false, statusMessage = "Shizuku not bound — grant permission")
            }
            return
        }

        val pipe = try {
            ParcelFileDescriptor.createPipe()
        } catch (t: Throwable) {
            Log.e(TAG, "Audio createPipe failed", t)
            return
        }
        val readFd = pipe[0]
        val writeFd = pipe[1]

        val audioMode = MirrorStateHolder.current().audioMode
        DebugLog.log("Audio", "Starting audio capture (mode=${audioMode.name})")
        val started = try {
            userService.startAudio(writeFd, audioMode.code)
        } catch (t: Throwable) {
            DebugLog.error("Audio", "userService.startAudio threw", t)
            false
        } finally {
            try {
                writeFd.close()
            } catch (_: Throwable) {
            }
        }
        ShizukuBridge.syncRemoteDebugLogs()

        if (!started) {
            try {
                readFd.close()
            } catch (_: Throwable) {
            }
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
            it.copy(
                audioStreaming = true,
                diagnosticInfo = audioDiag.ifEmpty { "Audio active" }
            )
        }
        server?.broadcastState()

        audioReadThread = Thread({
            val dis = DataInputStream(ParcelFileDescriptor.AutoCloseInputStream(readFd))
            var pcmBuf = ByteArray(8192)
            var rxPackets = 0L
            try {
                while (audioReading.get()) {
                    val tsUs = dis.readLong()
                    val len = dis.readInt()
                    if (len <= 0 || len > 131_072) {
                        DebugLog.error("Audio", "Invalid audio packet len=$len")
                        break
                    }
                    if (pcmBuf.size < len) pcmBuf = ByteArray(len)
                    dis.readFully(pcmBuf, 0, len)
                    rxPackets++
                    if (rxPackets <= 3L) {
                        DebugLog.log("Audio", "Pipe received packet #$rxPackets ($len bytes)")
                    }
                    server?.broadcastAudio(tsUs, pcmBuf, len)
                }
            } catch (_: EOFException) {
                DebugLog.log("Audio", "Audio pipe EOF after $rxPackets packets")
            } catch (t: Throwable) {
                if (audioReading.get()) DebugLog.error("Audio", "Audio pipe read ended after $rxPackets packets", t)
            } finally {
                audioReading.set(false)
                ShizukuBridge.syncRemoteDebugLogs()
                MirrorStateHolder.update { it.copy(audioStreaming = false) }
                server?.broadcastState()
            }
        }, "ADMirror-AudioPipeRead").also { it.start() }
    }

    @Synchronized
    private fun stopAudioCapture() {
        audioReading.set(false)
        try {
            ShizukuBridge.getService()?.stopAudio()
        } catch (_: Throwable) {
        }
        try {
            audioReadFd?.close()
        } catch (_: Throwable) {
        }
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
        val displayInfo = try {
            userService?.displayInfo
        } catch (_: Throwable) {
            null
        }
        val nativeW = displayInfo?.getOrNull(0) ?: resources.displayMetrics.widthPixels
        val nativeH = displayInfo?.getOrNull(1) ?: resources.displayMetrics.heightPixels
        val (targetW, targetH) = settings.resolveTargetSize(nativeW, nativeH)
        val bitrateBps = settings.bitrateMbps.coerceIn(1, 20) * 1_000_000
        val fps = settings.fps.coerceIn(15, 120)

        activeCodecWireId = settings.codec.wireId
        activeVideoW = targetW
        activeVideoH = targetH
        cachedVideoConfigPacket = null

        // Primary path: Shizuku privileged virtual display + hardware MediaCodec (no MediaProjection dialog!)
        if (userService != null) {
            val pipe = try {
                ParcelFileDescriptor.createPipe()
            } catch (_: Throwable) {
                null
            }
            if (pipe != null) {
                val readFd = pipe[0]
                val writeFd = pipe[1]
                val started = try {
                    DebugLog.log("Video", "Starting Shizuku video (${settings.codec.id} ${targetW}x${targetH}@${fps}fps ${settings.bitrateMbps}Mbps)")
                    userService.startVideo(writeFd, settings.codec.mimeType, targetW, targetH, bitrateBps, fps)
                } catch (t: Throwable) {
                    DebugLog.error("Video", "Shizuku startVideo threw", t)
                    false
                } finally {
                    try { writeFd.close() } catch (_: Throwable) {}
                }
                ShizukuBridge.syncRemoteDebugLogs()

                if (started) {
                    val vidDiag = try { userService.lastError } catch (_: Throwable) { "" }
                    videoReadFd = readFd
                    videoReading.set(true)
                    MirrorStateHolder.update {
                        it.copy(
                            videoStreaming = true,
                            activeVideoWidth = targetW,
                            activeVideoHeight = targetH,
                            needsMediaProjectionFallback = false,
                            diagnosticInfo = listOf(it.diagnosticInfo, vidDiag)
                                .filter { s -> s.isNotBlank() }
                                .distinct()
                                .takeLast(2)
                                .joinToString(" • ")
                        )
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

        // Fallback path: MediaProjection if already granted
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

        // Neither Shizuku virtual display nor MediaProjection succeeded yet — flag UI for optional MediaProjection fallback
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
        try {
            ShizukuBridge.getService()?.stopVideo()
        } catch (_: Throwable) {
        }
        mediaProjectionFallback?.stop()
        try {
            videoReadFd?.close()
        } catch (_: Throwable) {
        }
        videoReadFd = null
        videoReadThread?.let {
            if (it != Thread.currentThread()) {
                try { it.join(500) } catch (_: InterruptedException) {}
            }
        }
        videoReadThread = null
        cachedVideoConfigPacket = null
        MirrorStateHolder.update {
            it.copy(videoStreaming = false, activeVideoWidth = 0, activeVideoHeight = 0)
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
            val mode = if (state.videoStreaming) "Audio + Video" else "Audio Only"
            "AD-Mirror • ${state.activeClients} connected ($mode)"
        } else {
            "AD-Mirror • Idle (0 clients)"
        }

        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, MirrorForegroundService::class.java).apply { action = ACTION_STOP },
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
        stopVideoCapture()
        stopAudioCapture()
        releaseActiveLocks()
        server?.stop()
        server = null
        instance = null
        super.onDestroy()
    }
}
