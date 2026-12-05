package com.homeinfra.airplay2caster.audio

/**
 * Packs 352-sample stereo 16-bit PCM frames into uncompressed verbatim ALAC frames
 * or big-endian L16 RTP payloads with zero heap allocations on the hot path.
 */
object AlacEncoder {
    // 23 header bits and a 3-bit end tag, rounded up to a byte.
    const val VERBATIM_ALAC_SIZE = 4 + SharedAudioRingBuffer.BYTES_PER_FRAME

    fun packVerbatimAlac(pcmS16Le: ByteArray, out: ByteArray): Int {
        // Stereo pair with the frame length supplied by the ALAC configuration.
        out[0] = 0x20
        out[1] = 0x00
        var carry = 0x02 // Uncompressed flag. Audio starts in the low bit of this byte.
        var outputIndex = 2
        for (sampleOffset in 0 until SharedAudioRingBuffer.BYTES_PER_FRAME step 2) {
            val high = pcmS16Le[sampleOffset + 1].toInt() and 0xff
            val low = pcmS16Le[sampleOffset].toInt() and 0xff
            out[outputIndex++] = (carry or (high ushr 7)).toByte()
            out[outputIndex++] = ((high shl 1) or (low ushr 7)).toByte()
            carry = (low shl 1) and 0xfe
        }
        out[outputIndex++] = (carry or 1).toByte()
        out[outputIndex] = 0xc0.toByte() // Remaining two end-tag bits and zero padding.
        return VERBATIM_ALAC_SIZE
    }

    fun packL16BigEndian(pcmS16Le: ByteArray, out: ByteArray): Int {
        var i = 0
        while (i + 1 < SharedAudioRingBuffer.BYTES_PER_FRAME) {
            out[i] = pcmS16Le[i + 1]
            out[i + 1] = pcmS16Le[i]
            i += 2
        }
        return SharedAudioRingBuffer.BYTES_PER_FRAME
    }

    /**
     * Standard 36-byte ALAC magic cookie (`alac` FullAtom + 24-byte ALACSpecificConfig)
     * for 44.1 kHz, 16-bit stereo, 352 samples per packet (`ct = 2`, `audioFormat = 0x40000`).
     */
    fun magicCookie36(sampleRate: Int = 44100, spf: Int = 352): ByteArray {
        val bb = java.nio.ByteBuffer.allocate(36).order(java.nio.ByteOrder.BIG_ENDIAN)
        bb.putInt(36)
        bb.put('a'.code.toByte())
        bb.put('l'.code.toByte())
        bb.put('a'.code.toByte())
        bb.put('c'.code.toByte())
        bb.putInt(0) // version & flags
        bb.putInt(spf) // frameLength
        bb.put(0) // compatibleVersion
        bb.put(16) // bitDepth
        bb.put(40) // pb
        bb.put(10) // mb
        bb.put(14) // kb
        bb.put(2) // numChannels
        bb.putShort(255) // maxRun
        bb.putInt(0) // maxFrameBytes
        bb.putInt(0) // avgBitRate
        bb.putInt(sampleRate)
        return bb.array()
    }
}
