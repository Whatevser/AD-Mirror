package com.admirror.app.model

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class ShizukuStatus {
    NOT_RUNNING,
    PERMISSION_REQUIRED,
    BINDING,
    READY
}

enum class AudioCaptureMode(val code: Int, val displayName: String) {
    AUTO(0, "Auto (AudioPolicy -> Submix)"),
    AUDIOPOLICY_KEEP_SPEAKER(1, "Keep Phone Audio (AudioPolicy)"),
    AUDIOPOLICY_MUTE_PHONE(2, "Mute Phone (AudioPolicy)"),
    REMOTE_SUBMIX(3, "REMOTE_SUBMIX (scrcpy output)");

    companion object {
        fun fromCode(code: Int): AudioCaptureMode = entries.firstOrNull { it.code == code } ?: AUTO
    }
}

data class LaunchableApp(
    val label: String,
    val component: String
)

data class MirrorUiState(
    val shizukuStatus: ShizukuStatus = ShizukuStatus.NOT_RUNNING,
    val serverRunning: Boolean = false,
    val httpsEnabled: Boolean = false,
    val lanIp: String = "0.0.0.0",
    val httpPort: Int = 8080,
    val httpsPort: Int = 8443,
    val activeClients: Int = 0,
    val audioEnabled: Boolean = true,
    val audioStreaming: Boolean = false,
    val audioQuality: AudioQualityPreset = AudioQualityPreset.PCM_48K_16B_STEREO,
    val audioBuffer: AudioBufferPreset = AudioBufferPreset.BALANCED,
    val audioMode: AudioCaptureMode = AudioCaptureMode.AUTO,
    val videoStreaming: Boolean = false,
    val activeVideoWidth: Int = 0,
    val activeVideoHeight: Int = 0,
    val activeDisplayId: Int = 0,
    val dozeWhitelisted: Boolean = false,
    val availableCodecs: List<VideoCodec> = listOf(VideoCodec.H264),
    val videoSettings: VideoSettings = VideoSettings(),
    val launchableApps: List<LaunchableApp> = emptyList(),
    val selectedLaunchApp: String = "",
    val autoLaunchApp: Boolean = false,
    val interactiveControlEnabled: Boolean = true,
    val gamepadEnabled: Boolean = true,
    val autoRotateVideo: Boolean = true,
    val statusMessage: String = "Idle",
    val diagnosticInfo: String = "",
    val needsMediaProjectionFallback: Boolean = false
)

object MirrorStateHolder {
    private val _state = MutableStateFlow(MirrorUiState())
    val state: StateFlow<MirrorUiState> = _state.asStateFlow()

    fun update(block: (MirrorUiState) -> MirrorUiState) {
        _state.update(block)
    }

    fun current(): MirrorUiState = _state.value
}
