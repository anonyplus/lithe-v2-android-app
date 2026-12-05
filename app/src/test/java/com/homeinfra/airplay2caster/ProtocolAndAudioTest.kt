package com.homeinfra.airplay2caster

import com.homeinfra.airplay2caster.audio.AlacEncoder
import com.homeinfra.airplay2caster.audio.SharedAudioRingBuffer
import com.homeinfra.airplay2caster.protocol.ChaCha20Poly1305Encryptor
import com.homeinfra.airplay2caster.protocol.HapCrypto
import com.homeinfra.airplay2caster.protocol.RtspClient
import com.homeinfra.airplay2caster.protocol.Tlv8
import com.homeinfra.airplay2caster.sync.MasterClock
import java.net.ServerSocket
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolAndAudioTest {

    @Test
    fun tlv8RoundTripsLargeMultiChunkValue() {
        val largePayload = ByteArray(600) { (it and 0xFF).toByte() }
        val encoded = Tlv8.encode(
            listOf(
                Tlv8.STATE to byteArrayOf(0x01),
                Tlv8.PUBLIC_KEY to largePayload
            )
        )
        val decoded = Tlv8.decode(encoded)
        assertArrayEquals(byteArrayOf(0x01), decoded[Tlv8.STATE])
        assertArrayEquals(largePayload, decoded[Tlv8.PUBLIC_KEY])
    }

    @Test
    fun chacha20Poly1305EncryptDecryptRoundTrip() {
        val key = ByteArray(32) { it.toByte() }
        val nonce = ByteArray(12) { (it + 1).toByte() }
        val aad = "aad".toByteArray()
        val plain = "AirPlay2-Control-Frame".toByteArray()

        val cipher = HapCrypto.chacha20Poly1305Encrypt(key, nonce, aad, plain)
        val decrypted = HapCrypto.chacha20Poly1305Decrypt(key, nonce, aad, cipher)
        assertArrayEquals(plain, decrypted)
    }

    @Test
    fun sharedRingBufferAndAlacVerbatimPacking() {
        val ring = SharedAudioRingBuffer(capacityFrames = 8)
        val pcm = ByteArray(SharedAudioRingBuffer.BYTES_PER_FRAME) { (it * 93 + it / 11).toByte() }

        val idx = ring.writeFrame(pcm)
        assertEquals(0L, idx)

        val readOut = ByteArray(SharedAudioRingBuffer.BYTES_PER_FRAME)
        assertTrue(ring.readFrame(0L, readOut))
        assertFalse(ring.readFrame(1L, readOut))
        assertArrayEquals(pcm, readOut)

        val alacOut = ByteArray(AlacEncoder.VERBATIM_ALAC_SIZE)
        val len = AlacEncoder.packVerbatimAlac(readOut, alacOut)
        assertEquals(AlacEncoder.VERBATIM_ALAC_SIZE, len)
        var offset = 0
        fun readBits(count: Int): Int {
            var value = 0
            repeat(count) {
                val bit = (alacOut[offset / 8].toInt() ushr (7 - offset % 8)) and 1
                value = (value shl 1) or bit
                offset++
            }
            return value
        }
        assertEquals(1, readBits(3)) // Stereo pair
        assertEquals(0, readBits(19)) // Instance, reserved bits, and frame flags
        assertEquals(1, readBits(1)) // Verbatim PCM
        for (index in pcm.indices step 2) {
            val sample = ((pcm[index + 1].toInt() and 0xff) shl 8) or (pcm[index].toInt() and 0xff)
            assertEquals(sample, readBits(16))
        }
        assertEquals(7, readBits(3))
        assertEquals(0, readBits(6))
        assertEquals(len * 8, offset)
    }

    @Test
    fun rtspClientConnectsToTargetPortNotPortZero() {
        ServerSocket(0).use { server ->
            val acceptThread = Thread { server.accept().close() }.apply { start() }
            val client = RtspClient("127.0.0.1", server.localPort)
            client.connect(timeoutMs = 1500)
            client.close()
            acceptThread.join(1500)
        }
    }

    @Test
    fun masterClockHandlesNegativeMonotonicNanoTimeWithoutFractionCorruption() {
        val tNegHalf = MasterClock.nanoToNtp64(-500_000_000L)
        val tPosHalf = MasterClock.nanoToNtp64(500_000_000L)
        assertEquals(0x80000000L, tPosHalf and 0xFFFFFFFFL)
        assertEquals(0x80000000L, tNegHalf and 0xFFFFFFFFL)
        val secNeg = tNegHalf ushr 32
        val secPos = tPosHalf ushr 32
        assertEquals(1L, secPos - secNeg)
    }

    @Test
    fun reusableChaCha20EncryptorMatchesBouncyCastleAcrossPackets() {
        val key = ByteArray(32) { (it * 7 + 3).toByte() }
        val encryptor = ChaCha20Poly1305Encryptor(key)
        val plain = ByteArray(AlacEncoder.VERBATIM_ALAC_SIZE) { (it * 13).toByte() }
        val rtpBuf = ByteArray(12 + plain.size + 16 + 8)
        for (counter in 0L until 5L) {
            rtpBuf[4] = counter.toByte()
            rtpBuf[5] = 0x11
            rtpBuf[11] = 0x77
            val written = encryptor.encryptRtpAudio(
                counter = counter,
                rtpHeaderAadBuf = rtpBuf,
                aadOffset = 4,
                aadLen = 8,
                plainAudio = plain,
                plainLen = plain.size,
                outBuf = rtpBuf,
                outOffset = 12
            )
            assertEquals(plain.size + 16 + 8, written)
            val ctWithTag = rtpBuf.copyOfRange(12, 12 + plain.size + 16)
            val decrypted = HapCrypto.chacha20Poly1305Decrypt(
                key,
                HapCrypto.hapNonce(counter),
                rtpBuf.copyOfRange(4, 12),
                ctWithTag
            )
            assertArrayEquals(plain, decrypted)
        }
    }

    @Test
    fun lockFreeRingBufferPrepacksAlacAndTracksMonotonicCaptureTime() {
        val ring = SharedAudioRingBuffer(capacityFrames = 8)
        val pcm = ByteArray(SharedAudioRingBuffer.BYTES_PER_FRAME) { (it * 31).toByte() }
        val expectedAlac = ByteArray(AlacEncoder.VERBATIM_ALAC_SIZE)
        AlacEncoder.packVerbatimAlac(pcm, expectedAlac)

        val alacOut = ByteArray(AlacEncoder.VERBATIM_ALAC_SIZE)
        val nanoOut = LongArray(1)
        val idx0 = ring.writeFrame(pcm)
        val idx1 = ring.writeFrame(pcm)
        assertEquals(0L, idx0)
        assertEquals(1L, idx1)

        assertTrue(ring.readPrepackedFrame(0L, outPcm = null, outAlac = alacOut, outCaptureNano = nanoOut))
        val t0 = nanoOut[0]
        assertArrayEquals(expectedAlac, alacOut)
        assertTrue(ring.readPrepackedFrame(1L, outPcm = null, outAlac = alacOut, outCaptureNano = nanoOut))
        val t1 = nanoOut[0]
        assertArrayEquals(expectedAlac, alacOut)
        assertTrue(t1 > t0)
        assertTrue("Expected smoothed frame delta ~7.98ms, got ${t1 - t0}", (t1 - t0) in 7_500_000L..8_500_000L)
    }
}
