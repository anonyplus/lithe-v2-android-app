package com.homeinfra.airplay2caster.sync

import com.homeinfra.airplay2caster.audio.SharedAudioRingBuffer

/**
 * Anchors all AirPlay 2 speakers to a single monotonic System.nanoTime() clock (never wall clock),
 * converting frame indices and millisecond trims into exact 64-bit NTP timestamps and RTP timestamps.
 */
class MasterClock {
    val startNanoTime: Long = System.nanoTime()
    val rtpEpoch: Long = (startNanoTime ushr 8) and 0xFFFFFFFFL

    fun rtpTimestampForFrame(frameIndex: Long): Long =
        (rtpEpoch + frameIndex * SharedAudioRingBuffer.SAMPLES_PER_FRAME) and 0xFFFFFFFFL

    fun currentNtp64(): Long = nanoToNtp64(System.nanoTime())

    fun targetPlayoutNtp64(delayMs: Int): Long =
        nanoToNtp64(System.nanoTime() + delayMs * 1_000_000L)

    fun ntp64ForNano(monoNano: Long, delayMs: Int): Long =
        nanoToNtp64(monoNano + delayMs * 1_000_000L)

    companion object {
        private const val NTP_EPOCH_OFFSET_SECONDS = 2208988800L

        fun nanoToNtp64(monoNano: Long): Long {
            val seconds = Math.floorDiv(monoNano, 1_000_000_000L) + NTP_EPOCH_OFFSET_SECONDS
            val nanos = Math.floorMod(monoNano, 1_000_000_000L)
            val fraction = ((nanos shl 32) / 1_000_000_000L) and 0xFFFFFFFFL
            return (seconds shl 32) or fraction
        }
    }
}
