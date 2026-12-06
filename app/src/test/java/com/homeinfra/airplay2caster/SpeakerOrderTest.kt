package com.homeinfra.airplay2caster

import com.homeinfra.airplay2caster.data.decodeSpeakerOrder
import com.homeinfra.airplay2caster.data.encodeSpeakerOrder
import com.homeinfra.airplay2caster.data.mergeReorderedSpeakerOrder
import com.homeinfra.airplay2caster.data.sortSpeakersByCustomOrder
import com.homeinfra.airplay2caster.discovery.SpeakerDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeakerOrderTest {
    private fun device(id: String, name: String) = SpeakerDevice(
        id = id,
        mac = null,
        name = name,
        host = "192.0.2.10",
        airplayPort = 7000,
        raopPort = null
    )

    @Test
    fun encodeAndDecodeRoundTripDeduplicatesAndIgnoresMalformedPayloads() {
        val encoded = encodeSpeakerOrder(listOf("kitchen", " living-room ", "kitchen", "", "hallway"))
        assertEquals(listOf("kitchen", "living-room", "hallway"), decodeSpeakerOrder(encoded))

        assertTrue(decodeSpeakerOrder(null).isEmpty())
        assertTrue(decodeSpeakerOrder("").isEmpty())
        assertTrue(decodeSpeakerOrder("not-json").isEmpty())
        assertTrue(decodeSpeakerOrder("""{"id":"kitchen"}""").isEmpty())
        assertEquals(
            listOf("a", "b"),
            decodeSpeakerOrder("""[" a ", "", 42, "b", "a"]""")
        )
    }

    @Test
    fun sortSpeakersByCustomOrderRespectsSavedRankAndAppendsNewAlphabetically() {
        val speakers = listOf(
            device("s1", "Alpha"),
            device("s2", "Bravo"),
            device("s3", "Charlie"),
            device("s4", "Delta")
        )

        val alphaOnly = sortSpeakersByCustomOrder(speakers, emptyList())
        assertEquals(listOf("s1", "s2", "s3", "s4"), alphaOnly.map { it.id })

        val custom = sortSpeakersByCustomOrder(speakers, listOf("s3", "s1"))
        assertEquals(listOf("s3", "s1", "s2", "s4"), custom.map { it.id })
    }

    @Test
    fun mergeReorderedSpeakerOrderPreservesOfflineSpeakers() {
        val merged = mergeReorderedSpeakerOrder(
            visibleOrderedIds = listOf("kitchen", "den", "bedroom"),
            existingSavedOrder = listOf("den", "offline-patio", "kitchen", "bedroom", "offline-garage")
        )
        assertEquals(
            listOf("kitchen", "den", "bedroom", "offline-patio", "offline-garage"),
            merged
        )
    }
}
