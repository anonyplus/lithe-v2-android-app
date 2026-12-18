package com.homeinfra.airplay2caster.intercom

import kotlin.math.pow

/** A short hold preserves quiet consonants; the floor leaves suppression active. */
class VoiceGate {
    private var gain = 1.0
    private var holdMs = 0.0

    fun gainFor(rms: Double, sensitivity: Int, frameMs: Double, damping: Int = 95): Double {
        val scale = 4.0.pow((50.0 - sensitivity.coerceIn(0, 100)) / 50.0)
        val close = 220.0 * scale
        val open = 420.0 * scale
        val floor = (100 - damping.coerceIn(0, 100)) / 100.0
        val target = when {
            rms >= open -> {
                holdMs = 80.0
                1.0
            }
            holdMs > 0 -> {
                holdMs = (holdMs - frameMs).coerceAtLeast(0.0)
                1.0
            }
            rms <= close -> floor
            else -> floor + (1.0 - floor) * ((rms - close) / (open - close))
        }
        val coefficient = if (target > gain) 0.65 else 0.08
        gain += (target - gain) * coefficient
        return gain
    }
}
