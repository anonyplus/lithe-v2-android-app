package com.homeinfra.airplay2caster.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EndpointDeduplicatorTest {

    @Test
    fun pushToTalkLeavesManagementAvailableWhileAirplayIsWithdrawn() {
        val registry = EndpointDeduplicator()
        val host = "192.168.0.55"
        val air = RawMdnsEndpoint("_airplay._tcp.", "Room", host, 7000, mapOf("deviceid" to "CC90932C653C"))
        val raop = RawMdnsEndpoint("_raop._tcp.", "CC90932C653C@Room", host, 5000, emptyMap())
        val management = RawMdnsEndpoint("_lithe-speaker._tcp.", "Room", host, 8443, mapOf("id" to "room", "fp" to "pin"))
        for (first in listOf(air, management)) {
            registry.clear()
            val roomId = registry.upsert(first).id
            listOf(air, raop, management).forEach { registry.upsert(it) }
            registry.removeService(air.serviceType, air.serviceName)
            val room = registry.removeService(raop.serviceType, raop.serviceName).single()
            assertEquals(roomId, room.id)
            assertEquals(8443, room.speakerdPort)
            assertEquals("pin", room.speakerdFingerprint)
            assertEquals(null, room.airplayPort)
            assertEquals(roomId, registry.upsert(air).id)
            registry.removeService(management.serviceType, management.serviceName)
            assertEquals(null, registry.snapshot().single().speakerdPort)
        }
    }

    @Test
    fun mergesAirplayAndRaopByMacWithoutDuplicates() {
        val dedup = EndpointDeduplicator()

        dedup.upsert(
            RawMdnsEndpoint(
                serviceType = "_airplay._tcp.",
                serviceName = "Kitchen Ceiling",
                host = "192.168.1.50",
                port = 7000,
                txt = mapOf(
                    "deviceid" to "AA:BB:CC:DD:EE:FF",
                    "features" to "0x445F8A00,0x1C340",
                    "model" to "LitheAudio-IO1"
                )
            )
        )

        val merged = dedup.upsert(
            RawMdnsEndpoint(
                serviceType = "_raop._tcp.",
                serviceName = "AABBCCDDEEFF@Kitchen Ceiling",
                host = "192.168.1.50",
                port = 5000,
                txt = mapOf(
                    "am" to "LitheAudio-IO1",
                    "cn" to "0,1"
                )
            )
        )

        assertEquals(1, dedup.snapshot().size)
        assertEquals("AA:BB:CC:DD:EE:FF", merged.mac)
        assertEquals("Kitchen Ceiling", merged.name)
        assertEquals(7000, merged.airplayPort)
        assertEquals(5000, merged.raopPort)
        assertTrue(merged.capabilities.isLitheSpeaker)
        assertTrue(merged.capabilities.isAirPlay2Capable)
        assertEquals(ProtocolRoute.AIRPLAY2, merged.preferredRoute)
    }

    @Test
    fun selectsRaopWhenAirplay2CapabilitiesAbsent() {
        val dedup = EndpointDeduplicator()
        val dev = dedup.upsert(
            RawMdnsEndpoint(
                serviceType = "_raop._tcp.",
                serviceName = "112233445566@Living Room",
                host = "192.168.1.60",
                port = 5000,
                txt = mapOf("am" to "AirportExpress")
            )
        )

        assertEquals("Living Room", dev.name)
        assertFalse(dev.capabilities.isAirPlay2Capable)
        assertEquals(ProtocolRoute.RAOP, dev.preferredRoute)
    }

    @Test
    fun raopOnlyPort7000StillRoutesToAirPlay2() {
        val dedup = EndpointDeduplicator()
        val dev = dedup.upsert(
            RawMdnsEndpoint(
                serviceType = "_raop._tcp.",
                serviceName = "CC90932C691C@Guest Living Speaker",
                host = "192.168.0.222",
                port = 7000,
                txt = mapOf(
                    "am" to "WiFiCeilingSpeakerV2",
                    "cn" to "0,1",
                    "et" to "0,4"
                )
            )
        )

        assertEquals(7000, dev.airplayPort)
        assertEquals(7000, dev.raopPort)
        assertTrue(dev.capabilities.isLitheSpeaker)
        assertEquals(ProtocolRoute.AIRPLAY2, dev.preferredRoute)
    }

    @Test
    fun upsertHandlesDifferentHostMatchedBySpeakerdIdWithoutThrowing() {
        val dedup = EndpointDeduplicator()
        dedup.upsert(
            RawMdnsEndpoint(
                serviceType = "_lithe-speaker._tcp.",
                serviceName = "Hallway",
                host = "192.168.0.101",
                port = 8443,
                txt = mapOf("id" to "hallway-1", "fp" to "abc123")
            )
        )
        val updated = dedup.upsert(
            RawMdnsEndpoint(
                serviceType = "_lithe-speaker._tcp.",
                serviceName = "Hallway Updated",
                host = "192.168.0.102",
                port = 8443,
                txt = mapOf("id" to "hallway-1", "fp" to "abc123")
            )
        )
        assertEquals("hallway-1", updated.speakerdDeviceId)
    }
}
