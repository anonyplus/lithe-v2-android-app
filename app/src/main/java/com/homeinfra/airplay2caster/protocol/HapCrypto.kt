package com.homeinfra.airplay2caster.protocol

import org.bouncycastle.crypto.digests.SHA512Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.KeyParameter
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

object HapCrypto {
    private val rng = SecureRandom()

    // RFC 5054 3072-bit safe prime group (used by HomeKit / AirPlay 2 SRP-6a)
    val SRP_N = BigInteger(
        "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E08" +
            "8A67CC74020BBEA63B139B22514A08798E3404DDEF9519B3CD3A431B" +
            "302B0A6DF25F14374FE1356D6D51C245E485B576625E7EC6F44C42E9" +
            "A637ED6B0BFF5CB6F406B7EDEE386BFB5A899FA5AE9F24117C4B1FE6" +
            "49286651ECE45B3DC2007CB8A163BF0598DA48361C55D39A69163FA8" +
            "FD24CF5F83655D23DCA3AD961C62F356208552BB9ED529077096966D" +
            "670C354E4ABC9804F1746C08CA18217C32905E462E36CE3BE39E772C" +
            "180E86039B2783A2EC07A28FB5C55DF06F4C52C9DE2BCBF695581718" +
            "3995497CEA956AE515D2261898FA051015728E5A8AAAC42DAD33170D" +
            "04507A33A85521ABDF1CBA64ECFB850458DBEF0A8AEA71575D060C7D" +
            "B3970F85A6E1E4C7ABF5AE8CDB0933D71E8C94E04A25619DCEE3D226" +
            "1AD2EE6BF12FFA06D98A0864D87602733EC86A64521F2B18177B200C" +
            "BBE117577A615D6C770988C0BAD946E208E24FA074E5AB3143DB5BFC" +
            "E0FD108E4B82D120A93AD2CAFFFFFFFFFFFFFFFF",
        16
    )
    val SRP_G: BigInteger = BigInteger.valueOf(5)

    fun hkdfSha512(ikm: ByteArray, salt: String, info: String, length: Int = 32): ByteArray {
        val gen = HKDFBytesGenerator(SHA512Digest())
        gen.init(
            HKDFParameters(
                ikm,
                salt.toByteArray(StandardCharsets.UTF_8),
                info.toByteArray(StandardCharsets.UTF_8)
            )
        )
        val out = ByteArray(length)
        gen.generateBytes(out, 0, length)
        return out
    }

    fun chacha20Poly1305Encrypt(
        key: ByteArray,
        nonce12: ByteArray,
        aad: ByteArray,
        plaintext: ByteArray
    ): ByteArray {
        val cipher = ChaCha20Poly1305()
        cipher.init(true, AEADParameters(KeyParameter(key), 128, nonce12, aad))
        val out = ByteArray(cipher.getOutputSize(plaintext.size))
        val len = cipher.processBytes(plaintext, 0, plaintext.size, out, 0)
        cipher.doFinal(out, len)
        return out
    }

    fun chacha20Poly1305Decrypt(
        key: ByteArray,
        nonce12: ByteArray,
        aad: ByteArray,
        ciphertextWithTag: ByteArray
    ): ByteArray {
        val cipher = ChaCha20Poly1305()
        cipher.init(false, AEADParameters(KeyParameter(key), 128, nonce12, aad))
        val out = ByteArray(cipher.getOutputSize(ciphertextWithTag.size))
        val len = cipher.processBytes(ciphertextWithTag, 0, ciphertextWithTag.size, out, 0)
        cipher.doFinal(out, len)
        return out
    }

    fun hapNonce(counter: Long): ByteArray {
        val nonce = ByteArray(12)
        ByteBuffer.wrap(nonce, 4, 8).order(ByteOrder.LITTLE_ENDIAN).putLong(counter)
        return nonce
    }

    fun padTo384(value: BigInteger): ByteArray {
        val raw = value.toByteArray()
        val out = ByteArray(384)
        if (raw.size >= 384) {
            System.arraycopy(raw, raw.size - 384, out, 0, 384)
        } else {
            System.arraycopy(raw, 0, out, 384 - raw.size, raw.size)
        }
        return out
    }

