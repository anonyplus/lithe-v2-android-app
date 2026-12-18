package com.homeinfra.airplay2caster.control

import androidx.compose.runtime.Immutable
import java.util.Locale

enum class McuFieldKind {
    BOOL,
    EQ,
    PRESET,
    OUTPUT
}

@Immutable
data class McuFieldSpec(
    val name: String,
    val cmd: Int,
    val getter: Int,
    val setter: Int,
    val kind: McuFieldKind,
    val minVal: Int = 0,
    val maxVal: Int = 1
)

object SpeakerControlConstants {
    const val LUCI_PORT = 7777
    const val DEFAULT_MCU_PORT = 50007
    val FORBIDDEN_MCU_PORTS = setOf(7000, 7777, 8008, 8009, 38400)

    val PRESET_OPTIONS = linkedMapOf(
        0 to "Normal",
        1 to "Acoustic",
        2 to "Jazz",
        3 to "Pop",
        4 to "Hip Hop"
    )

    val OUTPUT_OPTIONS = linkedMapOf(
        0 to "Mono",
        1 to "Stereo",
        2 to "Left",
        3 to "Right"
    )

    val SOURCE_MAP = mapOf(
        0 to "Stream",
        1 to "Bluetooth",
        2 to "AUX",
        3 to "Optical"
    )

    val PLAY_STATE_MAP = mapOf(
        0 to "Idle",
        1 to "Playing",
        2 to "Paused",
        3 to "Buffering",
        6 to "Stopped"
    )

    val COORDINATOR_SOURCES = listOf(
        "airplay",
        "bluetooth",
        "aux",
        "cast",
        "spotify",
        "ptt",
        "automation",
        "aes67_mic"
    )

    val MCU_FIELDS = listOf(
        McuFieldSpec("treble", 0x09, 1, 2, McuFieldKind.EQ, -6, 6),
        McuFieldSpec("mid", 0x09, 3, 4, McuFieldKind.EQ, -6, 6),
        McuFieldSpec("bass", 0x09, 5, 6, McuFieldKind.EQ, -6, 6),
        McuFieldSpec("preset_index", 0x0A, 1, 2, McuFieldKind.PRESET, 0, 4),
        McuFieldSpec("loudness", 0x0B, 1, 2, McuFieldKind.BOOL, 0, 1),
        McuFieldSpec("night_mode", 0x0C, 1, 2, McuFieldKind.BOOL, 0, 1),
        McuFieldSpec("balance", 0x0E, 1, 2, McuFieldKind.EQ, -6, 6),
        McuFieldSpec("output", 0x0F, 1, 2, McuFieldKind.OUTPUT, 0, 3),
        McuFieldSpec("bluetooth_available", 0x20, 1, 2, McuFieldKind.BOOL, 0, 1),
        McuFieldSpec("aux_available", 0x21, 1, 2, McuFieldKind.BOOL, 0, 1)
    )

    val MCU_FIELD_BY_NAME: Map<String, McuFieldSpec> = MCU_FIELDS.associateBy { it.name }
    val TONE_LOCKED_FIELDS = setOf("bass", "mid", "treble")

    val SOFTWARE_BOOL_FIELDS = setOf(
        "airplay_available",
        "airplay_auth_enabled",
        "bluetooth_pairable",
        "bluetooth_pin_enabled",
        "cast_available",
        "spotify_available",
        "aux_exclusive"
    )

    val SOFTWARE_VOLUME_FIELDS = setOf(
        "volume_automation",
        "volume_aes67_mic",
        "volume_phone_ptt"
    )
}

@Immutable
data class McuSettingsState(
    val bluetoothAvailable: Boolean = false,
    val auxAvailable: Boolean = true,
    val loudness: Boolean = false,
    val nightMode: Boolean = false,
    val presetIndex: Int = 0,
    val bass: Int = 0,
    val mid: Int = 0,
    val treble: Int = 0,
    val balance: Int = 0,
    val outputMode: Int = 1
) {
    val presetName: String
        get() = SpeakerControlConstants.PRESET_OPTIONS[presetIndex] ?: "Normal"

    val outputName: String
        get() = SpeakerControlConstants.OUTPUT_OPTIONS[outputMode] ?: "Unconfirmed"

    val isToneLockedByPreset: Boolean
        get() = presetIndex != 0
}

