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

data class MirrorUiState(
    val shizukuStatus: ShizukuStatus = ShizukuStatus.NOT_RUNNING,
    val serverRunning: Boolean = false,
    val httpsEnabled: Boolean = false,
    val lanIp: String = "0.0.0.0",
    val httpPort: Int = 8080,
    val httpsPort: Int = 8443,
    val activeClients: Int = 0,
    val audioStreaming: Boolean = false,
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
