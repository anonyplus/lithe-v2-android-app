package com.homeinfra.airplay2caster.sync

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Sends periodic PT=84 (0xD4) RTP Sync beacons binding MasterClock's RTP timestamp
 * to the exact target NTP playout time (including per-speaker ms trim).
 */
class RtpSyncBroadcaster(private val clock: MasterClock) {
    private val pkt = ByteArray(20)

    fun sendSyncPacket(
        socket: DatagramSocket,
        targetAddr: InetAddress,
        controlPort: Int,
        currentFrame: Long,
        baseDelayMs: Int,
        speakerTrimMs: Int,
        frameCaptureNano: Long,
        first: Boolean
    ) {
        writeSyncPacket(currentFrame, baseDelayMs, speakerTrimMs, frameCaptureNano, first)
        socket.send(DatagramPacket(pkt, pkt.size, targetAddr, controlPort))
    }

    internal fun writeSyncPacket(
        frame: Long, delayMs: Int, trimMs: Int, captureNano: Long, first: Boolean
    ): ByteArray {
        // Keep the advertised latency identical across rooms. Put room trim on
        // the reference time so receivers with a fixed latency also honour it.
        val rtp = clock.rtpTimestampForFrame(frame)
        val delaySamples = delayMs * 44_100L / 1_000L
        ByteBuffer.wrap(pkt).order(ByteOrder.BIG_ENDIAN).apply {
            put((if (first) 0x90 else 0x80).toByte())
            put(0xD4.toByte())
            putShort(7)
            putInt((rtp - delaySamples).toInt())
            putLong(clock.ntp64ForNano(captureNano, trimMs))
            putInt(rtp.toInt())
        }
        return pkt
    }
}
