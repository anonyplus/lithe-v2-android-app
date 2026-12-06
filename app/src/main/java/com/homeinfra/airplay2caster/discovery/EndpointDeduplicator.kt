package com.homeinfra.airplay2caster.discovery

import java.util.Locale

data class RawMdnsEndpoint(
    val serviceType: String, // "_airplay._tcp.", "_raop._tcp.", or "_lithe-speaker._tcp."
    val serviceName: String,
    val host: String,
    val port: Int,
    val txt: Map<String, String>
)

/**
 * Merges _airplay._tcp., _raop._tcp., and _lithe-speaker._tcp. discoveries into one SpeakerDevice
 * per physical MAC / device ID so speakers never show up as duplicate rows.
 */
class EndpointDeduplicator {
    private data class Service(val type: String, val name: String)
    private val advertisements = linkedMapOf<Service, RawMdnsEndpoint>()
    private val devices = linkedMapOf<String, SpeakerDevice>()

    private fun service(type: String, name: String) =
        Service(type.trimEnd('.').lowercase(Locale.US), name.lowercase(Locale.US))

    // A single room may announce three independently removable DNS-SD services.
    // Preserve its UI identity while any of those services is still present.
    private fun rebuild() {
        val previous = devices.values.toList()
        devices.clear()
        for (raw in advertisements.values) merge(raw)
        val usedIds = hashSetOf<String>()
        devices.replaceAll { _, room ->
            val prior = previous.firstOrNull { old ->
                old.id !in usedIds && (
                    (room.mac != null && room.mac == old.mac) ||
                        (room.speakerdDeviceId != null && room.speakerdDeviceId == old.speakerdDeviceId) ||
                        (room.host == old.host && (room.mac == null || old.mac == null))
                    )
            }
            val resolvedId = if (prior != null && usedIds.add(prior.id)) prior.id else {
                usedIds.add(room.id)
                room.id
            }
            if (resolvedId == room.id) room else room.copy(id = resolvedId)
        }
    }

    @Synchronized
    fun upsert(raw: RawMdnsEndpoint): SpeakerDevice {
        advertisements[service(raw.serviceType, raw.serviceName)] = raw
        rebuild()
        val mac = extractMac(raw)
        val speakerdId = raw.txt.txtValue("id")?.trim()?.takeIf { it.isNotEmpty() }
        return devices.values.firstOrNull {
            (raw.host.isNotBlank() && it.host == raw.host) ||
                (mac != null && it.mac == mac) ||
                (speakerdId != null && it.speakerdDeviceId == speakerdId)
        } ?: devices.values.last()
    }


    private fun merge(raw: RawMdnsEndpoint): SpeakerDevice {
        val isSpeakerd = raw.serviceType.contains("_lithe-speaker")
        val mac = extractMac(raw)
        val cleanName = cleanDisplayName(raw.serviceName)
        val speakerdId = if (isSpeakerd) raw.txt.txtValue("id")?.trim()?.takeIf { it.isNotEmpty() } else null
        val existingKeyByHost = if (raw.host.isNotBlank()) {
            devices.entries.firstOrNull { it.value.host == raw.host }?.key
        } else {
            null
        }
        val existingKeyBySpeakerdId = if (speakerdId != null) {
            devices.entries.firstOrNull { it.value.speakerdDeviceId == speakerdId }?.key
        } else {
            null
        }
        val key = mac ?: existingKeyByHost ?: existingKeyBySpeakerdId ?: speakerdId ?: "${raw.host}:${cleanName.lowercase(Locale.US)}"
        val migrated = when {
            existingKeyByHost != null && existingKeyByHost != key -> devices.remove(existingKeyByHost)
            existingKeyBySpeakerdId != null && existingKeyBySpeakerdId != key -> devices.remove(existingKeyBySpeakerdId)
            else -> null
        }
        val caps = parseCapabilities(raw.txt, raw.modelHint(), cleanName)

        return devices.compute(key) { _, current ->
            val existing = current ?: migrated
            val isAirPlay = raw.serviceType.contains("_airplay")
            val isRaop = raw.serviceType.contains("_raop")
            val validPort = raw.port.takeIf { it > 0 }
            val mergedCaps = existing?.let { mergeCaps(it.capabilities, caps) } ?: caps
            val shairportDetected = mergedCaps.isShairportSync || existing?.isShairportSync == true
            val isAp2Port = !isSpeakerd && (isAirPlay || validPort == 7000 || mergedCaps.isAirPlay2Capable || mergedCaps.isLitheSpeaker || shairportDetected)
            val newSpeakerdPort = if (isSpeakerd && validPort != null) validPort else existing?.speakerdPort
            val newSpeakerdId = speakerdId ?: existing?.speakerdDeviceId
            val newSpeakerdFp = if (isSpeakerd) raw.txt.txtValue("fp") ?: existing?.speakerdFingerprint else existing?.speakerdFingerprint
            val newSpeakerdBackend = if (isSpeakerd) raw.txt.txtValue("backend") ?: existing?.speakerdBackend else existing?.speakerdBackend

            if (existing == null) {
                SpeakerDevice(
                    id = key,
                    mac = mac,
                    name = cleanName,
                    host = raw.host,
                    airplayPort = if (isAp2Port && validPort != null) validPort else null,
                    raopPort = if (isRaop) validPort else null,
                    model = raw.txt.txtValue("model") ?: raw.txt.txtValue("am") ?: "",
                    capabilities = mergedCaps,
                    isShairportSync = shairportDetected,
                    speakerdPort = newSpeakerdPort,
                    speakerdDeviceId = newSpeakerdId,
                    speakerdFingerprint = newSpeakerdFp,
                    speakerdBackend = newSpeakerdBackend
                )
            } else {
                existing.copy(
                    mac = existing.mac ?: mac,
                    name = if ((isAirPlay || existing.name.isBlank()) && cleanName.isNotBlank()) cleanName else existing.name,
                    host = raw.host.ifBlank { existing.host },
                    airplayPort = if (isAirPlay && validPort != null) {
                        validPort
                    } else {
                        existing.airplayPort ?: if (isAp2Port && validPort != null) validPort else null
                    },
                    raopPort = if (isRaop && validPort != null) validPort else existing.raopPort,
                    model = (raw.txt.txtValue("model") ?: raw.txt.txtValue("am") ?: existing.model),
                    capabilities = mergedCaps,
                    isShairportSync = shairportDetected,
                    speakerdPort = newSpeakerdPort,
                    speakerdDeviceId = newSpeakerdId,
                    speakerdFingerprint = newSpeakerdFp,
                    speakerdBackend = newSpeakerdBackend
                )
            }
        }!!
    }

