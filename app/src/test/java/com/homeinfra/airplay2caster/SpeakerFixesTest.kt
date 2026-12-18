package com.homeinfra.airplay2caster

import com.homeinfra.airplay2caster.control.ManagedSetting
import com.homeinfra.airplay2caster.control.confirmedOutput
import com.homeinfra.airplay2caster.intercom.PacketPacer
import com.homeinfra.airplay2caster.intercom.VoiceGate
import com.homeinfra.airplay2caster.sync.MasterClock
import com.homeinfra.airplay2caster.sync.RtpSyncBroadcaster
import com.homeinfra.airplay2caster.ui.PairOutcome
import com.homeinfra.airplay2caster.ui.pairingLabel
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class SpeakerFixesTest {
    @Test fun pairOnlyRetriesFailuresAndCompletes() {
        val ok = PairOutcome("a", "Room", true, "Paired · pending refresh")
        val fail = PairOutcome("b", "Room", false, "Wrong PIN")
        assertEquals("Pair (2)", pairingLabel(false, 2, emptyList()))
        assertEquals("Pairing…", pairingLabel(true, 2, emptyList()))
        assertEquals("Retry (1)", pairingLabel(false, 1, listOf(ok, fail)))
        assertEquals("Done", pairingLabel(false, 0, listOf(ok)))
    }

    @Test fun playbackModeRequiresConsistentReadback() {
        val mono = ManagedSetting(1, 0, true, "mcu")
        assertEquals(0, confirmedOutput(mono, true, 0))
        assertEquals(1, confirmedOutput(mono.copy(reported = 1L), true, 1))
        assertNull(confirmedOutput(mono, true, 1))
        assertNull(confirmedOutput(mono.copy(fresh = false), true, 0))
        assertNull(confirmedOutput(mono.copy(provenance = "simulated"), true, 0))
        assertNull(confirmedOutput(mono, false, 0))
        assertNull(confirmedOutput(null, true, 1))
        assertNull(confirmedOutput(mono.copy(reported = 9), true, null))
    }

    @Test fun roomTrimMovesTimeWithoutChangingRtpOrBufferSize() {
        val clock = MasterClock()
        val sync = RtpSyncBroadcaster(clock)
        val capture = 2_990_000_000L
        // Force the low 32 bits near zero so subtracting latency wraps.
        val frame = ((1L shl 32) - clock.rtpEpoch + 351L) / 352
        for (trim in listOf(-100, 0, 200)) {
            val packet = ByteBuffer.wrap(sync.writeSyncPacket(frame, 350, trim, capture, trim == -100))
            assertEquals(if (trim == -100) 0x90 else 0x80, packet.get().toInt() and 255)
            assertEquals(0xd4, packet.get().toInt() and 255)
            assertEquals(7, packet.short.toInt())
            val playout = packet.int
            assertEquals(MasterClock.nanoToNtp64(capture + trim * 1_000_000L), packet.long)
            val raw = packet.int
            assertEquals(clock.rtpTimestampForFrame(frame).toInt(), raw)
            assertEquals(15435, raw - playout)
        }
    }

    @Test fun intercomPacesBufferedAudioAndRecoversFromStalls() {
        val pace = PacketPacer(352, 44100)
        assertEquals(0L, pace.next(0))
        assertEquals(7_981_859L, pace.next(1_000_000))
        assertEquals(100_000_000L, pace.next(100_000_000))
        assertEquals(107_981_859L, pace.next(100_000_000))
    }

    @Test fun dampingControlsNoiseFloorWithoutChangingSpeechThreshold() {
        for (damping in listOf(0, 50, 95, 100)) {
            val gate = VoiceGate()
            repeat(200) { gate.gainFor(0.0, 50, 8.0, damping) }
            assertEquals(1.0 - damping / 100.0, gate.gainFor(0.0, 50, 8.0, damping), .0001)
            repeat(8) { gate.gainFor(1000.0, 50, 8.0, damping) }
            assertTrue(gate.gainFor(1000.0, 50, 8.0, damping) > .99)
        }
    }
}