@Immutable
data class SoftwareSettingsState(
    val airplayAvailable: Boolean = true,
    val airplayAuthEnabled: Boolean = false,
    val airplayPasswordSet: Boolean = false,
    val bluetoothPairable: Boolean = false,
    val bluetoothPinEnabled: Boolean = false,
    val bluetoothPinSet: Boolean = false,
    val castAvailable: Boolean = false,
    val spotifyAvailable: Boolean = false,
    val auxExclusive: Boolean = false,
    val volumeAutomation: Int = 80,
    val volumeAes67Mic: Int = 85,
    val volumePhonePtt: Int = 90,
    val activeSource: String = "idle",
    val activeSessionId: String = "",
    val leaseGeneration: Long = 0L,
    val lastReason: String = ""
)

@Immutable
data class SpeakerFullState(
    val ip: String,
    val mac: String,
    val name: String,
    val firmwareBase: String = "",
    val volume: Int = 80,
    val sourceId: Int = 0,
    val sourceName: String = "Stream",
    val playStateId: Int = 0,
    val playStateName: String = "Idle",
    val luciAvailable: Boolean = false,
    val mcuAvailable: Boolean = false,
    val mcuPort: Int = SpeakerControlConstants.DEFAULT_MCU_PORT,
    val mcuStatus: String = "unavailable",
    val mcuError: String? = null,
    val mcu: McuSettingsState = McuSettingsState(),
    val softwareAvailable: Boolean = false,
    val speakerdUrl: String = "",
    val speakerdPaired: Boolean = false,
    val backend: String = "legacy-luci",
    val hardwareConnected: Boolean = false,
    val bootId: String = "",
    val revision: Long = 0L,
    val software: SoftwareSettingsState = SoftwareSettingsState(),
    val restartStatus: String = "never_requested",
    val restartDetail: String = "No speaker restart has been requested.",
    val haEntityIds: Map<String, String> = buildHaEntityUniqueIds(mac)
)

@Immutable
data class LitheSpeakerTxt(
    val version: String = "",
    val deviceId: String = "",
    val fingerprint: String = "",
    val apiVersion: String = "",
    val schemaVersion: String = "",
    val tls: String = "",
    val proto: String = "",
    val backend: String = ""
)

@Immutable
data class SpeakerdPairingResult(
    val tokenId: String,
    val token: String,
    val deviceId: String,
    val fingerprint: String
)

@Immutable
data class SpeakerdSnapshot(
    val apiVersion: String,
    val schemaVersion: String,
    val bootId: String,
    val revision: Long,
    val backend: String,
    val hardwareConnected: Boolean,
    val airplayPasswordSet: Boolean,
    val mcu: McuSettingsState,
    val software: SoftwareSettingsState
)

@Immutable
data class ManagedSetting(
    val desired: Any?,
    val reported: Any?,
    val fresh: Boolean,
    val provenance: String
)

// The same fresh readback used by HA, cross-checked against the amplifier when available.
internal fun confirmedOutput(setting: ManagedSetting?, connected: Boolean, amplifier: Int?): Int? {
    if (setting == null || !setting.fresh || setting.provenance.contains("simulat")) return null
    if (!connected && !setting.provenance.startsWith("daemon_")) return null
    val mode = (setting.reported as? Number)?.toInt() ?: return null
    if (mode !in SpeakerControlConstants.OUTPUT_OPTIONS || (amplifier != null && mode != amplifier)) return null
    return mode
}

@Immutable
data class ManagedSnapshot(
    val bootId: String,
    val revision: Long,
    val hardwareConnected: Boolean,
    val source: String?,
    val settings: Map<String, ManagedSetting>
)