    @Synchronized
    fun removeService(type: String, name: String): List<SpeakerDevice> {
        if (advertisements.remove(service(type, name)) != null) rebuild()
        return snapshot()
    }

    @Synchronized
    fun snapshot(): List<SpeakerDevice> = devices.values.sortedBy { it.name.lowercase(Locale.US) }

    @Synchronized
    fun clear() {
        advertisements.clear()
        devices.clear()
    }

    private fun RawMdnsEndpoint.modelHint(): String = txt.txtValue("model") ?: txt.txtValue("am") ?: ""

    private fun mergeCaps(a: SpeakerCapabilities, b: SpeakerCapabilities): SpeakerCapabilities =
        SpeakerCapabilities(
            supportsBufferedAudio = a.supportsBufferedAudio || b.supportsBufferedAudio,
            supportsPtp = a.supportsPtp || b.supportsPtp,
            supportsUnifiedMediaControl = a.supportsUnifiedMediaControl || b.supportsUnifiedMediaControl,
            supportsCoreUtilsPairing = a.supportsCoreUtilsPairing || b.supportsCoreUtilsPairing,
            requiresPinOrPassword = a.requiresPinOrPassword || b.requiresPinOrPassword,
            isLitheSpeaker = a.isLitheSpeaker || b.isLitheSpeaker,
            isShairportSync = a.isShairportSync || b.isShairportSync
        )

    companion object {
        private fun Map<String, String>.txtValue(key: String): String? =
            entries.firstOrNull { it.key.equals(key, ignoreCase = true) }?.value

        fun normalizeMac(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            val hex = raw.replace(":", "").replace("-", "").trim().uppercase(Locale.US)
            if (!Regex("^[0-9A-F]{12}$").matches(hex)) return null
            return hex.chunked(2).joinToString(":")
        }

        fun extractMac(raw: RawMdnsEndpoint): String? {
            normalizeMac(raw.txt.txtValue("deviceid"))?.let { return it }
            val atIdx = raw.serviceName.indexOf('@')
            if (atIdx > 0) {
                normalizeMac(raw.serviceName.substring(0, atIdx))?.let { return it }
            }
            return null
        }

        fun cleanDisplayName(serviceName: String): String {
            val atIdx = serviceName.indexOf('@')
            return if (atIdx in 1 until serviceName.length - 1) {
                serviceName.substring(atIdx + 1).trim()
            } else {
                serviceName.trim()
            }
        }

        fun parseCapabilities(txt: Map<String, String>, model: String, name: String): SpeakerCapabilities {
            val featuresHex = txt.txtValue("features") ?: txt.txtValue("ft")
            val mask = parseFeatureMask(featuresHex)
            val hasBit = { bit: Int -> (mask and (1L shl bit)) != 0L }
            val pw = txt.txtValue("pw")?.equals("true", ignoreCase = true) == true
            val sf = txt.txtValue("sf")?.removePrefix("0x")?.removePrefix("0X")?.toLongOrNull(16) ?: 0L
            val pinRequired = pw || (sf and 0x8L) != 0L || (sf and 0x80L) != 0L
            val lithe = model.contains("Lithe", ignoreCase = true) ||
                model.contains("WiFiCeilingSpeaker", ignoreCase = true) ||
                name.contains("Lithe", ignoreCase = true) ||
                txt.txtValue("proto")?.contains("lithe-pair", ignoreCase = true) == true
            val shairport = model.contains("ShairportSync", ignoreCase = true) ||
                txt.txtValue("am")?.contains("ShairportSync", ignoreCase = true) == true
            return SpeakerCapabilities(
                supportsBufferedAudio = hasBit(40),
                supportsPtp = hasBit(41),
                supportsUnifiedMediaControl = hasBit(38),
                supportsCoreUtilsPairing = hasBit(48) || shairport,
                requiresPinOrPassword = pinRequired,
                isLitheSpeaker = lithe,
                isShairportSync = shairport
            )
        }

        fun parseFeatureMask(raw: String?): Long {
            if (raw.isNullOrBlank()) return 0L
            val parts = raw.split(",")
            return if (parts.size == 2) {
                val low = parts[0].trim().removePrefix("0x").removePrefix("0X").toLongOrNull(16) ?: 0L
                val high = parts[1].trim().removePrefix("0x").removePrefix("0X").toLongOrNull(16) ?: 0L
                (high shl 32) or (low and 0xFFFFFFFFL)
            } else {
                raw.trim().removePrefix("0x").removePrefix("0X").toLongOrNull(16) ?: 0L
            }
        }
    }
}
