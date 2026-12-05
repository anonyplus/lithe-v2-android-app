package com.homeinfra.airplay2caster

import com.homeinfra.airplay2caster.data.SpeakerGroup
import com.homeinfra.airplay2caster.data.decodeSpeakerGroups
import com.homeinfra.airplay2caster.data.encodeSpeakerGroups
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeakerGroupsTest {
    @Test
    fun roundTripPreservesGroupsAndFiltersInvalidEntries() {
        val groups = listOf(
            SpeakerGroup(
                id = "downstairs",
                name = "Downstairs",
                speakerIds = listOf("living-guest", "living-dining", "living-guest")
            ),
            SpeakerGroup(
                id = "upstairs",
                name = "Bedrooms",
                speakerIds = listOf("lithe-c6964", "living-room")
            )
        )
        val encoded = encodeSpeakerGroups(groups)
        val decoded = decodeSpeakerGroups(encoded)
        assertEquals(2, decoded.size)
        assertEquals("Downstairs", decoded[0].name)
        assertEquals(listOf("living-guest", "living-dining"), decoded[0].speakerIds)
        assertEquals("Bedrooms", decoded[1].name)
        assertEquals(listOf("lithe-c6964", "living-room"), decoded[1].speakerIds)
    }

    @Test
    fun ignoresBlankOrMalformedPayload() {
        assertTrue(decodeSpeakerGroups(null).isEmpty())
        assertTrue(decodeSpeakerGroups("").isEmpty())
        assertTrue(decodeSpeakerGroups("not-json").isEmpty())
        val raw = """[{"id":"a","name":"","speakerIds":["x"]},{"id":"b","name":"Valid","speakerIds":[]},{"id":"c","name":"Ok","speakerIds":["s1"]}]"""
        val decoded = decodeSpeakerGroups(raw)
        assertEquals(listOf(SpeakerGroup(id = "c", name = "Ok", speakerIds = listOf("s1"))), decoded)
    }
}
