package com.admirror.app.model

enum class AudioQualityPreset(
    val id: String,
    val displayName: String,
    val formatCode: Byte, // 0 = PCM16, 1 = PCM Float32, 2 = Opus
    val sampleRate: Int,
    val channels: Int,
    val bitrateBps: Int
) {
    PCM_48K_16B_STEREO("pcm_48k_16b_stereo", "PCM 48 kHz · 16-bit Stereo (1.54 Mbps)", 0, 48_000, 2, 1_536_000),
    PCM_48K_FLOAT_STEREO("pcm_48k_f32_stereo", "PCM 48 kHz · 32-bit Float (3.07 Mbps)", 1, 48_000, 2, 3_072_000),
    PCM_24K_16B_STEREO("pcm_24k_16b_stereo", "PCM 24 kHz · 16-bit Stereo (768 kbps)", 0, 24_000, 2, 768_000),
    PCM_48K_16B_MONO("pcm_48k_16b_mono", "PCM 48 kHz · 16-bit Mono (768 kbps)", 0, 48_000, 1, 768_000),
    OPUS_64K("opus_64k", "Opus 64 kbps (Low Bandwidth, HTTPS)", 2, 48_000, 2, 64_000),
    OPUS_128K("opus_128k", "Opus 128 kbps (Balanced, HTTPS)", 2, 48_000, 2, 128_000),
    OPUS_192K("opus_192k", "Opus 192 kbps (High Quality, HTTPS)", 2, 48_000, 2, 192_000),
    OPUS_256K("opus_256k", "Opus 256 kbps (Ultra, HTTPS)", 2, 48_000, 2, 256_000);

    val isOpus: Boolean get() = formatCode == 2.toByte()

    companion object {
        fun fromId(id: String?): AudioQualityPreset {
            return entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: PCM_48K_16B_STEREO
        }
    }
}

enum class AudioBufferPreset(val ms: Int, val displayName: String) {
    ULTRA_LOW(20, "20 ms (Ultra-Low Latency)"),
    BALANCED(35, "35 ms (Balanced)"),
    SMOOTH(80, "80 ms (Smooth)"),
    STABLE(150, "150 ms (Weak Wi-Fi)");

    companion object {
        fun fromMs(ms: Int): AudioBufferPreset {
            return entries.firstOrNull { it.ms == ms } ?: BALANCED
        }
    }
}
