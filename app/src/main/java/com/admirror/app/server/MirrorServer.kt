package com.admirror.app.server

import android.content.Context
import android.util.Base64
import android.util.Log
import com.admirror.app.model.DebugLog
import com.admirror.app.model.MirrorStateHolder
import com.admirror.app.model.ShizukuStatus
import com.admirror.app.shizuku.ShizukuBridge
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight single-port HTTP + RFC 6455 WebSocket server.
 * Supports plain HTTP/WS on :8080 and optional self-signed HTTPS/WSS on :8443.
 * Settings are phone-only; browser clients toggle Audio/Video streams and send interactive input events.
 */
class MirrorServer(
    private val context: Context,
    private val onClientCountChanged: (Int) -> Unit,
    private val onClientConnected: (WsClient) -> Unit,
    private val onStreamToggleCommand: (audioEnabled: Boolean?, videoEnabled: Boolean?) -> Unit,
    private val onClientCapabilitiesChanged: (allSupportOpus: Boolean) -> Unit,
    private val onKeyFrameRequested: () -> Unit,
    private val onTouchInput: (action: Int, nx: Float, ny: Float) -> Unit,
    private val onScrollInput: (nx: Float, ny: Float, dx: Float, dy: Float) -> Unit,
    private val onKeyInput: (keyCode: Int, metaState: Int) -> Unit,
    private val onTextInput: (text: String) -> Unit,
    private val onGamepadInput: (lx: Float, ly: Float, rx: Float, ry: Float, l2: Float, r2: Float, buttons: Int, hat: Int) -> Unit,
    private val onGamepadDisconnect: () -> Unit,
    private val onLaunchAppCommand: (component: String) -> Unit
) {

    companion object {
        private const val TAG = "MirrorServer"
        private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        const val HTTP_PORT = 8080
        const val HTTPS_PORT = 8443

        const val PACKET_TYPE_AUDIO: Byte = 0x01
        const val PACKET_TYPE_VIDEO: Byte = 0x02
    }

    private val running = AtomicBoolean(false)
    private var httpServerSocket: ServerSocket? = null
    private var httpsServerSocket: ServerSocket? = null
    private var httpAcceptThread: Thread? = null
    private var httpsAcceptThread: Thread? = null

    @Volatile
    private var currentCertPem: String = ""

    private val clients = CopyOnWriteArrayList<WsClient>()

    private val indexHtmlBytes: ByteArray by lazy {
        context.assets.open("web/index.html").use { it.readBytes() }
    }
    private val workletJsBytes: ByteArray by lazy {
        context.assets.open("web/worklet.js").use { it.readBytes() }
    }

    fun start(enableHttps: Boolean, lanIp: String) {
        if (running.getAndSet(true)) return

        val bindAddr = InetAddress.getByName("0.0.0.0")
        val plainSocket = ServerSocket(HTTP_PORT, 32, bindAddr).apply {
            reuseAddress = true
        }
        httpServerSocket = plainSocket
        httpAcceptThread = Thread({ acceptLoop(plainSocket, "HTTP") }, "ADMirror-HTTP-Accept").also { it.start() }

        if (enableHttps) {
            startHttpsListener(lanIp)
        }
        Log.i(TAG, "Server started on :$HTTP_PORT (https=$enableHttps)")
    }

    fun setHttpsEnabled(enabled: Boolean, lanIp: String) {
        if (!running.get()) return
        if (enabled && httpsServerSocket == null) {
            startHttpsListener(lanIp)
        } else if (!enabled && httpsServerSocket != null) {
            stopHttpsListener()
        }
        broadcastState()
    }

    private fun startHttpsListener(lanIp: String) {
        try {
            val tls = SelfSignedTlsHelper.getOrCreateTlsContext(lanIp)
            currentCertPem = tls.certPem
            val bindAddr = InetAddress.getByName("0.0.0.0")
            val sslSock = tls.sslContext.serverSocketFactory.createServerSocket(HTTPS_PORT, 32, bindAddr).apply {
                reuseAddress = true
            }
            httpsServerSocket = sslSock
            httpsAcceptThread = Thread({ acceptLoop(sslSock, "HTTPS") }, "ADMirror-HTTPS-Accept").also { it.start() }
            Log.i(TAG, "HTTPS/WSS listener started on :$HTTPS_PORT")
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to start HTTPS listener", t)
            MirrorStateHolder.update {
                it.copy(httpsEnabled = false, statusMessage = "HTTPS failed: ${t.message}")
            }
        }
    }

    private fun stopHttpsListener() {
        try { httpsServerSocket?.close() } catch (_: Throwable) {}
        httpsServerSocket = null
        httpsAcceptThread = null
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        try { httpServerSocket?.close() } catch (_: Throwable) {}
        httpServerSocket = null
        stopHttpsListener()

        for (c in clients) c.close()
        clients.clear()
        onClientCountChanged(0)
        Log.i(TAG, "Server stopped")
    }

    fun clientCount(): Int = clients.size

    fun allClientsSupportOpus(): Boolean {
        if (clients.isEmpty()) return true
        return clients.all { it.supportsOpus }
    }

    private fun acceptLoop(serverSocket: ServerSocket, label: String) {
        while (running.get() && !serverSocket.isClosed) {
            try {
                val socket = serverSocket.accept()
                socket.tcpNoDelay = true
                socket.soTimeout = 15_000
                Thread({ handleConnection(socket) }, "ADMirror-Conn-$label").start()
            } catch (_: SocketException) {
                break
            } catch (t: Throwable) {
                if (running.get()) Log.w(TAG, "Accept error ($label): ${t.message}")
            }
        }
    }

    private fun handleConnection(socket: Socket) {
        try {
            val input = BufferedInputStream(socket.getInputStream(), 8192)
            val output = socket.getOutputStream()

            val requestLine = readLineCrLf(input) ?: run {
                socket.close()
                return
            }
            val parts = requestLine.split(" ")
            if (parts.size < 2) {
                socket.close()
                return
            }
            val method = parts[0].uppercase()
            val rawPath = parts[1].substringBefore("?")

            val headers = HashMap<String, String>()
            while (true) {
                val line = readLineCrLf(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
                }
            }

            val upgrade = headers["upgrade"]?.lowercase()
            val wsKey = headers["sec-websocket-key"]

            if (upgrade == "websocket" && !wsKey.isNullOrEmpty()) {
                val accept = computeWebSocketAccept(wsKey)
                val handshake = buildString {
                    append("HTTP/1.1 101 Switching Protocols\r\n")
                    append("Upgrade: websocket\r\n")
                    append("Connection: Upgrade\r\n")
                    append("Sec-WebSocket-Accept: ").append(accept).append("\r\n\r\n")
                }
                output.write(handshake.toByteArray(Charsets.US_ASCII))
                output.flush()

                socket.soTimeout = 0
                val client = WsClient(socket, input, output)
                registerClient(client)
                client.runLoop()
                return
            }

            if (method != "GET" && method != "HEAD") {
                sendHttp(output, 405, "text/plain", "Method Not Allowed".toByteArray())
                socket.close()
                return
            }

            when (rawPath) {
                "/", "/index.html" -> {
                    sendHttp(output, 200, "text/html; charset=utf-8", indexHtmlBytes, method == "HEAD")
                }
                "/worklet.js" -> {
                    sendHttp(output, 200, "application/javascript; charset=utf-8", workletJsBytes, method == "HEAD")
                }
                "/api/info" -> {
                    val json = buildStateJson().toString().toByteArray(Charsets.UTF_8)
                    sendHttp(output, 200, "application/json; charset=utf-8", json, method == "HEAD")
                }
                "/api/debug" -> {
                    ShizukuBridge.syncRemoteDebugLogs()
                    val text = DebugLog.buildFullReport().toByteArray(Charsets.UTF_8)
                    sendHttp(output, 200, "text/plain; charset=utf-8", text, method == "HEAD")
                }
                "/api/apps" -> {
                    var apps = MirrorStateHolder.current().launchableApps
                    if (apps.isEmpty()) {
                        apps = ShizukuBridge.refreshLaunchableApps()
                    }
                    val arr = JSONArray()
                    for (a in apps) {
                        arr.put(JSONObject().apply {
                            put("label", a.label)
                            put("component", a.component)
                        })
                    }
                    sendHttp(output, 200, "application/json; charset=utf-8", arr.toString().toByteArray(Charsets.UTF_8), method == "HEAD")
                }
                "/cert.pem" -> {
                    if (currentCertPem.isNotEmpty()) {
                        sendHttp(output, 200, "application/x-pem-file", currentCertPem.toByteArray(Charsets.UTF_8), method == "HEAD")
                    } else {
                        sendHttp(output, 404, "text/plain", "HTTPS not enabled".toByteArray(), method == "HEAD")
                    }
                }
                else -> {
                    sendHttp(output, 404, "text/plain", "Not Found".toByteArray(), method == "HEAD")
                }
            }
            socket.close()
        } catch (_: Throwable) {
            try { socket.close() } catch (_: Throwable) {}
        }
    }

    private fun sendHttp(
        output: OutputStream,
        status: Int,
        contentType: String,
        body: ByteArray,
        headOnly: Boolean = false
    ) {
        val reason = when (status) {
            200 -> "OK"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            else -> "Error"
        }
        val header = buildString {
            append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(body.size).append("\r\n")
            append("Cache-Control: no-store\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(header.toByteArray(Charsets.US_ASCII))
        if (!headOnly && body.isNotEmpty()) {
            output.write(body)
        }
        output.flush()
    }

    private fun readLineCrLf(input: BufferedInputStream): String? {
        val baos = ByteArrayOutputStream(128)
        var prev = -1
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (baos.size() == 0) null else baos.toString("ISO-8859-1")
            }
            if (b == '\n'.code) {
                val bytes = baos.toByteArray()
                val len = if (prev == '\r'.code && bytes.isNotEmpty()) bytes.size - 1 else bytes.size
                return String(bytes, 0, len, Charsets.ISO_8859_1)
            }
            baos.write(b)
            prev = b
        }
    }

    private fun computeWebSocketAccept(key: String): String {
        val sha1 = MessageDigest.getInstance("SHA-1")
        val digest = sha1.digest((key + WS_GUID).toByteArray(Charsets.US_ASCII))
        return Base64.encodeToString(digest, Base64.NO_WRAP)
    }

    private fun registerClient(client: WsClient) {
        clients.add(client)
        val count = clients.size
        onClientCountChanged(count)
        client.sendText(buildStateJson().toString())
        onClientConnected(client)
        broadcastState()
    }

    private fun unregisterClient(client: WsClient) {
        if (clients.remove(client)) {
            val count = clients.size
            onClientCountChanged(count)
            broadcastState()
        }
    }

    fun broadcastState() {
        val text = buildStateJson().toString()
        for (c in clients) {
            c.sendText(text)
        }
    }

    /**
     * 16-byte 4-byte-aligned audio packet:
     * [0]=0x01, [1]=formatCode(0=PCM16,1=PCMF32,2=Opus), [2]=channels(1|2), [3]=flags,
     * [4..7]=sampleRate(uint32 BE), [8..15]=timestampUs(uint64 BE), [16..N]=payload
     */
    fun broadcastAudio(
        formatCode: Byte,
        channels: Byte,
        flags: Byte,
        sampleRate: Int,
        timestampUs: Long,
        payload: ByteArray,
        length: Int
    ) {
        if (clients.isEmpty()) return
        val frame = ByteArray(16 + length)
        frame[0] = PACKET_TYPE_AUDIO
        frame[1] = formatCode
        frame[2] = channels
        frame[3] = flags
        val bb = ByteBuffer.wrap(frame, 4, 12).order(ByteOrder.BIG_ENDIAN)
        bb.putInt(sampleRate)
        bb.putLong(timestampUs)
        System.arraycopy(payload, 0, frame, 16, length)

        for (c in clients) {
            c.enqueueBinary(frame, isAudio = true, isCritical = false)
        }
    }

    fun broadcastVideo(
        flags: Byte,
        codecWireId: Byte,
        width: Int,
        height: Int,
        ptsUs: Long,
        payload: ByteArray,
        targetClient: WsClient? = null
    ) {
        if (targetClient == null && clients.isEmpty()) return
        val frame = ByteArray(15 + payload.size)
        frame[0] = PACKET_TYPE_VIDEO
        frame[1] = flags
        frame[2] = codecWireId
        val bb = ByteBuffer.wrap(frame, 3, 12).order(ByteOrder.BIG_ENDIAN)
        bb.putShort(width.toShort())
        bb.putShort(height.toShort())
        bb.putLong(ptsUs)
        System.arraycopy(payload, 0, frame, 15, payload.size)

        val isCritical = flags.toInt() != 0
        if (targetClient != null) {
            targetClient.enqueueBinary(frame, isAudio = false, isCritical = isCritical)
        } else {
            for (c in clients) {
                c.enqueueBinary(frame, isAudio = false, isCritical = isCritical)
            }
        }
    }

    fun buildStateJson(): JSONObject {
        val s = MirrorStateHolder.current()
        return JSONObject().apply {
            put("type", "state")
            put("audio", JSONObject().apply {
                put("enabled", s.audioEnabled)
                put("active", s.audioStreaming)
                put("quality", s.audioQuality.displayName)
                put("formatCode", s.audioQuality.formatCode.toInt())
                put("sampleRate", s.audioQuality.sampleRate)
                put("channels", s.audioQuality.channels)
                put("bufferMs", s.audioBuffer.ms)
            })
            put("video", JSONObject().apply {
                put("enabled", s.videoSettings.enabled)
                put("streaming", s.videoStreaming)
                put("displayMode", s.videoSettings.displayMode.id)
                put("displayModeLabel", s.videoSettings.displayMode.displayName)
                put("displayId", s.activeDisplayId)
                put("codec", s.videoSettings.codec.displayName)
                put("resolution", if (s.videoSettings.displayMode.id == "custom_virtual") {
                    val (vw, vh, _) = s.videoSettings.resolveVirtualDisplayConfig()
                    "${vw}×${vh}"
                } else {
                    s.videoSettings.resolutionPreset.displayName
                })
                put("width", s.activeVideoWidth)
                put("height", s.activeVideoHeight)
                put("bitrateMbps", s.videoSettings.bitrateMbps)
                put("fps", s.videoSettings.fps)
            })
            put("control", JSONObject().apply {
                put("enabled", s.interactiveControlEnabled)
                put("gamepadEnabled", s.gamepadEnabled)
                put("autoRotate", s.autoRotateVideo)
            })
            put("server", JSONObject().apply {
                put("httpsEnabled", s.httpsEnabled)
                put("httpsPort", HTTPS_PORT)
                put("httpPort", HTTP_PORT)
                put("clients", clients.size)
                put("shizukuReady", s.shizukuStatus == ShizukuStatus.READY)
                put("statusMessage", s.statusMessage)
                put("diagnosticInfo", s.diagnosticInfo)
            })
        }
    }

    private fun handleClientText(client: WsClient, text: String) {
        try {
            val json = JSONObject(text)
            when (json.optString("type")) {
                "ping" -> {
                    val reply = JSONObject().apply {
                        put("type", "pong")
                        put("t", json.optLong("t", 0L))
                    }
                    client.sendText(reply.toString())
                }
                "hello" -> {
                    client.supportsOpus = json.optBoolean("supportsOpus", false)
                    onClientCapabilitiesChanged(allClientsSupportOpus())
                }
                "stream_toggle" -> {
                    val audio = if (json.has("audio")) json.optBoolean("audio") else null
                    val video = if (json.has("video")) json.optBoolean("video") else null
                    onStreamToggleCommand(audio, video)
                }
                "request_keyframe" -> {
                    onKeyFrameRequested()
                }
                "touch" -> {
                    if (!MirrorStateHolder.current().interactiveControlEnabled) return
                    val a = json.optInt("a", -1)
                    val x = json.optDouble("x", -1.0).toFloat()
                    val y = json.optDouble("y", -1.0).toFloat()
                    if (a in 0..3 && x in 0f..1f && y in 0f..1f) {
                        onTouchInput(a, x, y)
                    }
                }
                "scroll" -> {
                    if (!MirrorStateHolder.current().interactiveControlEnabled) return
                    val x = json.optDouble("x", 0.5).toFloat()
                    val y = json.optDouble("y", 0.5).toFloat()
                    val dx = json.optDouble("dx", 0.0).toFloat()
                    val dy = json.optDouble("dy", 0.0).toFloat()
                    onScrollInput(x, y, dx, dy)
                }
                "key" -> {
                    if (!MirrorStateHolder.current().interactiveControlEnabled) return
                    val code = json.optInt("code", 0)
                    val meta = json.optInt("meta", 0)
                    if (code > 0) onKeyInput(code, meta)
                }
                "text" -> {
                    if (!MirrorStateHolder.current().interactiveControlEnabled) return
                    val str = json.optString("t", "")
                    if (str.isNotEmpty() && str.length <= 64) {
                        onTextInput(str)
                    }
                }
                "gamepad" -> {
                    if (!MirrorStateHolder.current().gamepadEnabled) return
                    val lx = json.optDouble("lx", 0.0).toFloat()
                    val ly = json.optDouble("ly", 0.0).toFloat()
                    val rx = json.optDouble("rx", 0.0).toFloat()
                    val ry = json.optDouble("ry", 0.0).toFloat()
                    val l2 = json.optDouble("l2", 0.0).toFloat()
                    val r2 = json.optDouble("r2", 0.0).toFloat()
                    val b = json.optInt("b", 0)
                    val h = json.optInt("h", 0)
                    onGamepadInput(lx, ly, rx, ry, l2, r2, b, h)
                }
                "gamepad_disconnect" -> {
                    onGamepadDisconnect()
                }
                "launch_app" -> {
                    val comp = json.optString("component", "")
                    if (comp.isNotBlank()) onLaunchAppCommand(comp)
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Malformed client message: ${t.message}")
        }
    }

    inner class WsClient(
        private val socket: Socket,
        private val input: BufferedInputStream,
        private val output: OutputStream
    ) {
        @Volatile
        var supportsOpus: Boolean = true

        private val open = AtomicBoolean(true)
        private val sendQueue = LinkedBlockingQueue<OutboundFrame>(128)

        private val writerThread = Thread({
            try {
                while (open.get()) {
                    val frame = sendQueue.take()
                    if (!open.get()) break
                    writeWsFrame(frame.opcode, frame.payload)
                }
            } catch (_: InterruptedException) {
            } catch (_: Throwable) {
                close()
            }
        }, "ADMirror-WS-Write").also { it.start() }

        fun sendText(text: String) {
            if (!open.get()) return
            val frame = OutboundFrame(0x1, text.toByteArray(Charsets.UTF_8))
            if (!sendQueue.offer(frame)) {
                sendQueue.poll()
                sendQueue.offer(frame)
            }
        }

        fun enqueueBinary(payload: ByteArray, isAudio: Boolean, isCritical: Boolean) {
            if (!open.get()) return
            val frame = OutboundFrame(0x2, payload)
            if (sendQueue.offer(frame)) return
            if (isCritical || isAudio) {
                sendQueue.poll()
                sendQueue.offer(frame)
            }
        }

        fun runLoop() {
            val dis = DataInputStream(input)
            try {
                while (open.get()) {
                    val b0 = dis.readUnsignedByte()
                    val b1 = dis.readUnsignedByte()
                    val opcode = b0 and 0x0F
                    val masked = (b1 and 0x80) != 0
                    var payloadLen = (b1 and 0x7F).toLong()
                    if (payloadLen == 126L) {
                        payloadLen = dis.readUnsignedShort().toLong()
                    } else if (payloadLen == 127L) {
                        payloadLen = dis.readLong()
                    }
                    if (payloadLen < 0 || payloadLen > 1_048_576L) break

                    val maskKey = if (masked) ByteArray(4).also { dis.readFully(it) } else null
                    val payload = ByteArray(payloadLen.toInt())
                    if (payload.isNotEmpty()) {
                        dis.readFully(payload)
                        if (maskKey != null) {
                            for (i in payload.indices) {
                                payload[i] = (payload[i].toInt() xor maskKey[i and 3].toInt()).toByte()
                            }
                        }
                    }

                    when (opcode) {
                        0x1 -> handleClientText(this, String(payload, Charsets.UTF_8))
                        0x8 -> break
                        0x9 -> enqueueControl(0xA, payload)
                        0xA -> {}
                    }
                }
            } catch (_: EOFException) {
            } catch (_: IOException) {
            } finally {
                close()
                unregisterClient(this)
            }
        }

        private fun enqueueControl(opcode: Int, payload: ByteArray) {
            if (!open.get()) return
            sendQueue.offer(OutboundFrame(opcode, payload))
        }

        @Synchronized
        private fun writeWsFrame(opcode: Int, payload: ByteArray) {
            val len = payload.size
            val headerLen = when {
                len < 126 -> 2
                len <= 65535 -> 4
                else -> 10
            }
            val packet = ByteArray(headerLen + len)
            packet[0] = (0x80 or (opcode and 0x0F)).toByte()
            when {
                len < 126 -> packet[1] = len.toByte()
                len <= 65535 -> {
                    packet[1] = 126.toByte()
                    packet[2] = (len ushr 8).toByte()
                    packet[3] = len.toByte()
                }
                else -> {
                    packet[1] = 127.toByte()
                    val longLen = len.toLong()
                    for (i in 0..7) {
                        packet[2 + i] = (longLen ushr (56 - i * 8)).toByte()
                    }
                }
            }
            if (len > 0) System.arraycopy(payload, 0, packet, headerLen, len)
            output.write(packet)
            output.flush()
        }

        fun close() {
            if (!open.getAndSet(false)) return
            writerThread.interrupt()
            try { socket.close() } catch (_: Throwable) {}
        }
    }

    private class OutboundFrame(val opcode: Int, val payload: ByteArray)
}
