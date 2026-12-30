package com.admirror.app.shizuku

import android.annotation.SuppressLint
import android.app.Application
import android.app.Instrumentation
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import androidx.annotation.Keep
import com.admirror.app.IMirrorUserService
import com.admirror.app.model.HardwareCodecDetector
import java.io.File
import java.lang.reflect.Method
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.system.exitProcess

@Keep
class MirrorUserService : IMirrorUserService.Stub {

    companion object {
        private const val TAG = "ADMirrorUserService"
        private const val SHELL_PACKAGE_NAME = "com.android.shell"
        private const val CAPTURE_SAMPLE_RATE = 48_000
        private const val CAPTURE_CHANNELS = 2
        private const val BYTES_PER_PCM16_SAMPLE = 2
        private const val PCM16_READ_BYTES = 1024 * CAPTURE_CHANNELS * BYTES_PER_PCM16_SAMPLE
        private const val OPUS_FRAME_BYTES = 960 * CAPTURE_CHANNELS * BYTES_PER_PCM16_SAMPLE
        private const val PCMF32_READ_BYTES = 1024 * CAPTURE_CHANNELS * 4

        const val AUDIO_FMT_PCM16 = 0
        const val AUDIO_FMT_PCMF32 = 1
        const val AUDIO_FMT_OPUS = 2

        const val AUDIO_MODE_AUTO = 0
        const val AUDIO_MODE_POLICY_KEEP_SPEAKER = 1
        const val AUDIO_MODE_POLICY_MUTE_PHONE = 2
        const val AUDIO_MODE_REMOTE_SUBMIX = 3

        const val VIDEO_FLAG_KEYFRAME: Byte = 0x01
        const val VIDEO_FLAG_CONFIG: Byte = 0x02

        private const val INJECT_INPUT_EVENT_MODE_ASYNC = 0

        // Internal DisplayManager flags (exact scrcpy NewDisplayCapture values)
        private const val VD_FLAG_SUPPORTS_TOUCH = 1 shl 6
        private const val VD_FLAG_ROTATES_WITH_CONTENT = 1 shl 7
        private const val VD_FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 shl 8
        private const val VD_FLAG_SHOULD_SHOW_SYSTEM_DECORATIONS = 1 shl 9
        private const val VD_FLAG_TRUSTED = 1 shl 10
        private const val VD_FLAG_OWN_DISPLAY_GROUP = 1 shl 11
        private const val VD_FLAG_ALWAYS_UNLOCKED = 1 shl 12
        private const val VD_FLAG_TOUCH_FEEDBACK_DISABLED = 1 shl 13
        private const val VD_FLAG_OWN_FOCUS = 1 shl 14
        private const val VD_FLAG_DEVICE_DISPLAY_GROUP = 1 shl 15
    }

    private val baseContext: Context?

    @Volatile
    private var fakeContext: Context? = null

    @Volatile
    private var shellWorkaroundsApplied = false

    @Volatile
    private var lastError: String = ""

    private val debugBuffer = ArrayDeque<String>(240)

    // Audio state
    private val audioRunning = AtomicBoolean(false)
    @Volatile
    private var audioThread: Thread? = null
    @Volatile
    private var audioRecord: AudioRecord? = null
    @Volatile
    private var registeredAudioPolicy: Any? = null
    @Volatile
    private var audioFd: ParcelFileDescriptor? = null

    // Video & Display state
    private val videoRunning = AtomicBoolean(false)
    @Volatile
    private var videoThread: Thread? = null
    @Volatile
    private var videoCodec: MediaCodec? = null
    @Volatile
    private var videoInputSurface: Surface? = null
    @Volatile
    private var virtualDisplay: VirtualDisplay? = null
    @Volatile
    private var surfaceControlDisplayToken: IBinder? = null
    @Volatile
    private var videoFd: ParcelFileDescriptor? = null
    @Volatile
    private var activeVideoDisplayId: Int = Display.DEFAULT_DISPLAY
    @Volatile
    private var activeVideoDisplayUniqueId: String? = null
    @Volatile
    private var isCustomVirtualDisplay: Boolean = false
    @Volatile
    private var customDisplayWidth: Int = 0
    @Volatile
    private var customDisplayHeight: Int = 0