    fun sha512(vararg chunks: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-512")
        for (c in chunks) md.update(c)
        return md.digest()
    }

    fun randomBytes(len: Int): ByteArray = ByteArray(len).also { rng.nextBytes(it) }
}

class ControlCipher(
    private val writeKey: ByteArray,
    private val readKey: ByteArray
) {
    private var txCounter: Long = 0
    private var rxCounter: Long = 0

    fun encryptFrame(plaintext: ByteArray): ByteArray {
        val aad = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(plaintext.size.toShort()).array()
        val encrypted = HapCrypto.chacha20Poly1305Encrypt(
            writeKey,
            HapCrypto.hapNonce(txCounter++),
            aad,
            plaintext
        )
        return ByteArray(2 + encrypted.size).apply {
            System.arraycopy(aad, 0, this, 0, 2)
            System.arraycopy(encrypted, 0, this, 2, encrypted.size)
        }
    }

    fun decryptFrame(aadLenBytes: ByteArray, ciphertextWithTag: ByteArray): ByteArray =
        HapCrypto.chacha20Poly1305Decrypt(
            readKey,
            HapCrypto.hapNonce(rxCounter++),
            aadLenBytes,
            ciphertextWithTag
        )
}

/**
 * Reusable single-threaded ChaCha20-Poly1305 packet encryptor for the real-time audio TX path.
 * Uses Android's native JCE/Conscrypt ChaCha20-Poly1305 provider when available (falling back
 * to a single reused BouncyCastle instance on older JVMs) and writes directly into caller buffers.
 */
class ChaCha20Poly1305Encryptor(key32: ByteArray) {
    private val keyCopy = key32.copyOf()
    private val nonce12 = ByteArray(12)
    private val nonceBb = ByteBuffer.wrap(nonce12, 4, 8).order(ByteOrder.LITTLE_ENDIAN)
    private val aadScratch = ByteArray(8)
    private val jceKeySpec = SecretKeySpec(keyCopy, "ChaCha20")
    private val jceCipher: Cipher? = runCatching {
        val c = Cipher.getInstance("ChaCha20-Poly1305")
        val testNonce = ByteArray(12).apply { this[0] = -1 }
        c.init(Cipher.ENCRYPT_MODE, jceKeySpec, IvParameterSpec(testNonce))
        c.updateAAD(aadScratch, 0, 8)
        val probe = c.doFinal(aadScratch, 0, 8)
        if (probe.size == 24) c else null
    }.getOrNull()
    private val bcCipher = if (jceCipher == null) ChaCha20Poly1305() else null
    private val bcKey = if (jceCipher == null) KeyParameter(keyCopy) else null

    fun encryptRtpAudio(
        counter: Long,
        rtpHeaderAadBuf: ByteArray,
        aadOffset: Int,
        aadLen: Int,
        plainAudio: ByteArray,
        plainLen: Int,
        outBuf: ByteArray,
        outOffset: Int
    ): Int {
        nonceBb.putLong(4, counter)
        val written = if (jceCipher != null) {
            jceCipher.init(Cipher.ENCRYPT_MODE, jceKeySpec, IvParameterSpec(nonce12))
            jceCipher.updateAAD(rtpHeaderAadBuf, aadOffset, aadLen)
            jceCipher.doFinal(plainAudio, 0, plainLen, outBuf, outOffset)
        } else {
            val bc = bcCipher!!
            System.arraycopy(rtpHeaderAadBuf, aadOffset, aadScratch, 0, aadLen)
            val aadParam = if (aadLen == aadScratch.size) aadScratch else rtpHeaderAadBuf.copyOfRange(aadOffset, aadOffset + aadLen)
            bc.init(true, AEADParameters(bcKey!!, 128, nonce12, aadParam))
            val len = bc.processBytes(plainAudio, 0, plainLen, outBuf, outOffset)
            len + bc.doFinal(outBuf, outOffset + len)
        }
        System.arraycopy(nonce12, 4, outBuf, outOffset + written, 8)
        return written + 8
    }
}
