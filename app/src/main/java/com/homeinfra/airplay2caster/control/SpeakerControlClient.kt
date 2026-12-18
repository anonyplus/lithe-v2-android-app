package com.homeinfra.airplay2caster.control

import com.homeinfra.airplay2caster.discovery.SpeakerDevice
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

data class LuciResponseFrame(
    val remoteId: Int,
    val kind: Int,
    val mailbox: Int,
    val status: Int,
    val crc: Int,
    val payload: ByteArray
)

data class McuResponseFrame(
    val cmd: Int,
    val code: Int,
    val rawValue: Int
)

data class RestartResult(
    val status: String, // never_requested, requested, confirmed, rejected, unconfirmed
    val detail: String
)

/**
 * Pure-Kotlin protocol client implementing:
 * 1. Lithe V2 LUCI control protocol (TCP port 7777)
 * 2. Lithe V2 MCU EQ/Input/Output protocol (TCP port 50007 or cached mailbox 111)
 * 3. Guarded Speaker Restart (HTTPS :8443/setup/reboot + :8008 uptime verification)
 * 4. New `speakerd` v1 Native Control API + `lithe-pair-v1` HMAC-SHA256 pairing
 *
 * Has zero Android framework dependencies so every byte encoder/decoder and HTTP call
 * runs directly in Windows JVM unit tests as well as on Android.
 */
object SpeakerControlClient {
    private val lastRestartByTarget = ConcurrentHashMap<String, Long>()
    private val sslFactoryCache = ConcurrentHashMap<String, SSLSocketFactory>()
    private const val RESTART_COOLDOWN_MS = 120_000L

    // -------------------------------------------------------------------------
    // 1. LUCI Protocol (TCP Port 7777) - lithe_v2/protocol.py
    // -------------------------------------------------------------------------

    fun crc16Xmodem(data: ByteArray): Int {
        var crc = 0x0000
        for (byte in data) {
            crc = crc xor ((byte.toInt() and 0xFF) shl 8)
            repeat(8) {
                crc = if ((crc and 0x8000) != 0) {
                    ((crc shl 1) xor 0x1021) and 0xFFFF
                } else {
                    (crc shl 1) and 0xFFFF
                }
            }
        }
        return crc
    }

    fun buildLuciRequest(
        mailbox: Int,
        payload: ByteArray = ByteArray(0),
        kind: Int = 1,
        remoteId: Int = 0xAAAA
    ): ByteArray {
        val buf = ByteBuffer.allocate(10 + payload.size + 1).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(remoteId.toShort())
        buf.put(kind.toByte())
        buf.putShort(mailbox.toShort())
        buf.put(0.toByte())
        buf.putShort(0.toShort())
        buf.putShort(payload.size.toShort())
        buf.put(payload)
        buf.put(0.toByte())
        return buf.array()
    }

    fun registrationFrame(localIp: String): ByteArray =
        buildLuciRequest(
            mailbox = 3,
            payload = localIp.trim().toByteArray(StandardCharsets.US_ASCII),
            kind = 2
        )

    fun getterFrame(mailbox: Int): ByteArray =
        buildLuciRequest(mailbox = mailbox, kind = 1)

    fun volumeFrame(volume: Int): ByteArray {
        val clamped = volume.coerceIn(0, 100)
        return buildLuciRequest(
            mailbox = 64,
            payload = clamped.toString().toByteArray(StandardCharsets.US_ASCII),
            kind = 2,
            remoteId = 0x0000
        )
    }

    fun validateSpeakerName(name: String): String {
        val trimmed = name.trim()
        require(trimmed.isNotEmpty()) { "Speaker name cannot be empty" }
        require(!trimmed.contains('%')) { "Speaker name cannot contain '%'" }
        require(trimmed.none { it.code < 0x20 || it.code == 0x7F }) { "Speaker name cannot contain control characters" }
        val bytes = trimmed.toByteArray(StandardCharsets.UTF_8)
        require(bytes.size <= 49) { "Speaker name must be <= 49 UTF-8 bytes (got ${bytes.size})" }
        return trimmed
    }

    fun nameFrame(name: String): ByteArray {
        val clean = validateSpeakerName(name)
        return buildLuciRequest(
            mailbox = 90,
            payload = clean.toByteArray(StandardCharsets.UTF_8),
            kind = 2
        )
    }

    fun validateMcuPort(raw: String?, fallback: Int = SpeakerControlConstants.DEFAULT_MCU_PORT): Int {
        val port = raw?.trim()?.toIntOrNull() ?: return fallback
        if (port !in 1024..65535 || port in SpeakerControlConstants.FORBIDDEN_MCU_PORTS) {
            return fallback
        }
        return port
    }

    class LuciFrameDecoder {
        private val buffer = ByteArrayOutputStream()

        fun feed(chunk: ByteArray): List<LuciResponseFrame> {
            buffer.write(chunk)
            val data = buffer.toByteArray()
            val out = mutableListOf<LuciResponseFrame>()
            var offset = 0
            while (data.size - offset >= 10) {
                val hdr = ByteBuffer.wrap(data, offset, 10).order(ByteOrder.BIG_ENDIAN)
                val remoteId = hdr.short.toInt() and 0xFFFF
                val kind = hdr.get().toInt() and 0xFF
                val mailbox = hdr.short.toInt() and 0xFFFF
                val status = hdr.get().toInt() and 0xFF
                val crc = hdr.short.toInt() and 0xFFFF
                val length = hdr.short.toInt() and 0xFFFF
                if (data.size - offset < 10 + length) break

                val crcInput = ByteArray(8 + length)
                System.arraycopy(data, offset, crcInput, 0, 6)
                System.arraycopy(data, offset + 8, crcInput, 6, 2 + length)
                val computed = crc16Xmodem(crcInput)
                if (computed != crc) {
                    throw IllegalStateException(
                        "LUCI CRC mismatch on mailbox=$mailbox (expected=0x${crc.toString(16)}, actual=0x${computed.toString(16)})"
                    )
                }
                val payload = if (length > 0) {
                    data.copyOfRange(offset + 10, offset + 10 + length)
                } else {
                    ByteArray(0)
                }
                out += LuciResponseFrame(remoteId, kind, mailbox, status, crc, payload)
                offset += 10 + length
            }
            if (offset > 0) {
                val remaining = data.copyOfRange(offset, data.size)
                buffer.reset()
                if (remaining.isNotEmpty()) buffer.write(remaining)
            }
            return out
        }
    }

    // -------------------------------------------------------------------------
    // 2. MCU Protocol (TCP Port 50007) - lithe_v2/mcu.py & internal/legacy/settings.go
    // -------------------------------------------------------------------------

    fun mcuEncodeValue(spec: McuFieldSpec, value: Int): Int {
        return when (spec.kind) {
            McuFieldKind.BOOL -> if (value != 0) 1 else 0
            McuFieldKind.PRESET, McuFieldKind.OUTPUT -> {
                require(value in spec.minVal..spec.maxVal) {
                    "${spec.name} value $value out of range [${spec.minVal}..${spec.maxVal}]"
                }
                value
            }
            McuFieldKind.EQ -> {
                require(value in spec.minVal..spec.maxVal) {
                    "${spec.name} value $value out of range [${spec.minVal}..${spec.maxVal}]"
                }
                if (value >= 0) value else (0xF0 or kotlin.math.abs(value))
            }
        }
    }

    fun mcuDecodeValue(spec: McuFieldSpec, raw: Int): Int {
        val b = raw and 0xFF
        return when (spec.kind) {
            McuFieldKind.BOOL -> if (b != 0) 1 else 0
            McuFieldKind.PRESET -> {
                require(b in 0..8) { "${spec.name} raw byte 0x${b.toString(16)} out of range" }
                b
            }
            McuFieldKind.OUTPUT -> {
                require(b in spec.minVal..spec.maxVal) {
                    "${spec.name} raw byte 0x${b.toString(16)} out of range"
                }
                b
            }
            McuFieldKind.EQ -> when {
                b == 0 || b == 0xF0 -> 0
                b in 1..6 -> b
                (b and 0xF0) == 0xF0 && (b and 0x0F) in 1..6 -> -(b and 0x0F)
                else -> throw IllegalArgumentException("Invalid EQ raw byte 0x${b.toString(16)} for ${spec.name}")
            }
        }
    }

