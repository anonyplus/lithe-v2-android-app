package com.homeinfra.airplay2caster.protocol

import com.dd.plist.BinaryPropertyListWriter
import com.dd.plist.NSArray
import com.dd.plist.NSData
import com.dd.plist.NSDictionary
import com.dd.plist.PropertyListParser
import com.homeinfra.airplay2caster.audio.AlacEncoder
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.UUID

data class AirPlaySetupResult(
    val serverAudioDataPort: Int,
    val serverControlPort: Int,
    val serverTimingPort: Int,
    val sharedAudioKey: ByteArray,
    val codecType: Int = 1 // 1 = Raw PCM (0x800), 2 = ALAC (0x40000)
)

/**
 * Single persistent TCP_NODELAY RTSP client for AirPlay 2 (port 7000) with HAP encrypted
 * control channel upgrade, NTP timing mode (non-root compatible), and binary plist payloads.
 */
class RtspClient(
    private val host: String,
    private val port: Int,
    private val localDeviceName: String = "AirPlay2Caster"
) {
    private var socket: Socket? = null
    private var eventSocket: Socket? = null
    private var input: DataInputStream? = null
    private var output: OutputStream? = null
    private var cipher: ControlCipher? = null
    private var sharedSecret: ByteArray? = null
    private var cseq = 0
    private val sessionUuid = UUID.randomUUID().toString().uppercase()
    private val rtspSessionId = (System.nanoTime() and 0x7FFFFFFFL).toInt().coerceAtLeast(1)
    private val clientDeviceId = "AA:BB:CC:DD:EE:01"
    private val dacpId = "F0F5E9A5369C7724"
    private val activeRemote = "4165324971"
    var lastStep: String = "init"
        private set

    private fun rtspSessionUri(): String {
        val rawIp = socket?.localAddress?.hostAddress
            ?.removePrefix("/")
            ?.substringBefore('%')
            ?.replace(Regex("^::ffff:", RegexOption.IGNORE_CASE), "")
        val localIp = if (!rawIp.isNullOrBlank() && !rawIp.contains(':')) rawIp else host
        return "rtsp://$localIp/$rtspSessionId"
    }

    data class Response(val statusCode: Int, val headers: Map<String, String>, val body: ByteArray)

    fun connect(timeoutMs: Int = 4000, readTimeoutMs: Int = 8000) {
        lastStep = "connect"
        val targetHost = host
        val targetPort = port
        val sock = Socket().apply {
            tcpNoDelay = true
            keepAlive = true
            soTimeout = readTimeoutMs.coerceAtLeast(timeoutMs)
            connect(InetSocketAddress(targetHost, targetPort), timeoutMs)
        }
        socket = sock
        input = DataInputStream(sock.getInputStream())
        output = sock.getOutputStream()
    }

    fun getInfo(): NSDictionary? {
        lastStep = "GET /info"
        val resp = sendRequest(
            "GET",
            "/info",
            mapOf("Accept" to "application/x-apple-binary-plist")
        )
        if (resp.statusCode != 200 || resp.body.isEmpty()) return null
        return runCatching { PropertyListParser.parse(resp.body) as? NSDictionary }.getOrNull()
    }

    fun pairAndUpgradeControlChannel(
        pin: String = "3939",
        transient: Boolean = true,
        upgradeToEncrypted: Boolean = true
    ) {
        val pairing = HapPairingSession()
        if (!transient) {
            lastStep = "pair-pin-start"
            runCatching {
                sendRequest(
                    "POST",
                    "/pair-pin-start",
                    mapOf(
                        "Content-Type" to "application/octet-stream",
                        "X-Apple-HKP" to "4"
                    ),
                    ByteArray(0)
                )
            }
        }
        lastStep = "pair M1/M2"
        val m1 = pairing.buildM1(transient)
        val r2 = sendRequest(
            "POST",
            "/pair-setup",
            mapOf(
                "Content-Type" to "application/octet-stream",
                "X-Apple-HKP" to "4"
            ),
            m1
        )
        if (r2.statusCode !in 200..299) {
            throw IllegalStateException("pair-setup M1/M2 failed: HTTP ${r2.statusCode}")
        }
        val m3 = pairing.processM2AndBuildM3(r2.body, pin)
        lastStep = "pair M3/M4"
        val r4 = sendRequest(
            "POST",
            "/pair-setup",
            mapOf(
                "Content-Type" to "application/octet-stream",
                "X-Apple-HKP" to "4"
            ),
            m3
        )
        if (r4.statusCode !in 200..299) {
            throw IllegalStateException("pair-setup M3/M4 failed: HTTP ${r4.statusCode}")
        }
        val keys = pairing.processM4AndDeriveControlKeys(r4.body)
        sharedSecret = keys.sharedSecret
        if (upgradeToEncrypted) {
            cipher = ControlCipher(keys.writeKey, keys.readKey)
        }
    }

    fun setupNtpAndRealtimeAudio(localTimingPort: Int, localControlPort: Int): AirPlaySetupResult {
        lastStep = "SETUP-1"
        val stage1Plist = NSDictionary().apply {
            put("deviceID", clientDeviceId)
            put("sessionUUID", sessionUuid.uppercase())
            put("timingPort", localTimingPort)
            put("timingProtocol", "NTP")
            put("isMultiSelectAirPlay", true)
            put("groupContainsGroupLeader", false)
            put("macAddress", clientDeviceId)
            put("model", "iPhone14,3")
            put("name", localDeviceName)
            put("osBuildVersion", "20F66")
            put("osName", "iPhone OS")
            put("osVersion", "16.5")
            put("senderSupportsRelay", false)
            put("sourceVersion", "690.7.1")
            put("statsCollectionEnabled", false)
        }
        val r1 = sendRequest(
            "SETUP",
            rtspSessionUri(),
            mapOf("Content-Type" to "application/x-apple-binary-plist"),
            BinaryPropertyListWriter.writeToArray(stage1Plist)
        )
        if (r1.statusCode != 200) {
            throw IllegalStateException("AirPlay 2 Stage 1 SETUP failed: HTTP ${r1.statusCode}")
        }
        val dict1 = PropertyListParser.parse(r1.body) as? NSDictionary
        val serverTimingPort = (dict1?.get("timingPort") as? com.dd.plist.NSNumber)?.intValue()
            ?: dict1?.get("timingPort")?.toString()?.toIntOrNull() ?: 0
        val eventPort = (dict1?.get("eventPort") as? com.dd.plist.NSNumber)?.intValue()
            ?: dict1?.get("eventPort")?.toString()?.toIntOrNull() ?: 0
        println("[RtspClient] SETUP-1 resp: timingPort=$serverTimingPort eventPort=$eventPort keys=${dict1?.allKeys()?.toList()}")
        if (eventPort > 0) {
            lastStep = "eventPort:$eventPort"
            eventSocket?.close()
            var connectedEvent: Socket? = null
            for (attempt in 1..5) {
                try {
                    connectedEvent = Socket().apply {
                        tcpNoDelay = true
                        keepAlive = true
                        soTimeout = 4000
                        connect(InetSocketAddress(host, eventPort), 4000)
                    }
                    println("[RtspClient] eventPort:$eventPort connected on attempt $attempt")
                    break
                } catch (e: Exception) {
                    println("[RtspClient] eventPort:$eventPort attempt $attempt failed: ${e.message}")
                    Thread.sleep(200)
                }
            }
            eventSocket = connectedEvent
        }

        lastStep = "SETUP-2"
        val shk = sharedSecret?.let {
            HapCrypto.hkdfSha512(it, "Events-Salt", "Events-Write-Encryption-Key", 32)
        } ?: HapCrypto.randomBytes(32)
        val alacResult = sendStage2Setup(localControlPort, serverTimingPort, shk, codecType = 2)
        if (alacResult != null) {
            return alacResult
        }
        lastStep = "SETUP-2-PCM"
        return sendStage2Setup(localControlPort, serverTimingPort, shk, codecType = 1)
            ?: throw IllegalStateException("AirPlay 2 Stage 2 SETUP failed for both ct=2 (ALAC) and ct=1 (PCM)")
    }

    private fun sendStage2Setup(
        localControlPort: Int,
        serverTimingPort: Int,
        shk: ByteArray,
        codecType: Int
    ): AirPlaySetupResult? {
        val streamDict = NSDictionary().apply {
            if (codecType == 2) {
                put("asc", NSData(AlacEncoder.magicCookie36()))
                put("audioFormat", 0x40000L)
                put("ct", 2)
            } else {
                put("audioFormat", 0x800L)
                put("ct", 1) // Raw PCM (44.1kHz 16-bit stereo, 352 frames/packet)
            }
            put("audioMode", "default")
            put("controlPort", localControlPort)
            put("et", 4) // ChaCha20-Poly1305 audio encryption (required by AirTunes/366.0)
            put("isMedia", true)
            put("latencyMax", 88200)
            put("latencyMin", 11025)
            put("shk", shk)
            put("spf", 352)
            put("sr", 44100)
            put("type", 0x60)
            put("supportsDynamicStreamID", false)
            put("streamConnectionID", rtspSessionId)
        }
        val stage2Plist = NSDictionary().apply {
            put("streams", NSArray(streamDict))
        }
        val stage2Bytes = BinaryPropertyListWriter.writeToArray(stage2Plist)
        println("[RtspClient] Sending SETUP-2 ct=$codecType (${stage2Bytes.size}B bplist) to ${rtspSessionUri()}")
        val r2 = sendRequest(
            "SETUP",
            rtspSessionUri(),
            mapOf("Content-Type" to "application/x-apple-binary-plist"),
            stage2Bytes
        )
        if (r2.statusCode != 200) {
            return null
        }
        val dict2 = PropertyListParser.parse(r2.body) as? NSDictionary
        val streams = dict2?.get("streams") as? NSArray
        val firstStream = streams?.array?.firstOrNull() as? NSDictionary
        val dataPort = firstStream?.get("dataPort")?.toString()?.toIntOrNull() ?: 0
        val controlPort = firstStream?.get("controlPort")?.toString()?.toIntOrNull() ?: 0
        if (dataPort <= 0) {
            return null
        }
        return AirPlaySetupResult(
            serverAudioDataPort = dataPort,
            serverControlPort = controlPort,
            serverTimingPort = serverTimingPort,
            sharedAudioKey = shk,
            codecType = codecType
        )
    }

    fun record() {
        val resp = sendRequest("RECORD", rtspSessionUri())
        if (resp.statusCode != 200) {
            throw IllegalStateException("RECORD failed: HTTP ${resp.statusCode}")
        }
    }

    fun setVolumeDb(db: Float) {
        val clamped = db.coerceIn(-144.0f, 0.0f)
        val body = "volume: $clamped\r\n".toByteArray(StandardCharsets.UTF_8)
        sendRequest(
            "SET_PARAMETER",
            rtspSessionUri(),
            mapOf("Content-Type" to "text/parameters"),
            body
        )
    }

    fun sendFeedback() {
        val resp = sendRequest("POST", "/feedback")
        check(resp.statusCode in 200..299) { "AirPlay feedback failed: RTSP ${resp.statusCode}" }
    }

    fun drainEventChannel() {
        val sock = eventSocket ?: return
        val buf = ByteArray(1024)
        runCatching {
            val stream = sock.getInputStream()
            while (!sock.isClosed) {
                try {
                    val n = stream.read(buf)
                    if (n < 0) break
                } catch (_: java.net.SocketTimeoutException) {
                    // Keep draining until the RTSP session closes the event socket.
                }
            }
        }
    }

    @Synchronized
    fun teardown() {
        val controlSocket = socket ?: return
        try {
            controlSocket.soTimeout = 1200
            if (cipher == null) {
                sendRequest("TEARDOWN", rtspSessionUri())
            } else {
                sendRequest(
                    "TEARDOWN",
                    rtspSessionUri(),
                    mapOf("Content-Type" to "application/x-apple-binary-plist"),
                    BinaryPropertyListWriter.writeToArray(NSDictionary())
                )
            }
        } finally {
            close()
        }
    }

    fun close() {
        runCatching { eventSocket?.close() }
        runCatching { socket?.close() }
        eventSocket = null
        socket = null
        input = null
        output = null
        cipher = null
        sharedSecret = null
    }

    @Synchronized
    fun sendRequest(
        method: String,
        uri: String,
        extraHeaders: Map<String, String> = emptyMap(),
        body: ByteArray = ByteArray(0)
    ): Response {
        val out = output ?: error("RTSP socket not connected")
        val inp = input ?: error("RTSP socket not connected")

        val sb = StringBuilder()
        val isHttpAuth = uri.startsWith("/pair-")
        if (isHttpAuth) {
            sb.append("$method $uri HTTP/1.1\r\n")
            sb.append("User-Agent: AirPlay/320.20\r\n")
            sb.append("Connection: keep-alive\r\n")
        } else {
            sb.append("$method $uri RTSP/1.0\r\n")
            sb.append("CSeq: ${cseq++}\r\n")
            sb.append("User-Agent: AirPlay/550.10\r\n")
            sb.append("DACP-ID: $dacpId\r\n")
            sb.append("Active-Remote: $activeRemote\r\n")
            sb.append("Client-Instance: $dacpId\r\n")
        }
        for ((k, v) in extraHeaders) {
            sb.append("$k: $v\r\n")
        }
        if (body.isNotEmpty()) {
            sb.append("Content-Length: ${body.size}\r\n")
        }
        sb.append("\r\n")

        val headerBytes = sb.toString().toByteArray(StandardCharsets.UTF_8)
        val rawRequest = ByteArray(headerBytes.size + body.size).apply {
            System.arraycopy(headerBytes, 0, this, 0, headerBytes.size)
            System.arraycopy(body, 0, this, headerBytes.size, body.size)
        }

        val activeCipher = cipher
        if (activeCipher == null) {
            out.write(rawRequest)
            out.flush()
            return readPlainResponse(inp)
        } else {
            out.write(activeCipher.encryptFrame(rawRequest))
            out.flush()
            return readEncryptedResponse(inp, activeCipher)
        }
    }

    private fun readPlainResponse(inp: DataInputStream): Response {
        val raw = readHttpHeadersAndBody { inp.readByte().toInt() }
        return parseResponse(raw)
    }

    private fun readEncryptedResponse(inp: DataInputStream, activeCipher: ControlCipher): Response {
        val buf = ByteArrayOutputStream()
        while (true) {
            val aad = ByteArray(2)
            inp.readFully(aad)
            // Detect unencrypted plaintext RTSP response ("RT...") instead of blocking for 21,586 bytes
            if (buf.size() == 0 && aad[0] == 'R'.code.toByte() && aad[1] == 'T'.code.toByte()) {
                val rest = readHttpHeadersAndBody { inp.readByte().toInt() }
                val full = byteArrayOf(aad[0], aad[1]) + rest
                val plainResp = parseResponse(full)
                throw IllegalStateException("Server replied plaintext HTTP ${plainResp.statusCode} instead of encrypted frame")
            }
            val len = ByteBuffer.wrap(aad).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
            val encrypted = ByteArray(len + 16)
            inp.readFully(encrypted)
            val plain = activeCipher.decryptFrame(aad, encrypted)
            buf.write(plain)
            val text = buf.toString(StandardCharsets.UTF_8.name())
            val hdrEnd = text.indexOf("\r\n\r\n")
            if (hdrEnd >= 0) {
                val parsed = parseResponse(buf.toByteArray())
                val contentLen = parsed.headers["content-length"]?.toIntOrNull() ?: 0
                if (parsed.body.size >= contentLen) {
                    return parsed
                }
            }
        }
    }

    private inline fun readHttpHeadersAndBody(readByte: () -> Int): ByteArray {
        val headerOut = ByteArrayOutputStream()
        var state = 0
        while (state < 4) {
            val b = readByte() and 0xFF
            headerOut.write(b)
            state = when {
                (state == 0 || state == 2) && b == '\r'.code -> state + 1
                (state == 1 || state == 3) && b == '\n'.code -> state + 1
                b == '\r'.code -> 1
                else -> 0
            }
        }
        val headerBytes = headerOut.toByteArray()
        val headerStr = String(headerBytes, StandardCharsets.UTF_8)
        val contentLength = (headerStr.lines()
            .firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
            ?.substringAfter(":")?.trim()?.toIntOrNull() ?: 0).coerceAtLeast(0)
        val body = ByteArray(contentLength)
        input?.readFully(body)
        return headerBytes + body
    }

    private fun parseResponse(raw: ByteArray): Response {
        val text = String(raw, StandardCharsets.ISO_8859_1)
        val split = text.indexOf("\r\n\r\n")
        val head = if (split >= 0) text.substring(0, split) else text
        val bodyOffset = if (split >= 0) split + 4 else raw.size
        val lines = head.split("\r\n")
        val statusCode = lines.firstOrNull()?.split(" ")?.getOrNull(1)?.toIntOrNull() ?: 500
        val headers = linkedMapOf<String, String>()
        for (line in lines.drop(1)) {
            val idx = line.indexOf(':')
            if (idx > 0) {
                headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
            }
        }
        val body = if (bodyOffset < raw.size) raw.copyOfRange(bodyOffset, raw.size) else ByteArray(0)
        return Response(statusCode, headers, body)
    }
}
