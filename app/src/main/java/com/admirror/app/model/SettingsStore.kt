package com.admirror.app.model

import android.content.Context
import android.content.SharedPreferences

/**
 * Persists all phone-side AD-Mirror settings across app restarts.
 */
object SettingsStore {
    private const val PREFS_NAME = "ad_mirror_settings"

    private const val KEY_HTTPS_ENABLED = "https_enabled"
    private const val KEY_AUDIO_ENABLED_DEFAULT = "audio_enabled_default"
    private const val KEY_AUDIO_QUALITY = "audio_quality"
    private const val KEY_AUDIO_BUFFER_MS = "audio_buffer_ms"
    private const val KEY_AUDIO_MODE = "audio_mode"
    private const val KEY_VIDEO_ENABLED_DEFAULT = "video_enabled_default"
    private const val KEY_DISPLAY_MODE = "display_mode"
    private const val KEY_VD_PRESET = "vd_preset"
    private const val KEY_VD_WIDTH = "vd_width"
    private const val KEY_VD_HEIGHT = "vd_height"
    private const val KEY_VD_DPI = "vd_dpi"
    private const val KEY_VIDEO_CODEC = "video_codec"
    private const val KEY_VIDEO_RES_PRESET = "video_res_preset"
    private const val KEY_VIDEO_CUSTOM_MAX_DIM = "video_custom_max_dim"
    private const val KEY_VIDEO_BITRATE_MBPS = "video_bitrate_mbps"
    private const val KEY_VIDEO_FPS = "video_fps"
    private const val KEY_SELECTED_LAUNCH_APP = "selected_launch_app"
    private const val KEY_AUTO_LAUNCH_APP = "auto_launch_app"
    private const val KEY_INTERACTIVE_CONTROL = "interactive_control"
    private const val KEY_GAMEPAD_ENABLED = "gamepad_enabled"
    private const val KEY_AUTO_ROTATE_VIDEO = "auto_rotate_video"

    @Volatile
    private var prefs: SharedPreferences? = null

    private fun getPrefs(context: Context): SharedPreferences {
        return prefs ?: synchronized(this) {
            prefs ?: context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .also { prefs = it }
        }
    }

