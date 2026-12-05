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
        frameCaptureNano: Long = System.nanoTime()
    ) {
        val rtpNow = clock.rtpTimestampForFrame(currentFrame)
        val rtpAtPlayout = (rtpNow + ((baseDelayMs + speakerTrimMs) * 44100L / 1000L)) and 0xFFFFFFFFL
        val ntpAtPlayout = clock.ntp64ForNano(frameCaptureNano, baseDelayMs + speakerTrimMs)

        val bb = ByteBuffer.wrap(pkt).order(ByteOrder.BIG_ENDIAN)
        bb.put(0x90.toByte()) // RTP v2 + extension bit
        bb.put(0xD4.toByte()) // PT=84 Sync with marker
        bb.putShort(7)
        bb.putInt(rtpNow.toInt())
        bb.putLong(ntpAtPlayout)
        bb.putInt(rtpAtPlayout.toInt())
        socket.send(DatagramPacket(pkt, pkt.size, targetAddr, controlPort))
    }
}
