package com.admirror.app.shizuku

import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.os.Process
import android.util.DisplayMetrics
import android.util.Log
import android.view.Surface
import com.admirror.app.model.HardwareCodecDetector
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Fallback video encoder using standard MediaProjection if a device ROM restricts
 * Shizuku's privileged VirtualDisplay/SurfaceControl APIs.
 */
class MediaProjectionVideoFallback(private val context: Context) {

    companion object {
        private const val TAG = "MediaProjFallback"
    }

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var codec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var encodeThread: Thread? = null
    private val running = AtomicBoolean(false)

    @Volatile
    private var savedResultCode: Int = 0
    @Volatile
    private var savedResultData: Intent? = null

    fun setProjectionGrant(resultCode: Int, data: Intent?) {
        savedResultCode = resultCode
        savedResultData = data
    }

    fun hasGrant(): Boolean = savedResultData != null

    fun start(
        mimeType: String,
        width: Int,
        height: Int,
        bitrateBps: Int,
        fps: Int,
        onFrame: (flags: Byte, ptsUs: Long, payload: ByteArray) -> Unit
    ): Boolean {
        stop()
        val data = savedResultData ?: return false
        val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
            ?: return false

        val projection = try {
            mgr.getMediaProjection(savedResultCode, data)
        } catch (t: Throwable) {
            Log.e(TAG, "getMediaProjection failed", t)
            return false
        } ?: return false

        val hwName = HardwareCodecDetector.findHardwareEncoderName(mimeType)
        val mediaCodec = try {
            val c = if (hwName != null) MediaCodec.createByCodecName(hwName) else MediaCodec.createEncoderByType(mimeType)
            val fmt = MediaFormat.createVideoFormat(mimeType, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
            }
            c.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            c
        } catch (t: Throwable) {
            Log.e(TAG, "Fallback MediaCodec configure failed", t)
            projection.stop()
            return false
        }

        val surface = mediaCodec.createInputSurface()
        val vd = try {
            projection.createVirtualDisplay(
                "AD-Mirror-Fallback",
                width,
                height,
                DisplayMetrics.DENSITY_DEFAULT,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface,
                null,
                null
            )
        } catch (t: Throwable) {
            Log.e(TAG, "MediaProjection createVirtualDisplay failed", t)
            surface.release()
            mediaCodec.release()
            projection.stop()
            return false
        }

        mediaProjection = projection
        virtualDisplay = vd
        codec = mediaCodec
        inputSurface = surface
        running.set(true)

        encodeThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
            val info = MediaCodec.BufferInfo()
            try {
                mediaCodec.start()
                while (running.get()) {
                    val idx = mediaCodec.dequeueOutputBuffer(info, 25_000L)
                    if (idx >= 0) {
                        try {
                            val buf = mediaCodec.getOutputBuffer(idx)
                            if (buf != null && info.size > 0) {
                                buf.position(info.offset)
                                buf.limit(info.offset + info.size)
                                val dataBytes = ByteArray(info.size)
                                buf.get(dataBytes)
                                var flags = 0
                                if ((info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0) {
                                    flags = flags or MirrorUserService.VIDEO_FLAG_KEYFRAME.toInt()
                                }
                                if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                                    flags = flags or MirrorUserService.VIDEO_FLAG_CONFIG.toInt()
                                }
                                onFrame(flags.toByte(), info.presentationTimeUs, dataBytes)
                            }
                        } finally {
                            mediaCodec.releaseOutputBuffer(idx, false)
                        }
                    }
                }
            } catch (t: Throwable) {
                if (running.get()) Log.e(TAG, "Fallback encode error", t)
            } finally {
                cleanup()
            }
        }, "ADMirror-FallbackVideo").also { it.start() }

        return true
    }

    fun requestKeyFrame() {
        try {
            codec?.setParameters(Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            })
        } catch (_: Throwable) {
        }
    }

    @Synchronized
    private fun cleanup() {
        running.set(false)
        try { virtualDisplay?.release() } catch (_: Throwable) {}
        virtualDisplay = null
        try { codec?.stop() } catch (_: Throwable) {}
        try { codec?.release() } catch (_: Throwable) {}
        codec = null
        try { inputSurface?.release() } catch (_: Throwable) {}
        inputSurface = null
        try { mediaProjection?.stop() } catch (_: Throwable) {}
        mediaProjection = null
    }

    fun stop() {
        running.set(false)
        encodeThread?.let {
            if (it != Thread.currentThread()) {
                try { it.join(600) } catch (_: InterruptedException) {}
            }
        }
        encodeThread = null
        cleanup()
    }
}
