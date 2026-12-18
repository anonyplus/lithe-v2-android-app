package com.homeinfra.airplay2caster.sync

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Unprivileged ephemeral-port AirPlay NTP timing server (works on 100% non-root Android,
 * avoiding SELinux-blocked privileged PTP ports 319/320).
 */
class NtpTimingServer(private val clock: MasterClock) {
    private val socket = DatagramSocket(0)
    private val running = AtomicBoolean(false)
    private var thread: Thread? = null

    val localPort: Int get() = socket.localPort

    fun start() {
        if (!running.compareAndSet(false, true)) return
        thread = Thread({
            val buf = ByteArray(32)
            val pkt = DatagramPacket(buf, buf.size)
            while (running.get()) {
                try {
                    pkt.length = buf.size
                    socket.receive(pkt)
                    if (pkt.length >= 32 && (buf[1].toInt() and 0x7f) == 82) {
                        val rxTime = clock.currentNtp64()
                        val txTime = clock.currentNtp64()
                        val resp = ByteArray(32)
                        val bb = ByteBuffer.wrap(resp).order(ByteOrder.BIG_ENDIAN)
                        bb.put(0x80.toByte()) // RTP v2
                        bb.put(0xD3.toByte()) // PT=83 (Timing Response with marker)
                        bb.putShort(ByteBuffer.wrap(buf).getShort(2))
                        bb.putInt(0)
                        // Echo T1 (bytes 24..31 from request -> bytes 8..15 in response)
                        System.arraycopy(buf, 24, resp, 8, 8)
                        bb.position(16)
                        bb.putLong(rxTime)
                        bb.putLong(txTime)
                        socket.send(DatagramPacket(resp, resp.size, pkt.address, pkt.port))
                    }
                } catch (_: Exception) {
                    if (!running.get()) break
                }
            }
        }, "AirPlay2NtpTiming").apply { start() }
    }

    fun stop() {
        running.set(false)
        runCatching { socket.close() }
        thread?.join(300)
        thread = null
    }
}
