package com.admirror.app.model

import android.media.MediaCodecList
import android.media.MediaFormat

enum class VideoCodec(
    val id: String,
    val wireId: Byte,
    val displayName: String,
    val mimeType: String
) {
    H264("h264", 0, "H.264 (AVC)", MediaFormat.MIMETYPE_VIDEO_AVC),
    H265("h265", 1, "H.265 (HEVC)", MediaFormat.MIMETYPE_VIDEO_HEVC),
    VP9("vp9", 2, "VP9", MediaFormat.MIMETYPE_VIDEO_VP9),
    AV1("av1", 3, "AV1", MediaFormat.MIMETYPE_VIDEO_AV1);

    companion object {
        fun fromId(id: String?): VideoCodec {
            return entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: H264
        }

        fun fromMime(mime: String?): VideoCodec {
            return entries.firstOrNull { it.mimeType.equals(mime, ignoreCase = true) } ?: H264
        }
    }
}

enum class ResolutionPreset(
    val id: String,
    val displayName: String,
    val maxDimension: Int
) {
    P480("480p", "480p (854 max)", 854),
    P720("720p", "720p (1280 max)", 1280),
    P1080("1080p", "1080p (1920 max)", 1920),
    NATIVE("native", "Native", 0),
    CUSTOM("custom", "Custom", -1);

    companion object {
        fun fromId(id: String?): ResolutionPreset {
            return entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: P720
        }
    }
}

data class VideoSettings(
    val enabled: Boolean = false, // OFF by default for zero CPU/battery overhead
    val codec: VideoCodec = VideoCodec.H264,
    val resolutionPreset: ResolutionPreset = ResolutionPreset.P720,
    val customMaxDimension: Int = 1280,
    val bitrateMbps: Int = 4,
    val fps: Int = 30
) {
    fun resolveTargetSize(nativeWidth: Int, nativeHeight: Int): Pair<Int, Int> {
        val srcW = nativeWidth.coerceAtLeast(320)
        val srcH = nativeHeight.coerceAtLeast(320)
        val maxDim = when (resolutionPreset) {
            ResolutionPreset.NATIVE -> 0
            ResolutionPreset.CUSTOM -> customMaxDimension.coerceIn(320, 4096)
            else -> resolutionPreset.maxDimension
        }

        val (rawW, rawH) = if (maxDim <= 0 || maxOf(srcW, srcH) <= maxDim) {
            srcW to srcH
        } else {
            val scale = maxDim.toDouble() / maxOf(srcW, srcH).toDouble()
            (srcW * scale).toInt() to (srcH * scale).toInt()
        }

        // Round down to nearest multiple of 16 for broad hardware MediaCodec compatibility
        val alignedW = (rawW and 0xFFFFFFF0.toInt()).coerceAtLeast(256)
        val alignedH = (rawH and 0xFFFFFFF0.toInt()).coerceAtLeast(256)
        return alignedW to alignedH
    }
}

object HardwareCodecDetector {

    fun detectSupportedVideoCodecs(): List<VideoCodec> {
        val codecList = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        val supportedMimes = mutableSetOf<String>()

        for (info in codecList.codecInfos) {
            if (!info.isEncoder) continue
            if (!info.isHardwareAccelerated || info.isSoftwareOnly) continue
            for (type in info.supportedTypes) {
                supportedMimes.add(type.lowercase())
            }
        }

        val result = VideoCodec.entries.filter { codec ->
            supportedMimes.contains(codec.mimeType.lowercase())
        }

        // Safe fallback (e.g. virtual/emulator environment without HW flag)
        return result.ifEmpty { listOf(VideoCodec.H264) }
    }

    fun findHardwareEncoderName(mimeType: String): String? {
        val codecList = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        // Prefer non-alias hardware-accelerated encoder
        val preferred = codecList.codecInfos.firstOrNull { info ->
            info.isEncoder &&
                info.isHardwareAccelerated &&
                !info.isSoftwareOnly &&
                !info.isAlias &&
                info.supportedTypes.any { it.equals(mimeType, ignoreCase = true) }
        }
        if (preferred != null) return preferred.name

        return codecList.codecInfos.firstOrNull { info ->
            info.isEncoder &&
                info.isHardwareAccelerated &&
                !info.isSoftwareOnly &&
                info.supportedTypes.any { it.equals(mimeType, ignoreCase = true) }
        }?.name
    }
}