    // Input & Gamepad state
    @Volatile
    private var inputManagerObj: Any? = null
    @Volatile
    private var injectInputEventMethod: Method? = null
    @Volatile
    private var touchDownTime: Long = 0L
    private val keyCharMap: KeyCharacterMap by lazy {
        KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD)
    }
    private val uhidGamepad = UhidGamepad { msg -> dlog(msg) }
    @Volatile
    private var lastFallbackButtonsMask: Int = 0

    @Keep
    constructor() {
        this.baseContext = obtainSystemContext()
        dlog("MirrorUserService() initialized uid=${Process.myUid()} pid=${Process.myPid()}")
    }

    @Keep
    constructor(context: Context) {
        this.baseContext = context
        dlog("MirrorUserService(ctx) initialized uid=${Process.myUid()} pid=${Process.myPid()} ctxPkg=${context.packageName}")
    }

    @Synchronized
    private fun dlog(msg: String) {
        Log.i(TAG, msg)
        val ts = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
        if (debugBuffer.size >= 240) debugBuffer.removeFirst()
        debugBuffer.addLast("[$ts] [UserSvc] $msg")
    }

    @Synchronized
    override fun getDebugLogs(): String = debugBuffer.joinToString("\n")

    @Synchronized
    override fun clearDebugLogs() {
        debugBuffer.clear()
    }

    override fun destroy() {
        dlog("destroy() called")
        uhidGamepad.close()
        stopVideo()
        stopAudio()
        exitProcess(0)
    }

    override fun getLastError(): String = lastError

    override fun getActiveVideoDisplayId(): Int = activeVideoDisplayId

    @SuppressLint("PrivateApi")
    private fun obtainSystemContext(): Context? {
        return try {
            val activityThreadClass = Class.forName("android.app.ActivityThread")
            val currentMethod = activityThreadClass.getDeclaredMethod("currentActivityThread")
            var thread = currentMethod.invoke(null)
            if (thread == null) {
                val systemMain = activityThreadClass.getDeclaredMethod("systemMain")
                thread = systemMain.invoke(null)
            }
            val getSystemContext = activityThreadClass.getDeclaredMethod("getSystemContext")
            getSystemContext.invoke(thread) as? Context
        } catch (t: Throwable) {
            dlog("obtainSystemContext failed: ${t.message}")
            null
        }
    }

    @Synchronized
    private fun getShellFakeContext(): Context {
        fakeContext?.let { return it }
        val base = obtainSystemContext() ?: baseContext
            ?: throw IllegalStateException("No system context available")
        val targetPkg = if (Process.myUid() == Process.SHELL_UID) SHELL_PACKAGE_NAME else "android"
        val uid = Process.myUid()

        val wrapped = object : ContextWrapper(base) {
            override fun getPackageName(): String = targetPkg
            override fun getOpPackageName(): String = targetPkg
            override fun getApplicationContext(): Context = this

            override fun getAttributionSource(): AttributionSource {
                return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    AttributionSource.Builder(uid)
                        .setPackageName(targetPkg)
                        .build()
                } else {
                    super.getAttributionSource()
                }
            }

            override fun createPackageContext(packageName: String?, flags: Int): Context = this
        }
        fakeContext = wrapped
        return wrapped
    }

    @Synchronized
    @SuppressLint("PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi", "SoonBlockedPrivateApi")
    private fun ensureShellWorkarounds() {
        if (shellWorkaroundsApplied) return
        shellWorkaroundsApplied = true
        val ctx = getShellFakeContext()
        val targetPkg = if (Process.myUid() == Process.SHELL_UID) SHELL_PACKAGE_NAME else "android"

        try {
            val atClass = Class.forName("android.app.ActivityThread")
            var at = atClass.getDeclaredMethod("currentActivityThread").invoke(null)
            if (at == null) {
                at = atClass.getDeclaredMethod("systemMain").invoke(null)
            }
            if (at == null) return

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try {
                    val cfgField = atClass.getDeclaredField("mConfigurationController")
                    cfgField.isAccessible = true
                    if (cfgField.get(at) == null) {
                        val cfgClass = Class.forName("android.app.ConfigurationController")
                        val atInternalClass = Class.forName("android.app.ActivityThreadInternal")
                        val ctor = cfgClass.getDeclaredConstructor(atInternalClass)
                        ctor.isAccessible = true
                        cfgField.set(at, ctor.newInstance(at))
                    }
                } catch (_: Throwable) {
                }
            }

            try {
                val appBindDataClass = Class.forName("android.app.ActivityThread\$AppBindData")
                val ctor = appBindDataClass.getDeclaredConstructor()
                ctor.isAccessible = true
                val bindData = ctor.newInstance()
                val appInfo = ApplicationInfo().apply { packageName = targetPkg }
                val appInfoField = appBindDataClass.getDeclaredField("appInfo")
                appInfoField.isAccessible = true
                appInfoField.set(bindData, appInfo)
                val boundField = atClass.getDeclaredField("mBoundApplication")
                boundField.isAccessible = true
                boundField.set(at, bindData)
            } catch (t: Throwable) {
                dlog("fillAppInfo skipped: ${t.message}")
            }

            try {
                val app = Instrumentation.newApplication(Application::class.java, ctx)
                val initAppField = atClass.getDeclaredField("mInitialApplication")
                initAppField.isAccessible = true
                initAppField.set(at, app)
            } catch (t: Throwable) {
                dlog("fillAppContext skipped: ${t.message}")
            }
            dlog("Shell workarounds applied (targetPkg=$targetPkg, uid=${Process.myUid()})")
        } catch (t: Throwable) {
            dlog("ensureShellWorkarounds warning: ${t.message}")
        }
    }

    // ==================== SHIZUKU DEVICE / AUDIO / VIDEO / INPUT / UHID PROBE ====================

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    override fun probeDeviceEnvironment(): String {
        ensureShellWorkarounds()
        val sb = StringBuilder()
        val ctx = getShellFakeContext()

        sb.appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (brand=${Build.BRAND}, device=${Build.DEVICE}, product=${Build.PRODUCT})")
        sb.appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), build=${Build.DISPLAY}")
        sb.appendLine("Fingerprint: ${Build.FINGERPRINT}")
        val selinux = try {
            File("/proc/self/attr/current").readText().replace("\u0000", "").trim()
        } catch (_: Throwable) {
            "unknown"
        }
        sb.appendLine("Process: uid=${Process.myUid()} pid=${Process.myPid()} selinux=$selinux")

        val perms = listOf(
            "android.permission.CAPTURE_AUDIO_OUTPUT",
            "android.permission.CAPTURE_VOICE_COMMUNICATION_OUTPUT",
            "android.permission.MODIFY_AUDIO_ROUTING",
            "android.permission.RECORD_AUDIO",
            "android.permission.CAPTURE_VIDEO_OUTPUT",
            "android.permission.INJECT_EVENTS",
            "android.permission.ADD_TRUSTED_DISPLAY"
        )
        sb.appendLine("Permissions:")
        for (p in perms) {
            val res = try {
                if (ctx.checkPermission(p, Process.myPid(), Process.myUid()) == PackageManager.PERMISSION_GRANTED) "GRANTED" else "DENIED"
            } catch (t: Throwable) { "ERR(${t.message})" }
            sb.appendLine("  - $p: $res")
        }

        val inputReady = ensureInputInjector()
        val uhidFile = File("/dev/uhid")
        sb.appendLine("Input Injection: ready=$inputReady (${inputManagerObj?.javaClass?.simpleName ?: "none"})")
        sb.appendLine("UHID Gamepad (/dev/uhid): exists=${uhidFile.exists()} read=${uhidFile.canRead()} write=${uhidFile.canWrite()}")

        sb.appendLine("Displays:")
        try {
            val dmgClass = Class.forName("android.hardware.display.DisplayManagerGlobal")
            val dmg = dmgClass.getDeclaredMethod("getInstance").invoke(null)
            val ids = dmgClass.getMethod("getDisplayIds").invoke(dmg) as? IntArray ?: intArrayOf(0)
            for (id in ids) {
                val info = dmgClass.getMethod("getDisplayInfo", Int::class.javaPrimitiveType).invoke(dmg, id)
                if (info != null) {
                    val w = info.javaClass.getField("logicalWidth").getInt(info)
                    val h = info.javaClass.getField("logicalHeight").getInt(info)
                    val rot = info.javaClass.getField("rotation").getInt(info)
                    val flags = info.javaClass.getField("flags").getInt(info)
                    val name = info.javaClass.getField("name").get(info)
                    sb.appendLine("  - id=$id name=\"$name\" ${w}x${h} rot=$rot flags=0x${flags.toString(16)}")
                }
            }
        } catch (t: Throwable) {
            sb.appendLine("  DisplayManagerGlobal error: ${t.message}")
        }

        sb.appendLine("Hardware Video Encoders:")
        try {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            for (info in list.codecInfos) {
                if (!info.isEncoder) continue
                val videoTypes = info.supportedTypes.filter { it.startsWith("video/", ignoreCase = true) }
                if (videoTypes.isNotEmpty() && info.isHardwareAccelerated && !info.isSoftwareOnly) {
                    sb.appendLine("  - ${info.name} [alias=${info.isAlias}] types=${videoTypes.joinToString(",")}")
                }
            }
            val opusEnc = list.codecInfos.firstOrNull { info ->
                info.isEncoder && info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_AUDIO_OPUS, ignoreCase = true) }
            }
            sb.appendLine("Audio Opus Encoder: ${opusEnc?.name ?: "unavailable"}")
        } catch (t: Throwable) {
            sb.appendLine("  MediaCodecList error: ${t.message}")
        }

        sb.appendLine("Audio Subsystem:")
        try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (am != null) {
                val outs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                sb.appendLine("  Outputs (${outs.size}): " + outs.joinToString(", ") {
                    "${it.productName}(type=${audioDeviceTypeName(it.type)},id=${it.id})"
                })
                val ins = am.getDevices(AudioManager.GET_DEVICES_INPUTS)
                sb.appendLine("  Inputs (${ins.size}): " + ins.joinToString(", ") {
                    "${it.productName}(type=${audioDeviceTypeName(it.type)},id=${it.id})"
                })
            }
        } catch (t: Throwable) {
            sb.appendLine("  AudioManager devices error: ${t.message}")
        }

        val report = sb.toString().replace("\u0000", "").trim()
        dlog("Device environment probe completed (${report.length} chars)")
        return report
    }

    private fun audioDeviceTypeName(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "SPEAKER"
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "EARPIECE"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "HEADSET"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "HEADPHONES"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "BT_A2DP"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "BT_SCO"
        AudioDeviceInfo.TYPE_USB_DEVICE -> "USB_DEV"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "USB_HEADSET"
        AudioDeviceInfo.TYPE_REMOTE_SUBMIX -> "REMOTE_SUBMIX"
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "MIC"
        AudioDeviceInfo.TYPE_TELEPHONY -> "TELEPHONY"
        else -> "TYPE_$type"
    }

    // ==================== LAUNCHABLE APPS & LAUNCH ON VIRTUAL DISPLAY ====================

    override fun listLaunchableApps(): Array<String> {
        return try {
            val ctx = getShellFakeContext()
            val pm = ctx.packageManager
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolved = pm.queryIntentActivities(intent, 0)
            resolved.mapNotNull { ri ->
                val ai = ri.activityInfo ?: return@mapNotNull null
                val label = ri.loadLabel(pm)?.toString()?.replace("|", " ")?.trim()
                    ?.ifEmpty { ai.packageName } ?: ai.packageName
                val component = "${ai.packageName}/${ai.name}"
                "$label|$component"
            }.distinctBy { it.substringAfter("|") }
                .sortedBy { it.substringBefore("|").lowercase(Locale.US) }
                .toTypedArray()
        } catch (t: Throwable) {
            dlog("listLaunchableApps failed: ${t.message}")
            emptyArray()
        }
    }

    override fun launchAppOnDisplay(componentName: String?, displayId: Int): Boolean {
        if (componentName.isNullOrBlank()) return false
        val targetDisplay = if (displayId >= 0) displayId else activeVideoDisplayId
        return try {
            val cmd = arrayOf(
                "am", "start",
                "--display", targetDisplay.toString(),
                "-f", "0x10200000", // FLAG_ACTIVITY_NEW_TASK | FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
                "-n", componentName
            )
            val proc = Runtime.getRuntime().exec(cmd)
            val out = proc.inputStream.bufferedReader().readText().trim()
            val err = proc.errorStream.bufferedReader().readText().trim()
            val rc = proc.waitFor()
            dlog("launchApp($componentName -> display=$targetDisplay): rc=$rc out='$out' err='$err'")
            rc == 0
        } catch (t: Throwable) {
            dlog("launchAppOnDisplay failed: ${t.message}")
            false
        }
    }

    // ==================== PRIVILEGED INPUT INJECTION (TOUCH / SCROLL / KEY / GAMEPAD) ====================

    @Synchronized
    @SuppressLint("PrivateApi")
    private fun ensureInputInjector(): Boolean {
        if (inputManagerObj != null && injectInputEventMethod != null) return true
        val classNames = listOf(
            "android.hardware.input.InputManagerGlobal",
            "android.hardware.input.InputManager"
        )
        for (clsName in classNames) {
            try {
                val cls = Class.forName(clsName)
                val instance = cls.getDeclaredMethod("getInstance").invoke(null) ?: continue
                val method = cls.getMethod(
                    "injectInputEvent",
                    InputEvent::class.java,
                    Int::class.javaPrimitiveType
                )
                inputManagerObj = instance
                injectInputEventMethod = method
                dlog("Input injector initialized via $clsName")
                return true
            } catch (_: Throwable) {
            }
        }
        dlog("Input injector unavailable on this device")
        return false
    }

    @SuppressLint("PrivateApi")
    private fun applyDisplayId(event: InputEvent, displayId: Int) {
        if (displayId <= 0) return
        try {
            InputEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType)
                .invoke(event, displayId)
        } catch (_: Throwable) {
        }
    }

    private fun injectEvent(event: InputEvent): Boolean {
        if (!ensureInputInjector()) return false
        applyDisplayId(event, activeVideoDisplayId)
        return try {
            val res = injectInputEventMethod!!.invoke(inputManagerObj, event, INJECT_INPUT_EVENT_MODE_ASYNC)
            (res as? Boolean) ?: true
        } catch (t: Throwable) {
            val root = t.cause ?: t
            dlog("injectInputEvent failed: ${root.javaClass.simpleName}: ${root.message}")
            false
        }
    }

    private fun getActiveInputDimensions(): Pair<Int, Int> {
        if (isCustomVirtualDisplay && customDisplayWidth > 0 && customDisplayHeight > 0) {
            return customDisplayWidth to customDisplayHeight
        }
        val info = getDisplayInfoFor(activeVideoDisplayId)
        return info[0] to info[1]
    }

    override fun injectTouch(action: Int, normX: Float, normY: Float): Boolean {
        val (w, h) = getActiveInputDimensions()
        val x = normX.coerceIn(0f, 1f) * w
        val y = normY.coerceIn(0f, 1f) * h
        val now = SystemClock.uptimeMillis()

        val motionAction = when (action) {
            0 -> {
                touchDownTime = now
                MotionEvent.ACTION_DOWN
            }
            1 -> MotionEvent.ACTION_UP
            2 -> MotionEvent.ACTION_MOVE
            else -> MotionEvent.ACTION_CANCEL
        }
        val downTime = if (touchDownTime > 0L) touchDownTime else now

        val props = arrayOf(MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_FINGER
        })
        val coords = arrayOf(MotionEvent.PointerCoords().apply {
            this.x = x
            this.y = y
            pressure = if (motionAction == MotionEvent.ACTION_UP || motionAction == MotionEvent.ACTION_CANCEL) 0f else 1f
            size = 1f
        })

        val event = MotionEvent.obtain(
            downTime, now, motionAction, 1, props, coords,
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0
        )
        return try {
            injectEvent(event)
        } finally {
            event.recycle()
        }
    }

    override fun injectScroll(normX: Float, normY: Float, hScroll: Float, vScroll: Float): Boolean {
        val (w, h) = getActiveInputDimensions()
        val x = normX.coerceIn(0f, 1f) * w
        val y = normY.coerceIn(0f, 1f) * h
        val now = SystemClock.uptimeMillis()

        val props = arrayOf(MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_MOUSE
        })
        val coords = arrayOf(MotionEvent.PointerCoords().apply {
            this.x = x
            this.y = y
            setAxisValue(MotionEvent.AXIS_HSCROLL, hScroll)
            setAxisValue(MotionEvent.AXIS_VSCROLL, vScroll)
        })

        val event = MotionEvent.obtain(
            now, now, MotionEvent.ACTION_SCROLL, 1, props, coords,
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0
        )
        return try {
            injectEvent(event)
        } finally {
            event.recycle()
        }
    }

    override fun injectKey(keyCode: Int, metaState: Int): Boolean {
        val now = SystemClock.uptimeMillis()
        val down = KeyEvent(
            now, now, KeyEvent.ACTION_DOWN, keyCode, 0, metaState,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD
        )
        val up = KeyEvent(
            now, now + 10, KeyEvent.ACTION_UP, keyCode, 0, metaState,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD
        )
        return injectEvent(down) && injectEvent(up)
    }

    override fun injectText(text: String?): Boolean {
        if (text.isNullOrEmpty()) return false
        val events = keyCharMap.getEvents(text.toCharArray()) ?: return false
        var ok = true
        for (ev in events) {
            if (!injectEvent(ev)) ok = false
        }
        return ok
    }

    // Gamepad: Primary = real kernel /dev/uhid Xbox 360 HID gamepad; Fallback = InputManager SOURCE_GAMEPAD/JOYSTICK
    override fun sendGamepadState(
        lx: Float, ly: Float,
        rx: Float, ry: Float,
        l2: Float, r2: Float,
        buttonsMask: Int,
        hat: Int
    ): Boolean {
        val targetUniqueId = if (isCustomVirtualDisplay) activeVideoDisplayUniqueId else null
        if (uhidGamepad.ensureOpen(targetUniqueId)) {
            return uhidGamepad.sendReport(lx, ly, rx, ry, l2, r2, buttonsMask, hat)
        }
        // Fallback: InputManagerGlobal.injectInputEvent
        return injectGamepadFallback(lx, ly, rx, ry, l2, r2, buttonsMask, hat)
    }

    override fun disconnectGamepad() {
        uhidGamepad.close()
        if (lastFallbackButtonsMask != 0) {
            injectGamepadFallback(0f, 0f, 0f, 0f, 0f, 0f, 0, 0)
        }
    }

    private fun injectGamepadFallback(
        lx: Float, ly: Float,
        rx: Float, ry: Float,
        l2: Float, r2: Float,
        buttonsMask: Int,
        hat: Int
    ): Boolean {
        val now = SystemClock.uptimeMillis()

        // Button edge changes -> KeyEvent (SOURCE_GAMEPAD)
        val buttonMap = arrayOf(
            0x0001 to KeyEvent.KEYCODE_BUTTON_A,
            0x0002 to KeyEvent.KEYCODE_BUTTON_B,
            0x0008 to KeyEvent.KEYCODE_BUTTON_X,
            0x0010 to KeyEvent.KEYCODE_BUTTON_Y,
            0x0040 to KeyEvent.KEYCODE_BUTTON_L1,
            0x0080 to KeyEvent.KEYCODE_BUTTON_R1,
            0x0400 to KeyEvent.KEYCODE_BUTTON_SELECT,
            0x0800 to KeyEvent.KEYCODE_BUTTON_START,
            0x1000 to KeyEvent.KEYCODE_BUTTON_MODE,
            0x2000 to KeyEvent.KEYCODE_BUTTON_THUMBL,
            0x4000 to KeyEvent.KEYCODE_BUTTON_THUMBR
        )
        val diff = lastFallbackButtonsMask xor buttonsMask
        if (diff != 0) {
            for ((bit, keyCode) in buttonMap) {
                if ((diff and bit) != 0) {
                    val action = if ((buttonsMask and bit) != 0) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP
                    val ke = KeyEvent(
                        now, now, action, keyCode, 0, 0,
                        KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_GAMEPAD
                    )
                    injectEvent(ke)
                }
            }
            lastFallbackButtonsMask = buttonsMask
        }

        // Hat switch (1..8) -> AXIS_HAT_X / AXIS_HAT_Y
        val hatX = when (hat) {
            2, 3, 4 -> 1f
            6, 7, 8 -> -1f
            else -> 0f
        }
        val hatY = when (hat) {
            8, 1, 2 -> -1f
            4, 5, 6 -> 1f
            else -> 0f
        }

        val props = arrayOf(MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_UNKNOWN
        })
        val coords = arrayOf(MotionEvent.PointerCoords().apply {
            setAxisValue(MotionEvent.AXIS_X, lx.coerceIn(-1f, 1f))
            setAxisValue(MotionEvent.AXIS_Y, ly.coerceIn(-1f, 1f))
            setAxisValue(MotionEvent.AXIS_Z, rx.coerceIn(-1f, 1f))
            setAxisValue(MotionEvent.AXIS_RZ, ry.coerceIn(-1f, 1f))
            setAxisValue(MotionEvent.AXIS_LTRIGGER, l2.coerceIn(0f, 1f))
            setAxisValue(MotionEvent.AXIS_BRAKE, l2.coerceIn(0f, 1f))
            setAxisValue(MotionEvent.AXIS_RTRIGGER, r2.coerceIn(0f, 1f))
            setAxisValue(MotionEvent.AXIS_GAS, r2.coerceIn(0f, 1f))
            setAxisValue(MotionEvent.AXIS_HAT_X, hatX)
            setAxisValue(MotionEvent.AXIS_HAT_Y, hatY)
        })

        val ev = MotionEvent.obtain(
            now, now, MotionEvent.ACTION_MOVE, 1, props, coords,
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_JOYSTICK, 0
        )
        return try {
            injectEvent(ev)
        } finally {
            ev.recycle()
        }
    }

    // ==================== PRIVILEGED AUDIO CAPTURE (PCM16 / PCM FLOAT32 / OPUS) ====================

    @SuppressLint("MissingPermission")
    override fun startAudio(
        writeFd: ParcelFileDescriptor?,
        audioMode: Int,
        formatCode: Int,
        targetSampleRate: Int,
        targetChannels: Int,
        opusBitrateBps: Int
    ): Boolean {
        if (writeFd == null) {
            lastError = "Audio pipe FD is null"
            dlog(lastError)
            return false
        }
        stopAudio()
        ensureShellWorkarounds()
        dlog("startAudio(mode=$audioMode fmt=$formatCode sr=$targetSampleRate ch=$targetChannels opusBr=$opusBitrateBps)")

        val shellCtx = getShellFakeContext()
        val wantFloatCapture = (formatCode == AUDIO_FMT_PCMF32)
        val captureEncoding = if (wantFloatCapture) AudioFormat.ENCODING_PCM_FLOAT else AudioFormat.ENCODING_PCM_16BIT

        var captureFormat = AudioFormat.Builder()
            .setEncoding(captureEncoding)
            .setSampleRate(CAPTURE_SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()

        var actualCaptureEncoding = captureEncoding
        var recResult = openPrivilegedAudioRecord(shellCtx, captureFormat, audioMode)

        if (recResult == null && wantFloatCapture) {
            dlog("Native ENCODING_PCM_FLOAT unsupported by HAL; falling back to PCM16 -> Float32 conversion")
            actualCaptureEncoding = AudioFormat.ENCODING_PCM_16BIT
            captureFormat = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(CAPTURE_SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()
            recResult = openPrivilegedAudioRecord(shellCtx, captureFormat, audioMode)
        }

        if (recResult == null) {
            try { writeFd.close() } catch (_: Throwable) {}
            return false
        }

        val (record, policy, captureMode) = recResult

        var opusEncoder: MediaCodec? = null
        var effectiveFormatCode = formatCode
        var effectiveSampleRate = if (targetSampleRate == 24_000 && formatCode == AUDIO_FMT_PCM16) 24_000 else CAPTURE_SAMPLE_RATE
        var effectiveChannels = if (targetChannels == 1 && formatCode == AUDIO_FMT_PCM16) 1 else 2

        if (formatCode == AUDIO_FMT_OPUS) {
            opusEncoder = createOpusEncoder(opusBitrateBps.coerceIn(32_000, 320_000))
            if (opusEncoder == null) {
                dlog("Opus MediaCodec unavailable — falling back to PCM16 48kHz Stereo")
                effectiveFormatCode = AUDIO_FMT_PCM16
                effectiveSampleRate = CAPTURE_SAMPLE_RATE
                effectiveChannels = 2
            } else {
                effectiveSampleRate = CAPTURE_SAMPLE_RATE
                effectiveChannels = 2
            }
        }

        audioRecord = record
        registeredAudioPolicy = policy
        audioFd = writeFd
        audioRunning.set(true)
        val fmtLabel = when (effectiveFormatCode) {
            AUDIO_FMT_OPUS -> "Opus ${opusBitrateBps / 1000}kbps"
            AUDIO_FMT_PCMF32 -> "PCM32F 48kHz"
            else -> "PCM16 ${effectiveSampleRate / 1000}kHz ${if (effectiveChannels == 1) "Mono" else "Stereo"}"
        }
        lastError = "Audio OK ($captureMode · $fmtLabel)"
        dlog("Audio streaming started: $lastError")

        val thread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val out = ParcelFileDescriptor.AutoCloseOutputStream(writeFd)
            val header = ByteBuffer.allocate(20).order(ByteOrder.BIG_ENDIAN)

            fun writeAudioPacket(fmt: Int, ch: Int, flags: Int, sr: Int, tsUs: Long, payload: ByteArray, len: Int) {
                header.clear()
                header.put(fmt.toByte())
                header.put(ch.toByte())
                header.put(flags.toByte())
                header.put(0)
                header.putInt(sr)
                header.putLong(tsUs)
                header.putInt(len)
                out.write(header.array(), 0, 20)
                out.write(payload, 0, len)
            }

            var readCount = 0L
            var totalBytes = 0L
            var lastLogMs = System.currentTimeMillis()
            val enc = opusEncoder

            try {
                if (enc != null) {
                    enc.start()
                    val pcmBuf = ByteArray(OPUS_FRAME_BYTES)
                    val outInfo = MediaCodec.BufferInfo()
                    var ptsUs = 0L
                    while (audioRunning.get()) {
                        var filled = 0
                        while (filled < OPUS_FRAME_BYTES && audioRunning.get()) {
                            val r = record.read(pcmBuf, filled, OPUS_FRAME_BYTES - filled, AudioRecord.READ_BLOCKING)
                            if (r > 0) filled += r else if (r < 0) break
                        }
                        if (filled < OPUS_FRAME_BYTES) break

                        val inIdx = enc.dequeueInputBuffer(15_000L)
                        if (inIdx >= 0) {
                            val inBuf = enc.getInputBuffer(inIdx)
                            inBuf?.clear()
                            inBuf?.put(pcmBuf, 0, filled)
                            enc.queueInputBuffer(inIdx, 0, filled, ptsUs, 0)
                            ptsUs += 20_000L
                        }

                        while (audioRunning.get()) {
                            val outIdx = enc.dequeueOutputBuffer(outInfo, 0L)
                            if (outIdx >= 0) {
                                try {
                                    val outBuf = enc.getOutputBuffer(outIdx)
                                    val isCfg = (outInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                                    if (outBuf != null && outInfo.size > 0 && !isCfg) {
                                        outBuf.position(outInfo.offset)
                                        outBuf.limit(outInfo.offset + outInfo.size)
                                        val opusBytes = ByteArray(outInfo.size)
                                        outBuf.get(opusBytes)
                                        writeAudioPacket(AUDIO_FMT_OPUS, 2, 0, CAPTURE_SAMPLE_RATE, outInfo.presentationTimeUs, opusBytes, opusBytes.size)
                                        readCount++
                                        totalBytes += opusBytes.size
                                    }
                                } finally {
                                    enc.releaseOutputBuffer(outIdx, false)
                                }
                            } else break
                        }

                        val now = System.currentTimeMillis()
                        if (now - lastLogMs >= 5000L) {
                            dlog("Audio Opus stats ($captureMode): frames=$readCount totalKB=${totalBytes / 1024}")
                            lastLogMs = now
                        }
                    }
                } else if (actualCaptureEncoding == AudioFormat.ENCODING_PCM_FLOAT) {
                    val directBuf = ByteBuffer.allocateDirect(PCMF32_READ_BYTES)
                    val copyBuf = ByteArray(PCMF32_READ_BYTES)
                    while (audioRunning.get()) {
                        directBuf.clear()
                        val read = record.read(directBuf, PCMF32_READ_BYTES)
                        if (read > 0) {
                            directBuf.position(0)
                            directBuf.get(copyBuf, 0, read)
                            writeAudioPacket(AUDIO_FMT_PCMF32, 2, 0, CAPTURE_SAMPLE_RATE, System.nanoTime() / 1000L, copyBuf, read)
                            readCount++
                            totalBytes += read
                        } else if (read < 0) break
                    }
                } else {
                    val directBuf = ByteBuffer.allocateDirect(PCM16_READ_BYTES)
                    val rawBuf = ByteArray(PCM16_READ_BYTES)
                    val procBuf = ByteArray(PCM16_READ_BYTES * 2)
                    var windowPeak = 0

                    while (audioRunning.get()) {
                        directBuf.clear()
                        val read = record.read(directBuf, PCM16_READ_BYTES)
                        if (read > 0) {
                            directBuf.position(0)
                            directBuf.get(rawBuf, 0, read)

                            var i = 0
                            while (i + 1 < read) {
                                val s = (rawBuf[i + 1].toInt() shl 8) or (rawBuf[i].toInt() and 0xFF)
                                val a = abs(s)
                                if (a > windowPeak) windowPeak = a
                                i += 8
                            }

                            val tsUs = System.nanoTime() / 1000L
                            when {
                                effectiveFormatCode == AUDIO_FMT_PCMF32 -> {
                                    val samples = read / 2
                                    val outBb = ByteBuffer.wrap(procBuf, 0, samples * 4).order(ByteOrder.LITTLE_ENDIAN)
                                    for (sIdx in 0 until samples) {
                                        val sample = ((rawBuf[sIdx * 2 + 1].toInt() shl 8) or (rawBuf[sIdx * 2].toInt() and 0xFF)).toShort()
                                        outBb.putFloat(sample / 32768.0f)
                                    }
                                    writeAudioPacket(AUDIO_FMT_PCMF32, 2, 0, CAPTURE_SAMPLE_RATE, tsUs, procBuf, samples * 4)
                                }
                                effectiveSampleRate == 24_000 -> {
                                    val outFrames = (read / 4) / 2
                                    var outPos = 0
                                    for (f in 0 until outFrames) {
                                        val b0 = (f * 2) * 4
                                        val b1 = b0 + 4
                                        val l0 = ((rawBuf[b0 + 1].toInt() shl 8) or (rawBuf[b0].toInt() and 0xFF)).toShort().toInt()
                                        val r0 = ((rawBuf[b0 + 3].toInt() shl 8) or (rawBuf[b0 + 2].toInt() and 0xFF)).toShort().toInt()
                                        val l1 = ((rawBuf[b1 + 1].toInt() shl 8) or (rawBuf[b1].toInt() and 0xFF)).toShort().toInt()
                                        val r1 = ((rawBuf[b1 + 3].toInt() shl 8) or (rawBuf[b1 + 2].toInt() and 0xFF)).toShort().toInt()
                                        val lAvg = (l0 + l1) shr 1
                                        val rAvg = (r0 + r1) shr 1
                                        procBuf[outPos++] = (lAvg and 0xFF).toByte()
                                        procBuf[outPos++] = ((lAvg shr 8) and 0xFF).toByte()
                                        procBuf[outPos++] = (rAvg and 0xFF).toByte()
                                        procBuf[outPos++] = ((rAvg shr 8) and 0xFF).toByte()
                                    }
                                    writeAudioPacket(AUDIO_FMT_PCM16, 2, 0, 24_000, tsUs, procBuf, outPos)
                                }
                                effectiveChannels == 1 -> {
                                    val inFrames = read / 4
                                    var outPos = 0
                                    for (f in 0 until inFrames) {
                                        val b = f * 4
                                        val l = ((rawBuf[b + 1].toInt() shl 8) or (rawBuf[b].toInt() and 0xFF)).toShort().toInt()
                                        val r = ((rawBuf[b + 3].toInt() shl 8) or (rawBuf[b + 2].toInt() and 0xFF)).toShort().toInt()
                                        val mono = (l + r) shr 1
                                        procBuf[outPos++] = (mono and 0xFF).toByte()
                                        procBuf[outPos++] = ((mono shr 8) and 0xFF).toByte()
                                    }
                                    writeAudioPacket(AUDIO_FMT_PCM16, 1, 0, CAPTURE_SAMPLE_RATE, tsUs, procBuf, outPos)
                                }
                                else -> {
                                    writeAudioPacket(AUDIO_FMT_PCM16, 2, 0, CAPTURE_SAMPLE_RATE, tsUs, rawBuf, read)
                                }
                            }

                            readCount++
                            totalBytes += read
                            if (readCount <= 2) {
                                dlog("Audio read #$readCount ($captureMode): $read bytes, peak=$windowPeak")
                            } else {
                                val now = System.currentTimeMillis()
                                if (now - lastLogMs >= 5000L) {
                                    dlog("Audio stats ($captureMode · $fmtLabel): packets=$readCount totalKB=${totalBytes / 1024} peak=$windowPeak")
                                    windowPeak = 0
                                    lastLogMs = now
                                }
                            }
                        } else if (read == 0) {
                            Thread.sleep(5)
                        } else {
                            lastError = "AudioRecord.read returned $read ($captureMode)"
                            dlog(lastError)
                            break
                        }
                    }
                }
            } catch (t: Throwable) {
                if (audioRunning.get()) {
                    lastError = "Audio loop error ($captureMode): ${t.javaClass.simpleName}: ${t.message}"
                    dlog(lastError)
                }
            } finally {
                try { enc?.stop() } catch (_: Throwable) {}
                try { enc?.release() } catch (_: Throwable) {}
                dlog("Audio loop exited ($captureMode), packets=$readCount, totalKB=${totalBytes / 1024}")
                try { out.close() } catch (_: Throwable) {}
                cleanupAudioResources()
            }
        }, "ADMirror-AudioCapture")
        audioThread = thread
        thread.start()
        return true
    }

    private fun createOpusEncoder(bitrateBps: Int): MediaCodec? {
        return try {
            val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
            val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, CAPTURE_SAMPLE_RATE, 2).apply {
                setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            }
            codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            dlog("Configured Opus encoder ${codec.name} @ ${bitrateBps / 1000} kbps")
            codec
        } catch (t: Throwable) {
            dlog("Opus encoder init failed: ${t.message}")
            null
        }
    }

    @SuppressLint("MissingPermission")
    private fun openPrivilegedAudioRecord(
        shellCtx: Context,
        format: AudioFormat,
        audioMode: Int
    ): Triple<AudioRecord, Any?, String>? {
        val minBuf = AudioRecord.getMinBufferSize(
            format.sampleRate,
            AudioFormat.CHANNEL_IN_STEREO,
            format.encoding
        ).coerceAtLeast(PCM16_READ_BYTES * 2)

        val strategies = when (audioMode) {
            AUDIO_MODE_POLICY_KEEP_SPEAKER -> listOf("POLICY_RENDER")
            AUDIO_MODE_POLICY_MUTE_PHONE -> listOf("POLICY_LOOPBACK")
            AUDIO_MODE_REMOTE_SUBMIX -> listOf("REMOTE_SUBMIX")
            else -> buildList {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    add("POLICY_RENDER")
                    add("POLICY_LOOPBACK")
                }
                add("REMOTE_SUBMIX")
            }
        }

        val errors = mutableListOf<String>()
        for (strategy in strategies) {
            dlog("Trying audio strategy: $strategy (enc=${format.encoding})")
            var candidateRecord: AudioRecord? = null
            var candidatePolicy: Any? = null

            when (strategy) {
                "POLICY_RENDER" -> {
                    val res = tryCreateAudioPolicyRecord(shellCtx, format, "ROUTE_FLAG_LOOP_BACK_RENDER", errors)
                    if (res != null) { candidateRecord = res.first; candidatePolicy = res.second }
                }
                "POLICY_LOOPBACK" -> {
                    val res = tryCreateAudioPolicyRecord(shellCtx, format, "ROUTE_FLAG_LOOP_BACK", errors)
                    if (res != null) { candidateRecord = res.first; candidatePolicy = res.second }
                }
                "REMOTE_SUBMIX" -> {
                    candidateRecord = tryCreateRemoteSubmixRecord(shellCtx, format, minBuf * 4, errors)
                }
            }

            if (candidateRecord == null) continue
            if (candidateRecord.state != AudioRecord.STATE_INITIALIZED) {
                errors.add("$strategy: state=${candidateRecord.state}")
                try { candidateRecord.release() } catch (_: Throwable) {}
                unregisterAudioPolicy(candidatePolicy)
                continue
            }

            try {
                candidateRecord.startRecording()
                val recState = candidateRecord.recordingState
                dlog("$strategy: startRecording() done, recordingState=$recState, session=${candidateRecord.audioSessionId}")
                if (recState != AudioRecord.RECORDSTATE_RECORDING) {
                    errors.add("$strategy: recordingState=$recState")
                    try { candidateRecord.release() } catch (_: Throwable) {}
                    unregisterAudioPolicy(candidatePolicy)
                    continue
                }
                return Triple(candidateRecord, candidatePolicy, strategy)
            } catch (t: Throwable) {
                errors.add("$strategy startRecording threw: ${t.message}")
                try { candidateRecord.release() } catch (_: Throwable) {}
                unregisterAudioPolicy(candidatePolicy)
            }
        }
        lastError = "Audio init failed: ${errors.joinToString(" | ").ifEmpty { "no strategy succeeded" }}"
        dlog(lastError)
        return null
    }

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    private fun tryCreateAudioPolicyRecord(
        ctx: Context,
        format: AudioFormat,
        routeFlagName: String,
        errors: MutableList<String>
    ): Pair<AudioRecord, Any>? {
        val usageProfiles = listOf("full" to true, "media_only" to false)

        for ((profileName, includeVoiceComm) in usageProfiles) {
            var policyObj: Any? = null
            try {
                val ruleClass = Class.forName("android.media.audiopolicy.AudioMixingRule")
                val ruleBuilderClass = Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder")
                val ruleBuilder = ruleBuilderClass.getConstructor().newInstance()

                val mixRolePlayers = ruleClass.getField("MIX_ROLE_PLAYERS").getInt(null)
                ruleBuilderClass.getMethod("setTargetMixRole", Int::class.javaPrimitiveType)
                    .invoke(ruleBuilder, mixRolePlayers)

                val usages = mutableListOf(
                    AudioAttributes.USAGE_MEDIA,
                    AudioAttributes.USAGE_GAME,
                    AudioAttributes.USAGE_UNKNOWN,
                    AudioAttributes.USAGE_ALARM,
                    AudioAttributes.USAGE_ASSISTANT,
                    AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY,
                    AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE,
                    AudioAttributes.USAGE_ASSISTANCE_SONIFICATION,
                    AudioAttributes.USAGE_NOTIFICATION,
                    AudioAttributes.USAGE_NOTIFICATION_EVENT,
                    AudioAttributes.USAGE_NOTIFICATION_RINGTONE,
                    AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING
                )

                if (includeVoiceComm && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    usages.add(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    try {
                        ruleBuilderClass.getMethod("voiceCommunicationCaptureAllowed", Boolean::class.javaPrimitiveType)
                            .invoke(ruleBuilder, true)
                    } catch (_: Throwable) {}
                }

                val ruleMatchUsage = ruleClass.getField("RULE_MATCH_ATTRIBUTE_USAGE").getInt(null)
                val addMixRule = ruleBuilderClass.getMethod("addMixRule", Int::class.javaPrimitiveType, Any::class.java)
                for (usage in usages) {
                    addMixRule.invoke(ruleBuilder, ruleMatchUsage, AudioAttributes.Builder().setUsage(usage).build())
                }
                val mixingRule = ruleBuilderClass.getMethod("build").invoke(ruleBuilder)

                val mixClass = Class.forName("android.media.audiopolicy.AudioMix")
                val mixBuilderClass = Class.forName("android.media.audiopolicy.AudioMix\$Builder")
                val mixBuilder = mixBuilderClass.getConstructor(ruleClass).newInstance(mixingRule)
                mixBuilderClass.getMethod("setFormat", AudioFormat::class.java).invoke(mixBuilder, format)
                val routeFlags = mixClass.getField(routeFlagName).getInt(null)
                mixBuilderClass.getMethod("setRouteFlags", Int::class.javaPrimitiveType).invoke(mixBuilder, routeFlags)
                val audioMix = mixBuilderClass.getMethod("build").invoke(mixBuilder)

                val policyClass = Class.forName("android.media.audiopolicy.AudioPolicy")
                val policyBuilderClass = Class.forName("android.media.audiopolicy.AudioPolicy\$Builder")
                val policyBuilder = policyBuilderClass.getConstructor(Context::class.java).newInstance(ctx)
                policyBuilderClass.getMethod("addMix", mixClass).invoke(policyBuilder, audioMix)
                policyObj = policyBuilderClass.getMethod("build").invoke(policyBuilder)

                val registerStatic = AudioManager::class.java.getDeclaredMethod("registerAudioPolicyStatic", policyClass)
                registerStatic.isAccessible = true
                var status = registerStatic.invoke(null, policyObj) as Int
                var policyStatus = try { policyClass.getMethod("getStatus").invoke(policyObj) as? Int ?: -1 } catch (_: Throwable) { -1 }
                val mixReg = try { mixClass.getMethod("getRegistration").invoke(audioMix) as? String ?: "" } catch (_: Throwable) { "" }
                dlog("registerAudioPolicyStatic($routeFlagName/$profileName) -> status=$status policyStatus=$policyStatus mixReg='$mixReg'")

                if (status != 0) {
                    val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                    if (am != null) {
                        status = AudioManager::class.java.getMethod("registerAudioPolicy", policyClass).invoke(am, policyObj) as Int
                    }
                }
                if (status != 0) {
                    errors.add("AudioPolicy($routeFlagName/$profileName) status=$status")
                    continue
                }

                val createSink = policyClass.getMethod("createAudioRecordSink", mixClass)
                var record = createSink.invoke(policyObj, audioMix) as? AudioRecord
                dlog("createAudioRecordSink($routeFlagName/$profileName) -> record=${record != null} state=${record?.state}")

                if (record == null || record.state != AudioRecord.STATE_INITIALIZED) {
                    try { record?.release() } catch (_: Throwable) {}
                    val resolvedReg = try { mixClass.getMethod("getRegistration").invoke(audioMix) as? String ?: "" } catch (_: Throwable) { "" }
                    if (resolvedReg.isNotEmpty()) {
                        record = tryCreateDirectPolicySinkRecord(ctx, format, resolvedReg)
                    }
                }

                if (record != null && record.state == AudioRecord.STATE_INITIALIZED) {
                    dlog("AudioPolicy sink ready ($routeFlagName/$profileName, state=${record.state})")
                    return record to policyObj!!
                }
                errors.add("AudioPolicy($routeFlagName/$profileName) sink=${record?.state}")
                record?.release()
                unregisterAudioPolicy(policyObj)
            } catch (t: Throwable) {
                val root = t.cause ?: t
                val msg = "${root.javaClass.simpleName}: ${root.message}"
                dlog("AudioPolicy($routeFlagName/$profileName) threw: $msg")
                errors.add("AudioPolicy($routeFlagName/$profileName): $msg")
                unregisterAudioPolicy(policyObj)
            }
        }
        return null
    }

    @SuppressLint("MissingPermission", "PrivateApi", "DiscouragedPrivateApi")
    private fun tryCreateDirectPolicySinkRecord(
        ctx: Context,
        format: AudioFormat,
        mixRegistration: String
    ): AudioRecord? {
        return try {
            val attrBuilder = AudioAttributes.Builder()
            AudioAttributes.Builder::class.java
                .getMethod("setInternalCapturePreset", Int::class.javaPrimitiveType)
                .invoke(attrBuilder, MediaRecorder.AudioSource.REMOTE_SUBMIX)

            val addTag = AudioAttributes.Builder::class.java.getMethod("addTag", String::class.java)
            addTag.invoke(attrBuilder, "addr=$mixRegistration")
            addTag.invoke(attrBuilder, "fixedVolume")
            val attrs = attrBuilder.build()

            val minBuf = AudioRecord.getMinBufferSize(
                format.sampleRate, AudioFormat.CHANNEL_IN_STEREO, format.encoding
            ).coerceAtLeast(PCM16_READ_BYTES * 2)

            val recBuilder = AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(minBuf * 4)
            AudioRecord.Builder::class.java
                .getMethod("setAudioAttributes", AudioAttributes::class.java)
                .invoke(recBuilder, attrs)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                recBuilder.setContext(ctx)
            }
            val rec = recBuilder.build()
            dlog("Direct policy sink AudioRecord (addr=$mixRegistration): state=${rec.state}")
            if (rec.state == AudioRecord.STATE_INITIALIZED) rec else { rec.release(); null }
        } catch (t: Throwable) {
            val root = t.cause ?: t
            dlog("Direct policy sink fallback failed (addr=$mixRegistration): ${root.javaClass.simpleName}: ${root.message}")
            null
        }
    }

    @SuppressLint("MissingPermission")
    private fun tryCreateRemoteSubmixRecord(
        ctx: Context,
        format: AudioFormat,
        bufferSize: Int,
        errors: MutableList<String>
    ): AudioRecord? {
        return try {
            val builder = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.REMOTE_SUBMIX)
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufferSize)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                builder.setContext(ctx)
            }
            val rec = builder.build()
            dlog("REMOTE_SUBMIX AudioRecord built: state=${rec.state} bufSize=$bufferSize")
            if (rec.state == AudioRecord.STATE_INITIALIZED) rec else {
                errors.add("REMOTE_SUBMIX state=${rec.state}")
                rec.release()
                null
            }
        } catch (t: Throwable) {
            val root = t.cause ?: t
            val msg = "${root.javaClass.simpleName}: ${root.message}"
            errors.add("REMOTE_SUBMIX: $msg")
            dlog("REMOTE_SUBMIX failed: $msg")
            null
        }
    }

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    private fun unregisterAudioPolicy(policy: Any?) {
        if (policy == null) return
        try {
            val policyClass = Class.forName("android.media.audiopolicy.AudioPolicy")
            val unregister = AudioManager::class.java.getDeclaredMethod("unregisterAudioPolicyAsyncStatic", policyClass)
            unregister.isAccessible = true
            unregister.invoke(null, policy)
            dlog("Unregistered AudioPolicy")
        } catch (_: Throwable) {
        }
    }

    @Synchronized
    private fun cleanupAudioResources() {
        audioRunning.set(false)
        try { audioRecord?.stop() } catch (_: Throwable) {}
        try { audioRecord?.release() } catch (_: Throwable) {}
        audioRecord = null
        unregisterAudioPolicy(registeredAudioPolicy)
        registeredAudioPolicy = null
        try { audioFd?.close() } catch (_: Throwable) {}
        audioFd = null
    }

    override fun stopAudio() {
        if (audioRunning.get() || audioRecord != null || registeredAudioPolicy != null) {
            dlog("stopAudio()")
        }
        audioRunning.set(false)
        try { audioRecord?.stop() } catch (_: Throwable) {}
        try { audioFd?.close() } catch (_: Throwable) {}
        audioThread?.let { t ->
            if (t != Thread.currentThread()) {
                try { t.join(600) } catch (_: InterruptedException) {}
            }
        }
        audioThread = null
        cleanupAudioResources()
    }

    // ==================== PRIVILEGED VIDEO CAPTURE (MIRROR OR CUSTOM VIRTUAL DISPLAY) ====================

    override fun startVideo(
        writeFd: ParcelFileDescriptor?,
        mimeType: String?,
        width: Int,
        height: Int,
        bitrateBps: Int,
        fps: Int,
        createNewDisplay: Boolean,
        virtualDpi: Int
    ): Boolean {
        if (writeFd == null || mimeType.isNullOrBlank()) {
            lastError = "Invalid video arguments"
            return false
        }
        stopVideo()
        ensureShellWorkarounds()

        val safeW = (width and 0xFFFFFFF0.toInt()).coerceIn(256, 3840)
        val safeH = (height and 0xFFFFFFF0.toInt()).coerceIn(256, 3840)
        val safeBitrate = bitrateBps.coerceIn(500_000, 45_000_000)
        val safeFps = fps.coerceIn(15, 120)
        val safeDpi = virtualDpi.coerceIn(120, 640)
        dlog("startVideo(mime=$mimeType ${safeW}x${safeH}@${safeFps}fps ${safeBitrate}bps newDisplay=$createNewDisplay dpi=$safeDpi)")

        val codecResult = createAndConfigureHardwareEncoder(mimeType, safeW, safeH, safeBitrate, safeFps)
        if (codecResult == null) {
            try { writeFd.close() } catch (_: Throwable) {}
            return false
        }
        val (codec, codecName) = codecResult

        val inputSurface = try {
            codec.createInputSurface()
        } catch (t: Throwable) {
            lastError = "createInputSurface failed: ${t.message}"
            dlog(lastError)
            codec.release()
            try { writeFd.close() } catch (_: Throwable) {}
            return false
        }

        val displayMode = if (createNewDisplay) {
            createCustomVirtualDisplay(safeW, safeH, safeDpi, safeFps, inputSurface)
        } else {
            createMirrorDisplay(safeW, safeH, inputSurface)
        }

        if (displayMode == null) {
            lastError = lastError.ifEmpty { "Failed to create display" }
            dlog(lastError)
            inputSurface.release()
            codec.release()
            try { writeFd.close() } catch (_: Throwable) {}
            return false
        }

        videoCodec = codec
        videoInputSurface = inputSurface
        videoFd = writeFd
        videoRunning.set(true)
        lastError = "Video OK ($displayMode · id=$activeVideoDisplayId · $codecName · ${safeFps}fps)"
        dlog(lastError)

        val thread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
            val out = ParcelFileDescriptor.AutoCloseOutputStream(writeFd)
            val bufferInfo = MediaCodec.BufferInfo()
            val header = ByteBuffer.allocate(13).order(ByteOrder.BIG_ENDIAN)
            var frameCount = 0L
            try {
                codec.start()
                while (videoRunning.get()) {
                    val index = codec.dequeueOutputBuffer(bufferInfo, 15_000L)
                    if (index >= 0) {
                        try {
                            val outBuf = codec.getOutputBuffer(index)
                            if (outBuf != null && bufferInfo.size > 0) {
                                outBuf.position(bufferInfo.offset)
                                outBuf.limit(bufferInfo.offset + bufferInfo.size)
                                val data = ByteArray(bufferInfo.size)
                                outBuf.get(data)

                                var flags = 0
                                if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0) {
                                    flags = flags or VIDEO_FLAG_KEYFRAME.toInt()
                                }
                                if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                                    flags = flags or VIDEO_FLAG_CONFIG.toInt()
                                }

                                header.clear()
                                header.put(flags.toByte())
                                header.putLong(bufferInfo.presentationTimeUs)
                                header.putInt(data.size)
                                out.write(header.array(), 0, 13)
                                out.write(data)

                                frameCount++
                                if (frameCount <= 2) {
                                    val preview = data.take(12).joinToString(" ") { "%02X".format(it) }
                                    dlog("Video frame #$frameCount: flags=$flags size=${data.size} hex=[$preview]")
                                }
                            }
                        } finally {
                            codec.releaseOutputBuffer(index, false)
                        }
                    } else if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        dlog("Video output format changed: ${codec.outputFormat}")
                    }
                }
            } catch (t: Throwable) {
                if (videoRunning.get()) {
                    lastError = "Video encoder loop error: ${t.javaClass.simpleName}: ${t.message}"
                    dlog(lastError)
                }
            } finally {
                dlog("Video loop exited, frames=$frameCount")
                try { out.close() } catch (_: Throwable) {}
                cleanupVideoResources()
            }
        }, "ADMirror-VideoEncode")
        videoThread = thread
        thread.start()
        return true
    }

    private fun createAndConfigureHardwareEncoder(
        mimeType: String,
        width: Int,
        height: Int,
        bitrateBps: Int,
        fps: Int
    ): Pair<MediaCodec, String>? {
        val hwName = HardwareCodecDetector.findHardwareEncoderName(mimeType)
        fun buildFormat(lowLatencyExtras: Boolean): MediaFormat {
            return MediaFormat.createVideoFormat(mimeType, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
                if (lowLatencyExtras) {
                    setInteger(MediaFormat.KEY_PRIORITY, 0)
                    setInteger(MediaFormat.KEY_LATENCY, 0)
                    setInteger(MediaFormat.KEY_OPERATING_RATE, fps)
                    setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
                    setFloat("max-fps-to-encoder", fps.toFloat())
                }
            }
        }

        for (extras in listOf(true, false)) {
            var codec: MediaCodec? = null
            try {
                codec = if (hwName != null) MediaCodec.createByCodecName(hwName) else MediaCodec.createEncoderByType(mimeType)
                codec.configure(buildFormat(extras), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                val actualName = codec.name
                dlog("Configured encoder $actualName ${width}x${height}@${fps}fps ${bitrateBps}bps (extras=$extras)")
                return codec to actualName
            } catch (t: Throwable) {
                lastError = "MediaCodec configure failed ($mimeType, extras=$extras): ${t.message}"
                dlog(lastError)
                try { codec?.release() } catch (_: Throwable) {}
            }
        }
        return null
    }

    /**
     * Creates a brand-new independent VirtualDisplay (scrcpy --new-display style) with optional
     * 90/120 Hz requested refresh rate on Android 13-15.
     */
    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    private fun createCustomVirtualDisplay(
        width: Int,
        height: Int,
        dpi: Int,
        fps: Int,
        surface: Surface
    ): String? {
        val ctx = getShellFakeContext()
        val baseFlags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
            DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION or
            DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
            VD_FLAG_SUPPORTS_TOUCH or
            VD_FLAG_ROTATES_WITH_CONTENT or
            VD_FLAG_DESTROY_CONTENT_ON_REMOVAL or
            VD_FLAG_SHOULD_SHOW_SYSTEM_DECORATIONS

        var fullFlags = baseFlags
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            fullFlags = fullFlags or VD_FLAG_TRUSTED or VD_FLAG_OWN_DISPLAY_GROUP or
                VD_FLAG_ALWAYS_UNLOCKED or VD_FLAG_TOUCH_FEEDBACK_DISABLED
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                fullFlags = fullFlags or VD_FLAG_OWN_FOCUS or VD_FLAG_DEVICE_DISPLAY_GROUP
            }
        }

        val flagAttempts = if (fullFlags != baseFlags) listOf("full" to fullFlags, "safe" to baseFlags) else listOf("base" to baseFlags)
        val errors = mutableListOf<String>()

        val dmCtor = try {
            DisplayManager::class.java.getDeclaredConstructor(Context::class.java).apply { isAccessible = true }
        } catch (_: Throwable) { null }
        val dm = try {
            dmCtor?.newInstance(ctx) ?: (ctx.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)
        } catch (_: Throwable) {
            ctx.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        }

        if (dm == null) {
            lastError = "DisplayManager unavailable"
            return null
        }

        for ((label, flags) in flagAttempts) {
            // Attempt 1: VirtualDisplayConfig.Builder with setRequestedRefreshRate(fps) on Android 13-15
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                try {
                    val vdcClass = Class.forName("android.hardware.display.VirtualDisplayConfig")
                    val builderClass = Class.forName("android.hardware.display.VirtualDisplayConfig\$Builder")
                    val builder = builderClass.getConstructor(
                        String::class.java,
                        Int::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType
                    ).newInstance("AD-Mirror-VD", width, height, dpi)

                    builderClass.getMethod("setSurface", Surface::class.java).invoke(builder, surface)
                    builderClass.getMethod("setFlags", Int::class.javaPrimitiveType).invoke(builder, flags)
                    var appliedRefresh = false
                    try {
                        builderClass.getMethod("setRequestedRefreshRate", Float::class.javaPrimitiveType)
                            .invoke(builder, fps.toFloat())
                        appliedRefresh = true
                    } catch (_: Throwable) {
                    }
                    val config = builderClass.getMethod("build").invoke(builder)

                    val createMethod = DisplayManager::class.java.getMethod(
                        "createVirtualDisplay",
                        vdcClass,
                        Handler::class.java,
                        VirtualDisplay.Callback::class.java
                    )
                    val vd = createMethod.invoke(dm, config, null, null) as? VirtualDisplay
                    if (vd != null) {
                        onVirtualDisplayCreated(vd, width, height)
                        dlog("Custom VirtualDisplay created via VirtualDisplayConfig($label, reqHz=${if (appliedRefresh) fps else 60}): id=$activeVideoDisplayId ${width}x${height}@${dpi}dpi")
                        return "VirtualDisplay(${if (appliedRefresh) "${fps}Hz" else "60Hz"})"
                    }
                } catch (t: Throwable) {
                    val msg = t.cause?.message ?: t.message ?: t.javaClass.simpleName
                    dlog("VirtualDisplayConfig($label) failed: $msg")
                    errors.add("VDC($label): $msg")
                }
            }

            // Attempt 2: Standard DisplayManager.createVirtualDisplay(name, w, h, dpi, surface, flags)
            try {
                val vd = dm.createVirtualDisplay("AD-Mirror-VD", width, height, dpi, surface, flags)
                if (vd != null) {
                    onVirtualDisplayCreated(vd, width, height)
                    dlog("Custom VirtualDisplay created via DisplayManager($label): id=$activeVideoDisplayId ${width}x${height}@${dpi}dpi")
                    return "VirtualDisplay($label)"
                }
            } catch (t: Throwable) {
                val msg = t.cause?.message ?: t.message ?: t.javaClass.simpleName
                dlog("DisplayManager.createVirtualDisplay($label) failed: $msg")
                errors.add("DM($label): $msg")
            }
        }

        lastError = "Custom VirtualDisplay failed: ${errors.joinToString(" | ")}"
        return null
    }

    @SuppressLint("PrivateApi")
    private fun onVirtualDisplayCreated(vd: VirtualDisplay, width: Int, height: Int) {
        virtualDisplay = vd
        isCustomVirtualDisplay = true
        customDisplayWidth = width
        customDisplayHeight = height
        activeVideoDisplayId = vd.display.displayId
        activeVideoDisplayUniqueId = try {
            val dmgClass = Class.forName("android.hardware.display.DisplayManagerGlobal")
            val dmg = dmgClass.getDeclaredMethod("getInstance").invoke(null)
            val info = dmgClass.getMethod("getDisplayInfo", Int::class.javaPrimitiveType)
                .invoke(dmg, activeVideoDisplayId)
            info?.javaClass?.getField("uniqueId")?.get(info) as? String
        } catch (_: Throwable) {
            null
        }
    }

    @SuppressLint("PrivateApi")
    private fun createMirrorDisplay(width: Int, height: Int, surface: Surface): String? {
        val errors = mutableListOf<String>()
        isCustomVirtualDisplay = false
        customDisplayWidth = 0
        customDisplayHeight = 0
        activeVideoDisplayId = Display.DEFAULT_DISPLAY
        activeVideoDisplayUniqueId = null

        try {
            val method = DisplayManager::class.java.getMethod(
                "createVirtualDisplay",
                String::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Surface::class.java
            )
            val vd = method.invoke(null, "AD-Mirror", width, height, Display.DEFAULT_DISPLAY, surface) as? VirtualDisplay
            if (vd != null) {
                virtualDisplay = vd
                dlog("Mirror display created via static DisplayManager.createVirtualDisplay")
                return "DisplayManager"
            }
            errors.add("DisplayManager static returned null")
        } catch (t: Throwable) {
            val msg = t.cause?.message ?: t.message ?: t.javaClass.simpleName
            dlog("Static DisplayManager.createVirtualDisplay failed: $msg")
            errors.add("DisplayManager: $msg")
        }

        try {
            val scClass = Class.forName("android.view.SurfaceControl")
            val createDisplay = scClass.getMethod("createDisplay", String::class.java, Boolean::class.javaPrimitiveType)
            val secure = (Process.myUid() == 0) || (Build.VERSION.SDK_INT < Build.VERSION_CODES.S)
            val token = createDisplay.invoke(null, "AD-Mirror", secure) as? IBinder
            if (token != null) {
                val displayInfo = getDisplayInfo()
                val srcRect = Rect(0, 0, displayInfo[0], displayInfo[1])
                val dstRect = Rect(0, 0, width, height)

                scClass.getMethod("openTransaction").invoke(null)
                try {
                    scClass.getMethod("setDisplaySurface", IBinder::class.java, Surface::class.java).invoke(null, token, surface)
                    scClass.getMethod(
                        "setDisplayProjection",
                        IBinder::class.java, Int::class.javaPrimitiveType, Rect::class.java, Rect::class.java
                    ).invoke(null, token, 0, srcRect, dstRect)
                    scClass.getMethod("setDisplayLayerStack", IBinder::class.java, Int::class.javaPrimitiveType).invoke(null, token, 0)
                } finally {
                    scClass.getMethod("closeTransaction").invoke(null)
                }
                surfaceControlDisplayToken = token
                dlog("Mirror display created via SurfaceControl (secure=$secure)")
                return "SurfaceControl"
            }
            errors.add("SurfaceControl returned null")
        } catch (t: Throwable) {
            val msg = t.cause?.message ?: t.message ?: t.javaClass.simpleName
            dlog("SurfaceControl.createDisplay failed: $msg")
            errors.add("SurfaceControl: $msg")
        }

        lastError = "Mirror display failed: ${errors.joinToString(" | ")}"
        return null
    }

    override fun requestKeyFrame() {
        try {
            videoCodec?.setParameters(Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            })
        } catch (_: Throwable) {
        }
    }

    @Synchronized
    private fun cleanupVideoResources() {
        videoRunning.set(false)
        try { virtualDisplay?.release() } catch (_: Throwable) {}
        virtualDisplay = null

        surfaceControlDisplayToken?.let { token ->
            try {
                Class.forName("android.view.SurfaceControl")
                    .getMethod("destroyDisplay", IBinder::class.java)
                    .invoke(null, token)
            } catch (_: Throwable) {}
        }
        surfaceControlDisplayToken = null

        try { videoCodec?.stop() } catch (_: Throwable) {}
        try { videoCodec?.release() } catch (_: Throwable) {}
        videoCodec = null

        try { videoInputSurface?.release() } catch (_: Throwable) {}
        videoInputSurface = null

        try { videoFd?.close() } catch (_: Throwable) {}
        videoFd = null

        activeVideoDisplayId = Display.DEFAULT_DISPLAY
        activeVideoDisplayUniqueId = null
        isCustomVirtualDisplay = false
        customDisplayWidth = 0
        customDisplayHeight = 0
    }

    override fun stopVideo() {
        if (videoRunning.get() || videoCodec != null) {
            dlog("stopVideo()")
        }
        videoRunning.set(false)
        try { videoFd?.close() } catch (_: Throwable) {}
        videoThread?.let { t ->
            if (t != Thread.currentThread()) {
                try { t.join(700) } catch (_: InterruptedException) {}
            }
        }
        videoThread = null
        cleanupVideoResources()
    }

    // ==================== DISPLAY INFO, CODECS & DOZE ====================

    override fun getDisplayInfo(): IntArray = getDisplayInfoFor(Display.DEFAULT_DISPLAY)

    @SuppressLint("PrivateApi")
    private fun getDisplayInfoFor(displayId: Int): IntArray {
        try {
            val dmgClass = Class.forName("android.hardware.display.DisplayManagerGlobal")
            val dmg = dmgClass.getDeclaredMethod("getInstance").invoke(null)
            val info = dmgClass.getMethod("getDisplayInfo", Int::class.javaPrimitiveType)
                .invoke(dmg, displayId)
            if (info != null) {
                val w = info.javaClass.getField("logicalWidth").getInt(info)
                val h = info.javaClass.getField("logicalHeight").getInt(info)
                val rot = info.javaClass.getField("rotation").getInt(info)
                if (w > 0 && h > 0) return intArrayOf(w, h, rot)
            }
        } catch (_: Throwable) {
        }

        try {
            val ctx = getShellFakeContext()
            val dm = ctx.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            val display = dm?.getDisplay(displayId)
            if (display != null) {
                val mode = display.mode
                val rot = display.rotation
                var w = mode.physicalWidth
                var h = mode.physicalHeight
                if (rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270) {
                    val tmp = w
                    w = h
                    h = tmp
                }
                return intArrayOf(w, h, rot)
            }
        } catch (_: Throwable) {
        }
        return intArrayOf(1080, 1920, 0)
    }

    override fun getSupportedVideoCodecs(): Array<String> {
        return HardwareCodecDetector.detectSupportedVideoCodecs().map { it.id }.toTypedArray()
    }

    override fun setDozeWhitelist(packageName: String?, enabled: Boolean): Boolean {
        if (packageName.isNullOrBlank()) return false
        return try {
            val arg = if (enabled) "+$packageName" else "-$packageName"
            val proc = Runtime.getRuntime().exec(arrayOf("dumpsys", "deviceidle", "whitelist", arg))
            val rc = proc.waitFor()
            dlog("dumpsys deviceidle whitelist $arg -> exit=$rc")
            rc == 0
        } catch (t: Throwable) {
            lastError = "Doze whitelist error: ${t.message}"
            dlog(lastError)
            false
        }
    }

    override fun isDozeWhitelisted(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        return try {
            val pm = getShellFakeContext().getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (pm != null) {
                pm.isIgnoringBatteryOptimizations(packageName)
            } else {
                val proc = Runtime.getRuntime().exec(arrayOf("dumpsys", "deviceidle", "whitelist"))
                val out = proc.inputStream.bufferedReader().readText()
                proc.waitFor()
                out.contains(",$packageName,") || out.contains("user,$packageName")
            }
        } catch (_: Throwable) {
            false
        }
    }
}
