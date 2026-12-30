package com.admirror.app.model

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object DebugLog {
    private const val MAX_LINES = 250
    private val lines = ArrayDeque<String>(MAX_LINES)
    private val _logText = MutableStateFlow("")
    val logText: StateFlow<String> = _logText.asStateFlow()

    @Volatile
    private var shizukuProbeReport: String = ""

    @Volatile
    private var remoteUserServiceLogs: String = ""

    private fun timestamp(): String {
        return SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
    }

    @Synchronized
    fun log(tag: String, message: String) {
        Log.i("ADMirror/$tag", message)
        val entry = "[${timestamp()}] [$tag] $message"
        if (lines.size >= MAX_LINES) lines.removeFirst()
        lines.addLast(entry)
        publish()
    }

    @Synchronized
    fun error(tag: String, message: String, throwable: Throwable? = null) {
        val full = if (throwable != null) {
            "$message: ${throwable.javaClass.simpleName}: ${throwable.message}"
        } else {
            message
        }
        Log.e("ADMirror/$tag", full, throwable)
        val entry = "[${timestamp()}] [ERR/$tag] $full"
        if (lines.size >= MAX_LINES) lines.removeFirst()
        lines.addLast(entry)
        publish()
    }

    @Synchronized
    fun setShizukuProbeReport(report: String) {
        shizukuProbeReport = report
        publish()
    }

    @Synchronized
    fun setRemoteUserServiceLogs(remoteLogs: String) {
        remoteUserServiceLogs = remoteLogs
        publish()
    }

    @Synchronized
    fun clear() {
        lines.clear()
        shizukuProbeReport = ""
        remoteUserServiceLogs = ""
        publish()
    }

    @Synchronized
    fun buildFullReport(): String {
        return buildString {
            if (shizukuProbeReport.isNotBlank()) {
                appendLine("=== SHIZUKU DEVICE PROBE ===")
                appendLine(shizukuProbeReport.trim())
                appendLine()
            }
            if (remoteUserServiceLogs.isNotBlank()) {
                appendLine("=== SHIZUKU USER SERVICE LOGS ===")
                appendLine(remoteUserServiceLogs.trim())
                appendLine()
            }
            appendLine("=== APP & SERVER LOGS ===")
            if (lines.isEmpty()) {
                appendLine("(empty)")
            } else {
                for (line in lines) appendLine(line)
            }
        }.replace("\u0000", "")
    }

    private fun publish() {
        _logText.value = buildFullReport()
    }
}