    fun mcuGetterFrame(fieldName: String): ByteArray {
        val spec = SpeakerControlConstants.MCU_FIELD_BY_NAME[fieldName]
            ?: throw IllegalArgumentException("Unknown MCU field: $fieldName")
        val checksum = (spec.cmd + spec.getter) and 0xFF
        return byteArrayOf(0x00, 0x03, checksum.toByte(), spec.cmd.toByte(), spec.getter.toByte())
    }

    fun mcuSetterFrame(fieldName: String, value: Int): ByteArray {
        val spec = SpeakerControlConstants.MCU_FIELD_BY_NAME[fieldName]
            ?: throw IllegalArgumentException("Unknown MCU field: $fieldName")
        val raw = mcuEncodeValue(spec, value)
        val checksum = (spec.cmd + spec.setter + raw) and 0xFF
        return byteArrayOf(
            0x00,
            0x04,
            checksum.toByte(),
            spec.cmd.toByte(),
            spec.setter.toByte(),
            raw.toByte()
        )
    }

    class McuFrameDecoder {
        private val buffer = ByteArrayOutputStream()

        fun feed(chunk: ByteArray): List<McuResponseFrame> {
            buffer.write(chunk)
            val data = buffer.toByteArray()
            val out = mutableListOf<McuResponseFrame>()
            var offset = 0
            while (data.size - offset >= 6) {
                val frameLen = ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)
                if (frameLen != 4) {
                    throw IllegalStateException("Unexpected MCU response length=$frameLen")
                }
                val checksum = data[offset + 2].toInt() and 0xFF
                val cmd = data[offset + 3].toInt() and 0xFF
                val code = data[offset + 4].toInt() and 0xFF
                val raw = data[offset + 5].toInt() and 0xFF
                val expected = (cmd + code + raw) and 0xFF
                // Real Lithe V2 MCU firmware sets response byte[2] to 0x00; accept both 0 and computed sum.
                if (checksum != 0 && checksum != expected) {
                    throw IllegalStateException(
                        "MCU checksum mismatch (expected=0x${expected.toString(16)}, actual=0x${checksum.toString(16)})"
                    )
                }
                out += McuResponseFrame(cmd, code, raw)
                offset += 6
            }
            if (offset > 0) {
                val remaining = data.copyOfRange(offset, data.size)
                buffer.reset()
                if (remaining.isNotEmpty()) buffer.write(remaining)
            }
            return out
        }
    }

    // -------------------------------------------------------------------------
    // 3. New `speakerd` v1 Native Control Client & Pairing
    // -------------------------------------------------------------------------

    fun parseLitheSpeakerTxt(txt: Map<String, String>): LitheSpeakerTxt {
        fun get(k: String): String =
            txt.entries.firstOrNull { it.key.equals(k, ignoreCase = true) }?.value?.trim().orEmpty()
        return LitheSpeakerTxt(
            version = get("v"),
            deviceId = get("id"),
            fingerprint = get("fp"),
            apiVersion = get("api"),
            schemaVersion = get("schema"),
            tls = get("tls"),
            proto = get("proto"),
            backend = get("backend")
        )
    }

    fun computePairingProof(
        pin: String,
        deviceId: String,
        sessionId: String,
        serverNonce: String,
        clientNonce: String
    ): String {
        val message = "lithe-pair-v1|$deviceId|$sessionId|$serverNonce|$clientNonce"
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(pin.toByteArray(StandardCharsets.US_ASCII), "HmacSHA256"))
        return mac.doFinal(message.toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    fun validateAirPlayPassword(password: String): String {
        require(password.length in 4..64) { "AirPlay password must be 4..64 characters" }
        require(password.all { it.code in 0x20..0x7E }) { "AirPlay password must contain printable ASCII characters only" }
        require(!password.contains('"') && !password.contains('\\') && !password.contains(';')) {
            "AirPlay password cannot contain '\"', '\\\\', or ';'"
        }
        return password
    }

    fun validateBluetoothPin(pin: String): String {
        require(pin.length in 4..16) { "Bluetooth PIN must be 4..16 characters" }
        require(pin.all { it.code in 0x20..0x7E }) { "Bluetooth PIN must contain printable ASCII characters only" }
        return pin
    }

    fun validateAdminPassword(password: String): String {
        require(password.length in 6..64) { "Admin password must be 6..64 characters" }
        require(password.all { it.code in 0x20..0x7E }) { "Admin password must contain printable ASCII characters only" }
        return password
    }

    fun validateManagementPin(pin: String): String {
        val clean = pin.trim()
        require(clean.length == 8 && clean.all { it in '0'..'9' }) {
            "Management PIN must be exactly 8 digits"
        }
        return clean
    }

    fun validateDeviceName(name: String): String {
        val clean = name.trim()
        require(clean.length in 1..48) { "Speaker name must be 1..48 characters" }
        require(clean.all { it.code in 0x20..0x7E }) { "Speaker name must contain printable ASCII characters only" }
        require(!clean.contains('"') && !clean.contains('\\') && !clean.contains(';') && !clean.contains('$') && !clean.contains('`')) {
            "Speaker name contains unsupported characters"
        }
        return clean
    }

    fun pairWithSpeakerd(
        baseUrl: String,
        deviceId: String,
        pin: String,
        clientName: String = "AirPlay2Caster",
        expectedFingerprint: String? = null
    ): SpeakerdPairingResult {
        val cleanPin = pin.trim()
        require(cleanPin.isNotEmpty()) { "Pairing PIN cannot be empty" }
        val cleanBase = baseUrl.trimEnd('/')
        var lastTimeout: java.io.IOException? = null
        for (attempt in 1..2) {
            try {
                val beginResp = httpJsonRequest(
                    method = "POST",
                    urlStr = "$cleanBase/v1/pairing/begin",
                    bodyJson = MiniJson.stringify(mapOf("client_name" to clientName)),
                    timeoutMs = 10_000,
                    expectedFingerprint = expectedFingerprint
                )
                val beginMap = MiniJson.parseObject(beginResp)
                val sessionId = beginMap.str("session_id")
                val serverNonce = beginMap.str("server_nonce")
                val resolvedDeviceId = beginMap.str("device_id").ifBlank { deviceId }
                require(sessionId.isNotBlank() && serverNonce.isNotBlank()) {
                    "Invalid /v1/pairing/begin response"
                }

                val nonceBytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
                val clientNonce = nonceBytes.joinToString("") { "%02x".format(it) }
                val proof = computePairingProof(cleanPin, resolvedDeviceId, sessionId, serverNonce, clientNonce)

                val completeResp = httpJsonRequest(
                    method = "POST",
                    urlStr = "$cleanBase/v1/pairing/complete",
                    bodyJson = MiniJson.stringify(
                        mapOf(
                            "session_id" to sessionId,
                            "client_nonce" to clientNonce,
                            "proof" to proof,
                            "name" to clientName
                        )
                    ),
                    timeoutMs = 10_000,
                    expectedFingerprint = expectedFingerprint
                )
                val completeMap = MiniJson.parseObject(completeResp)
                val token = completeMap.str("token").ifBlank { completeMap.str("value") }
                val tokenId = completeMap.str("token_id").ifBlank { completeMap.str("id") }
                require(token.isNotBlank()) { "Pairing failed: missing bearer token" }
                return SpeakerdPairingResult(
                    tokenId = tokenId,
                    token = token,
                    deviceId = resolvedDeviceId,
                    fingerprint = expectedFingerprint.orEmpty()
                )
            } catch (e: java.io.IOException) {
                val isTransient = e is java.net.SocketTimeoutException ||
                    e is java.net.ConnectException ||
                    e is java.io.InterruptedIOException
                if (!isTransient || attempt == 2) throw e
                lastTimeout = e
                Thread.sleep(350)
            }
        }
        throw lastTimeout ?: java.net.SocketTimeoutException("Pairing timed out")
    }

    fun fetchSpeakerdState(
        baseUrl: String,
        token: String?,
        expectedFingerprint: String? = null
    ): SpeakerdSnapshot? {
        val cleanBase = baseUrl.trimEnd('/')
        val stateRaw = runCatching {
            httpJsonRequest(
                method = "GET",
                urlStr = "$cleanBase/v1/state",
                bearerToken = token?.takeIf { it.isNotBlank() },
                expectedFingerprint = expectedFingerprint
            )
        }.getOrNull()

        if (stateRaw != null) {
            val root = MiniJson.parseObject(stateRaw)
            val settingsMap = root.obj("settings")
            fun settingAny(key: String): Any? {
                val entry = settingsMap[key]
                return if (entry is Map<*, *>) {
                    entry["reported"] ?: entry["desired"] ?: entry["value"]
                } else {
                    entry
                }
            }
            fun settingBool(key: String, default: Boolean): Boolean {
                val v = settingAny(key)
                return when (v) {
                    is Boolean -> v
                    is Number -> v.toInt() != 0
                    is String -> v.equals("true", ignoreCase = true) || v == "1"
                    else -> default
                }
            }
            fun settingInt(key: String, default: Int): Int {
                val v = settingAny(key)
                return when (v) {
                    is Number -> v.toInt()
                    is String -> v.toIntOrNull() ?: default
                    else -> default
                }
            }
            val src = root.obj("source")
            val health = root.obj("health")
            val mcu = McuSettingsState(
                bluetoothAvailable = settingBool("bluetooth_available", false),
                auxAvailable = settingBool("aux_available", true),
                loudness = settingBool("loudness", false),
                nightMode = settingBool("night_mode", false),
                presetIndex = settingInt("preset_index", 0),
                bass = settingInt("bass", 0),
                mid = settingInt("mid", 0),
                treble = settingInt("treble", 0),
                balance = settingInt("balance", 0),
                outputMode = settingInt("output", 1)
            )
            val pwSet = settingBool("airplay_password_set", false) ||
                root.bool("airplay_password_set", false) ||
                health.bool("airplay_password_set", false)
            val btPinSet = settingBool("bluetooth_pin_set", false) ||
                root.bool("bluetooth_pin_set", false)
            val software = SoftwareSettingsState(
                airplayAvailable = settingBool("airplay_available", true),
                airplayAuthEnabled = settingBool("airplay_auth_enabled", false),
                airplayPasswordSet = pwSet,
                bluetoothPairable = settingBool("bluetooth_pairable", false),
                bluetoothPinEnabled = settingBool("bluetooth_pin_enabled", false),
                bluetoothPinSet = btPinSet,
                castAvailable = settingBool("cast_available", false),
                spotifyAvailable = settingBool("spotify_available", false),
                auxExclusive = settingBool("aux_exclusive", false),
                volumeAutomation = settingInt("volume_automation", 80),
                volumeAes67Mic = settingInt("volume_aes67_mic", 85),
                volumePhonePtt = settingInt("volume_phone_ptt", 90),
                activeSource = src.str("active").ifBlank { src.str("source").ifBlank { "idle" } },
                activeSessionId = src.str("session_id"),
                leaseGeneration = src.long("lease_generation", 0L),
                lastReason = src.str("last_reason").ifBlank { src.str("reason") }
            )
            return SpeakerdSnapshot(
                apiVersion = root.str("api_version").ifBlank { "1" },
                schemaVersion = root.str("schema_version").ifBlank { "1.3" },
                bootId = root.str("boot_id"),
                revision = root.long("revision", 0L),
                backend = root.str("backend").ifBlank { "speakerd" },
                hardwareConnected = root.bool("hardware_connected", false),
                airplayPasswordSet = pwSet,
                mcu = mcu,
                software = software
            )
        }

        // Unauthenticated fallback to /healthz if /v1/state returned 401/unavailable
        val healthRaw = runCatching {
            httpJsonRequest("GET", "$cleanBase/healthz", expectedFingerprint = expectedFingerprint)
        }.getOrNull() ?: return null
        val hMap = MiniJson.parseObject(healthRaw)
        return SpeakerdSnapshot(
            apiVersion = "1",
            schemaVersion = "1.3",
            bootId = hMap.str("boot_id"),
            revision = 0L,
            backend = hMap.str("backend").ifBlank { "speakerd" },
            hardwareConnected = hMap.bool("hardware_connected", false),
            airplayPasswordSet = false,
            mcu = McuSettingsState(),
            software = SoftwareSettingsState()
        )
    }

    fun revokeManagement(baseUrl: String, token: String, fingerprint: String, grantId: String) {
        require(grantId.matches(Regex("[0-9a-f]{16}")))
        httpJsonRequest("DELETE", "$baseUrl/v1/pairing/tokens/$grantId",
            bearerToken = token, expectedFingerprint = fingerprint)
    }

    fun fetchManagedState(baseUrl: String, token: String, fingerprint: String): ManagedSnapshot {
        val response = httpJsonRequest("GET", "$baseUrl/v1/state", bearerToken = token,
            expectedFingerprint = fingerprint)
        return parseManagedSnapshot(MiniJson.parseObject(response))
    }

    internal fun parseManagedSnapshot(root: Map<String, Any?>): ManagedSnapshot {
        require(root.str("api_version") == "1" && root.str("boot_id").isNotBlank()) {
            "Unsupported speaker state response"
        }
        val settings = root.obj("settings").keys.associateWith { key ->
            val entry = root.obj("settings").obj(key)
            ManagedSetting(entry["desired"], entry["reported"], entry.bool("fresh", false),
                entry.str("provenance"))
        }
        val source = root.obj("source")
        return ManagedSnapshot(
            bootId = root.str("boot_id"),
            revision = root.long("revision", 0),
            hardwareConnected = root.bool("hardware_connected", false),
            source = source.str("reported").takeIf { it.isNotBlank() && source.bool("fresh", false) },
            settings = settings
        )
    }

    /**
     * Opens a long-lived Server-Sent Events (SSE) stream to `GET /v1/events` for
     * sub-50 ms multi-client synchronization (other phones, Home Assistant, physical buttons).
     * Blocks until the stream closes, fails, or [isCancelled] returns true.
     */
    fun streamManagedEvents(
        baseUrl: String,
        token: String,
        fingerprint: String,
        isCancelled: () -> Boolean = { Thread.currentThread().isInterrupted },
        onHardwareAudio: ((HardwareAudioSnapshot) -> Unit)? = null,
        onSnapshot: (ManagedSnapshot) -> Unit
    ) {
        val url = URL("${baseUrl.trimEnd('/')}/v1/events")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            if (this is HttpsURLConnection) {
                sslSocketFactory = createPermissiveLocalSslFactory(fingerprint)
                hostnameVerifier = HostnameVerifier { _, _ -> true }
            }
            requestMethod = "GET"
            connectTimeout = 4_000
            readTimeout = 45_000 // speakerd sends SSE keepalives every 15s
            setRequestProperty("Accept", "text/event-stream")
            setRequestProperty("Cache-Control", "no-cache")
            setRequestProperty("Authorization", "Bearer $token")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("SSE HTTP $code from $url")
            }
            conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { reader ->
                while (!isCancelled()) {
                    val line = reader.readLine() ?: break
                    if (!line.startsWith("data:")) continue
                    val payload = line.removePrefix("data:").trim()
                    if (payload.isEmpty()) continue
                    runCatching {
                        val event = MiniJson.parseObject(payload)
                        val snapObj = event.obj("snapshot")
                        if (snapObj.isNotEmpty()) {
                            onSnapshot(parseManagedSnapshot(snapObj))
                        }
                        val hwObj = event.obj("hardware_audio")
                        if (hwObj.isNotEmpty()) {
                            onHardwareAudio?.invoke(parseHardwareAudio(hwObj))
                        }
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    fun fetchRuntimeFingerprint(baseUrl: String, token: String, fingerprint: String): String? {
        val raw = httpJsonRequest("GET", "$baseUrl/v1/capabilities",
            bearerToken = token, expectedFingerprint = fingerprint, timeoutMs = 6000)
        return MiniJson.parseObject(raw).str("runtime_fingerprint").takeIf {
            it.matches(Regex("[a-f0-9]{64}"))
        }
    }

    fun fetchManagedCommand(baseUrl: String, token: String, fingerprint: String, id: String): Map<String, Any?> {
        require(id.matches(Regex("[A-Za-z0-9_-]{1,64}"))) { "Invalid speaker command receipt" }
        return MiniJson.parseObject(httpJsonRequest("GET", "$baseUrl/v1/commands/$id",
            bearerToken = token, expectedFingerprint = fingerprint))
    }

    fun fetchNetworkStatus(baseUrl: String, token: String, fingerprint: String): NetworkStatusSnapshot {
        val raw = httpJsonRequest(
            method = "GET",
            urlStr = "${baseUrl.trimEnd('/')}/v1/network/status",
            bearerToken = token,
            expectedFingerprint = fingerprint
        )
        val root = MiniJson.parseObject(raw)
        return NetworkStatusSnapshot(
            mode = root.str("mode"),
            wlanIp = root.str("wlan_ip"),
            apIp = root.str("ap_ip"),
            ssid = root.str("ssid"),
            mac = root.str("mac"),
            wpaConfigured = root.bool("wpa_configured", false),
            deviceName = root.str("device_name"),
            wifiRssiDbm = (root["wifi_rssi_dbm"] as? Number)?.toInt(),
            wifiSignalPct = (root["wifi_signal_pct"] as? Number)?.toInt(),
            wifiNoiseDbm = (root["wifi_noise_dbm"] as? Number)?.toInt(),
            wifiLinkQuality = (root["wifi_link_quality"] as? Number)?.toInt()
        )
    }

    fun configureSpeakerWifi(
        baseUrl: String,
        token: String,
        ssid: String,
        psk: String,
        deviceName: String = "",
        adminToken: String? = null,
        expectedFingerprint: String? = null
    ): Map<String, Any?> {
        val cleanSsid = ssid.trim()
        require(cleanSsid.isNotEmpty() && cleanSsid.toByteArray(StandardCharsets.UTF_8).size <= 32) {
            "SSID must be 1 to 32 bytes"
        }
        val cleanPsk = psk
        require(cleanPsk.isEmpty() || cleanPsk.length in 8..64) {
            "Wi-Fi password must be empty (open network) or 8 to 64 characters"
        }
        val raw = httpJsonRequest(
            method = "POST",
            urlStr = "${baseUrl.trimEnd('/')}/v1/network/wifi",
            bodyJson = MiniJson.stringify(
                mapOf(
                    "ssid" to cleanSsid,
                    "psk" to cleanPsk,
                    "device_name" to deviceName.trim()
                )
            ),
            bearerToken = token,
            adminToken = adminToken,
            timeoutMs = 5000,
            expectedFingerprint = expectedFingerprint
        )
        return MiniJson.parseObject(raw)
    }

    fun resetSpeakerWifi(
        baseUrl: String,
        token: String,
        adminToken: String? = null,
        expectedFingerprint: String? = null
    ): Map<String, Any?> {
        val raw = httpJsonRequest(
            method = "POST",
            urlStr = "${baseUrl.trimEnd('/')}/v1/network/reset",
            bodyJson = MiniJson.stringify(mapOf("confirm" to true)),
            bearerToken = token,
            adminToken = adminToken,
            timeoutMs = 5000,
            expectedFingerprint = expectedFingerprint
        )
        return MiniJson.parseObject(raw)
    }

    internal fun parseHardwareAudio(
        root: Map<String, Any?>,
        fallbackVolume: Int = 85,
        fallbackMuted: Boolean = false,
        fallbackSource: String = "wifi"
    ): HardwareAudioSnapshot {
        return HardwareAudioSnapshot(
            volume = root.long("volume", fallbackVolume.toLong()).toInt().coerceIn(0, 100),
            channelsLinked = root.bool("channels_linked", true),
            outputMode = (root["output_mode"] as? Number)?.toInt(),
            leftVolume = root.long("left_volume", 100L).toInt().coerceIn(0, 100),
            rightVolume = root.long("right_volume", 100L).toInt().coerceIn(0, 100),
            muted = root.bool("muted", fallbackMuted),
            source = root.str("source").ifBlank { fallbackSource },
            bluetoothRadioReady = root["bluetooth_radio_ready"] as? Boolean,
            bluetoothService = root["bluetooth_service"] as? String,
            bluetoothConnected = root.bool("bluetooth_connected", false),
            bluetoothPeerName = root.str("bluetooth_peer_name"),
            bluetoothPeerAddr = root.str("bluetooth_peer_addr"),
            bluetoothLocalAddr = root.str("bluetooth_local_addr"),
            wifiRssiDbm = (root["wifi_rssi_dbm"] as? Number)?.toInt(),
            wifiSignalPct = (root["wifi_signal_pct"] as? Number)?.toInt(),
            wifiNoiseDbm = (root["wifi_noise_dbm"] as? Number)?.toInt(),
            wifiLinkQuality = (root["wifi_link_quality"] as? Number)?.toInt(),
            airplayActive = root.bool("airplay_active", false),
            airplayClientName = root.str("airplay_client_name"),
            airplayTitle = root.str("airplay_title"),
            airplayArtist = root.str("airplay_artist"),
            priorityLevel = root.str("priority_level"),
            priorityOwner = root.str("priority_owner"),
            priorityLabel = root.str("priority_label"),
            priorityExpiresAt = root.str("priority_expires_at")
        )
    }

    fun fetchHardwareAudio(baseUrl: String, token: String, fingerprint: String? = null): HardwareAudioSnapshot {
        val raw = httpJsonRequest(
            method = "GET",
            urlStr = "${baseUrl.trimEnd('/')}/v1/hardware/audio",
            bearerToken = token,
            expectedFingerprint = fingerprint
        )
        return parseHardwareAudio(MiniJson.parseObject(raw))
    }

    fun setHardwareAudio(
        baseUrl: String,
        token: String,
        volume: Int? = null,
        leftVolume: Int? = null,
        rightVolume: Int? = null,
        channelsLinked: Boolean? = null,
        muted: Boolean? = null,
        source: String? = null,
        expectedFingerprint: String? = null
    ): HardwareAudioSnapshot {
        val payload = linkedMapOf<String, Any?>()
        if (volume != null) payload["volume"] = volume.coerceIn(0, 100)
        if (leftVolume != null) payload["left_volume"] = leftVolume.coerceIn(0, 100)
        if (rightVolume != null) payload["right_volume"] = rightVolume.coerceIn(0, 100)
        if (channelsLinked != null) payload["channels_linked"] = channelsLinked
        if (muted != null) payload["muted"] = muted
        if (source != null) payload["source"] = source
        val raw = httpJsonRequest(
            method = "POST",
            urlStr = "${baseUrl.trimEnd('/')}/v1/hardware/audio",
            bodyJson = MiniJson.stringify(payload),
            bearerToken = token,
            timeoutMs = 5000,
            expectedFingerprint = expectedFingerprint
        )
        return parseHardwareAudio(
            MiniJson.parseObject(raw),
            fallbackVolume = volume ?: 85,
            fallbackMuted = muted ?: false,
            fallbackSource = source ?: "wifi"
        )
    }

    fun setSpeakerdBluetoothPin(
        baseUrl: String,
        token: String,
        pin: String,
        adminToken: String? = null,
        expectedFingerprint: String? = null
    ): Map<String, Any?> {
        val valid = validateBluetoothPin(pin)
        val cleanBase = baseUrl.trimEnd('/')
        val raw = httpJsonRequest(
            method = "POST",
            urlStr = "$cleanBase/v1/bluetooth/pin",
            bodyJson = MiniJson.stringify(mapOf("pin" to valid)),
            bearerToken = token,
            adminToken = adminToken,
            expectedFingerprint = expectedFingerprint
        )
        return MiniJson.parseObject(raw)
    }

    fun submitSpeakerdCommand(
        baseUrl: String,
        token: String,
        field: String,
        value: Any,
        timeoutMs: Int = 1500,
        adminToken: String? = null,
        expectedFingerprint: String? = null
    ): Map<String, Any?> {
        val cleanBase = baseUrl.trimEnd('/')
        val body = MiniJson.stringify(
            mapOf(
                "id" to UUID.randomUUID().toString(),
                "field" to field,
                "value" to value,
                "timeout_ms" to timeoutMs
            )
        )
        val raw = httpJsonRequest(
            method = "POST",
            urlStr = "$cleanBase/v1/commands",
            bodyJson = body,
            bearerToken = token,
            adminToken = adminToken,
            expectedFingerprint = expectedFingerprint
        )
        return MiniJson.parseObject(raw)
    }

    fun setSpeakerdAirPlayPassword(
        baseUrl: String,
        token: String,
        password: String,
        adminToken: String? = null,
        expectedFingerprint: String? = null
    ): Map<String, Any?> {
        val valid = validateAirPlayPassword(password)
        val cleanBase = baseUrl.trimEnd('/')
        val raw = httpJsonRequest(
            method = "POST",
            urlStr = "$cleanBase/v1/airplay/password",
            bodyJson = MiniJson.stringify(mapOf("password" to valid)),
            bearerToken = token,
            adminToken = adminToken,
            expectedFingerprint = expectedFingerprint
        )
        return MiniJson.parseObject(raw)
    }

    internal fun parseAdminStatus(root: Map<String, Any?>): AdminStatusSnapshot {
        return AdminStatusSnapshot(
            passwordSet = root.bool("password_set", false),
            sshEnabled = root.bool("ssh_enabled", true),
            sshRunning = root.bool("ssh_running", false),
            adminUnlocked = root.bool("admin_unlocked", false)
        )
    }

    fun fetchAdminStatus(
        baseUrl: String,
        token: String,
        expectedFingerprint: String? = null,
        adminToken: String? = null
    ): AdminStatusSnapshot {
        val raw = httpJsonRequest(
            method = "GET",
            urlStr = "${baseUrl.trimEnd('/')}/v1/admin/status",
            bearerToken = token,
            adminToken = adminToken,
            expectedFingerprint = expectedFingerprint
        )
        return parseAdminStatus(MiniJson.parseObject(raw))
    }

    fun setAdminPassword(
        baseUrl: String,
        token: String,
        currentPassword: String,
        newPassword: String,
        disableSsh: Boolean? = null,
        expectedFingerprint: String? = null
    ): Pair<String, AdminStatusSnapshot> {
        val validNew = validateAdminPassword(newPassword)
        val payload = linkedMapOf<String, Any?>(
            "current_password" to currentPassword,
            "new_password" to validNew
        )
        if (disableSsh != null) {
            payload["disable_ssh"] = disableSsh
        }
        val raw = httpJsonRequest(
            method = "POST",
            urlStr = "${baseUrl.trimEnd('/')}/v1/admin/password",
            bodyJson = MiniJson.stringify(payload),
            bearerToken = token,
            timeoutMs = 8000,
            expectedFingerprint = expectedFingerprint
        )
        val root = MiniJson.parseObject(raw)
        val adminToken = root.str("admin_token")
        return adminToken to parseAdminStatus(root)
    }

    fun unlockAdmin(
        baseUrl: String,
        token: String,
        password: String,
        expectedFingerprint: String? = null
    ): String {
        require(password.isNotEmpty()) { "Admin password is required" }
        val raw = httpJsonRequest(
            method = "POST",
            urlStr = "${baseUrl.trimEnd('/')}/v1/admin/unlock",
            bodyJson = MiniJson.stringify(mapOf("password" to password)),
            bearerToken = token,
            timeoutMs = 8000,
            expectedFingerprint = expectedFingerprint
        )
        val adminToken = MiniJson.parseObject(raw).str("admin_token")
        require(adminToken.isNotBlank()) { "Speaker did not return an admin token" }
        return adminToken
    }

    fun lockAdmin(
        baseUrl: String,
        token: String,
        adminToken: String? = null,
        expectedFingerprint: String? = null
    ) {
        httpJsonRequest(
            method = "POST",
            urlStr = "${baseUrl.trimEnd('/')}/v1/admin/lock",
            bodyJson = "{}",
            bearerToken = token,
            adminToken = adminToken,
            expectedFingerprint = expectedFingerprint
        )
    }

    fun clearPlaybackPriority(
        baseUrl: String,
        token: String,
        adminToken: String? = null,
        expectedFingerprint: String? = null
    ): HardwareAudioSnapshot {
        val path = if (!adminToken.isNullOrBlank()) {
            "/v1/playback/priority?force=true"
        } else {
            "/v1/playback/priority"
        }
        val raw = httpJsonRequest(
            method = "DELETE",
            urlStr = "${baseUrl.trimEnd('/')}$path",
            bearerToken = token,
            adminToken = adminToken,
            timeoutMs = 5000,
            expectedFingerprint = expectedFingerprint
        )
        return parseHardwareAudio(MiniJson.parseObject(raw))
    }

    fun setSpeakerSshEnabled(
        baseUrl: String,
        token: String,
        enabled: Boolean,
        adminToken: String? = null,
        expectedFingerprint: String? = null
    ): AdminStatusSnapshot {
        val raw = httpJsonRequest(
            method = "POST",
            urlStr = "${baseUrl.trimEnd('/')}/v1/admin/ssh",
            bodyJson = MiniJson.stringify(mapOf("enabled" to enabled)),
            bearerToken = token,
            adminToken = adminToken,
            timeoutMs = 6000,
            expectedFingerprint = expectedFingerprint
        )
        return parseAdminStatus(MiniJson.parseObject(raw))
    }

    fun setManagementPin(
        baseUrl: String,
        token: String,
        pin: String,
        adminToken: String? = null,
        expectedFingerprint: String? = null
    ): Map<String, Any?> {
        val valid = validateManagementPin(pin)
        val raw = httpJsonRequest(
            method = "POST",
            urlStr = "${baseUrl.trimEnd('/')}/v1/pairing/pin",
            bodyJson = MiniJson.stringify(mapOf("pin" to valid)),
            bearerToken = token,
            adminToken = adminToken,
            timeoutMs = 10_000,
            expectedFingerprint = expectedFingerprint
        )
        return MiniJson.parseObject(raw)
    }

    fun setSpeakerDeviceName(
        baseUrl: String,
        token: String,
        deviceName: String,
        expectedFingerprint: String? = null
    ): String {
        val valid = validateDeviceName(deviceName)
        val raw = httpJsonRequest(
            method = "POST",
            urlStr = "${baseUrl.trimEnd('/')}/v1/device/name",
            bodyJson = MiniJson.stringify(mapOf("device_name" to valid)),
            bearerToken = token,
            timeoutMs = 6000,
            expectedFingerprint = expectedFingerprint
        )
        return MiniJson.parseObject(raw).str("device_name").ifBlank { valid }
    }

    fun rebootSpeakerd(
        baseUrl: String,
        token: String,
        adminToken: String? = null,
        expectedFingerprint: String? = null
    ): Map<String, Any?> {
        val raw = httpJsonRequest(
            method = "POST",
            urlStr = "${baseUrl.trimEnd('/')}/v1/system/reboot",
            bodyJson = MiniJson.stringify(mapOf("confirm" to true)),
            bearerToken = token,
            adminToken = adminToken,
            timeoutMs = 5000,
            expectedFingerprint = expectedFingerprint
        )
        return MiniJson.parseObject(raw)
    }

    fun softwareResetSpeakerd(
        baseUrl: String,
        token: String,
        adminToken: String? = null,
        expectedFingerprint: String? = null
    ): Map<String, Any?> {
        val raw = httpJsonRequest(
            method = "POST",
            urlStr = "${baseUrl.trimEnd('/')}/v1/system/software-reset",
            bodyJson = MiniJson.stringify(mapOf("confirm" to true)),
            bearerToken = token,
            adminToken = adminToken,
            timeoutMs = 5000,
            expectedFingerprint = expectedFingerprint
        )
        return MiniJson.parseObject(raw)
    }

    fun factoryResetSpeakerd(
        baseUrl: String,
        token: String,
        adminToken: String? = null,
        expectedFingerprint: String? = null
    ): Map<String, Any?> {
        val raw = httpJsonRequest(
            method = "POST",
            urlStr = "${baseUrl.trimEnd('/')}/v1/system/factory-reset",
            bodyJson = MiniJson.stringify(mapOf("confirm" to true)),
            bearerToken = token,
            adminToken = adminToken,
            timeoutMs = 5000,
            expectedFingerprint = expectedFingerprint
        )
        return MiniJson.parseObject(raw)
    }

    fun submitSpeakerdSourceCommand(
        baseUrl: String,
        token: String,
        operation: String,
        source: String = "",
        sessionId: String = "",
        takeover: Boolean = false,
        expectedFingerprint: String? = null
    ): Map<String, Any?> {
        val cleanBase = baseUrl.trimEnd('/')
        val payload = linkedMapOf<String, Any?>(
            "id" to UUID.randomUUID().toString(),
            "operation" to operation
        )
        if (source.isNotBlank()) payload["source"] = source
        if (sessionId.isNotBlank()) payload["session_id"] = sessionId
        if (takeover) payload["takeover"] = true
        val raw = httpJsonRequest(
            method = "POST",
            urlStr = "$cleanBase/v1/source-commands",
            bodyJson = MiniJson.stringify(payload),
            bearerToken = token,
            expectedFingerprint = expectedFingerprint
        )
        return MiniJson.parseObject(raw)
    }

    // -------------------------------------------------------------------------
    // 4. Live Legacy LUCI + MCU Network Operations (Lithe V2 Hardware)
    // -------------------------------------------------------------------------

    fun probeLuciStatus(host: String, timeoutMs: Int = 3000): LuciStatusResult? {
        repeat(2) { attempt ->
            val res = runCatching { probeLuciOnce(host, timeoutMs) }
                .onFailure { println("[LUCI] $host attempt ${attempt + 1} failed: ${it.message}") }
                .getOrNull()
            if (res != null) return res
            if (attempt == 0) Thread.sleep(250)
        }
        return null
    }

    private fun probeLuciOnce(host: String, timeoutMs: Int): LuciStatusResult? {
        Socket().use { sock ->
            sock.tcpNoDelay = true
            sock.soTimeout = timeoutMs
            sock.connect(InetSocketAddress(host, SpeakerControlConstants.LUCI_PORT), timeoutMs)
            val out = sock.getOutputStream()
            val inp = sock.getInputStream()
            val localIp = sock.localAddress.hostAddress
                ?.substringBefore('%')
                ?.replace(Regex("^::ffff:", RegexOption.IGNORE_CASE), "")
                ?.takeIf { !it.contains(':') }
                ?: "127.0.0.1"
            out.write(registrationFrame(localIp))
            out.flush()
            Thread.sleep(150)
            val getterMailboxes = intArrayOf(90, 5, 64, 50, 51, 111)
            for (mb in getterMailboxes) {
                out.write(getterFrame(mb))
                out.flush()
                Thread.sleep(80)
            }

            val decoder = LuciFrameDecoder()
            val responses = linkedMapOf<Int, String>()
            val buf = ByteArray(2048)
            val deadline = System.currentTimeMillis() + timeoutMs
            while (responses.size < getterMailboxes.size && System.currentTimeMillis() < deadline) {
                val read = try {
                    inp.read(buf)
                } catch (_: Exception) {
                    break
                }
                if (read <= 0) break
                for (frame in decoder.feed(buf.copyOf(read))) {
                    if (frame.kind == 1 && frame.status == 1) {
                        val text = String(frame.payload, StandardCharsets.UTF_8).trimEnd('\u0000').trim()
                        responses[frame.mailbox] = text
                    }
                }
            }
            if (responses.isEmpty()) return null
            val vol = responses[64]?.toIntOrNull()?.coerceIn(0, 100) ?: 80
            val srcId = responses[50]?.toIntOrNull() ?: 0
            val playId = responses[51]?.toIntOrNull() ?: 0
            val mcuPort = validateMcuPort(responses[111])
            return LuciStatusResult(
                name = responses[90]?.ifBlank { null },
                firmwareBase = responses[5].orEmpty(),
                volume = vol,
                sourceId = srcId,
                playStateId = playId,
                mcuPort = mcuPort
            )
        }
    }

    data class LuciStatusResult(
        val name: String?,
        val firmwareBase: String,
        val volume: Int,
        val sourceId: Int,
        val playStateId: Int,
        val mcuPort: Int
    )

    fun setLuciVolume(host: String, volume: Int, timeoutMs: Int = 2500) {
        sendLuciWrite(host, volumeFrame(volume), timeoutMs)
    }

    fun renameSpeaker(host: String, newName: String, timeoutMs: Int = 2500) {
        sendLuciWrite(host, nameFrame(newName), timeoutMs)
    }

    private fun sendLuciWrite(host: String, frame: ByteArray, timeoutMs: Int) {
        Socket().use { sock ->
            sock.tcpNoDelay = true
            sock.soTimeout = timeoutMs
            sock.connect(InetSocketAddress(host, SpeakerControlConstants.LUCI_PORT), timeoutMs)
            val out = sock.getOutputStream()
            val localIp = sock.localAddress.hostAddress
                ?.substringBefore('%')
                ?.replace(Regex("^::ffff:", RegexOption.IGNORE_CASE), "")
                ?.takeIf { !it.contains(':') }
                ?: "127.0.0.1"
            out.write(registrationFrame(localIp))
            out.flush()
            Thread.sleep(150)
            out.write(frame)
            out.flush()
            Thread.sleep(200)
        }
    }

    fun readMcuState(host: String, port: Int = SpeakerControlConstants.DEFAULT_MCU_PORT, timeoutMs: Int = 2500): McuSettingsState {
        Socket().use { sock ->
            sock.tcpNoDelay = true
            sock.soTimeout = timeoutMs
            sock.connect(InetSocketAddress(host, port), timeoutMs)
            val out = sock.getOutputStream()
            val inp = sock.getInputStream()
            val values = linkedMapOf<String, Int>()
            val decoder = McuFrameDecoder()
            val buf = ByteArray(256)
            for (spec in SpeakerControlConstants.MCU_FIELDS) {
                out.write(mcuGetterFrame(spec.name))
                out.flush()
                val read = inp.read(buf)
                if (read > 0) {
                    val frame = decoder.feed(buf.copyOf(read))
                        .lastOrNull { it.cmd == spec.cmd && it.code == spec.getter }
                    if (frame != null) {
                        values[spec.name] = mcuDecodeValue(spec, frame.rawValue)
                    }
                }
            }
            require(values.isNotEmpty()) { "No MCU response from $host:$port" }
            return McuSettingsState(
                bluetoothAvailable = (values["bluetooth_available"] ?: 0) != 0,
                auxAvailable = (values["aux_available"] ?: 1) != 0,
                loudness = (values["loudness"] ?: 0) != 0,
                nightMode = (values["night_mode"] ?: 0) != 0,
                presetIndex = values["preset_index"] ?: 0,
                bass = values["bass"] ?: 0,
                mid = values["mid"] ?: 0,
                treble = values["treble"] ?: 0,
                balance = values["balance"] ?: 0,
                outputMode = values["output"] ?: 1
            )
        }
    }

    /**
     * Single-write + 150ms settle + readback verification. Never auto-retries a write command!
     * Enforces Normal-preset lock rule on bass, mid, and treble.
     */
    fun setMcuField(
        host: String,
        port: Int = SpeakerControlConstants.DEFAULT_MCU_PORT,
        fieldName: String,
        value: Int,
        currentPresetIndex: Int,
        timeoutMs: Int = 3000
    ): Int {
        if (fieldName in SpeakerControlConstants.TONE_LOCKED_FIELDS && currentPresetIndex != 0) {
            throw IllegalStateException("Switch EQ Preset to Normal before changing $fieldName")
        }
        val spec = SpeakerControlConstants.MCU_FIELD_BY_NAME[fieldName]
            ?: throw IllegalArgumentException("Unknown MCU field: $fieldName")
        val setter = mcuSetterFrame(fieldName, value)
        val getter = mcuGetterFrame(fieldName)
        Socket().use { sock ->
            sock.tcpNoDelay = true
            sock.soTimeout = timeoutMs
            sock.connect(InetSocketAddress(host, port), timeoutMs)
            val out = sock.getOutputStream()
            val inp = sock.getInputStream()
            // Send write frame ONCE (never auto-retry)
            out.write(setter)
            out.flush()
            Thread.sleep(150)
            out.write(getter)
            out.flush()
            val decoder = McuFrameDecoder()
            val buf = ByteArray(256)
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                val read = inp.read(buf)
                if (read <= 0) break
                val frames = decoder.feed(buf.copyOf(read))
                val match = frames.lastOrNull { it.cmd == spec.cmd && it.code == spec.getter }
                if (match != null) {
                    return mcuDecodeValue(spec, match.rawValue)
                }
            }
            return value
        }
    }

    // -------------------------------------------------------------------------
    // 5. Guarded Speaker Restart - lithe_v2/client.py
    // -------------------------------------------------------------------------

    fun restartSpeaker(host: String, targetKey: String): RestartResult {
        val now = System.currentTimeMillis()
        val prev = lastRestartByTarget[targetKey]
        if (prev != null && (now - prev) < RESTART_COOLDOWN_MS) {
            val remainingSec = ((RESTART_COOLDOWN_MS - (now - prev)) / 1000L).coerceAtLeast(1L)
            return RestartResult(
                status = "rejected",
                detail = "Restart cooldown active (${remainingSec}s remaining)"
            )
        }
        val preUptime = fetchEurekaUptime(host)
        lastRestartByTarget[targetKey] = now
        val rebootOk = runCatching {
            val conn = (URL("https://$host:8443/setup/reboot").openConnection() as HttpsURLConnection).apply {
                sslSocketFactory = createPermissiveLocalSslFactory(expectedFingerprint = null)
                hostnameVerifier = HostnameVerifier { _, _ -> true }
                requestMethod = "POST"
                connectTimeout = 3000
                readTimeout = 4000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
            conn.outputStream.use { it.write("""{"params":"now"}""".toByteArray(StandardCharsets.UTF_8)) }
            val code = conn.responseCode
            conn.disconnect()
            code in 200..299
        }.getOrDefault(false)

        if (!rebootOk) {
            return RestartResult(
                status = "unconfirmed",
                detail = "Reboot HTTPS request failed or speaker rejected request."
            )
        }

        // Poll briefly for uptime reset / reboot confirmation
        if (preUptime != null) {
            repeat(5) {
                Thread.sleep(1000)
                val postUptime = fetchEurekaUptime(host)
                if (postUptime != null && postUptime < preUptime) {
                    return RestartResult(
                        status = "confirmed",
                        detail = "Speaker reboot confirmed (uptime reset from ${preUptime}s to ${postUptime}s)."
                    )
                }
            }
        }
        return RestartResult(
            status = "requested",
            detail = "Reboot command accepted by speaker; rebooting now."
        )
    }

    private fun fetchEurekaUptime(host: String): Int? = runCatching {
        val raw = httpJsonRequest("GET", "http://$host:8008/setup/eureka_info?params=name,uptime", timeoutMs = 2000)
        val obj = MiniJson.parseObject(raw)
        obj.long("uptime", -1L).toInt().takeIf { it >= 0 }
    }.getOrNull()

    // -------------------------------------------------------------------------
    // 6. Unified Refresh Combining `speakerd` v1 + LUCI + MCU
    // -------------------------------------------------------------------------

    fun refreshSpeaker(
        device: SpeakerDevice,
        speakerdUrlOverride: String? = null,
        speakerdToken: String? = null
    ): SpeakerFullState {
        val mac = device.mac ?: device.speakerdDeviceId ?: device.id
        val candidateUrl = speakerdUrlOverride?.trim()?.takeIf { it.isNotEmpty() }
            ?: device.speakerdPort?.takeIf { it > 0 }?.let { port ->
                if (!device.speakerdFingerprint.isNullOrBlank() || port == 443 || port == 8443) {
                    "https://${device.host}:$port"
                } else {
                    "http://${device.host}:$port"
                }
            }
            ?: ""

        val speakerdSnap = if (candidateUrl.isNotBlank()) {
            fetchSpeakerdState(candidateUrl, speakerdToken, device.speakerdFingerprint)
        } else {
            null
        }

        val luci = if (device.host.isNotBlank()) probeLuciStatus(device.host) else null
        val mcuPort = luci?.mcuPort ?: SpeakerControlConstants.DEFAULT_MCU_PORT

        var mcuError: String? = null
        val mcuRead = if (speakerdSnap != null && !speakerdToken.isNullOrBlank()) {
            speakerdSnap.mcu
        } else if (device.host.isNotBlank()) {
            try {
                readMcuState(device.host, mcuPort)
            } catch (e: Exception) {
                mcuError = e.message ?: "MCU unreachable"
                null
            }
        } else {
            null
        }

        val effectiveMcu = mcuRead ?: speakerdSnap?.mcu ?: McuSettingsState()
        val mcuAvail = mcuRead != null || (speakerdSnap != null && speakerdSnap.hardwareConnected)
        val mcuStatus = when {
            speakerdSnap != null && speakerdSnap.hardwareConnected -> "ready (${speakerdSnap.backend})"
            mcuRead != null -> "ready (tcp:$mcuPort)"
            speakerdSnap != null -> "${speakerdSnap.backend} (simulated/no-mcu)"
            luci != null -> "luci-only ($mcuError)"
            else -> "unavailable"
        }

        val srcId = luci?.sourceId ?: 0
        val playId = luci?.playStateId ?: 0
        return SpeakerFullState(
            ip = device.host,
            mac = mac,
            name = luci?.name ?: device.name,
            firmwareBase = luci?.firmwareBase.orEmpty(),
            volume = luci?.volume ?: (device.volume * 100f).toInt().coerceIn(0, 100),
            sourceId = srcId,
            sourceName = SpeakerControlConstants.SOURCE_MAP[srcId] ?: "Source $srcId",
            playStateId = playId,
            playStateName = SpeakerControlConstants.PLAY_STATE_MAP[playId] ?: "State $playId",
            luciAvailable = luci != null,
            mcuAvailable = mcuAvail,
            mcuPort = mcuPort,
            mcuStatus = mcuStatus,
            mcuError = mcuError,
            mcu = effectiveMcu,
            softwareAvailable = speakerdSnap != null,
            speakerdUrl = candidateUrl,
            speakerdPaired = !speakerdToken.isNullOrBlank(),
            backend = speakerdSnap?.backend ?: device.speakerdBackend ?: if (luci != null) "legacy-luci" else "unknown",
            hardwareConnected = speakerdSnap?.hardwareConnected ?: (mcuRead != null),
            bootId = speakerdSnap?.bootId.orEmpty(),
            revision = speakerdSnap?.revision ?: 0L,
            software = speakerdSnap?.software ?: SoftwareSettingsState(),
            haEntityIds = buildHaEntityUniqueIds(mac)
        )
    }

    // -------------------------------------------------------------------------
    // HTTP/HTTPS & Pure-Kotlin JSON Helpers
    // -------------------------------------------------------------------------

    private fun httpJsonRequest(
        method: String,
        urlStr: String,
        bodyJson: String? = null,
        bearerToken: String? = null,
        adminToken: String? = null,
        timeoutMs: Int = 3000,
        expectedFingerprint: String? = null
    ): String {
        val url = URL(urlStr)
        val conn = (url.openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            if (this is HttpsURLConnection) {
                sslSocketFactory = createPermissiveLocalSslFactory(expectedFingerprint)
                hostnameVerifier = HostnameVerifier { _, _ -> true }
            }
            requestMethod = method
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            setRequestProperty("Accept", "application/json")
            if (!bearerToken.isNullOrBlank()) {
                setRequestProperty("Authorization", "Bearer $bearerToken")
            }
            if (!adminToken.isNullOrBlank()) {
                setRequestProperty("X-Admin-Token", adminToken)
            }
            if (bodyJson != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
        }
        try {
            if (bodyJson != null) {
                conn.outputStream.use { it.write(bodyJson.toByteArray(StandardCharsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream: InputStream? = if (code in 200..299) conn.inputStream else conn.errorStream
            val responseText = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code from $urlStr: ${responseText.take(200)}")
            }
            return responseText
        } finally {
            conn.disconnect()
        }
    }

    private fun createPermissiveLocalSslFactory(expectedFingerprint: String?): SSLSocketFactory {
        val expected = expectedFingerprint?.replace(":", "")?.lowercase(Locale.US)?.takeIf { it.length == 64 }
        val cacheKey = expected ?: "__unpinned__"
        return sslFactoryCache.computeIfAbsent(cacheKey) {
            val tm = arrayOf<TrustManager>(object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                    if (expected != null) {
                        if (chain.isEmpty()) throw java.security.cert.CertificateException("Missing speaker certificate")
                        val digest = MessageDigest.getInstance("SHA-256").digest(chain[0].encoded)
                        val hex = digest.joinToString("") { "%02x".format(it) }
                        if (hex != expected) {
                            throw java.security.cert.CertificateException("speakerd fingerprint mismatch: $hex != $expected")
                        }
                    }
                }
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            })
            SSLContext.getInstance("TLS").apply { init(null, tm, SecureRandom()) }.socketFactory
        }
    }
}

private fun Map<String, Any?>.str(key: String): String =
    when (val v = this[key]) {
        is String -> v
        is Number -> v.toString()
        is Boolean -> v.toString()
        else -> ""
    }

private fun Map<String, Any?>.bool(key: String, default: Boolean): Boolean =
    when (val v = this[key]) {
        is Boolean -> v
        is Number -> v.toInt() != 0
        is String -> v.equals("true", ignoreCase = true) || v == "1"
        else -> default
    }

private fun Map<String, Any?>.long(key: String, default: Long): Long =
    when (val v = this[key]) {
        is Number -> v.toLong()
        is String -> v.toLongOrNull() ?: default
        else -> default
    }

@Suppress("UNCHECKED_CAST")
private fun Map<String, Any?>.obj(key: String): Map<String, Any?> =
    this[key] as? Map<String, Any?> ?: emptyMap()

/**
 * Tiny zero-dependency JSON parser/writer so Android stubbed `org.json` never breaks Windows JVM unit tests.
 */
object MiniJson {
    fun stringify(value: Any?): String {
        val sb = StringBuilder()
        writeJson(value, sb)
        return sb.toString()
    }

    private fun writeJson(value: Any?, sb: StringBuilder) {
        when (value) {
            null -> sb.append("null")
            is Boolean -> sb.append(if (value) "true" else "false")
            is Number -> sb.append(value.toString())
            is String -> writeEscaped(value, sb)
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((k, v) in value) {
                    if (!first) sb.append(',')
                    first = false
                    writeEscaped(k.toString(), sb)
                    sb.append(':')
                    writeJson(v, sb)
                }
                sb.append('}')
            }
            is Iterable<*> -> {
                sb.append('[')
                var first = true
                for (item in value) {
                    if (!first) sb.append(',')
                    first = false
                    writeJson(item, sb)
                }
                sb.append(']')
            }
            else -> writeEscaped(value.toString(), sb)
        }
    }

    private fun writeEscaped(s: String, sb: StringBuilder) {
        sb.append('"')
        for (ch in s) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (ch.code < 0x20) sb.append("\\u%04x".format(ch.code)) else sb.append(ch)
            }
        }
        sb.append('"')
    }

    @Suppress("UNCHECKED_CAST")
    fun parseObject(json: String): Map<String, Any?> =
        (parse(json) as? Map<String, Any?>) ?: emptyMap()

    fun parse(json: String): Any? = Parser(json).parseValue()

    private class Parser(private val s: String) {
        private var pos = 0

        fun parseValue(): Any? {
            skipWs()
            if (pos >= s.length) return null
            return when (val c = s[pos]) {
                '{' -> parseObj()
                '[' -> parseArr()
                '"' -> parseStr()
                't' -> {
                    require(s.startsWith("true", pos)) { "Invalid JSON literal at $pos" }
                    pos += 4
                    true
                }
                'f' -> {
                    require(s.startsWith("false", pos)) { "Invalid JSON literal at $pos" }
                    pos += 5
                    false
                }
                'n' -> {
                    require(s.startsWith("null", pos)) { "Invalid JSON literal at $pos" }
                    pos += 4
                    null
                }
                '-', in '0'..'9' -> parseNum()
                else -> throw IllegalArgumentException("Unexpected JSON char '$c' at $pos")
            }
        }

        private fun parseObj(): Map<String, Any?> {
            pos++ // '{'
            skipWs()
            val map = linkedMapOf<String, Any?>()
            if (pos < s.length && s[pos] == '}') { pos++; return map }
            while (pos < s.length) {
                skipWs()
                val key = parseStr()
                skipWs()
                if (pos < s.length && s[pos] == ':') pos++
                map[key] = parseValue()
                skipWs()
                if (pos < s.length && s[pos] == ',') { pos++; continue }
                if (pos < s.length && s[pos] == '}') { pos++; break }
                break
            }
            return map
        }

        private fun parseArr(): List<Any?> {
            pos++ // '['
            skipWs()
            val list = mutableListOf<Any?>()
            if (pos < s.length && s[pos] == ']') { pos++; return list }
            while (pos < s.length) {
                list += parseValue()
                skipWs()
                if (pos < s.length && s[pos] == ',') { pos++; continue }
                if (pos < s.length && s[pos] == ']') { pos++; break }
                break
            }
            return list
        }

        private fun parseStr(): String {
            pos++ // '"'
            val sb = StringBuilder()
            while (pos < s.length) {
                val c = s[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> if (pos < s.length) {
                        when (val esc = s[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> if (pos + 4 <= s.length) {
                                val code = s.substring(pos, pos + 4).toIntOrNull(16)
                                    ?: throw IllegalArgumentException("Invalid unicode escape at $pos")
                                sb.append(code.toChar())
                                pos += 4
                            }
                            else -> sb.append(esc)
                        }
                    }
                    else -> sb.append(c)
                }
            }
            return sb.toString()
        }

        private fun parseNum(): Number {
            val start = pos
            while (pos < s.length && s[pos] in "0123456789.-+eE") pos++
            val raw = s.substring(start, pos)
            return if (raw.contains('.') || raw.contains('e') || raw.contains('E')) {
                raw.toDoubleOrNull() ?: 0.0
            } else {
                raw.toLongOrNull() ?: 0L
            }
        }

        private fun skipWs() {
            while (pos < s.length && s[pos].isWhitespace()) pos++
        }
    }
}
