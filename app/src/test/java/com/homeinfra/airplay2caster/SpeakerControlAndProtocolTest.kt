package com.homeinfra.airplay2caster

import com.homeinfra.airplay2caster.audio.AlacEncoder
import com.homeinfra.airplay2caster.control.MiniJson
import com.homeinfra.airplay2caster.control.SpeakerControlClient
import com.homeinfra.airplay2caster.control.SpeakerControlConstants
import com.homeinfra.airplay2caster.control.buildHaEntityUniqueIds
import com.homeinfra.airplay2caster.discovery.EndpointAttempt
import com.homeinfra.airplay2caster.discovery.EndpointDeduplicator
import com.homeinfra.airplay2caster.discovery.ProtocolRoute
import com.homeinfra.airplay2caster.discovery.RawMdnsEndpoint
import com.homeinfra.airplay2caster.ui.formatBluetoothConnectionLabel
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.BufferedInputStream
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import kotlin.concurrent.thread

class SpeakerControlAndProtocolTest {

    @Test
    fun luciRequestEncodingAndCrcDecoderRoundTrip() {
        val reg = SpeakerControlClient.registrationFrame("192.0.2.10")
        assertEquals(10 + 12 + 1, reg.size)
        val hdr = ByteBuffer.wrap(reg, 0, 10).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0xAAAA, hdr.short.toInt() and 0xFFFF)
        assertEquals(2, hdr.get().toInt() and 0xFF)
        assertEquals(3, hdr.short.toInt() and 0xFFFF)
        hdr.get()
        hdr.short
        assertEquals(12, hdr.short.toInt() and 0xFFFF)
        assertEquals(0, reg.last().toInt())

