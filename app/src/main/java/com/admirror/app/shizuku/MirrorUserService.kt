package com.admirror.app.shizuku

import android.annotation.SuppressLint
import android.app.Application
import android.app.Instrumentation
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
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
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

@Keep
class MirrorUserService : IMirrorUserService.Stub {

    companion object {
        private const val TAG = "ADMirrorUserService"
        private const val SHELL_PACKAGE_NAME = "com.android.shell"
        private const val SAMPLE_RATE = 48_000
        private const val CHANNELS = 2
        private const val BYTES_PER_SAMPLE = 2
        // 10ms chunk = 480 frames * 2 channels * 2 bytes = 1920 bytes
        private const val AUDIO_CHUNK_BYTES = (SAMPLE_RATE / 100) * CHANNELS * BYTES_PER_SAMPLE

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
    }

    @Keep
    constructor(context: Context) {
        this.baseContext = context
    }

    override fun destroy() {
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
            Log.w(TAG, "Failed to obtain system context: ${t.message}")
            null
        }
    }

    /**
     * scrcpy-style FakeContext that reports packageName/opPackageName/AttributionSource as
     * "com.android.shell" matching SHELL_UID (2000) so AudioPolicy, AudioRecord, and
     * DisplayManager pass Android 12-15 AppOps & AttributionSource verification.
     */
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

    /**
     * Applies scrcpy-style ActivityThread shell identity workarounds so hidden static AOSP APIs
     * (DisplayManager.createVirtualDisplay, AudioManager.registerAudioPolicyStatic) resolve
     * currentPackageName() == "com.android.shell" matching UID 2000.
     */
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

            // Fill mConfigurationController on Android 12+ (needed on Samsung/OEM devices)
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

            // Fill mBoundApplication.appInfo.packageName = "com.android.shell"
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
                Log.d(TAG, "fillAppInfo skipped: ${t.message}")
            }

            // Fill mInitialApplication with FakeContext
            try {
                val app = Instrumentation.newApplication(Application::class.java, ctx)
                val initAppField = atClass.getDeclaredField("mInitialApplication")
                initAppField.isAccessible = true
                initAppField.set(at, app)
            } catch (t: Throwable) {
                Log.d(TAG, "fillAppContext skipped: ${t.message}")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "ensureShellWorkarounds warning: ${t.message}")
        }
    }

    // ==================== PRIVILEGED AUDIO CAPTURE ====================

    @SuppressLint("MissingPermission")
    override fun startAudio(writeFd: ParcelFileDescriptor?): Boolean {
        if (writeFd == null) {
            lastError = "Audio pipe FD is null"
            return false
        }
        stopAudio()
        ensureShellWorkarounds()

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
        ).coerceAtLeast(AUDIO_CHUNK_BYTES * 4)

        var record: AudioRecord? = null
        var policy: Any? = null
        var captureMode = ""
        val errors = mutableListOf<String>()

        // Strategy 1 (Android 13+ / API 33+): scrcpy AudioPlaybackCapture via AudioPolicy + registerAudioPolicyStatic
        // Captures internal playback without muting phone speakers (ROUTE_FLAG_LOOP_BACK_RENDER),
        // with fallback to ROUTE_FLAG_LOOP_BACK.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val result = tryCreateAudioPolicyRecord(shellCtx, format, errors)
            if (result != null) {
                record = result.first
                policy = result.second
                captureMode = "AudioPolicy"
            }
        }

        // Strategy 2 (Android 11-15 fallback): Direct REMOTE_SUBMIX AudioRecord with FakeContext AttributionSource
        if (record == null) {
            record = tryCreateRemoteSubmixRecord(shellCtx, format, minBuf * 2, errors)
            if (record != null) {
                captureMode = "REMOTE_SUBMIX"
            }
        }

        if (record == null || record.state != AudioRecord.STATE_INITIALIZED) {
            lastError = "Audio init failed: ${errors.joinToString(" | ").ifEmpty { "STATE_UNINITIALIZED" }}"
            Log.e(TAG, lastError)
            try { record?.release() } catch (_: Throwable) {}
            unregisterAudioPolicy(policy)
            try { writeFd.close() } catch (_: Throwable) {}
            return false
        }

        audioRecord = record
        registeredAudioPolicy = policy
        audioFd = writeFd
        audioRunning.set(true)
        lastError = "Audio OK ($captureMode)"

        val thread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val out = ParcelFileDescriptor.AutoCloseOutputStream(writeFd)
            val pcmBuf = ByteArray(AUDIO_CHUNK_BYTES)
            val header = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
            try {
                record.startRecording()
                while (audioRunning.get()) {
                    val read = record.read(pcmBuf, 0, pcmBuf.size, AudioRecord.READ_BLOCKING)
                    if (read > 0) {
                        val tsUs = System.nanoTime() / 1000L
                        header.clear()
                        header.putLong(tsUs)
                        header.putInt(read)
                        out.write(header.array(), 0, 12)
                        out.write(pcmBuf, 0, read)
                    } else if (read < 0) {
                        lastError = "AudioRecord.read error $read ($captureMode)"
                        Log.w(TAG, lastError)
                        break
                    }
                }
            } catch (t: Throwable) {
                if (audioRunning.get()) {
                    lastError = "Audio loop error ($captureMode): ${t.message}"
                    Log.e(TAG, lastError, t)
                }
            } finally {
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
        errors: MutableList<String>
    ): Pair<AudioRecord, Any>? {
        val routeFlagNames = listOf("ROUTE_FLAG_LOOP_BACK_RENDER", "ROUTE_FLAG_LOOP_BACK")

        for (routeFlagName in routeFlagNames) {
            var policyObj: Any? = null
            try {
                val ruleClass = Class.forName("android.media.audiopolicy.AudioMixingRule")
                val ruleBuilderClass = Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder")
                val ruleBuilder = ruleBuilderClass.getConstructor().newInstance()

                // setTargetMixRole(AudioMixingRule.MIX_ROLE_PLAYERS)
                val mixRolePlayers = ruleClass.getField("MIX_ROLE_PLAYERS").getInt(null)
                ruleBuilderClass.getMethod("setTargetMixRole", Int::class.javaPrimitiveType)
                    .invoke(ruleBuilder, mixRolePlayers)

                val usages = mutableListOf(
                    AudioAttributes.USAGE_ALARM,
                    AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY,
                    AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE,
                    AudioAttributes.USAGE_ASSISTANCE_SONIFICATION,
                    AudioAttributes.USAGE_ASSISTANT,
                    AudioAttributes.USAGE_GAME,
                    AudioAttributes.USAGE_MEDIA,
                    AudioAttributes.USAGE_NOTIFICATION,
                    AudioAttributes.USAGE_NOTIFICATION_EVENT,
                    AudioAttributes.USAGE_NOTIFICATION_RINGTONE,
                    AudioAttributes.USAGE_UNKNOWN,
                    AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING
                )

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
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

                // Exact scrcpy method: static AudioManager.registerAudioPolicyStatic(audioPolicy)
                val registerStatic = AudioManager::class.java.getDeclaredMethod(
                    "registerAudioPolicyStatic",
                    policyClass
                )
                registerStatic.isAccessible = true
                val status = registerStatic.invoke(null, policyObj) as Int
                if (status != 0) {
                    errors.add("AudioPolicy($routeFlagName) status=$status")
                    continue
                }

                val createSink = policyClass.getMethod("createAudioRecordSink", mixClass)
                val record = createSink.invoke(policyObj, audioMix) as? AudioRecord
                if (record != null && record.state == AudioRecord.STATE_INITIALIZED) {
                    Log.i(TAG, "AudioPolicy loopback initialized ($routeFlagName)")
                    return record to policyObj!!
                }
                errors.add("AudioPolicy($routeFlagName) sink uninitialized")
                record?.release()
                unregisterAudioPolicy(policyObj)
            } catch (t: Throwable) {
                val msg = t.cause?.message ?: t.message ?: t.javaClass.simpleName
                Log.w(TAG, "AudioPolicy($routeFlagName) failed: $msg")
                errors.add("AudioPolicy($routeFlagName): $msg")
                unregisterAudioPolicy(policyObj)
            }
        }
        return null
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
            if (rec.state == AudioRecord.STATE_INITIALIZED) {
                Log.i(TAG, "REMOTE_SUBMIX AudioRecord initialized")
                rec
            } else {
                errors.add("REMOTE_SUBMIX uninitialized")
                rec.release()
                null
            }
        } catch (t: Throwable) {
            val msg = t.cause?.message ?: t.message ?: t.javaClass.simpleName
            errors.add("REMOTE_SUBMIX: $msg")
            Log.e(TAG, "REMOTE_SUBMIX failed: $msg", t)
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
        audioRunning.set(false)
        try { audioRecord?.stop() } catch (_: Throwable) {}
        try { audioFd?.close() } catch (_: Throwable) {}
        audioThread?.let { t ->
            if (t != Thread.currentThread()) {
                try { t.join(500) } catch (_: InterruptedException) {}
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

        val codec = createAndConfigureHardwareEncoder(mimeType, safeW, safeH, safeBitrate, safeFps)
        if (codec == null) {
            try { writeFd.close() } catch (_: Throwable) {}
            return false
        }

        val inputSurface = try {
            codec.createInputSurface()
        } catch (t: Throwable) {
            lastError = "createInputSurface failed: ${t.message}"
            codec.release()
            try { writeFd.close() } catch (_: Throwable) {}
            return false
        }

        val displayMode = createMirrorDisplay(safeW, safeH, inputSurface)
        if (displayMode == null) {
            lastError = lastError.ifEmpty { "Failed to create privileged mirror display" }
            inputSurface.release()
            codec.release()
            try { writeFd.close() } catch (_: Throwable) {}
            return false
        }

        videoCodec = codec
        videoInputSurface = inputSurface
        videoFd = writeFd
        videoRunning.set(true)
        lastError = "Video OK ($displayMode)"

        val thread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
            val out = ParcelFileDescriptor.AutoCloseOutputStream(writeFd)
            val bufferInfo = MediaCodec.BufferInfo()
            val header = ByteBuffer.allocate(13).order(ByteOrder.BIG_ENDIAN)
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
                            }
                        } finally {
                            codec.releaseOutputBuffer(index, false)
                        }
                    }
                }
            } catch (t: Throwable) {
                if (videoRunning.get()) {
                    lastError = "Video encoder loop error: ${t.message}"
                    Log.e(TAG, lastError, t)
                }
            } finally {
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
    ): MediaCodec? {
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
                Log.i(TAG, "Configured encoder ${hwName ?: mimeType} ${width}x${height}@${fps}fps ${bitrateBps}bps")
                return codec
            } catch (t: Throwable) {
                lastError = "MediaCodec configure failed ($mimeType): ${t.message}"
                Log.w(TAG, lastError)
                try { codec?.release() } catch (_: Throwable) {}
            }
        }
        return null
    }

    /**
     * Exact scrcpy screen-mirroring sequence:
     * 1) Static DisplayManager.createVirtualDisplay(name, width, height, displayIdToMirror, surface)
     * 2) SurfaceControl.createDisplay("AD-Mirror", secure) + setDisplaySurface/Projection/LayerStack
     * Note: Never calls the public 6-arg dm.createVirtualDisplay(AUTO_MIRROR) because AOSP strips
     * AUTO_MIRROR without MediaProjection, resulting in a blank black virtual display.
     */
    @SuppressLint("PrivateApi")
    private fun createMirrorDisplay(
        width: Int,
        height: Int,
        surface: Surface
    ): String? {
        val errors = mutableListOf<String>()

        // Path 1: Static DisplayManager.createVirtualDisplay(String, int, int, int, Surface) (scrcpy Android 14-15+)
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
                Log.i(TAG, "Mirror display created via static DisplayManager.createVirtualDisplay")
                return "DisplayManager"
            }
            errors.add("DisplayManager static returned null")
        } catch (t: Throwable) {
            val msg = t.cause?.message ?: t.message ?: t.javaClass.simpleName
            Log.w(TAG, "Static DisplayManager.createVirtualDisplay failed: $msg")
            errors.add("DisplayManager: $msg")
        }

        // Path 2: SurfaceControl.createDisplay (scrcpy Android 11-13 & root)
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
                Log.i(TAG, "Mirror display created via SurfaceControl (secure=$secure)")
                return "SurfaceControl"
            }
            errors.add("SurfaceControl returned null")
        } catch (t: Throwable) {
            val msg = t.cause?.message ?: t.message ?: t.javaClass.simpleName
            Log.w(TAG, "SurfaceControl.createDisplay failed: $msg")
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
        // Prefer DisplayManagerGlobal.getDisplayInfo(0) (exact scrcpy path)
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
            Log.d(TAG, "DisplayManagerGlobal.getDisplayInfo fallback: ${t.message}")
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
            Log.w(TAG, "getDisplayInfo failed: ${t.message}")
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
            proc.waitFor() == 0
        } catch (t: Throwable) {
            lastError = "Doze whitelist error: ${t.message}"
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
