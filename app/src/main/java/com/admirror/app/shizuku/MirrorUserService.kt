package com.admirror.app.shizuku

import android.annotation.SuppressLint
import android.content.Context
import android.content.ContextWrapper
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
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Surface
import androidx.annotation.Keep
import com.admirror.app.IMirrorUserService
import com.admirror.app.model.HardwareCodecDetector
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

@Keep
class MirrorUserService : IMirrorUserService.Stub {

    companion object {
        private const val TAG = "ADMirrorUserService"
        private const val SAMPLE_RATE = 48_000
        private const val CHANNELS = 2
        private const val BYTES_PER_SAMPLE = 2
        // 10ms chunk = 480 frames * 2 channels * 2 bytes = 1920 bytes
        private const val AUDIO_CHUNK_BYTES = (SAMPLE_RATE / 100) * CHANNELS * BYTES_PER_SAMPLE

        private const val ROUTE_FLAG_RENDER = 0x1
        private const val ROUTE_FLAG_LOOP_BACK = 0x2
        private const val ROUTE_FLAG_LOOP_BACK_RENDER = ROUTE_FLAG_LOOP_BACK or ROUTE_FLAG_RENDER
        private const val RULE_MATCH_ATTRIBUTE_USAGE = 0x1

        const val VIDEO_FLAG_KEYFRAME: Byte = 0x01
        const val VIDEO_FLAG_CONFIG: Byte = 0x02
    }

    private val baseContext: Context?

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

