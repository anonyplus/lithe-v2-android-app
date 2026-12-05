package com.homeinfra.airplay2caster.protocol

import java.math.BigInteger
import java.nio.charset.StandardCharsets

/**
 * Implements AirPlay 2 / HomeKit transient (/pair-setup with PIN "3939") and PIN-protected
 * SRP-6a pairing, deriving the RTSP Control-Write / Control-Read ChaCha20-Poly1305 keys.
 */
class HapPairingSession {
    data class Keys(
        val writeKey: ByteArray,
        val readKey: ByteArray,
        val sharedSecret: ByteArray
    )

    private var clientPrivateA: BigInteger = BigInteger.ZERO
    private var clientPublicA: ByteArray = ByteArray(0)
    private var sharedSecretK: ByteArray = ByteArray(0)

    fun buildM1(transient: Boolean): ByteArray =
        Tlv8.encode(
            buildList {
                add(Tlv8.METHOD to byteArrayOf(0x00))
                add(Tlv8.STATE to byteArrayOf(0x01))
                if (transient) {
                    add(Tlv8.FLAGS to byteArrayOf(0x10)) // kPairingFlag_Transient
                }
            }
        )

    fun processM2AndBuildM3(m2Bytes: ByteArray, pin: String = "3939"): ByteArray {
        val m2 = Tlv8.decode(m2Bytes)
        val err = m2[Tlv8.ERROR]
        if (err != null && err.isNotEmpty()) {
            throw IllegalStateException("AirPlay pair-setup M2 error: ${err[0].toInt() and 0xFF}")
        }
        val salt = m2[Tlv8.SALT] ?: error("Missing SRP salt in M2")
        val serverBBytes = m2[Tlv8.PUBLIC_KEY] ?: error("Missing server public key B in M2")

        val n = HapCrypto.SRP_N
        val g = HapCrypto.SRP_G
        val bBig = BigInteger(1, serverBBytes)
        require(bBig.mod(n) != BigInteger.ZERO) { "Invalid SRP server public key" }

        clientPrivateA = BigInteger(1, HapCrypto.randomBytes(32))
        val aBig = g.modPow(clientPrivateA, n)
        clientPublicA = HapCrypto.padTo384(aBig)

        val k = BigInteger(1, HapCrypto.sha512(HapCrypto.padTo384(n), HapCrypto.padTo384(g)))
        val u = BigInteger(1, HapCrypto.sha512(clientPublicA, HapCrypto.padTo384(bBig)))
        val identity = "Pair-Setup:$pin".toByteArray(StandardCharsets.UTF_8)
        val innerHash = HapCrypto.sha512(identity)
        val x = BigInteger(1, HapCrypto.sha512(salt, innerHash))

        val gx = g.modPow(x, n)
        val base = bBig.subtract(k.multiply(gx)).mod(n)
        val exp = clientPrivateA.add(u.multiply(x))
        val sBig = base.modPow(exp, n)
        sharedSecretK = HapCrypto.sha512(HapCrypto.padTo384(sBig))

        val hn = HapCrypto.sha512(HapCrypto.padTo384(n))
        val hg = HapCrypto.sha512(byteArrayOf(0x05)) // RFC 5054 / HAP: H(g) uses unpadded g (0x05)
        val hXor = ByteArray(hn.size) { i -> (hn[i].toInt() xor hg[i].toInt()).toByte() }
        val hUser = HapCrypto.sha512("Pair-Setup".toByteArray(StandardCharsets.UTF_8))
        val proofM1 = HapCrypto.sha512(
            hXor,
            hUser,
            salt,
            clientPublicA,
            HapCrypto.padTo384(bBig),
            sharedSecretK
        )

        return Tlv8.encode(
            listOf(
                Tlv8.STATE to byteArrayOf(0x03),
                Tlv8.PUBLIC_KEY to clientPublicA,
                Tlv8.PROOF to proofM1
            )
        )
    }

    fun processM4AndDeriveControlKeys(m4Bytes: ByteArray): Keys {
        val m4 = Tlv8.decode(m4Bytes)
        val err = m4[Tlv8.ERROR]
        if (err != null && err.isNotEmpty()) {
            throw IllegalStateException("AirPlay pair-setup M4 rejected (error=${err[0].toInt() and 0xFF})")
        }
        val writeKey = HapCrypto.hkdfSha512(
            sharedSecretK,
            "Control-Salt",
            "Control-Write-Encryption-Key"
        )
        val readKey = HapCrypto.hkdfSha512(
            sharedSecretK,
            "Control-Salt",
            "Control-Read-Encryption-Key"
        )
        return Keys(writeKey = writeKey, readKey = readKey, sharedSecret = sharedSecretK)
    }
}
