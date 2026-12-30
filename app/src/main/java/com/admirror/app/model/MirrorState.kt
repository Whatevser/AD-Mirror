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
    AUDIOPOLICY_KEEP_SPEAKER(1, "AudioPolicy (Keep Phone Audio)"),
    AUDIOPOLICY_MUTE_PHONE(2, "AudioPolicy (Mute Phone)"),
    REMOTE_SUBMIX(3, "REMOTE_SUBMIX (scrcpy output)");

    companion object {
        fun fromCode(code: Int): AudioCaptureMode = entries.firstOrNull { it.code == code } ?: AUTO
    }
}

data class MirrorUiState(
    val shizukuStatus: ShizukuStatus = ShizukuStatus.NOT_RUNNING,
    val serverRunning: Boolean = false,
    val httpsEnabled: Boolean = false,
    val lanIp: String = "0.0.0.0",
    val httpPort: Int = 8080,
    val httpsPort: Int = 8443,
    val activeClients: Int = 0,
    val audioStreaming: Boolean = false,
    val audioMode: AudioCaptureMode = AudioCaptureMode.AUTO,
    val videoStreaming: Boolean = false,
    val activeVideoWidth: Int = 0,
    val activeVideoHeight: Int = 0,
    val dozeWhitelisted: Boolean = false,
    val availableCodecs: List<VideoCodec> = listOf(VideoCodec.H264),
    val videoSettings: VideoSettings = VideoSettings(),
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
