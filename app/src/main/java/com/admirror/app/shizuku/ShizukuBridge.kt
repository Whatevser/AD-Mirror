package com.admirror.app.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.util.Log
import com.admirror.app.BuildConfig
import com.admirror.app.IMirrorUserService
import com.admirror.app.model.DebugLog
import com.admirror.app.model.HardwareCodecDetector
import com.admirror.app.model.LaunchableApp
import com.admirror.app.model.MirrorStateHolder
import com.admirror.app.model.ShizukuStatus
import com.admirror.app.model.VideoCodec
import rikka.shizuku.Shizuku

object ShizukuBridge {
    private const val TAG = "ShizukuBridge"
    const val SHIZUKU_PERMISSION_REQUEST_CODE = 10042

    @Volatile
    private var userService: IMirrorUserService? = null

    @Volatile
    private var initialized = false

    @Volatile
    private var bindingInProgress = false

    @Volatile
    private var appContext: Context? = null

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        refreshStatus()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        userService = null
        bindingInProgress = false
        MirrorStateHolder.update {
            it.copy(
                shizukuStatus = ShizukuStatus.NOT_RUNNING,
                statusMessage = "Shizuku disconnected"
            )
        }
    }

    private val permissionResultListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == SHIZUKU_PERMISSION_REQUEST_CODE) {
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                bindUserService()
            } else {
                MirrorStateHolder.update {
                    it.copy(
                        shizukuStatus = ShizukuStatus.PERMISSION_REQUIRED,
                        statusMessage = "Shizuku permission denied"
                    )
                }
            }
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            bindingInProgress = false
            if (service != null && service.pingBinder()) {
                val stub = IMirrorUserService.Stub.asInterface(service)
                userService = stub
                Log.i(TAG, "Shizuku UserService connected")
                DebugLog.log("Shizuku", "UserService connected")

                val codecs = try {
                    stub.supportedVideoCodecs?.map { VideoCodec.fromId(it) }?.ifEmpty { null }
                } catch (_: Throwable) {
                    null
                } ?: HardwareCodecDetector.detectSupportedVideoCodecs()

                val dozeOk = try {
                    appContext?.packageName?.let { stub.isDozeWhitelisted(it) } ?: false
                } catch (_: Throwable) {
                    false
                }

                // Automatically probe device/audio/video/codec names & load launchable apps on startup via Shizuku
                Thread({
                    runEnvironmentProbe()
                    refreshLaunchableApps()
                }, "ADMirror-Probe").start()

                MirrorStateHolder.update { state ->
                    val currentCodec = if (codecs.contains(state.videoSettings.codec)) {
                        state.videoSettings.codec
                    } else {
                        codecs.first()
                    }
                    state.copy(
                        shizukuStatus = ShizukuStatus.READY,
                        availableCodecs = codecs,
                        videoSettings = state.videoSettings.copy(codec = currentCodec),
                        dozeWhitelisted = dozeOk,
                        statusMessage = "Shizuku ready"
                    )
                }
            } else {
                MirrorStateHolder.update {
                    it.copy(shizukuStatus = ShizukuStatus.NOT_RUNNING)
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            userService = null
            bindingInProgress = false
            refreshStatus()
        }
    }

    fun init(context: Context) {
        appContext = context.applicationContext
        if (initialized) {
            refreshStatus()
            return
        }
        initialized = true
        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
        Shizuku.addRequestPermissionResultListener(permissionResultListener)

        val localCodecs = HardwareCodecDetector.detectSupportedVideoCodecs()
        MirrorStateHolder.update { state ->
            state.copy(
                availableCodecs = localCodecs,
                videoSettings = state.videoSettings.copy(
                    codec = if (localCodecs.contains(state.videoSettings.codec)) state.videoSettings.codec else localCodecs.first()
                )
            )
        }
        refreshStatus()
    }

    fun getService(): IMirrorUserService? {
        val svc = userService
        return if (svc != null && svc.asBinder().pingBinder()) svc else null
    }

    fun refreshStatus() {
        val alive = try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }
        if (!alive) {
            userService = null
            bindingInProgress = false
            MirrorStateHolder.update { it.copy(shizukuStatus = ShizukuStatus.NOT_RUNNING) }
            return
        }

        val granted = try {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }

        if (!granted) {
            MirrorStateHolder.update { it.copy(shizukuStatus = ShizukuStatus.PERMISSION_REQUIRED) }
            return
        }

        if (getService() != null) {
            MirrorStateHolder.update { it.copy(shizukuStatus = ShizukuStatus.READY) }
        } else {
            bindUserService()
        }
    }

    fun requestPermission() {
        try {
            if (!Shizuku.pingBinder()) {
                MirrorStateHolder.update {
                    it.copy(
                        shizukuStatus = ShizukuStatus.NOT_RUNNING,
                        statusMessage = "Start Shizuku app first"
                    )
                }
                return
            }
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                bindUserService()
            } else {
                Shizuku.requestPermission(SHIZUKU_PERMISSION_REQUEST_CODE)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "requestPermission failed", t)
            MirrorStateHolder.update { it.copy(statusMessage = "Shizuku error: ${t.message}") }
        }
    }

    @Synchronized
    fun bindUserService() {
        if (getService() != null) {
            MirrorStateHolder.update { it.copy(shizukuStatus = ShizukuStatus.READY) }
            return
        }
        if (bindingInProgress) return
        val ctx = appContext ?: return
        try {
            if (!Shizuku.pingBinder() || Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                return
            }
            bindingInProgress = true
            MirrorStateHolder.update { it.copy(shizukuStatus = ShizukuStatus.BINDING) }
            val args = Shizuku.UserServiceArgs(ComponentName(ctx.packageName, MirrorUserService::class.java.name))
                .daemon(false)
                .processNameSuffix("mirror_service")
                .debuggable(BuildConfig.DEBUG)
                .version(BuildConfig.VERSION_CODE)
            Shizuku.bindUserService(args, serviceConnection)
        } catch (t: Throwable) {
            bindingInProgress = false
            Log.e(TAG, "bindUserService failed", t)
            MirrorStateHolder.update {
                it.copy(
                    shizukuStatus = ShizukuStatus.NOT_RUNNING,
                    statusMessage = "Bind failed: ${t.message}"
                )
            }
        }
    }

    fun unbindUserService() {
        val ctx = appContext ?: return
        try {
            val args = Shizuku.UserServiceArgs(ComponentName(ctx.packageName, MirrorUserService::class.java.name))
                .processNameSuffix("mirror_service")
            Shizuku.unbindUserService(args, serviceConnection, true)
        } catch (_: Throwable) {
        }
        userService = null
        bindingInProgress = false
    }

    fun setDozeWhitelist(packageName: String, enabled: Boolean): Boolean {
        val svc = getService() ?: return false
        return try {
            val ok = svc.setDozeWhitelist(packageName, enabled)
            val current = svc.isDozeWhitelisted(packageName)
            MirrorStateHolder.update { it.copy(dozeWhitelisted = current) }
            syncRemoteDebugLogs()
            ok
        } catch (t: Throwable) {
            DebugLog.error("Shizuku", "setDozeWhitelist failed", t)
            false
        }
    }

    fun runEnvironmentProbe(): String {
        val svc = getService()
        if (svc == null) {
            val msg = "Shizuku UserService not bound yet"
            DebugLog.log("Probe", msg)
            return msg
        }
        return try {
            val report = svc.probeDeviceEnvironment().orEmpty()
            DebugLog.setShizukuProbeReport(report)
            syncRemoteDebugLogs()
            report
        } catch (t: Throwable) {
            DebugLog.error("Probe", "probeDeviceEnvironment failed", t)
            "Probe error: ${t.message}"
        }
    }

    fun syncRemoteDebugLogs() {
        val svc = getService() ?: return
        try {
            val logs = svc.debugLogs.orEmpty()
            DebugLog.setRemoteUserServiceLogs(logs)
        } catch (_: Throwable) {
        }
    }

    fun clearAllDebugLogs() {
        try {
            getService()?.clearDebugLogs()
        } catch (_: Throwable) {
        }
        DebugLog.clear()
    }

    fun refreshLaunchableApps(): List<LaunchableApp> {
        val svc = getService() ?: return emptyList()
        return try {
            val raw = svc.listLaunchableApps().orEmpty()
            val parsed = raw.mapNotNull { entry ->
                val idx = entry.indexOf('|')
                if (idx <= 0) null
                else LaunchableApp(entry.substring(0, idx), entry.substring(idx + 1))
            }
            MirrorStateHolder.update { it.copy(launchableApps = parsed) }
            DebugLog.log("Apps", "Loaded ${parsed.size} launchable apps")
            parsed
        } catch (t: Throwable) {
            DebugLog.error("Apps", "listLaunchableApps failed", t)
            emptyList()
        }
    }

    fun launchApp(componentName: String, displayId: Int = -1): Boolean {
        val svc = getService() ?: return false
        return try {
            val ok = svc.launchAppOnDisplay(componentName, displayId)
            syncRemoteDebugLogs()
            ok
        } catch (t: Throwable) {
            DebugLog.error("Apps", "launchApp failed", t)
            false
        }
    }
}
