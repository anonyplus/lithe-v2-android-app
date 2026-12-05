package com.homeinfra.airplay2caster.discovery

import androidx.compose.runtime.Immutable

enum class ProtocolRoute {
    AIRPLAY2,
    RAOP
}

data class EndpointAttempt(
    val route: ProtocolRoute,
    val port: Int
)

enum class ConnectionState {
    DISCONNECTED,
    CONNECTING,
    PLAYING,
    RECONNECTING,
    ERROR
}

@Immutable
data class SpeakerCapabilities(
    val supportsBufferedAudio: Boolean = false,
    val supportsPtp: Boolean = false,
    val supportsUnifiedMediaControl: Boolean = false,
    val supportsCoreUtilsPairing: Boolean = false,
    val requiresPinOrPassword: Boolean = false,
    val isLitheSpeaker: Boolean = false,
    val isShairportSync: Boolean = false
) {
    val isAirPlay2Capable: Boolean
        get() = supportsCoreUtilsPairing && (supportsBufferedAudio || supportsUnifiedMediaControl || supportsPtp)
}

@Immutable
data class SpeakerDevice(
    val id: String,
    val mac: String?,
    val name: String,
    val host: String,
    val airplayPort: Int?,
    val raopPort: Int?,
    val model: String = "",
    val capabilities: SpeakerCapabilities = SpeakerCapabilities(),
    val state: ConnectionState = ConnectionState.DISCONNECTED,
    val statusDetail: String = "",
    val volume: Float = 0.8f,
    val syncTrimMs: Int = 0,
    val aes67Port: Int = 5004,
    val isShairportSync: Boolean = false,
    val speakerdPort: Int? = null,
    val speakerdDeviceId: String? = null,
    val speakerdFingerprint: String? = null,
    val speakerdBackend: String? = null
) {
    val preferredRoute: ProtocolRoute
        get() = if (airplayPort != null || raopPort == 7000 || capabilities.isAirPlay2Capable || capabilities.isLitheSpeaker || isShairportSync) {
            ProtocolRoute.AIRPLAY2
        } else if (raopPort != null) {
            ProtocolRoute.RAOP
        } else {
            ProtocolRoute.AIRPLAY2
        }

    /**
     * Ordered endpoint attempts for connecting to this speaker.
     * Supports both `software-rewrite` Shairport Sync (AP2 on port 7000 or port 5000)
     * and legacy/third-party AirPlay 2 + RAOP devices.
     */
    fun preferredRoutes(): List<EndpointAttempt> {
        val attempts = linkedSetOf<EndpointAttempt>()
        val isAp2 = isShairportSync || capabilities.isShairportSync || capabilities.isAirPlay2Capable || capabilities.isLitheSpeaker || airplayPort != null
        if (isAp2) {
            val primaryAp2Port = airplayPort?.takeIf { it > 0 }
                ?: raopPort?.takeIf { it > 0 }
                ?: 7000
            attempts += EndpointAttempt(ProtocolRoute.AIRPLAY2, primaryAp2Port)
            if (isShairportSync || capabilities.isShairportSync) {
                if (raopPort != null && raopPort > 0 && raopPort != primaryAp2Port) {
                    attempts += EndpointAttempt(ProtocolRoute.AIRPLAY2, raopPort)
                }
                if (primaryAp2Port != 7000) attempts += EndpointAttempt(ProtocolRoute.AIRPLAY2, 7000)
                if (primaryAp2Port != 5000) attempts += EndpointAttempt(ProtocolRoute.AIRPLAY2, 5000)
            }
        }
        if (!capabilities.isLitheSpeaker) {
            val primaryRaopPort = raopPort?.takeIf { it > 0 } ?: 5000
            attempts += EndpointAttempt(ProtocolRoute.RAOP, primaryRaopPort)
            if (airplayPort != null && airplayPort > 0 && airplayPort != primaryRaopPort) {
                attempts += EndpointAttempt(ProtocolRoute.RAOP, airplayPort)
            }
        }
        return attempts.toList()
    }
}
