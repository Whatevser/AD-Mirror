package com.admirror.app.shizuku

import android.annotation.SuppressLint
import android.app.Application
import android.app.Instrumentation
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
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
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.Process
import android.util.Log
import android.view.Display
import android.view.Surface
import androidx.annotation.Keep
import com.admirror.app.IMirrorUserService
import com.admirror.app.model.HardwareCodecDetector
import java.io.File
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
        private const val SAMPLE_RATE = 48_000
        private const val CHANNELS = 2
        private const val BYTES_PER_SAMPLE = 2
        // Exact scrcpy AudioConfig.MAX_READ_SIZE: 1024 stereo 16-bit frames = 4096 bytes (~21.3ms)
        private const val AUDIO_READ_BYTES = 1024 * CHANNELS * BYTES_PER_SAMPLE

        const val AUDIO_MODE_AUTO = 0
        const val AUDIO_MODE_POLICY_KEEP_SPEAKER = 1
        const val AUDIO_MODE_POLICY_MUTE_PHONE = 2
        const val AUDIO_MODE_REMOTE_SUBMIX = 3

        const val VIDEO_FLAG_KEYFRAME: Byte = 0x01
        const val VIDEO_FLAG_CONFIG: Byte = 0x02
    }

    private val baseContext: Context?

    @Volatile
    private var fakeContext: Context? = null

    @Volatile
    private var shellWorkaroundsApplied = false

    @Volatile
    private var lastError: String = ""

    private val debugBuffer = ArrayDeque<String>(200)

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

    // Video state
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
        if (debugBuffer.size >= 200) debugBuffer.removeFirst()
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
        stopVideo()
        stopAudio()
        exitProcess(0)
    }

    override fun getLastError(): String = lastError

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

    // ==================== SHIZUKU DEVICE / AUDIO / VIDEO PROBE ====================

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

        // Permissions check
        val perms = listOf(
            "android.permission.CAPTURE_AUDIO_OUTPUT",
            "android.permission.CAPTURE_VOICE_COMMUNICATION_OUTPUT",
            "android.permission.MODIFY_AUDIO_ROUTING",
            "android.permission.RECORD_AUDIO",
            "android.permission.CAPTURE_VIDEO_OUTPUT"
        )
        sb.appendLine("Permissions:")
        for (p in perms) {
            val res = try {
                if (ctx.checkPermission(p, Process.myPid(), Process.myUid()) == PackageManager.PERMISSION_GRANTED) "GRANTED" else "DENIED"
            } catch (t: Throwable) { "ERR(${t.message})" }
            sb.appendLine("  - $p: $res")
        }

        // Displays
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
        val hasStaticVd = try {
            DisplayManager::class.java.getMethod(
                "createVirtualDisplay",
                String::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType, Surface::class.java
            )
            true
        } catch (_: Throwable) { false }
        val hasSurfaceControl = try {
            Class.forName("android.view.SurfaceControl")
                .getMethod("createDisplay", String::class.java, Boolean::class.javaPrimitiveType)
            true
        } catch (_: Throwable) { false }
        sb.appendLine("  Mirror APIs: staticDisplayManager=$hasStaticVd, surfaceControlCreateDisplay=$hasSurfaceControl")

        // Hardware Video Encoders
        sb.appendLine("Hardware Video Encoders:")
        try {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            for (info in list.codecInfos) {
                if (!info.isEncoder) continue
                val videoTypes = info.supportedTypes.filter { it.startsWith("video/", ignoreCase = true) }
                if (videoTypes.isEmpty()) continue
                if (info.isHardwareAccelerated && !info.isSoftwareOnly) {
                    sb.appendLine("  - ${info.name} [alias=${info.isAlias}] types=${videoTypes.joinToString(",")}")
                }
            }
        } catch (t: Throwable) {
            sb.appendLine("  MediaCodecList error: ${t.message}")
        }

        // Audio Devices & AudioPolicy APIs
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
                val activePlaybacks = am.activePlaybackConfigurations
                sb.appendLine("  ActivePlaybackConfigs: ${activePlaybacks.size} " + activePlaybacks.joinToString(", ") {
                    "usage=${it.audioAttributes.usage}/ct=${it.audioAttributes.contentType}"
                })
            }
        } catch (t: Throwable) {
            sb.appendLine("  AudioManager devices error: ${t.message}")
        }

        try {
            val amMethods = AudioManager::class.java.declaredMethods
                .filter { it.name.contains("AudioPolicy", ignoreCase = true) }
                .map { "${it.name}(${it.parameterTypes.joinToString(",") { p -> p.simpleName }})" }
            sb.appendLine("  AudioManager policy methods: ${amMethods.joinToString("; ")}")
        } catch (_: Throwable) {
        }

        try {
            val ruleBuilderClass = Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder")
            val methods = ruleBuilderClass.methods
                .filter { it.name.contains("Rule") || it.name.contains("Mix") || it.name.contains("Voice") }
                .map { "${it.name}(${it.parameterTypes.joinToString(",") { p -> p.simpleName }})" }
                .distinct()
            sb.appendLine("  AudioMixingRule.Builder: ${methods.joinToString("; ")}")
        } catch (t: Throwable) {
            sb.appendLine("  AudioMixingRule.Builder inspect err: ${t.message}")
        }

        val report = sb.toString().trim()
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

    // ==================== PRIVILEGED AUDIO CAPTURE ====================

    @SuppressLint("MissingPermission")
    override fun startAudio(writeFd: ParcelFileDescriptor?, audioMode: Int): Boolean {
        if (writeFd == null) {
            lastError = "Audio pipe FD is null"
            dlog(lastError)
            return false
        }
        stopAudio()
        ensureShellWorkarounds()
        dlog("startAudio(mode=$audioMode, api=${Build.VERSION.SDK_INT})")

        val shellCtx = getShellFakeContext()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()

        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(AUDIO_READ_BYTES * 2)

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

        var record: AudioRecord? = null
        var policy: Any? = null
        var captureMode = ""
        val errors = mutableListOf<String>()

        for (strategy in strategies) {
            dlog("Trying audio strategy: $strategy")
            var candidateRecord: AudioRecord? = null
            var candidatePolicy: Any? = null

            when (strategy) {
                "POLICY_RENDER" -> {
                    val res = tryCreateAudioPolicyRecord(shellCtx, format, "ROUTE_FLAG_LOOP_BACK_RENDER", errors)
                    if (res != null) {
                        candidateRecord = res.first
                        candidatePolicy = res.second
                    }
                }
                "POLICY_LOOPBACK" -> {
                    val res = tryCreateAudioPolicyRecord(shellCtx, format, "ROUTE_FLAG_LOOP_BACK", errors)
                    if (res != null) {
                        candidateRecord = res.first
                        candidatePolicy = res.second
                    }
                }
                "REMOTE_SUBMIX" -> {
                    candidateRecord = tryCreateRemoteSubmixRecord(shellCtx, format, minBuf * 4, errors)
                }
            }

            if (candidateRecord == null) continue

            if (candidateRecord.state != AudioRecord.STATE_INITIALIZED) {
                val msg = "$strategy: state=${candidateRecord.state} (not INITIALIZED)"
                dlog(msg)
                errors.add(msg)
                try { candidateRecord.release() } catch (_: Throwable) {}
                unregisterAudioPolicy(candidatePolicy)
                continue
            }

            // Start recording synchronously right here so we catch startRecording failures immediately!
            try {
                candidateRecord.startRecording()
                val recState = candidateRecord.recordingState
                dlog("$strategy: startRecording() done, recordingState=$recState, session=${candidateRecord.audioSessionId}, bufFrames=${candidateRecord.bufferSizeInFrames}")
                if (recState != AudioRecord.RECORDSTATE_RECORDING) {
                    val msg = "$strategy: recordingState=$recState (not RECORDING)"
                    dlog(msg)
                    errors.add(msg)
                    try { candidateRecord.release() } catch (_: Throwable) {}
                    unregisterAudioPolicy(candidatePolicy)
                    continue
                }
                record = candidateRecord
                policy = candidatePolicy
                captureMode = strategy
                break
            } catch (t: Throwable) {
                val msg = "$strategy startRecording threw: ${t.javaClass.simpleName}: ${t.message}"
                dlog(msg)
                errors.add(msg)
                try { candidateRecord.release() } catch (_: Throwable) {}
                unregisterAudioPolicy(candidatePolicy)
            }
        }

        if (record == null) {
            lastError = "Audio init failed: ${errors.joinToString(" | ").ifEmpty { "no strategy succeeded" }}"
            dlog(lastError)
            try { writeFd.close() } catch (_: Throwable) {}
            return false
        }

        audioRecord = record
        registeredAudioPolicy = policy
        audioFd = writeFd
        audioRunning.set(true)
        lastError = "Audio OK ($captureMode)"
        dlog("Audio streaming started with $captureMode")

        val thread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val out = ParcelFileDescriptor.AutoCloseOutputStream(writeFd)
            val directBuf = ByteBuffer.allocateDirect(AUDIO_READ_BYTES)
            val copyBuf = ByteArray(AUDIO_READ_BYTES)
            val header = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
            var readCount = 0L
            var totalBytes = 0L
            var windowPeak = 0
            var lastLogMs = System.currentTimeMillis()
            try {
                while (audioRunning.get()) {
                    directBuf.clear()
                    val read = record.read(directBuf, AUDIO_READ_BYTES)
                    if (read > 0) {
                        directBuf.position(0)
                        directBuf.get(copyBuf, 0, read)

                        // Compute peak 16-bit sample for diagnostics
                        var i = 0
                        while (i + 1 < read) {
                            val lo = copyBuf[i].toInt() and 0xFF
                            val hi = copyBuf[i + 1].toInt()
                            val sample = (hi shl 8) or lo
                            val a = abs(sample)
                            if (a > windowPeak) windowPeak = a
                            i += 8
                        }

                        val tsUs = System.nanoTime() / 1000L
                        header.clear()
                        header.putLong(tsUs)
                        header.putInt(read)
                        out.write(header.array(), 0, 12)
                        out.write(copyBuf, 0, read)

                        readCount++
                        totalBytes += read
                        if (readCount <= 3) {
                            dlog("Audio read #$readCount ($captureMode): $read bytes, peak=$windowPeak")
                        } else {
                            val now = System.currentTimeMillis()
                            if (now - lastLogMs >= 5000L) {
                                dlog("Audio stats ($captureMode): packets=$readCount totalKB=${totalBytes / 1024} peak=$windowPeak")
                                windowPeak = 0
                                lastLogMs = now
                            }
                        }
                    } else if (read == 0) {
                        if (readCount == 0L) {
                            val now = System.currentTimeMillis()
                            if (now - lastLogMs >= 2000L) {
                                dlog("Audio read ($captureMode) returned 0 bytes (waiting for playback...)")
                                lastLogMs = now
                            }
                        }
                        Thread.sleep(5)
                    } else {
                        lastError = "AudioRecord.read returned $read ($captureMode)"
                        dlog(lastError)
                        break
                    }
                }
            } catch (t: Throwable) {
                if (audioRunning.get()) {
                    lastError = "Audio loop error ($captureMode): ${t.javaClass.simpleName}: ${t.message}"
                    dlog(lastError)
                }
            } finally {
                dlog("Audio loop exited ($captureMode), packets=$readCount, totalKB=${totalBytes / 1024}")
                try { out.close() } catch (_: Throwable) {}
                cleanupAudioResources()
            }
        }, "ADMirror-AudioCapture")
        audioThread = thread
        thread.start()
        return true
    }

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    private fun tryCreateAudioPolicyRecord(
        ctx: Context,
        format: AudioFormat,
        routeFlagName: String,
        errors: MutableList<String>
    ): Pair<AudioRecord, Any>? {
        val usageProfiles = listOf(
            "full" to true,
            "media_only" to false
        )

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
                        ruleBuilderClass.getMethod(
                            "voiceCommunicationCaptureAllowed",
                            Boolean::class.javaPrimitiveType
                        ).invoke(ruleBuilder, true)
                    } catch (_: Throwable) {
                    }
                }

                val ruleMatchUsage = ruleClass.getField("RULE_MATCH_ATTRIBUTE_USAGE").getInt(null)
                val addMixRule = ruleBuilderClass.getMethod(
                    "addMixRule",
                    Int::class.javaPrimitiveType,
                    Any::class.java
                )
                for (usage in usages) {
                    val attrs = AudioAttributes.Builder().setUsage(usage).build()
                    addMixRule.invoke(ruleBuilder, ruleMatchUsage, attrs)
                }
                val mixingRule = ruleBuilderClass.getMethod("build").invoke(ruleBuilder)

                val mixClass = Class.forName("android.media.audiopolicy.AudioMix")
                val mixBuilderClass = Class.forName("android.media.audiopolicy.AudioMix\$Builder")
                val mixBuilder = mixBuilderClass.getConstructor(ruleClass).newInstance(mixingRule)
                mixBuilderClass.getMethod("setFormat", AudioFormat::class.java).invoke(mixBuilder, format)
                val routeFlags = mixClass.getField(routeFlagName).getInt(null)
                mixBuilderClass.getMethod("setRouteFlags", Int::class.javaPrimitiveType)
                    .invoke(mixBuilder, routeFlags)
                val audioMix = mixBuilderClass.getMethod("build").invoke(mixBuilder)

                val policyClass = Class.forName("android.media.audiopolicy.AudioPolicy")
                val policyBuilderClass = Class.forName("android.media.audiopolicy.AudioPolicy\$Builder")
                val policyBuilder = policyBuilderClass.getConstructor(Context::class.java).newInstance(ctx)
                policyBuilderClass.getMethod("addMix", mixClass).invoke(policyBuilder, audioMix)
                policyObj = policyBuilderClass.getMethod("build").invoke(policyBuilder)

                val registerStatic = AudioManager::class.java.getDeclaredMethod(
                    "registerAudioPolicyStatic",
                    policyClass
                )
                registerStatic.isAccessible = true
                var status = registerStatic.invoke(null, policyObj) as Int
                var policyStatus = try {
                    policyClass.getMethod("getStatus").invoke(policyObj) as? Int ?: -1
                } catch (_: Throwable) { -1 }
                val mixReg = try {
                    mixClass.getMethod("getRegistration").invoke(audioMix) as? String ?: ""
                } catch (_: Throwable) { "" }
                dlog("registerAudioPolicyStatic($routeFlagName/$profileName) -> status=$status policyStatus=$policyStatus mixReg='$mixReg'")

                if (status != 0) {
                    // Try instance registerAudioPolicy fallback
                    val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                    if (am != null) {
                        val regInst = AudioManager::class.java.getMethod("registerAudioPolicy", policyClass)
                        status = regInst.invoke(am, policyObj) as Int
                        policyStatus = try {
                            policyClass.getMethod("getStatus").invoke(policyObj) as? Int ?: -1
                        } catch (_: Throwable) { -1 }
                        dlog("registerAudioPolicy(instance) -> status=$status policyStatus=$policyStatus")
                    }
                }
                if (status != 0) {
                    errors.add("AudioPolicy($routeFlagName/$profileName) status=$status")
                    continue
                }

                val createSink = policyClass.getMethod("createAudioRecordSink", mixClass)
                var record = createSink.invoke(policyObj, audioMix) as? AudioRecord
                dlog("createAudioRecordSink($routeFlagName/$profileName) -> record=${record != null} state=${record?.state}")

                // If AudioPolicy.createAudioRecordSink returned null or uninitialized on Android 15,
                // construct the matching REMOTE_SUBMIX AudioRecord directly with FakeContext + mix address tag.
                if (record == null || record.state != AudioRecord.STATE_INITIALIZED) {
                    try { record?.release() } catch (_: Throwable) {}
                    val resolvedReg = try {
                        mixClass.getMethod("getRegistration").invoke(audioMix) as? String ?: ""
                    } catch (_: Throwable) { "" }
                    if (resolvedReg.isNotEmpty()) {
                        record = tryCreateDirectPolicySinkRecord(ctx, format, resolvedReg)
                    }
                }

                if (record != null && record.state == AudioRecord.STATE_INITIALIZED) {
                    dlog("AudioPolicy sink ready ($routeFlagName/$profileName, state=${record.state})")
                    return record to policyObj!!
                }
                val failMsg = "AudioPolicy($routeFlagName/$profileName) sink=${record?.state} (policyStatus=$policyStatus, mixReg='$mixReg')"
                dlog(failMsg)
                errors.add(failMsg)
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
            val setPreset = AudioAttributes.Builder::class.java.getMethod(
                "setInternalCapturePreset",
                Int::class.javaPrimitiveType
            )
            setPreset.invoke(attrBuilder, MediaRecorder.AudioSource.REMOTE_SUBMIX)

            val addTag = AudioAttributes.Builder::class.java.getMethod("addTag", String::class.java)
            addTag.invoke(attrBuilder, "addr=$mixRegistration")
            addTag.invoke(attrBuilder, "fixedVolume")
            val attrs = attrBuilder.build()

            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_STEREO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(AUDIO_READ_BYTES * 2)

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
            if (rec.state == AudioRecord.STATE_INITIALIZED) rec else {
                rec.release()
                null
            }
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
            if (rec.state == AudioRecord.STATE_INITIALIZED) {
                rec
            } else {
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
            val unregister = AudioManager::class.java.getDeclaredMethod(
                "unregisterAudioPolicyAsyncStatic",
                policyClass
            )
            unregister.isAccessible = true
            unregister.invoke(null, policy)
            dlog("Unregistered AudioPolicy")
        } catch (t: Throwable) {
            dlog("unregisterAudioPolicyAsyncStatic warning: ${t.message}")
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

    // ==================== PRIVILEGED VIDEO CAPTURE + HARDWARE ENCODE ====================

    override fun startVideo(
        writeFd: ParcelFileDescriptor?,
        mimeType: String?,
        width: Int,
        height: Int,
        bitrateBps: Int,
        fps: Int
    ): Boolean {
        if (writeFd == null || mimeType.isNullOrBlank()) {
            lastError = "Invalid video arguments"
            return false
        }
        stopVideo()
        ensureShellWorkarounds()

        val safeW = (width and 0xFFFFFFF0.toInt()).coerceIn(256, 4096)
        val safeH = (height and 0xFFFFFFF0.toInt()).coerceIn(256, 4096)
        val safeBitrate = bitrateBps.coerceIn(500_000, 30_000_000)
        val safeFps = fps.coerceIn(10, 120)
        dlog("startVideo(mime=$mimeType ${safeW}x${safeH} ${safeBitrate}bps ${safeFps}fps)")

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

        val displayMode = createMirrorDisplay(safeW, safeH, inputSurface)
        if (displayMode == null) {
            lastError = lastError.ifEmpty { "Failed to create privileged mirror display" }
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
        lastError = "Video OK ($displayMode / $codecName)"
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
                    val index = codec.dequeueOutputBuffer(bufferInfo, 25_000L)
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
                                if (frameCount <= 3) {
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
                    setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
                    setFloat("max-fps-to-encoder", fps.toFloat())
                }
            }
        }

        for (extras in listOf(true, false)) {
            var codec: MediaCodec? = null
            try {
                codec = if (hwName != null) {
                    MediaCodec.createByCodecName(hwName)
                } else {
                    MediaCodec.createEncoderByType(mimeType)
                }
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

    @SuppressLint("PrivateApi")
    private fun createMirrorDisplay(
        width: Int,
        height: Int,
        surface: Surface
    ): String? {
        val errors = mutableListOf<String>()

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
            val createDisplay = scClass.getMethod(
                "createDisplay",
                String::class.java,
                Boolean::class.javaPrimitiveType
            )
            val secure = (Process.myUid() == 0) || (Build.VERSION.SDK_INT < Build.VERSION_CODES.S)
            val token = createDisplay.invoke(null, "AD-Mirror", secure) as? IBinder
            if (token != null) {
                val displayInfo = getDisplayInfo()
                val srcRect = Rect(0, 0, displayInfo[0], displayInfo[1])
                val dstRect = Rect(0, 0, width, height)

                scClass.getMethod("openTransaction").invoke(null)
                try {
                    scClass.getMethod("setDisplaySurface", IBinder::class.java, Surface::class.java)
                        .invoke(null, token, surface)
                    scClass.getMethod(
                        "setDisplayProjection",
                        IBinder::class.java,
                        Int::class.javaPrimitiveType,
                        Rect::class.java,
                        Rect::class.java
                    ).invoke(null, token, 0, srcRect, dstRect)
                    scClass.getMethod("setDisplayLayerStack", IBinder::class.java, Int::class.javaPrimitiveType)
                        .invoke(null, token, 0)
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
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            }
            videoCodec?.setParameters(params)
            dlog("Requested video keyframe")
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
                val scClass = Class.forName("android.view.SurfaceControl")
                scClass.getMethod("destroyDisplay", IBinder::class.java).invoke(null, token)
            } catch (_: Throwable) {
            }
        }
        surfaceControlDisplayToken = null

        try { videoCodec?.stop() } catch (_: Throwable) {}
        try { videoCodec?.release() } catch (_: Throwable) {}
        videoCodec = null

        try { videoInputSurface?.release() } catch (_: Throwable) {}
        videoInputSurface = null

        try { videoFd?.close() } catch (_: Throwable) {}
        videoFd = null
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

    @SuppressLint("PrivateApi")
    override fun getDisplayInfo(): IntArray {
        try {
            val dmgClass = Class.forName("android.hardware.display.DisplayManagerGlobal")
            val dmg = dmgClass.getDeclaredMethod("getInstance").invoke(null)
            val info = dmgClass.getMethod("getDisplayInfo", Int::class.javaPrimitiveType)
                .invoke(dmg, Display.DEFAULT_DISPLAY)
            if (info != null) {
                val w = info.javaClass.getField("logicalWidth").getInt(info)
                val h = info.javaClass.getField("logicalHeight").getInt(info)
                val rot = info.javaClass.getField("rotation").getInt(info)
                if (w > 0 && h > 0) return intArrayOf(w, h, rot)
            }
        } catch (t: Throwable) {
            dlog("DisplayManagerGlobal.getDisplayInfo fallback: ${t.message}")
        }

        try {
            val ctx = getShellFakeContext()
            val dm = ctx.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)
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
        } catch (t: Throwable) {
            dlog("getDisplayInfo failed: ${t.message}")
        }
        return intArrayOf(1080, 1920, 0)
    }

    override fun getSupportedVideoCodecs(): Array<String> {
        return HardwareCodecDetector.detectSupportedVideoCodecs()
            .map { it.id }
            .toTypedArray()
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