@Immutable
data class NetworkStatusSnapshot(
    val mode: String,
    val wlanIp: String,
    val apIp: String,
    val ssid: String,
    val mac: String,
    val wpaConfigured: Boolean,
    val deviceName: String,
    val wifiRssiDbm: Int? = null,
    val wifiSignalPct: Int? = null,
    val wifiNoiseDbm: Int? = null,
    val wifiLinkQuality: Int? = null
)

@Immutable
data class HardwareAudioSnapshot(
    val volume: Int = 85,
    val channelsLinked: Boolean = true,
    val outputMode: Int? = null,
    val auxEnabled: Boolean = false,
    val leftVolume: Int = 100,
    val rightVolume: Int = 100,
    val muted: Boolean = false,
    val source: String = "wifi",
    val bluetoothRadioReady: Boolean? = null,
    val bluetoothService: String? = null,
    val bluetoothConnected: Boolean = false,
    val bluetoothPeerName: String = "",
    val bluetoothPeerAddr: String = "",
    val bluetoothLocalAddr: String = "",
    val wifiRssiDbm: Int? = null,
    val wifiSignalPct: Int? = null,
    val wifiNoiseDbm: Int? = null,
    val wifiLinkQuality: Int? = null,
    val airplayActive: Boolean = false,
    val airplayClientName: String = "",
    val airplayTitle: String = "",
    val airplayArtist: String = "",
    val priorityLevel: String = "",
    val priorityOwner: String = "",
    val priorityLabel: String = "",
    val priorityExpiresAt: String = ""
) {
    val isHighPriority: Boolean
        get() = priorityLevel.equals("high", ignoreCase = true)
}

@Immutable
data class AdminStatusSnapshot(
    val passwordSet: Boolean = false,
    val sshEnabled: Boolean = true,
    val sshRunning: Boolean = false,
    val adminUnlocked: Boolean = false
)

/**
 * Normalizes a MAC address (or falls back to host identifier) and returns all
 * 17 core `lithe_v2` entity unique IDs plus 7 `speakerd` software entity unique IDs.
 */
fun buildHaEntityUniqueIds(macOrId: String): Map<String, String> {
    val cleanHex = macOrId.replace(":", "").replace("-", "").trim().lowercase(Locale.US)
    val anchor = if (Regex("^[0-9a-f]{12}$").matches(cleanHex)) {
        cleanHex.chunked(2).joinToString(":")
    } else {
        macOrId.trim().lowercase(Locale.US).ifBlank { "unknown" }
    }
    return linkedMapOf(
        // 17 Core lithe_v2 Entities
        "mcu_bass" to "${anchor}_mcu_bass",
        "mcu_mid" to "${anchor}_mcu_mid",
        "mcu_treble" to "${anchor}_mcu_treble",
        "mcu_balance" to "${anchor}_mcu_balance",
        "mcu_preset_index" to "${anchor}_mcu_preset_index",
        "mcu_output" to "${anchor}_mcu_output",
        "mcu_bluetooth_available" to "${anchor}_mcu_bluetooth_available",
        "mcu_loudness" to "${anchor}_mcu_loudness",
        "mcu_night_mode" to "${anchor}_mcu_night_mode",
        "mcu_aux_available" to "${anchor}_mcu_aux_available",
        "source_id" to "${anchor}_source_id",
        "play_state_id" to "${anchor}_play_state_id",
        "firmware_base" to "${anchor}_firmware_base",
        "mcu_status" to "${anchor}_mcu_status",
        "refresh" to "${anchor}_refresh",
        "restart" to "${anchor}_restart",
        "speaker_name" to "${anchor}_speaker_name",
        // 7 Software speakerd / lithe_native_ha Entities
        "airplay_auth_enabled" to "${anchor}_airplay_auth_enabled",
        "airplay_password" to "${anchor}_airplay_password",
        "bluetooth_pairable" to "${anchor}_bluetooth_pairable",
        "cast_available" to "${anchor}_cast_available",
        "volume_automation" to "${anchor}_volume_automation",
        "volume_aes67_mic" to "${anchor}_volume_aes67_mic",
        "volume_phone_ptt" to "${anchor}_volume_phone_ptt"
    )
}
