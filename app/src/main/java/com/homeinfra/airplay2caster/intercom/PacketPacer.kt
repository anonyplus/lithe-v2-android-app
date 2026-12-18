package com.homeinfra.airplay2caster.intercom

/** Smooth short AudioRecord bursts without trying to replay a missed clock after a stall. */
internal class PacketPacer(samples: Int, sampleRate: Int) {
    private val period = samples * 1_000_000_000L / sampleRate
    private var deadline: Long? = null

    fun next(now: Long): Long {
        val scheduled = deadline ?: now
        val target = if (now - scheduled >= period) now else scheduled
        deadline = target + period
        return target
    }
}
