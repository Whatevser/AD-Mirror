package com.admirror.app.model

import android.media.MediaCodecList
import android.media.MediaFormat

enum class DisplayMode(val id: String, val displayName: String) {
    MIRROR_MAIN("mirror_main", "Mirror Main Phone Screen"),
    CUSTOM_VIRTUAL("custom_virtual", "Custom Virtual Display (16:9 / Gaming)");

    companion object {
        fun fromId(id: String?): DisplayMode {
            return entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: MIRROR_MAIN
        }
    }
}

enum class VirtualDisplayPreset(
    val id: String,
    val displayName: String,
    val width: Int,
    val height: Int,
    val dpi: Int
) {
    HD_720("720p_16_9", "1280×720 (720p 16:9, 240 dpi)", 1280, 720, 240),
    FHD_1080("1080p_16_9", "1920×1080 (1080p 16:9, 320 dpi)", 1920, 1080, 320),
    QHD_1440("1440p_16_9", "2560×1440 (1440p 16:9, 400 dpi)", 2560, 1440, 400),
    CUSTOM("custom", "Custom Width × Height × DPI", 1920, 1080, 320);

    companion object {
        fun fromId(id: String?): VirtualDisplayPreset {
            return entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: FHD_1080
        }
    }
}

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
    val enabled: Boolean = false,
    val displayMode: DisplayMode = DisplayMode.MIRROR_MAIN,
    val virtualDisplayPreset: VirtualDisplayPreset = VirtualDisplayPreset.FHD_1080,
    val virtualWidth: Int = 1920,
    val virtualHeight: Int = 1080,
    val virtualDpi: Int = 320,
    val codec: VideoCodec = VideoCodec.H264,
    val resolutionPreset: ResolutionPreset = ResolutionPreset.P720,
    val customMaxDimension: Int = 1280,
    val bitrateMbps: Int = 4,
    val fps: Int = 30
) {
    fun resolveVirtualDisplayConfig(): Triple<Int, Int, Int> {
        val (w, h, dpi) = if (virtualDisplayPreset == VirtualDisplayPreset.CUSTOM) {
            Triple(
                virtualWidth.coerceIn(480, 3840),
                virtualHeight.coerceIn(320, 2160),
                virtualDpi.coerceIn(120, 640)
            )
        } else {
            Triple(virtualDisplayPreset.width, virtualDisplayPreset.height, virtualDisplayPreset.dpi)
        }
        val alignedW = (w and 0xFFFFFFF0.toInt()).coerceAtLeast(320)
        val alignedH = (h and 0xFFFFFFF0.toInt()).coerceAtLeast(256)
        return Triple(alignedW, alignedH, dpi)
    }

    fun resolveTargetSize(nativeWidth: Int, nativeHeight: Int): Pair<Int, Int> {
        if (displayMode == DisplayMode.CUSTOM_VIRTUAL) {
            val (vw, vh, _) = resolveVirtualDisplayConfig()
            return vw to vh
        }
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

        return result.ifEmpty { listOf(VideoCodec.H264) }
    }

    fun findHardwareEncoderName(mimeType: String): String? {
        val codecList = MediaCodecList(MediaCodecList.REGULAR_CODECS)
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