    private fun resolveShellContext(): Context? {
        val ctx = baseContext ?: obtainSystemContext() ?: return null
        val targetPkg = if (Process.myUid() == 2000) "com.android.shell" else "android"
        try {
            val pkgCtx = ctx.createPackageContext(targetPkg, Context.CONTEXT_IGNORE_SECURITY)
            if (pkgCtx != null) return pkgCtx
        } catch (t: Throwable) {
            Log.d(TAG, "createPackageContext($targetPkg) fallback: ${t.message}")
        }
        return object : ContextWrapper(ctx) {
            override fun getPackageName(): String = targetPkg
            override fun getOpPackageName(): String = targetPkg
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

        val shellCtx = resolveShellContext()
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

        // Strategy 1: Privileged AudioPolicy loopback (no MediaProjection needed; supports apps blocking capture)
        if (shellCtx != null) {
            val result = tryCreateAudioPolicyRecord(shellCtx, format)
            if (result != null) {
                record = result.first
                policy = result.second
            }
        }

        // Strategy 2: Direct REMOTE_SUBMIX AudioRecord fallback (uses CAPTURE_AUDIO_OUTPUT)
        if (record == null) {
            record = tryCreateRemoteSubmixRecord(shellCtx, format, minBuf)
        }

        if (record == null || record.state != AudioRecord.STATE_INITIALIZED) {
            lastError = lastError.ifEmpty { "Failed to initialize privileged AudioRecord" }
            try {
                record?.release()
            } catch (_: Throwable) {
            }
            unregisterAudioPolicy(shellCtx, policy)
            try {
                writeFd.close()
            } catch (_: Throwable) {
            }
            return false
        }

        audioRecord = record
        registeredAudioPolicy = policy
        audioFd = writeFd
        audioRunning.set(true)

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
                        Log.w(TAG, "AudioRecord.read returned $read")
                        break
                    }
                }
            } catch (t: Throwable) {
                if (audioRunning.get()) {
                    lastError = "Audio capture error: ${t.message}"
                    Log.e(TAG, lastError, t)
                }
            } finally {
                try {
                    out.close()
                } catch (_: Throwable) {
                }
                cleanupAudioResources(shellCtx)
            }
        }, "ADMirror-AudioCapture")
        audioThread = thread
        thread.start()
        lastError = ""
        return true
    }

    @SuppressLint("PrivateApi")
    private fun tryCreateAudioPolicyRecord(
        ctx: Context,
        format: AudioFormat
    ): Pair<AudioRecord, Any>? {
        val routeModes = intArrayOf(ROUTE_FLAG_LOOP_BACK_RENDER, ROUTE_FLAG_LOOP_BACK)
        val audioManager = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return null

        for (routeFlags in routeModes) {
            var policyObj: Any? = null
            try {
                val ruleBuilderClass = Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder")
                val ruleBuilder = ruleBuilderClass.getDeclaredConstructor().newInstance()
                val addRuleMethod = ruleBuilderClass.getMethod(
                    "addRule",
                    AudioAttributes::class.java,
                    Int::class.javaPrimitiveType
                )
                val usages = intArrayOf(
                    AudioAttributes.USAGE_MEDIA,
                    AudioAttributes.USAGE_GAME,
                    AudioAttributes.USAGE_UNKNOWN,
                    AudioAttributes.USAGE_ASSISTANT,
                    AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE,
                    AudioAttributes.USAGE_ASSISTANCE_SONIFICATION
                )
                for (usage in usages) {
                    val attrs = AudioAttributes.Builder().setUsage(usage).build()
                    addRuleMethod.invoke(ruleBuilder, attrs, RULE_MATCH_ATTRIBUTE_USAGE)
                }
                // Allow capturing privileged streams if method exists
                try {
                    val allowVoice = ruleBuilderClass.getMethod(
                        "voiceCommunicationCaptureAllowed",
                        Boolean::class.javaPrimitiveType
                    )
                    allowVoice.invoke(ruleBuilder, true)
                } catch (_: Throwable) {
                }
                val mixingRule = ruleBuilderClass.getMethod("build").invoke(ruleBuilder)

                val mixClass = Class.forName("android.media.audiopolicy.AudioMix")
                val mixBuilderClass = Class.forName("android.media.audiopolicy.AudioMix\$Builder")
                val mixingRuleClass = Class.forName("android.media.audiopolicy.AudioMixingRule")
                val mixBuilder = mixBuilderClass.getDeclaredConstructor(mixingRuleClass).newInstance(mixingRule)
                mixBuilderClass.getMethod("setFormat", AudioFormat::class.java).invoke(mixBuilder, format)
                mixBuilderClass.getMethod("setRouteFlags", Int::class.javaPrimitiveType).invoke(mixBuilder, routeFlags)
                val audioMix = mixBuilderClass.getMethod("build").invoke(mixBuilder)

                val policyClass = Class.forName("android.media.audiopolicy.AudioPolicy")
                val policyBuilderClass = Class.forName("android.media.audiopolicy.AudioPolicy\$Builder")
                val policyBuilder = policyBuilderClass.getDeclaredConstructor(Context::class.java).newInstance(ctx)
                policyBuilderClass.getMethod("addMix", mixClass).invoke(policyBuilder, audioMix)
                policyObj = policyBuilderClass.getMethod("build").invoke(policyBuilder)

                val registerMethod = AudioManager::class.java.getMethod("registerAudioPolicy", policyClass)
                val status = registerMethod.invoke(audioManager, policyObj) as Int
                if (status != 0) {
                    Log.w(TAG, "registerAudioPolicy(flags=$routeFlags) failed with status=$status")
                    continue
                }

                val createSink = policyClass.getMethod("createAudioRecordSink", mixClass)
                val record = createSink.invoke(policyObj, audioMix) as? AudioRecord
                if (record != null && record.state == AudioRecord.STATE_INITIALIZED) {
                    Log.i(TAG, "AudioPolicy loopback initialized (routeFlags=$routeFlags)")
                    return record to policyObj!!
                }
                record?.release()
                unregisterAudioPolicy(ctx, policyObj)
            } catch (t: Throwable) {
                val msg = t.cause?.message ?: t.message
                Log.w(TAG, "AudioPolicy attempt (flags=$routeFlags) failed: $msg")
                lastError = "AudioPolicy: $msg"
                unregisterAudioPolicy(ctx, policyObj)
            }
        }
        return null
    }

    @SuppressLint("MissingPermission")
    private fun tryCreateRemoteSubmixRecord(
        ctx: Context?,
        format: AudioFormat,
        bufferSize: Int
    ): AudioRecord? {
        return try {
            val builder = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.REMOTE_SUBMIX)
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufferSize)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && ctx != null) {
                builder.setContext(ctx)
            }
            val rec = builder.build()
            if (rec.state == AudioRecord.STATE_INITIALIZED) {
                Log.i(TAG, "REMOTE_SUBMIX AudioRecord initialized")
                rec
            } else {
                rec.release()
                null
            }
        } catch (t: Throwable) {
            lastError = "REMOTE_SUBMIX failed: ${t.message}"
            Log.e(TAG, lastError, t)
            null
        }
    }

    private fun unregisterAudioPolicy(ctx: Context?, policy: Any?) {
        if (ctx == null || policy == null) return
        try {
            val audioManager = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            val policyClass = Class.forName("android.media.audiopolicy.AudioPolicy")
            val unregister = AudioManager::class.java.getMethod("unregisterAudioPolicy", policyClass)
            unregister.invoke(audioManager, policy)
        } catch (_: Throwable) {
        }
    }

    @Synchronized
    private fun cleanupAudioResources(ctx: Context?) {
        audioRunning.set(false)
        try {
            audioRecord?.stop()
        } catch (_: Throwable) {
        }
        try {
            audioRecord?.release()
        } catch (_: Throwable) {
        }
        audioRecord = null
        unregisterAudioPolicy(ctx ?: resolveShellContext(), registeredAudioPolicy)
        registeredAudioPolicy = null
        try {
            audioFd?.close()
        } catch (_: Throwable) {
        }
        audioFd = null
    }

    override fun stopAudio() {
        audioRunning.set(false)
        try {
            audioRecord?.stop()
        } catch (_: Throwable) {
        }
        try {
            audioFd?.close()
        } catch (_: Throwable) {
        }
        audioThread?.let { t ->
            if (t != Thread.currentThread()) {
                try {
                    t.join(500)
                } catch (_: InterruptedException) {
                }
            }
        }
        audioThread = null
        cleanupAudioResources(resolveShellContext())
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

        val safeW = (width and 0xFFFFFFF0.toInt()).coerceIn(256, 4096)
        val safeH = (height and 0xFFFFFFF0.toInt()).coerceIn(256, 4096)
        val safeBitrate = bitrateBps.coerceIn(500_000, 30_000_000)
        val safeFps = fps.coerceIn(10, 120)

        val codec = createAndConfigureHardwareEncoder(mimeType, safeW, safeH, safeBitrate, safeFps)
        if (codec == null) {
            try {
                writeFd.close()
            } catch (_: Throwable) {
            }
            return false
        }

        val inputSurface = try {
            codec.createInputSurface()
        } catch (t: Throwable) {
            lastError = "createInputSurface failed: ${t.message}"
            codec.release()
            try {
                writeFd.close()
            } catch (_: Throwable) {
            }
            return false
        }

        val shellCtx = resolveShellContext()
        val displayCreated = createMirrorDisplay(shellCtx, safeW, safeH, inputSurface)
        if (!displayCreated) {
            lastError = lastError.ifEmpty { "Failed to create privileged virtual display" }
            inputSurface.release()
            codec.release()
            try {
                writeFd.close()
            } catch (_: Throwable) {
            }
            return false
        }

        videoCodec = codec
        videoInputSurface = inputSurface
        videoFd = writeFd
        videoRunning.set(true)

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

                                var flags: Int = 0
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
                    } else if (index == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        // continue
                    }
                }
            } catch (t: Throwable) {
                if (videoRunning.get()) {
                    lastError = "Video encoder loop error: ${t.message}"
                    Log.e(TAG, lastError, t)
                }
            } finally {
                try {
                    out.close()
                } catch (_: Throwable) {
                }
                cleanupVideoResources()
            }
        }, "ADMirror-VideoEncode")
        videoThread = thread
        thread.start()
        lastError = ""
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

        val attempts = listOf(true, false)
        for (extras in attempts) {
            var codec: MediaCodec? = null
            try {
                codec = if (hwName != null) {
                    MediaCodec.createByCodecName(hwName)
                } else {
                    MediaCodec.createEncoderByType(mimeType)
                }
                codec.configure(buildFormat(extras), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                Log.i(TAG, "Configured encoder ${hwName ?: mimeType} ${width}x${height}@${fps}fps ${bitrateBps}bps (extras=$extras)")
                return codec
            } catch (t: Throwable) {
                lastError = "MediaCodec configure failed ($mimeType): ${t.message}"
                Log.w(TAG, lastError)
                try {
                    codec?.release()
                } catch (_: Throwable) {
                }
            }
        }
        return null
    }

    @SuppressLint("PrivateApi")
    private fun createMirrorDisplay(
        shellCtx: Context?,
        width: Int,
        height: Int,
        surface: Surface
    ): Boolean {
        // Path 1: AOSP hidden DisplayManager.createVirtualDisplay(String, int, int, int, Surface) (scrcpy path for Android 11-15)
        if (shellCtx != null) {
            try {
                val dm = shellCtx.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
                if (dm != null) {
                    val method = DisplayManager::class.java.getMethod(
                        "createVirtualDisplay",
                        String::class.java,
                        Int::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType,
                        Surface::class.java
                    )
                    val vd = method.invoke(dm, "AD-Mirror", width, height, Display.DEFAULT_DISPLAY, surface) as? VirtualDisplay
                    if (vd != null) {
                        virtualDisplay = vd
                        Log.i(TAG, "VirtualDisplay created via DisplayManager hidden 5-arg API")
                        return true
                    }
                }
            } catch (t: Throwable) {
                val msg = t.cause?.message ?: t.message
                Log.w(TAG, "DisplayManager 5-arg virtual display failed: $msg")
                lastError = "DisplayManager: $msg"
            }

            // Path 2: DisplayManager public createVirtualDisplay with AUTO_MIRROR flag (works with shell permissions on Android 11-15)
            try {
                val dm = shellCtx.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
                if (dm != null) {
                    val flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR or
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
                    val vd = dm.createVirtualDisplay(
                        "AD-Mirror",
                        width,
                        height,
                        DisplayMetrics.DENSITY_DEFAULT,
                        surface,
                        flags
                    )
                    if (vd != null) {
                        virtualDisplay = vd
                        Log.i(TAG, "VirtualDisplay created via DisplayManager AUTO_MIRROR")
                        return true
                    }
                }
            } catch (t: Throwable) {
                val msg = t.cause?.message ?: t.message
                Log.w(TAG, "DisplayManager AUTO_MIRROR failed: $msg")
                lastError = "DisplayManager(AUTO_MIRROR): $msg"
            }
        }

        // Path 3: SurfaceControl.createDisplay (Android 11-13 & root on Android 14/15)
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
                Log.i(TAG, "Virtual display created via SurfaceControl (secure=$secure)")
                return true
            }
        } catch (t: Throwable) {
            val msg = t.cause?.message ?: t.message
            Log.w(TAG, "SurfaceControl.createDisplay failed: $msg")
            lastError = "SurfaceControl: $msg"
        }

        return false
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
        try {
            virtualDisplay?.release()
        } catch (_: Throwable) {
        }
        virtualDisplay = null

        surfaceControlDisplayToken?.let { token ->
            try {
                val scClass = Class.forName("android.view.SurfaceControl")
                scClass.getMethod("destroyDisplay", IBinder::class.java).invoke(null, token)
            } catch (_: Throwable) {
            }
        }
        surfaceControlDisplayToken = null

        try {
            videoCodec?.stop()
        } catch (_: Throwable) {
        }
        try {
            videoCodec?.release()
        } catch (_: Throwable) {
        }
        videoCodec = null

        try {
            videoInputSurface?.release()
        } catch (_: Throwable) {
        }
        videoInputSurface = null

        try {
            videoFd?.close()
        } catch (_: Throwable) {
        }
        videoFd = null
    }

    override fun stopVideo() {
        videoRunning.set(false)
        try {
            videoFd?.close()
        } catch (_: Throwable) {
        }
        videoThread?.let { t ->
            if (t != Thread.currentThread()) {
                try {
                    t.join(700)
                } catch (_: InterruptedException) {
                }
            }
        }
        videoThread = null
        cleanupVideoResources()
    }

    // ==================== DISPLAY INFO, CODECS & DOZE ====================

    override fun getDisplayInfo(): IntArray {
        try {
            val ctx = resolveShellContext()
            val dm = ctx?.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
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
            val pm = resolveShellContext()?.getSystemService(Context.POWER_SERVICE) as? PowerManager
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
