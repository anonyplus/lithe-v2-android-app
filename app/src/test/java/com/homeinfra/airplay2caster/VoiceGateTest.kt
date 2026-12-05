package com.homeinfra.airplay2caster

import com.homeinfra.airplay2caster.intercom.VoiceGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceGateTest {
    @Test fun firstSyllableAndQuietConsonantsSurvive() {
        val gate = VoiceGate()
        assertEquals(1.0, gate.gainFor(700.0, 50, 5.0), 0.0001)
        repeat(12) { assertTrue(gate.gainFor(100.0, 50, 5.0) > .99) }
        var quiet = 1.0
        repeat(160) { quiet = gate.gainFor(0.0, 50, 5.0) }
        assertTrue(quiet in .05..0.051)
        repeat(4) { quiet = gate.gainFor(700.0, 50, 5.0) }
        assertTrue(quiet > .98)
    }

    @Test fun sensitivityChangesThresholdWithoutDisablingSuppression() {
        val low = VoiceGate()
        val high = VoiceGate()
        var lowGain = 1.0
        var highGain = 1.0
        repeat(200) {
            lowGain = low.gainFor(200.0, 0, 5.0)
            highGain = high.gainFor(200.0, 100, 5.0)
        }
        assertTrue(lowGain < .06)
        assertTrue(highGain > .99)
        repeat(200) { highGain = high.gainFor(0.0, 100, 5.0) }
        assertTrue(highGain < .06)
    }
}