        val vol = SpeakerControlClient.volumeFrame(45)
        val volHdr = ByteBuffer.wrap(vol, 0, 10).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0, volHdr.short.toInt() and 0xFFFF)
        assertEquals(2, volHdr.get().toInt() and 0xFF)
        assertEquals(64, volHdr.short.toInt() and 0xFFFF)

        val payload = "Kitchen".toByteArray(StandardCharsets.UTF_8)
        val respHdr = ByteBuffer.allocate(10).order(ByteOrder.BIG_ENDIAN).apply {
            putShort(0xAAAA.toShort())
            put(1)
            putShort(90)
            put(1)
            putShort(0)
            putShort(payload.size.toShort())
        }.array()
        val crcInput = respHdr.copyOfRange(0, 6) + respHdr.copyOfRange(8, 10) + payload
        val crc = SpeakerControlClient.crc16Xmodem(crcInput)
        ByteBuffer.wrap(respHdr).order(ByteOrder.BIG_ENDIAN).putShort(6, crc.toShort())

        val decoder = SpeakerControlClient.LuciFrameDecoder()
        val frames = decoder.feed(respHdr + payload)
        assertEquals(1, frames.size)
        assertEquals(90, frames[0].mailbox)
        assertEquals(1, frames[0].status)
        assertEquals("Kitchen", String(frames[0].payload, StandardCharsets.UTF_8))

        val corrupted = (respHdr + payload).also { it[it.size - 1] = 'X'.code.toByte() }
        try {
            SpeakerControlClient.LuciFrameDecoder().feed(corrupted)
            fail("Expected CRC mismatch")
        } catch (_: IllegalStateException) {
        }

        assertEquals(50007, SpeakerControlClient.validateMcuPort("7000"))
        assertEquals(50007, SpeakerControlClient.validateMcuPort("8080".takeIf { false }))
        assertEquals(50123, SpeakerControlClient.validateMcuPort("50123"))
    }

    @Test
    fun mcuEncodeDecodeAllFieldsAndEnforceNormalPresetLock() {
        for (spec in SpeakerControlConstants.MCU_FIELDS) {
            val setter = SpeakerControlClient.mcuSetterFrame(spec.name, spec.minVal)
            assertEquals(6, setter.size)
            val getter = SpeakerControlClient.mcuGetterFrame(spec.name)
            assertEquals(5, getter.size)
            val encodedMin = SpeakerControlClient.mcuEncodeValue(spec, spec.minVal)
            assertEquals(spec.minVal, SpeakerControlClient.mcuDecodeValue(spec, encodedMin))
            val encodedMax = SpeakerControlClient.mcuEncodeValue(spec, spec.maxVal)
            assertEquals(spec.maxVal, SpeakerControlClient.mcuDecodeValue(spec, encodedMax))
        }

        val trebleSpec = SpeakerControlConstants.MCU_FIELD_BY_NAME.getValue("treble")
        assertEquals(0xF6, SpeakerControlClient.mcuEncodeValue(trebleSpec, -6))
        assertEquals(-6, SpeakerControlClient.mcuDecodeValue(trebleSpec, 0xF6))
        assertEquals(-1, SpeakerControlClient.mcuDecodeValue(trebleSpec, 0xF1))
        assertEquals(0, SpeakerControlClient.mcuDecodeValue(trebleSpec, 0xF0))
        assertEquals(5, SpeakerControlClient.mcuDecodeValue(trebleSpec, 0x05))

        // Local mock MCU server confirming single write + readback and preset lock
        ServerSocket(0).use { server ->
            var writeCount = 0
            var bassRaw = 0xF3 // -3 dB
            val srvThread = thread {
                server.accept().use { client ->
                    val inp = client.getInputStream()
                    val out = client.getOutputStream()
                    val buf = ByteArray(16)
                    while (true) {
                        val b0 = inp.read()
                        if (b0 < 0) break
                        val b1 = inp.read()
                        val frameLen = (b0 shl 8) or b1
                        val rest = ByteArray(frameLen)
                        var off = 0
                        while (off < frameLen) {
                            val r = inp.read(rest, off, frameLen - off)
                            if (r <= 0) break
                            off += r
                        }
                        if (frameLen == 4) {
                            writeCount++
                            bassRaw = rest[3].toInt() and 0xFF
                        } else if (frameLen == 3) {
                            val cmd = rest[1]
                            val code = rest[2]
                            val sum = ((cmd.toInt() and 0xFF) + (code.toInt() and 0xFF) + bassRaw) and 0xFF
                            out.write(byteArrayOf(0x00, 0x04, sum.toByte(), cmd, code, bassRaw.toByte()))
                            out.flush()
                        }
                    }
                }
            }

            try {
                SpeakerControlClient.setMcuField(
                    host = "127.0.0.1",
                    port = server.localPort,
                    fieldName = "bass",
                    value = 4,
                    currentPresetIndex = 2 // Pop preset -> locked!
                )
                fail("Expected tone lock when preset_index != 0")
            } catch (_: IllegalStateException) {
            }

            val readback = SpeakerControlClient.setMcuField(
                host = "127.0.0.1",
                port = server.localPort,
                fieldName = "bass",
                value = -4,
                currentPresetIndex = 0
            )
            srvThread.join(2000)
            assertEquals(-4, readback)
            assertEquals(1, writeCount)
        }
    }

    @Test
    fun speakerdHttpPairingStateCommandsAndPasswordOverLoopback() {
        val deviceId = "lithe-room-01"
        val pin = "12345678"
        val issuedToken = "deadbeef".repeat(8)
        var lastAirplayPw: String? = null
        var lastBtPin: String? = null
        var lastSourceOp = ""
        var bluetoothAvail = false
        var bluetoothPinEnabled = false
        var airplayAuth = false
        var volumePtt = 90
        var activeSource = "idle"
        var hwMaster = 80
        var hwLeft = 100
        var hwRight = 100

        val server = ServerSocket(0)
        val running = java.util.concurrent.atomic.AtomicBoolean(true)
        val serverThread = thread {
            while (running.get()) {
                val client = try {
                    server.accept()
                } catch (_: Exception) {
                    break
                }
                try {
                    client.use { sock ->
                        val inp = BufferedInputStream(sock.getInputStream())
                        val headerBuf = StringBuilder()
                        while (true) {
                            val b = inp.read()
                            if (b < 0) break
                            headerBuf.append(b.toChar())
                            if (headerBuf.endsWith("\r\n\r\n")) break
                        }
                        val lines = headerBuf.toString().split("\r\n")
                        val reqParts = lines.firstOrNull()?.split(" ") ?: emptyList()
                        val path = reqParts.getOrNull(1) ?: "/"
                        val headers = lines.drop(1).mapNotNull { line ->
                            val idx = line.indexOf(':')
                            if (idx > 0) line.substring(0, idx).trim().lowercase() to line.substring(idx + 1).trim() else null
                        }.toMap()
                        val contentLen = headers["content-length"]?.toIntOrNull() ?: 0
                        val bodyBytes = ByteArray(contentLen)
                        var off = 0
                        while (off < contentLen) {
                            val r = inp.read(bodyBytes, off, contentLen - off)
                            if (r <= 0) break
                            off += r
                        }
                        val bodyText = String(bodyBytes, StandardCharsets.UTF_8)

                        val respJson = when (path) {
                            "/v1/pairing/begin" ->
                                """{"session_id":"sess-1","server_nonce":"0011223344556677","device_id":"$deviceId"}"""
                            "/v1/pairing/complete" -> {
                                val obj = MiniJson.parseObject(bodyText)
                                val expectedProof = SpeakerControlClient.computePairingProof(
                                    pin = pin,
                                    deviceId = deviceId,
                                    sessionId = obj["session_id"].toString(),
                                    serverNonce = "0011223344556677",
                                    clientNonce = obj["client_nonce"].toString()
                                )
                                assertEquals(expectedProof, obj["proof"])
                                """{"token":"$issuedToken","token_id":"tok-1234"}"""
                            }
                            "/v1/state" -> {
                                assertEquals("Bearer $issuedToken", headers["authorization"])
                                """
                                {
                                  "api_version": "1",
                                  "schema_version": "1.3",
                                  "boot_id": "boot-xyz",
                                  "revision": 7,
                                  "backend": "simulated",
                                  "hardware_connected": false,
                                  "settings": {
                                    "bluetooth_available": {"desired": $bluetoothAvail, "reported": $bluetoothAvail},
                                    "aux_available": {"desired": true, "reported": true},
                                    "airplay_available": {"desired": true, "reported": true},
                                    "airplay_auth_enabled": {"desired": $airplayAuth, "reported": $airplayAuth},
                                    "airplay_password_set": {"desired": ${lastAirplayPw != null}, "reported": ${lastAirplayPw != null}},
                                    "bluetooth_pairable": {"desired": true, "reported": true},
                                    "bluetooth_pin_enabled": {"desired": $bluetoothPinEnabled, "reported": $bluetoothPinEnabled},
                                    "bluetooth_pin_set": {"desired": ${lastBtPin != null}, "reported": ${lastBtPin != null}},
                                    "cast_available": {"desired": true, "reported": true},
                                    "spotify_available": {"desired": false, "reported": false},
                                    "aux_exclusive": {"desired": false, "reported": false},
                                    "volume_automation": {"desired": 75, "reported": 75},
                                    "volume_aes67_mic": {"desired": 82, "reported": 82},
                                    "volume_phone_ptt": {"desired": $volumePtt, "reported": $volumePtt},
                                    "preset_index": {"desired": 0, "reported": 0},
                                    "output": {"desired": 1, "reported": 1}
                                  },
                                  "source": {"active": "$activeSource", "lease_generation": 2}
                                }
                                """.trimIndent()
                            }
                            "/v1/commands" -> {
                                val obj = MiniJson.parseObject(bodyText)
                                when (obj["field"]) {
                                    "bluetooth_available" -> bluetoothAvail = obj["value"] == true
                                    "bluetooth_pin_enabled" -> bluetoothPinEnabled = obj["value"] == true
                                    "airplay_auth_enabled" -> airplayAuth = obj["value"] == true
                                    "volume_phone_ptt" -> volumePtt = (obj["value"] as Number).toInt()
                                }
                                """{"status":"ok"}"""
                            }
                            "/v1/airplay/password" -> {
                                val obj = MiniJson.parseObject(bodyText)
                                lastAirplayPw = obj["password"]?.toString()
                                """{"status":"ok"}"""
                            }
                            "/v1/bluetooth/pin" -> {
                                val obj = MiniJson.parseObject(bodyText)
                                lastBtPin = obj["pin"]?.toString()
                                """{"bluetooth_pin_set":true}"""
                            }
                            "/v1/hardware/audio" -> {
                                if (bodyText.isNotEmpty()) {
                                    val obj = MiniJson.parseObject(bodyText)
                                    (obj["volume"] as? Number)?.let { hwMaster = it.toInt() }
                                    (obj["left_volume"] as? Number)?.let { hwLeft = it.toInt() }
                                    (obj["right_volume"] as? Number)?.let { hwRight = it.toInt() }
                                }
                                """{"volume":$hwMaster,"left_volume":$hwLeft,"right_volume":$hwRight,"muted":false,"source":"bluetooth","bluetooth_radio_ready":true,"bluetooth_service":"ready"}"""
                            }
                            "/v1/source-commands" -> {
                                val obj = MiniJson.parseObject(bodyText)
                                lastSourceOp = obj["operation"].toString()
                                if (lastSourceOp == "select") activeSource = obj["source"].toString()
                                """{"status":"accepted"}"""
                            }
                            else -> "{}"
                        }

                        val bytes = respJson.toByteArray(StandardCharsets.UTF_8)
                        val httpResp = (
                            "HTTP/1.1 200 OK\r\n" +
                                "Content-Type: application/json\r\n" +
                                "Content-Length: ${bytes.size}\r\n" +
                                "Connection: close\r\n\r\n"
                            ).toByteArray(StandardCharsets.US_ASCII) + bytes
                        val out = sock.getOutputStream()
                        out.write(httpResp)
                        out.flush()
                    }
                } catch (_: Exception) {
                }
            }
        }

        try {
            val baseUrl = "http://127.0.0.1:${server.localPort}"
            val pairing = SpeakerControlClient.pairWithSpeakerd(baseUrl, deviceId, pin)
            assertEquals(issuedToken, pairing.token)
            assertEquals("tok-1234", pairing.tokenId)

            SpeakerControlClient.submitSpeakerdCommand(baseUrl, issuedToken, "bluetooth_available", true)
            SpeakerControlClient.submitSpeakerdCommand(baseUrl, issuedToken, "bluetooth_pin_enabled", true)
            SpeakerControlClient.submitSpeakerdCommand(baseUrl, issuedToken, "airplay_auth_enabled", true)
            SpeakerControlClient.submitSpeakerdCommand(baseUrl, issuedToken, "volume_phone_ptt", 95)
            SpeakerControlClient.setSpeakerdAirPlayPassword(baseUrl, issuedToken, "Kitchen2026")
            SpeakerControlClient.setSpeakerdBluetoothPin(baseUrl, issuedToken, "4829")
            val hwUpdated = SpeakerControlClient.setHardwareAudio(baseUrl, issuedToken, volume = 65, leftVolume = 50, rightVolume = 90)
            SpeakerControlClient.submitSpeakerdSourceCommand(baseUrl, issuedToken, "select", "airplay", "sess-1", takeover = true)

            val snap = SpeakerControlClient.fetchSpeakerdState(baseUrl, issuedToken)
            assertNotNull(snap)
            assertEquals("simulated", snap!!.backend)
            assertTrue(snap.mcu.bluetoothAvailable)
            assertTrue(snap.software.airplayAuthEnabled)
            assertTrue(snap.software.airplayPasswordSet)
            assertTrue(snap.software.bluetoothPairable)
            assertTrue(snap.software.bluetoothPinEnabled)
            assertTrue(snap.software.bluetoothPinSet)
            assertTrue(snap.software.castAvailable)
            assertEquals(95, snap.software.volumePhonePtt)
            assertEquals("airplay", snap.software.activeSource)
            assertEquals("Kitchen2026", lastAirplayPw)
            assertEquals("4829", lastBtPin)
            assertEquals(65, hwUpdated.volume)
            assertEquals(50, hwUpdated.leftVolume)
            assertEquals(90, hwUpdated.rightVolume)
            assertEquals("select", lastSourceOp)

            val sseSample = MiniJson.parseObject(
                """{"volume":72,"left_volume":60,"right_volume":100,"muted":false,"source":"bluetooth","bluetooth_service":"ready","bluetooth_connected":true,"bluetooth_peer_name":"Owner S20 FE","bluetooth_peer_addr":"D4:3B:04:9C:2A:65","bluetooth_local_addr":"AA:BB:CC:DD:EE:FF","wifi_rssi_dbm":-58,"wifi_signal_pct":80,"wifi_noise_dbm":-91,"wifi_link_quality":4}"""
            )
            val parsedHw = SpeakerControlClient.parseHardwareAudio(sseSample)
            assertEquals(72, parsedHw.volume)
            assertEquals(60, parsedHw.leftVolume)
            assertEquals(100, parsedHw.rightVolume)
            assertEquals("ready", parsedHw.bluetoothService)
            assertTrue(parsedHw.bluetoothConnected)
            assertEquals("Owner S20 FE", parsedHw.bluetoothPeerName)
            assertEquals("D4:3B:04:9C:2A:65", parsedHw.bluetoothPeerAddr)
            assertEquals("AA:BB:CC:DD:EE:FF", parsedHw.bluetoothLocalAddr)
            assertEquals(-58, parsedHw.wifiRssiDbm)
            assertEquals(80, parsedHw.wifiSignalPct)
            assertEquals(-91, parsedHw.wifiNoiseDbm)
            assertEquals(4, parsedHw.wifiLinkQuality)
            assertEquals("Connected via Bluetooth", formatBluetoothConnectionLabel(true, parsedHw))
            assertEquals(
                "Connected via Bluetooth to Owner S20 FE",
                formatBluetoothConnectionLabel(false, parsedHw)
            )
            assertEquals(
                "Connected via Bluetooth",
                formatBluetoothConnectionLabel(false, parsedHw.copy(bluetoothPeerName = ""))
            )
            assertNull(formatBluetoothConnectionLabel(false, parsedHw.copy(bluetoothConnected = false)))
            assertNull(formatBluetoothConnectionLabel(true, null))

            for (badPw in listOf("123", "bad\"pw", "bad;pw", "bad\\pw")) {
                try {
                    SpeakerControlClient.validateAirPlayPassword(badPw)
                    fail("Expected invalid password rejection for $badPw")
                } catch (_: IllegalArgumentException) {
                }
            }
            for (badPin in listOf("123", "12345678901234567")) {
                try {
                    SpeakerControlClient.validateBluetoothPin(badPin)
                    fail("Expected invalid Bluetooth PIN rejection for $badPin")
                } catch (_: IllegalArgumentException) {
                }
            }
        } finally {
            running.set(false)
            runCatching { server.close() }
            serverThread.join(1000)
        }
    }

    @Test
    fun deduplicatorMergesLitheSpeakerTxtAndShairportSyncRoutes() {
        val dedup = EndpointDeduplicator()
        dedup.upsert(
            RawMdnsEndpoint(
                serviceType = "_lithe-speaker._tcp.",
                serviceName = "Kitchen Native",
                host = "192.0.2.210",
                port = 8443,
                txt = mapOf(
                    "v" to "1",
                    "id" to "lithe-kitchen-01",
                    "fp" to "a".repeat(64),
                    "api" to "1",
                    "schema" to "1.3",
                    "tls" to "1.3",
                    "proto" to "lithe-pair-v1",
                    "backend" to "linux-native"
                )
            )
        )
        val merged = dedup.upsert(
            RawMdnsEndpoint(
                serviceType = "_airplay._tcp.",
                serviceName = "Kitchen Native",
                host = "192.0.2.210",
                port = 5000,
                txt = mapOf(
                    "deviceid" to "AA:11:22:33:44:55",
                    "model" to "ShairportSync",
                    "features" to "0x405F8A00,0x1C340"
                )
            )
        )
        assertEquals(1, dedup.snapshot().size)
        assertTrue(merged.isShairportSync)
        assertEquals(8443, merged.speakerdPort)
        assertEquals("lithe-kitchen-01", merged.speakerdDeviceId)
        assertEquals("linux-native", merged.speakerdBackend)
        assertEquals(5000, merged.airplayPort)
        val routes = merged.preferredRoutes()
        assertTrue(EndpointAttempt(ProtocolRoute.AIRPLAY2, 5000) in routes)
        assertTrue(EndpointAttempt(ProtocolRoute.AIRPLAY2, 7000) in routes)
        assertEquals(ProtocolRoute.AIRPLAY2, routes.first().route)
    }

    @Test
    fun haEntityUniqueIdsCoverAll24EntitiesAndAlacCookieMatchesSpec() {
        val ids = buildHaEntityUniqueIds("AA-BB-CC-DD-EE-FF")
        assertEquals(24, ids.size)
        assertEquals("aa:bb:cc:dd:ee:ff_mcu_bluetooth_available", ids["mcu_bluetooth_available"])
        assertEquals("aa:bb:cc:dd:ee:ff_airplay_password", ids["airplay_password"])
        assertEquals("aa:bb:cc:dd:ee:ff_volume_phone_ptt", ids["volume_phone_ptt"])

        val cookie = AlacEncoder.magicCookie36()
        assertEquals(36, cookie.size)
        assertArrayEquals(byteArrayOf('a'.code.toByte(), 'l'.code.toByte(), 'a'.code.toByte(), 'c'.code.toByte()), cookie.copyOfRange(4, 8))
        val bb = ByteBuffer.wrap(cookie).order(ByteOrder.BIG_ENDIAN)
        assertEquals(36, bb.getInt(0))
        assertEquals(352, bb.getInt(12))
        assertEquals(16, cookie[17].toInt() and 0xFF)
        assertEquals(2, cookie[21].toInt() and 0xFF)
        assertEquals(44100, bb.getInt(32))
    }

    @Test
    fun adminModeSshAndSystemActionsOverLoopback() {
        for (badPw in listOf("12345", "a".repeat(65), "bad\npw")) {
            try {
                SpeakerControlClient.validateAdminPassword(badPw)
                fail("Expected invalid admin password rejection for length=${badPw.length}")
            } catch (_: IllegalArgumentException) {
            }
        }
        assertEquals("SecretPass1", SpeakerControlClient.validateAdminPassword("SecretPass1"))
        val parsed = SpeakerControlClient.parseAdminStatus(
            mapOf("password_set" to true, "ssh_enabled" to false, "ssh_running" to false, "admin_unlocked" to true)
        )
        assertTrue(parsed.passwordSet)
        assertEquals(false, parsed.sshEnabled)
        assertTrue(parsed.adminUnlocked)

        val token = "deadbeef".repeat(8)
        val adminToken = "cafebabe".repeat(8)
        var passwordSet = false
        var sshEnabled = true
        var lastAdminHdr: String? = null
        var rebootConfirmed = false
        var swResetConfirmed = false
        var factoryResetConfirmed = false
        var lockedCalled = false
        var savedManagementPin: String? = null

        val server = ServerSocket(0)
        val running = java.util.concurrent.atomic.AtomicBoolean(true)
        val serverThread = thread {
            while (running.get()) {
                val client = try {
                    server.accept()
                } catch (_: Exception) {
                    break
                }
                try {
                    client.use { sock ->
                        val inp = BufferedInputStream(sock.getInputStream())
                        val headerBuf = StringBuilder()
                        while (true) {
                            val b = inp.read()
                            if (b < 0) break
                            headerBuf.append(b.toChar())
                            if (headerBuf.endsWith("\r\n\r\n")) break
                        }
                        val lines = headerBuf.toString().split("\r\n")
                        val reqParts = lines.firstOrNull()?.split(" ") ?: emptyList()
                        val path = reqParts.getOrNull(1) ?: "/"
                        val headers = lines.drop(1).mapNotNull { line ->
                            val idx = line.indexOf(':')
                            if (idx > 0) line.substring(0, idx).trim().lowercase() to line.substring(idx + 1).trim() else null
                        }.toMap()
                        val contentLen = headers["content-length"]?.toIntOrNull() ?: 0
                        val bodyBytes = ByteArray(contentLen)
                        var off = 0
                        while (off < contentLen) {
                            val r = inp.read(bodyBytes, off, contentLen - off)
                            if (r <= 0) break
                            off += r
                        }
                        val bodyText = String(bodyBytes, StandardCharsets.UTF_8)
                        lastAdminHdr = headers["x-admin-token"]

                        var statusLine = "HTTP/1.1 200 OK"
                        val respJson = when (path) {
                            "/v1/admin/status" -> {
                                val unlocked = !passwordSet || headers["x-admin-token"] == adminToken
                                """{"password_set":$passwordSet,"ssh_enabled":$sshEnabled,"ssh_running":$sshEnabled,"admin_unlocked":$unlocked}"""
                            }
                            "/v1/admin/password" -> {
                                val obj = MiniJson.parseObject(bodyText)
                                assertEquals("SecretPass1", obj["new_password"])
                                if (obj["disable_ssh"] == true) sshEnabled = false
                                passwordSet = true
                                """{"password_set":true,"admin_token":"$adminToken","ssh_enabled":$sshEnabled,"ssh_running":false,"admin_unlocked":true}"""
                            }
                            "/v1/admin/unlock" -> {
                                val obj = MiniJson.parseObject(bodyText)
                                assertEquals("SecretPass1", obj["password"])
                                """{"admin_token":"$adminToken","admin_unlocked":true}"""
                            }
                            "/v1/admin/lock" -> {
                                assertEquals(adminToken, headers["x-admin-token"])
                                lockedCalled = true
                                """{"admin_unlocked":false}"""
                            }
                            "/v1/admin/ssh" -> {
                                assertEquals(adminToken, headers["x-admin-token"])
                                val obj = MiniJson.parseObject(bodyText)
                                sshEnabled = obj["enabled"] == true
                                """{"password_set":$passwordSet,"ssh_enabled":$sshEnabled,"ssh_running":$sshEnabled,"admin_unlocked":true}"""
                            }
                            "/v1/pairing/pin" -> {
                                assertEquals(adminToken, headers["x-admin-token"])
                                savedManagementPin = MiniJson.parseObject(bodyText)["pin"]?.toString()
                                """{"pin_set":true}"""
                            }
                            "/v1/commands" -> {
                                assertEquals(adminToken, headers["x-admin-token"])
                                """{"command":{"id":"1","status":"confirmed"}}"""
                            }
                            "/v1/system/reboot" -> {
                                assertEquals(adminToken, headers["x-admin-token"])
                                rebootConfirmed = MiniJson.parseObject(bodyText)["confirm"] == true
                                statusLine = "HTTP/1.1 202 Accepted"
                                """{"status":"rebooting"}"""
                            }
                            "/v1/system/software-reset" -> {
                                assertEquals(adminToken, headers["x-admin-token"])
                                swResetConfirmed = MiniJson.parseObject(bodyText)["confirm"] == true
                                statusLine = "HTTP/1.1 202 Accepted"
                                """{"status":"resetting_software"}"""
                            }
                            "/v1/system/factory-reset" -> {
                                assertEquals(adminToken, headers["x-admin-token"])
                                factoryResetConfirmed = MiniJson.parseObject(bodyText)["confirm"] == true
                                statusLine = "HTTP/1.1 202 Accepted"
                                """{"status":"factory_resetting"}"""
                            }
                            "/v1/device/name" -> {
                                val nextName = MiniJson.parseObject(bodyText)["device_name"]?.toString()?.trim().orEmpty()
                                """{"status":"updated","device_name":"$nextName","hostname":"living-dining"}"""
                            }
                            else -> "{}"
                        }
                        val bytes = respJson.toByteArray(StandardCharsets.UTF_8)
                        val httpResp = (
                            "$statusLine\r\n" +
                                "Content-Type: application/json\r\n" +
                                "Content-Length: ${bytes.size}\r\n" +
                                "Connection: close\r\n\r\n"
                            ).toByteArray(StandardCharsets.US_ASCII) + bytes
                        val out = sock.getOutputStream()
                        out.write(httpResp)
                        out.flush()
                    }
                } catch (_: Exception) {
                }
            }
        }

        try {
            val baseUrl = "http://127.0.0.1:${server.localPort}"
            val initial = SpeakerControlClient.fetchAdminStatus(baseUrl, token)
            assertEquals(false, initial.passwordSet)
            assertTrue(initial.sshEnabled)

            val (tok, afterPw) = SpeakerControlClient.setAdminPassword(
                baseUrl, token, "", "SecretPass1", disableSsh = true
            )
            assertEquals(adminToken, tok)
            assertTrue(afterPw.passwordSet)
            assertEquals(false, afterPw.sshEnabled)

            val unlockedTok = SpeakerControlClient.unlockAdmin(baseUrl, token, "SecretPass1")
            assertEquals(adminToken, unlockedTok)

            val afterSsh = SpeakerControlClient.setSpeakerSshEnabled(baseUrl, token, true, adminToken = unlockedTok)
            assertTrue(afterSsh.sshEnabled)

            val pinResp = SpeakerControlClient.setManagementPin(baseUrl, token, "87654321", adminToken = unlockedTok)
            assertEquals(true, pinResp["pin_set"])
            assertEquals("87654321", savedManagementPin)
            for (badPin in listOf("1234", "1234567a", "123456789")) {
                try {
                    SpeakerControlClient.validateManagementPin(badPin)
                    fail("Expected invalid management PIN rejection for $badPin")
                } catch (_: IllegalArgumentException) {
                }
            }

            SpeakerControlClient.submitSpeakerdCommand(baseUrl, token, "airplay_auth_enabled", true, adminToken = unlockedTok)
            assertEquals(adminToken, lastAdminHdr)

            val rebootResp = SpeakerControlClient.rebootSpeakerd(baseUrl, token, adminToken = unlockedTok)
            assertEquals("rebooting", rebootResp["status"])
            assertTrue(rebootConfirmed)

            val swResp = SpeakerControlClient.softwareResetSpeakerd(baseUrl, token, adminToken = unlockedTok)
            assertEquals("resetting_software", swResp["status"])
            assertTrue(swResetConfirmed)

            val factoryResp = SpeakerControlClient.factoryResetSpeakerd(baseUrl, token, adminToken = unlockedTok)
            assertEquals("factory_resetting", factoryResp["status"])
            assertTrue(factoryResetConfirmed)

            val renamed = SpeakerControlClient.setSpeakerDeviceName(baseUrl, token, "  Living Dining  ")
            assertEquals("Living Dining", renamed)
            for (badName in listOf("", "   ", "A".repeat(49), "Bad\"Name", "Bad;Name", "Bad`Name")) {
                try {
                    SpeakerControlClient.validateDeviceName(badName)
                    fail("Expected invalid device name rejection for $badName")
                } catch (_: IllegalArgumentException) {
                }
            }

            SpeakerControlClient.lockAdmin(baseUrl, token, adminToken = unlockedTok)
            assertTrue(lockedCalled)
        } finally {
            running.set(false)
            runCatching { server.close() }
            serverThread.join(1000)
        }
    }
}
