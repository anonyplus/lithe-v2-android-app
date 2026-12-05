package com.homeinfra.airplay2caster.protocol

import java.io.ByteArrayOutputStream

object Tlv8 {
    const val METHOD: Int = 0x00
    const val IDENTIFIER: Int = 0x01
    const val SALT: Int = 0x02
    const val PUBLIC_KEY: Int = 0x03
    const val PROOF: Int = 0x04
    const val ENCRYPTED_DATA: Int = 0x05
    const val STATE: Int = 0x06
    const val ERROR: Int = 0x07
    const val SIGNATURE: Int = 0x0A
    const val FLAGS: Int = 0x13

    fun encode(items: List<Pair<Int, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        for ((tag, value) in items) {
            if (value.isEmpty()) {
                out.write(tag and 0xFF)
                out.write(0)
                continue
            }
            var offset = 0
            while (offset < value.size) {
                val chunk = minOf(255, value.size - offset)
                out.write(tag and 0xFF)
                out.write(chunk)
                out.write(value, offset, chunk)
                offset += chunk
            }
        }
        return out.toByteArray()
    }

    fun decode(bytes: ByteArray): Map<Int, ByteArray> {
        val result = linkedMapOf<Int, ByteArrayOutputStream>()
        var i = 0
        while (i + 1 < bytes.size) {
            val tag = bytes[i].toInt() and 0xFF
            val len = bytes[i + 1].toInt() and 0xFF
            i += 2
            val end = minOf(i + len, bytes.size)
            val buf = result.getOrPut(tag) { ByteArrayOutputStream() }
            if (end > i) {
                buf.write(bytes, i, end - i)
            }
            i = end
        }
        return result.mapValues { it.value.toByteArray() }
    }
}
