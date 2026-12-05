package com.homeinfra.airplay2caster.protocol

import java.nio.charset.StandardCharsets

/**
 * Fallback AirPlay 1 (RAOP) RTSP session when a receiver rejects AirPlay 2 HAP pairing
 * or omits Bit 48 (SupportsCoreUtilsPairingAndEncryption).
 */
class RaopSession(
    private val host: String,
    private val port: Int
) {
    private val client = RtspClient(host, port)
    private var serverPort = 6000
    private var controlPort = 6001
    private var timingPort = 6002

    private val commonHeaders = mapOf(
        "Client-Instance" to "1122334455667788",
        "DACP-ID" to "1122334455667788",
        "Active-Remote" to "1234567890"
    )

    data class SetupPorts(val audioPort: Int, val controlPort: Int, val timingPort: Int)

    fun start(localControlPort: Int, localTimingPort: Int, pairPin: String? = "3939"): SetupPorts {
        client.connect(timeoutMs = 3000)
        val sdp = """
            v=0
            o=iTunes 0 0 IN IP4 127.0.0.1
            s=AirPlay2Caster
            c=IN IP4 $host
            t=0 0
            m=audio 0 RTP/AVP 96
            a=rtpmap:96 AppleLossless
            a=fmtp:96 352 0 16 40 10 14 2 255 0 0 44100
        """.trimIndent().replace("\n", "\r\n") + "\r\n"

        val announce = client.sendRequest(
            "ANNOUNCE",
            "rtsp://$host:$port/1",
            commonHeaders + ("Content-Type" to "application/sdp"),
            sdp.toByteArray(StandardCharsets.UTF_8)
        )
        if (announce.statusCode !in 200..299) {
            throw IllegalStateException("ANNOUNCE HTTP ${announce.statusCode}")
        }

        val setup = client.sendRequest(
            "SETUP",
            "rtsp://$host:$port/1",
            commonHeaders + (
                "Transport" to "RTP/AVP/UDP;unicast;mode=record;control_port=$localControlPort;timing_port=$localTimingPort"
                )
        )
        if (setup.statusCode !in 200..299) {
            throw IllegalStateException("SETUP HTTP ${setup.statusCode}")
        }

        val transport = setup.headers["transport"] ?: ""
        serverPort = extractPort(transport, "server_port") ?: 6000
        controlPort = extractPort(transport, "control_port") ?: 6001
        timingPort = extractPort(transport, "timing_port") ?: 6002

        val rec = client.sendRequest("RECORD", "rtsp://$host:$port/1", commonHeaders)
        if (rec.statusCode !in 200..299) {
            throw IllegalStateException("RECORD HTTP ${rec.statusCode}")
        }
        return SetupPorts(serverPort, controlPort, timingPort)
    }

    fun setVolumeDb(db: Float) = client.setVolumeDb(db)

    fun stop() = client.teardown()

    fun close() = client.close()

    private fun extractPort(transport: String, key: String): Int? =
        Regex("$key=(\\d+)").find(transport)?.groupValues?.getOrNull(1)?.toIntOrNull()
}