    fun loadIntoState(context: Context) {
        val p = getPrefs(context)
        val https = p.getBoolean(KEY_HTTPS_ENABLED, false)
        val audioEnabled = p.getBoolean(KEY_AUDIO_ENABLED_DEFAULT, true)
        val audioQuality = AudioQualityPreset.fromId(p.getString(KEY_AUDIO_QUALITY, null))
        val audioBuffer = AudioBufferPreset.fromMs(p.getInt(KEY_AUDIO_BUFFER_MS, AudioBufferPreset.BALANCED.ms))
        val audioMode = AudioCaptureMode.fromCode(p.getInt(KEY_AUDIO_MODE, AudioCaptureMode.AUTO.code))

        val videoEnabled = p.getBoolean(KEY_VIDEO_ENABLED_DEFAULT, false)
        val displayMode = DisplayMode.fromId(p.getString(KEY_DISPLAY_MODE, null))
        val vdPreset = VirtualDisplayPreset.fromId(p.getString(KEY_VD_PRESET, null))
        val vdWidth = p.getInt(KEY_VD_WIDTH, 1920).coerceIn(480, 3840)
        val vdHeight = p.getInt(KEY_VD_HEIGHT, 1080).coerceIn(320, 2160)
        val vdDpi = p.getInt(KEY_VD_DPI, 320).coerceIn(120, 640)
        val videoCodec = VideoCodec.fromId(p.getString(KEY_VIDEO_CODEC, null))
        val resPreset = ResolutionPreset.fromId(p.getString(KEY_VIDEO_RES_PRESET, null))
        val customMaxDim = p.getInt(KEY_VIDEO_CUSTOM_MAX_DIM, 1280).coerceIn(320, 4096)
        val bitrateMbps = p.getInt(KEY_VIDEO_BITRATE_MBPS, 4).coerceIn(1, 40)
        val fps = p.getInt(KEY_VIDEO_FPS, 30).coerceIn(15, 120)

        val selectedApp = p.getString(KEY_SELECTED_LAUNCH_APP, "") ?: ""
        val autoLaunch = p.getBoolean(KEY_AUTO_LAUNCH_APP, false)
        val interactive = p.getBoolean(KEY_INTERACTIVE_CONTROL, true)
        val gamepad = p.getBoolean(KEY_GAMEPAD_ENABLED, true)
        val autoRotate = p.getBoolean(KEY_AUTO_ROTATE_VIDEO, true)

        MirrorStateHolder.update { cur ->
            val validCodec = if (cur.availableCodecs.contains(videoCodec)) videoCodec else cur.availableCodecs.first()
            cur.copy(
                httpsEnabled = https,
                audioEnabled = audioEnabled,
                audioQuality = audioQuality,
                audioBuffer = audioBuffer,
                audioMode = audioMode,
                videoSettings = VideoSettings(
                    enabled = videoEnabled,
                    displayMode = displayMode,
                    virtualDisplayPreset = vdPreset,
                    virtualWidth = vdWidth,
                    virtualHeight = vdHeight,
                    virtualDpi = vdDpi,
                    codec = validCodec,
                    resolutionPreset = resPreset,
                    customMaxDimension = customMaxDim,
                    bitrateMbps = bitrateMbps,
                    fps = fps
                ),
                selectedLaunchApp = selectedApp,
                autoLaunchApp = autoLaunch,
                interactiveControlEnabled = interactive,
                gamepadEnabled = gamepad,
                autoRotateVideo = autoRotate
            )
        }
    }

    fun saveFromState(context: Context, state: MirrorUiState = MirrorStateHolder.current()) {
        getPrefs(context).edit()
            .putBoolean(KEY_HTTPS_ENABLED, state.httpsEnabled)
            .putBoolean(KEY_AUDIO_ENABLED_DEFAULT, state.audioEnabled)
            .putString(KEY_AUDIO_QUALITY, state.audioQuality.id)
            .putInt(KEY_AUDIO_BUFFER_MS, state.audioBuffer.ms)
            .putInt(KEY_AUDIO_MODE, state.audioMode.code)
            .putBoolean(KEY_VIDEO_ENABLED_DEFAULT, state.videoSettings.enabled)
            .putString(KEY_DISPLAY_MODE, state.videoSettings.displayMode.id)
            .putString(KEY_VD_PRESET, state.videoSettings.virtualDisplayPreset.id)
            .putInt(KEY_VD_WIDTH, state.videoSettings.virtualWidth)
            .putInt(KEY_VD_HEIGHT, state.videoSettings.virtualHeight)
            .putInt(KEY_VD_DPI, state.videoSettings.virtualDpi)
            .putString(KEY_VIDEO_CODEC, state.videoSettings.codec.id)
            .putString(KEY_VIDEO_RES_PRESET, state.videoSettings.resolutionPreset.id)
            .putInt(KEY_VIDEO_CUSTOM_MAX_DIM, state.videoSettings.customMaxDimension)
            .putInt(KEY_VIDEO_BITRATE_MBPS, state.videoSettings.bitrateMbps)
            .putInt(KEY_VIDEO_FPS, state.videoSettings.fps)
            .putString(KEY_SELECTED_LAUNCH_APP, state.selectedLaunchApp)
            .putBoolean(KEY_AUTO_LAUNCH_APP, state.autoLaunchApp)
            .putBoolean(KEY_INTERACTIVE_CONTROL, state.interactiveControlEnabled)
            .putBoolean(KEY_GAMEPAD_ENABLED, state.gamepadEnabled)
            .putBoolean(KEY_AUTO_ROTATE_VIDEO, state.autoRotateVideo)
            .apply()
    }
}
