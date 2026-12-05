package com.homeinfra.airplay2caster.audio

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicLongArray
import kotlin.math.abs

/**
 * Lock-free multi-consumer circular ring buffer of fixed 352-sample stereo 16-bit frames
 * (1,408 PCM bytes / 1,412 verbatim ALAC bytes), indexed by a strictly monotonic frame counter.
 * Verbatim ALAC packing and smoothed capture timestamping happen once per frame on write so
 * SpeakerWorkers read concurrently with zero lock contention and zero priority inversion.
 */
class SharedAudioRingBuffer(val capacityFrames: Int = 256) {
    companion object {
        const val SAMPLES_PER_FRAME = 352
        const val BYTES_PER_FRAME = SAMPLES_PER_FRAME * 4 // 2ch * 16-bit
        private const val FRAME_NS_NUMERATOR = SAMPLES_PER_FRAME * 1_000_000_000L
        private const val SAMPLE_RATE = 44100L
        private const val SNAP_THRESHOLD_NS = 150_000_000L
    }

    private val pcmSlots = Array(capacityFrames) { ByteArray(BYTES_PER_FRAME) }
    private val alacSlots = Array(capacityFrames) { ByteArray(AlacEncoder.VERBATIM_ALAC_SIZE) }
    private val captureNanos = LongArray(capacityFrames)
    private val slotSeqs = AtomicLongArray(capacityFrames)
    private val writeCounter = AtomicLong(0L)
    private val writeLock = Any()
    private var anchorNano = 0L

    fun latestFrameIndex(): Long = writeCounter.get() - 1L

    fun writeFrame(pcm1408: ByteArray): Long {
        val nowNano = System.nanoTime()
        synchronized(writeLock) {
            val idx = writeCounter.get()
            val slot = (idx % capacityFrames).toInt()
            val offsetNano = frameOffsetNano(idx)
            if (idx == 0L) {
                anchorNano = nowNano - offsetNano
            } else {
                val expected = anchorNano + offsetNano
                val err = nowNano - expected
                if (abs(err) > SNAP_THRESHOLD_NS) {
                    anchorNano += err
                } else {
                    anchorNano += err / 64L
                }
            }
            val smoothedNano = anchorNano + offsetNano

            // Odd sequence marks slot write-in-progress; even commits frame idx for lock-free readers.
            slotSeqs.set(slot, idx * 2L + 1L)
            System.arraycopy(pcm1408, 0, pcmSlots[slot], 0, BYTES_PER_FRAME)
            AlacEncoder.packVerbatimAlac(pcm1408, alacSlots[slot])
            captureNanos[slot] = smoothedNano
            slotSeqs.set(slot, idx * 2L + 2L)
            writeCounter.set(idx + 1L)
            return idx
        }
    }

    fun readFrame(frameIndex: Long, outBuf: ByteArray): Boolean =
        readPrepackedFrame(frameIndex, outPcm = outBuf, outAlac = null, outCaptureNano = null)

    fun readPrepackedFrame(
        frameIndex: Long,
        outPcm: ByteArray? = null,
        outAlac: ByteArray? = null,
        outCaptureNano: LongArray? = null
    ): Boolean {
        if (frameIndex < 0L) return false
        val slot = (frameIndex % capacityFrames).toInt()
        val expectedSeq = frameIndex * 2L + 2L
        for (attempt in 0 until 2) {
            val s1 = slotSeqs.get(slot)
            if (s1 != expectedSeq) return false
            if (outPcm != null) {
                System.arraycopy(pcmSlots[slot], 0, outPcm, 0, BYTES_PER_FRAME)
            }
            if (outAlac != null) {
                System.arraycopy(alacSlots[slot], 0, outAlac, 0, AlacEncoder.VERBATIM_ALAC_SIZE)
            }
            if (outCaptureNano != null && outCaptureNano.isNotEmpty()) {
                outCaptureNano[0] = captureNanos[slot]
            }
            val s2 = slotSeqs.get(slot)
            if (s1 == s2) return true
        }
        return false
    }

    private fun frameOffsetNano(idx: Long): Long =
        (idx / SAMPLE_RATE) * FRAME_NS_NUMERATOR + ((idx % SAMPLE_RATE) * FRAME_NS_NUMERATOR) / SAMPLE_RATE
}
