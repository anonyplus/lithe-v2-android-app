package com.homeinfra.airplay2caster.ui

import android.app.Application
import android.os.SystemClock
import androidx.compose.runtime.Immutable
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.homeinfra.airplay2caster.control.AdminStatusSnapshot
import com.homeinfra.airplay2caster.control.HardwareAudioSnapshot
import com.homeinfra.airplay2caster.control.ManagedSnapshot
import com.homeinfra.airplay2caster.control.NetworkStatusSnapshot
import com.homeinfra.airplay2caster.control.SpeakerControlClient
import com.homeinfra.airplay2caster.data.PreferencesStore
import com.homeinfra.airplay2caster.discovery.SpeakerDevice
import com.homeinfra.airplay2caster.intercom.Aes67PttStreamer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

@Immutable
data class ManagementState(
    val snapshot: ManagedSnapshot? = null,
    val networkStatus: NetworkStatusSnapshot? = null,
    val hardwareAudio: HardwareAudioSnapshot? = null,
    val adminStatus: AdminStatusSnapshot? = null,
    val pttStreaming: Boolean = false,
    val pttStatus: String = "Ready - tap to talk",
    val online: Boolean = false,
    val paired: Boolean = false,
    val busy: Boolean = false,
    val notice: String? = null,
    val error: String? = null
)

class ManagedSpeakerViewModel(app: Application) : AndroidViewModel(app) {
    private val prefs = PreferencesStore(app)
    private val sessions = ConcurrentHashMap<String, Long>()
    private val locks = ConcurrentHashMap<String, Mutex>()
    private val _rooms = MutableStateFlow<Map<String, ManagementState>>(emptyMap())
    val rooms = _rooms.asStateFlow()
    val pairedRoomIds: StateFlow<Set<String>> = _rooms
        .map { map -> map.filterValues { it.paired }.keys }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptySet())
    private val _batchPairingBusy = MutableStateFlow(false)
    val batchPairingBusy = _batchPairingBusy.asStateFlow()
    private val _batchPairingStatus = MutableStateFlow<List<PairOutcome>>(emptyList())
    internal val batchPairingStatus = _batchPairingStatus.asStateFlow()
    private val pttStreamer = Aes67PttStreamer(app.applicationContext)
    private var activePttRoomId: String? = null
    val micSensitivity = prefs.micSensitivity
    val micLevel = prefs.micLevel
    val micDamping = prefs.micDamping

    fun setMicLevel(value: Int) { viewModelScope.launch { prefs.saveMicLevel(value) } }
    fun setMicDamping(value: Int) { viewModelScope.launch { prefs.saveMicDamping(value) } }

    fun setMicSensitivity(value: Int) {
        viewModelScope.launch { prefs.saveMicSensitivity(value) }
    }

    init {
        viewModelScope.launch { prefs.micLevel.collect { pttStreamer.micLevel = it } }
        viewModelScope.launch { prefs.micDamping.collect { pttStreamer.micDamping = it } }
        viewModelScope.launch {
            prefs.micSensitivity.collect { pttStreamer.micSensitivity = it }
        }
        viewModelScope.launch {
            pttStreamer.status.collect { st ->
                val target = activePttRoomId ?: return@collect
                update(target) {
                    it.copy(pttStreaming = pttStreamer.isStreaming, pttStatus = st)
                }
            }
        }
    }

    override fun onCleared() {
        pttStreamer.stop()
        super.onCleared()
    }

    private data class Endpoint(val url: String, val identity: String, val fingerprint: String)
    private data class ReadBundle(
        val snapshot: ManagedSnapshot,
        val netStatus: NetworkStatusSnapshot?,
        val hwAudio: HardwareAudioSnapshot?,
        val adminStatus: AdminStatusSnapshot?
    )

    private fun endpoint(device: SpeakerDevice): Endpoint {
        val identity = requireNotNull(device.speakerdDeviceId) { "Waiting for speaker identity" }
        val port = requireNotNull(device.speakerdPort) { "Speaker management is unavailable" }
        val fingerprint = requireNotNull(device.speakerdFingerprint).replace(":", "").lowercase()
        require(fingerprint.matches(Regex("[a-f0-9]{64}"))) { "Invalid speaker fingerprint" }
        val host = if (':' in device.host) "[${device.host}]" else device.host
        return Endpoint("https://$host:$port", identity, fingerprint)
    }

    private fun update(id: String, transform: (ManagementState) -> ManagementState) {
        _rooms.update { current ->
            val prev = current[id] ?: ManagementState()
            val next = transform(prev)
            if (next == prev) current else current + (id to next)
        }
    }

    private suspend fun credential(ep: Endpoint): String? {
        val savedFingerprint = prefs.observeManagementPinning(ep.identity).first() ?: return null
        check(savedFingerprint == ep.fingerprint) { "Speaker identity changed. Verify its certificate before pairing again." }
        return prefs.observeSpeakerdToken(ep.identity).first().takeIf { it.isNotEmpty() }
    }

    private suspend fun adminToken(ep: Endpoint): String? =
        prefs.observeSpeakerdAdminToken(ep.identity).first().takeIf { it.isNotEmpty() }

    private suspend fun read(
        device: SpeakerDevice,
        ep: Endpoint,
        token: String,
        includeNetwork: Boolean = true
    ) {
        val adminTok = adminToken(ep)
        val bundle = withContext(Dispatchers.IO) {
            coroutineScope {
                val snapDef = async { SpeakerControlClient.fetchManagedState(ep.url, token, ep.fingerprint) }
                val netDef = if (includeNetwork) {
                    async {
                        runCatching {
                            SpeakerControlClient.fetchNetworkStatus(ep.url, token, ep.fingerprint)
                        }.getOrNull()
                    }
                } else {
                    null
                }
                val hwDef = async {
                    runCatching {
                        SpeakerControlClient.fetchHardwareAudio(ep.url, token, ep.fingerprint)
                    }.getOrNull()
                }
                val admDef = async {
                    runCatching {
                        SpeakerControlClient.fetchAdminStatus(ep.url, token, ep.fingerprint, adminTok)
                    }.getOrNull()
                }
                ReadBundle(
                    snapshot = snapDef.await(),
                    netStatus = netDef?.await(),
                    hwAudio = hwDef.await(),
                    adminStatus = admDef.await()
                )
            }
        }
        update(device.id) { previous ->
            val last = previous.snapshot
            val usable = last == null || last.bootId != bundle.snapshot.bootId || last.revision <= bundle.snapshot.revision
            previous.copy(
                snapshot = if (usable) bundle.snapshot else last,
                networkStatus = bundle.netStatus ?: previous.networkStatus,
                hardwareAudio = bundle.hwAudio ?: previous.hardwareAudio,
                adminStatus = bundle.adminStatus ?: previous.adminStatus,
                online = true,
                paired = true,
                error = null
            )
        }
    }

    suspend fun refresh(device: SpeakerDevice, includeNetwork: Boolean = true) {
        locks.computeIfAbsent(device.id) { Mutex() }.withLock {
            try {
                val ep = endpoint(device)
                val savedFingerprint = prefs.observeManagementPinning(ep.identity).first()
                if (savedFingerprint != null && savedFingerprint != ep.fingerprint) {
                    update(device.id) {
                        it.copy(
                            online = false,
                            paired = false,
                            snapshot = null,
                            hardwareAudio = null,
                            adminStatus = null,
                            error = "Speaker certificate changed (e.g. after reset). Enter the 8-digit Management PIN below to pair again."
                        )
                    }
                    return@withLock
                }
                val token = credential(ep)
                if (token == null) {
                    update(device.id) { it.copy(online = false, paired = false) }
                } else {
                    read(device, ep, token, includeNetwork = includeNetwork)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                update(device.id) {
                    it.copy(online = false, error = error.message?.take(180) ?: "Speaker unavailable")
                }
            }
        }
    }

    suspend fun observeEvents(device: SpeakerDevice) {
        var backoffMs = 1_000L
        var consecutiveFailures = 0
        while (currentCoroutineContext().isActive) {
            try {
                val ep = endpoint(device)
                val generation = sessions[device.id]
                val token = credential(ep)
                if (token == null) {
                    consecutiveFailures = 0
                    update(device.id) { previous ->
                        if (sessions[device.id] != generation || (!previous.paired && previous.online)) {
                            previous
                        } else {
                            previous.copy(online = true, paired = false, error = null)
                        }
                    }
                    delay(2_000)
                    continue
                }
                val ctx = currentCoroutineContext()
                withContext(Dispatchers.IO) {
                    SpeakerControlClient.streamManagedEvents(
                        baseUrl = ep.url,
                        token = token,
                        fingerprint = ep.fingerprint,
                        isCancelled = { !ctx.isActive || sessions[device.id] != generation },
                        onHardwareAudio = { hw ->
                            backoffMs = 1_000L
                            consecutiveFailures = 0
                            update(device.id) { previous ->
                                if (sessions[device.id] != generation) return@update previous
                                previous.copy(
                                    hardwareAudio = hw,
                                    online = true,
                                    paired = true,
                                    error = null
                                )
                            }
                        }
                    ) { snap ->
                        backoffMs = 1_000L
                        consecutiveFailures = 0
                        update(device.id) { previous ->
                            if (sessions[device.id] != generation) return@update previous
                            val last = previous.snapshot
                            val usable = last == null || last.bootId != snap.bootId || last.revision <= snap.revision
                            previous.copy(
                                snapshot = if (usable) snap else last,
                                online = true,
                                paired = true,
                                error = null
                            )
                        }
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                consecutiveFailures++
            }
            if (currentCoroutineContext().isActive) {
                if (consecutiveFailures >= 2) {
                    update(device.id) { it.copy(online = false, hardwareAudio = null) }
                }
                delay(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(5_000L)
            }
        }
    }

    fun pair(device: SpeakerDevice, pin: String) = action(device, "Pairing with speaker...") { ep ->
        pairInternal(device, ep, pin)
    }

    fun unpair(device: SpeakerDevice, localOnly: Boolean) = action(device, "Unpairing…") { ep ->
        if (!localOnly) {
            val token = checkNotNull(credential(ep)) { "Already unpaired" }
            val grant = checkNotNull(prefs.grantId(ep.identity)?.takeIf { it.isNotBlank() }) {
                "This older pairing has no saved grant ID. Choose Forget on phone to remove it locally."
            }
            withContext(Dispatchers.IO) {
                SpeakerControlClient.revokeManagement(ep.url, token, ep.fingerprint, grant)
            }
        }
        stopPtt(device)
        prefs.forgetManagement(ep.identity)
        sessions.merge(device.id, 1L, Long::plus)
        update(device.id) { ManagementState() }
        if (localOnly) "Forgot this phone’s login. The speaker grant may still be valid."
        else "Unpaired this phone from ${device.name}"

    }

    fun clearBatchPairingStatus() {
        _batchPairingStatus.value = emptyList()
    }

    fun pairMultiple(devices: List<SpeakerDevice>, pin: String) {
        val cleanPin = pin.trim()
        val targets = devices.distinctBy { it.id }
        if (targets.isEmpty() || cleanPin.length != 8 || _batchPairingBusy.value) return
        _batchPairingBusy.value = true
        clearBatchPairingStatus()
        viewModelScope.launch {
            try {
                val results = coroutineScope {
                    targets.map { dev ->
                        async {
                            runCatching {
                                locks.computeIfAbsent(dev.id) { Mutex() }.withLock {
                                    update(dev.id) { it.copy(busy = true, notice = "Pairing...", error = null) }
                                    try {
                                        val ep = endpoint(dev)
                                        val message = pairInternal(dev, ep, cleanPin)
                                        update(dev.id) { it.copy(notice = message, error = null) }
                                        PairOutcome(dev.id, dev.name, true, message)
                                    } finally {
                                        update(dev.id) { it.copy(busy = false) }
                                    }
                                }
                            }.fold(
                                onSuccess = { it },
                                onFailure = { err ->
                                    if (err is CancellationException) throw err
                                    val msg = friendlyPairingError(err, dev.host)
                                    update(dev.id) { it.copy(notice = null, error = msg) }
                                    PairOutcome(dev.id, dev.name, false, msg)
                                }
                            )
                        }
                    }.awaitAll()
                }
                _batchPairingStatus.value = results
            } finally {
                _batchPairingBusy.value = false
            }
        }
    }

    private suspend fun pairInternal(device: SpeakerDevice, ep: Endpoint, pin: String): String {
        if (prefs.observeManagementPinning(ep.identity).first() == ep.fingerprint) {
            credential(ep)?.let { token ->
                if (_rooms.value[device.id]?.paired == true) return refreshAfterPair(device, ep, token)
            }
        }
        val result = withContext(Dispatchers.IO) {
            try {
                SpeakerControlClient.pairWithSpeakerd(
                    ep.url,
                    ep.identity,
                    pin,
                    clientName = "Android",
                    expectedFingerprint = ep.fingerprint
                )
            } catch (e: Throwable) {
                throw IllegalStateException(friendlyPairingError(e, device.host), e)
            }
        }
        check(result.deviceId == ep.identity) { "Speaker identity does not match discovery" }
        prefs.saveManagementCredential(ep.identity, ep.fingerprint, result.token, result.tokenId)
        sessions.merge(device.id, 1L, Long::plus)
        update(device.id) { it.copy(paired = true, online = true, error = null) }
        return refreshAfterPair(device, ep, result.token)
    }

    private suspend fun refreshAfterPair(device: SpeakerDevice, ep: Endpoint, token: String): String {
        return try {
            read(device, ep, token)
            "Paired"
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            "Paired · controls will retry when connected"
        }
    }

    private fun friendlyPairingError(error: Throwable, host: String): String {
        val msg = error.message.orEmpty()
        return when {
            error is java.net.SocketTimeoutException || error.cause is java.net.SocketTimeoutException ->
                "Timed out on $host — check Wi-Fi signal and retry"
            msg.contains("429") || msg.contains("cooldown", ignoreCase = true) ->
                "Too many wrong PIN attempts — wait 60s and retry"
            msg.contains("403") || msg.contains("proof", ignoreCase = true) ->
                "Wrong 8-digit Management PIN"
            msg.isNotBlank() -> msg.take(140)
            else -> "Pairing failed on $host"
        }
    }

    fun set(device: SpeakerDevice, field: String, value: Any) {
        val beforeSnapshot = _rooms.value[device.id]?.snapshot
        update(device.id) { prev ->
            val snap = prev.snapshot ?: return@update prev
            val existing = snap.settings[field]
            if (existing == null) prev else prev.copy(
                snapshot = snap.copy(
                    settings = snap.settings + (field to existing.copy(desired = value))
                )
            )
        }
        action(
            device,
            null,
            onFailureRollback = {
                if (beforeSnapshot != null) {
                    update(device.id) { it.copy(snapshot = beforeSnapshot) }
                }
            }
        ) { ep ->
            val token = checkNotNull(credential(ep)) { "Pair the speaker first" }
            val adminTok = adminToken(ep)
            val result = withContext(Dispatchers.IO) {
                val receipt = SpeakerControlClient.submitSpeakerdCommand(
                    ep.url, token, field, value,
                    adminToken = adminTok,
                    expectedFingerprint = ep.fingerprint
                )
                val command = receipt["command"] as? Map<*, *> ?: error("Missing speaker command receipt")
                val id = command["id"] as? String ?: error("Missing speaker command ID")
                var status = command["status"] as? String
                val deadline = SystemClock.elapsedRealtime() + 2_500
                while (status in setOf("accepted", "running") && SystemClock.elapsedRealtime() < deadline) {
                    delay(100)
                    status = SpeakerControlClient.fetchManagedCommand(ep.url, token, ep.fingerprint, id)["status"] as? String
                }
                status
            }
            read(device, ep, token)
            when (result) {
                "applied", "confirmed" -> null
                "accepted", "running", null -> "Change still unconfirmed"
                else -> "Change result: ${result.replace('_', ' ')}"
            }
        }
    }

    fun configureWifi(device: SpeakerDevice, ssid: String, psk: String, roomName: String) =
        action(device, "Saving Wi-Fi settings...") { ep ->
            val token = checkNotNull(credential(ep)) { "Pair the speaker first" }
            val adminTok = adminToken(ep)
            withContext(Dispatchers.IO) {
                SpeakerControlClient.configureSpeakerWifi(
                    baseUrl = ep.url,
                    token = token,
                    ssid = ssid,
                    psk = psk,
                    deviceName = roomName,
                    adminToken = adminTok,
                    expectedFingerprint = ep.fingerprint
                )
            }
            "Wi-Fi credentials sent; speaker is connecting to $ssid"
        }

    fun resetWifi(device: SpeakerDevice) =
        action(device, "Resetting Wi-Fi to Onboarding SoftAP...") { ep ->
            val token = checkNotNull(credential(ep)) { "Pair the speaker first" }
            val adminTok = adminToken(ep)
            withContext(Dispatchers.IO) {
                SpeakerControlClient.resetSpeakerWifi(
                    baseUrl = ep.url,
                    token = token,
                    adminToken = adminTok,
                    expectedFingerprint = ep.fingerprint
                )
            }
            "Speaker entering Lithe-Setup SoftAP mode"
        }

    fun stepHardwareVolume(device: SpeakerDevice, delta: Int) {
        val audio = _rooms.value[device.id]?.hardwareAudio ?: return
        if (!audio.channelsLinked && audio.outputMode in listOf(null, 1, 4)) return
        val current = audio.volume
        val next = (current + delta).coerceIn(0, 100)
        update(device.id) { prev ->
            prev.copy(
                hardwareAudio = prev.hardwareAudio?.let { cur ->
                    if (cur.channelsLinked) {
                        cur.copy(volume = next, leftVolume = next, rightVolume = next)
                    } else {
                        cur.copy(volume = next)
                    }
                }
            )
        }
        setHardwareVolume(device, next, rollbackAudio = audio)
    }

    fun setHardwareVolume(
        device: SpeakerDevice,
        volume: Int,
        rollbackAudio: HardwareAudioSnapshot? = _rooms.value[device.id]?.hardwareAudio
    ) =
        action(
            device,
            "Setting amplifier volume...",
            onFailureRollback = {
                if (rollbackAudio != null) {
                    update(device.id) { it.copy(hardwareAudio = rollbackAudio) }
                }
            }
        ) { ep ->
            val token = checkNotNull(credential(ep)) { "Pair the speaker first" }
            val updated = withContext(Dispatchers.IO) {
                SpeakerControlClient.setHardwareAudio(
                    baseUrl = ep.url,
                    token = token,
                    volume = volume,
                    muted = if (volume > 0 && _rooms.value[device.id]?.hardwareAudio?.muted == true) false else null,
                    expectedFingerprint = ep.fingerprint
                )
            }
            update(device.id) { it.copy(hardwareAudio = updated) }
            "Amplifier volume set to ${updated.volume}%"
        }

    fun setChannelVolumes(
        device: SpeakerDevice,
        leftVolume: Int? = null,
        rightVolume: Int? = null
    ) {
        val beforeAudio = _rooms.value[device.id]?.hardwareAudio
        update(device.id) { prev ->
            val cur = prev.hardwareAudio ?: return@update prev
            prev.copy(
                hardwareAudio = cur.copy(
                    leftVolume = (leftVolume ?: cur.leftVolume).coerceIn(0, 100),
                    rightVolume = (rightVolume ?: cur.rightVolume).coerceIn(0, 100)
                )
            )
        }
        action(
            device,
            "Setting speaker channel volume...",
            onFailureRollback = {
                if (beforeAudio != null) {
                    update(device.id) { it.copy(hardwareAudio = beforeAudio) }
                }
            }
        ) { ep ->
            val token = checkNotNull(credential(ep)) { "Pair the speaker first" }
            val updated = withContext(Dispatchers.IO) {
                SpeakerControlClient.setHardwareAudio(
                    baseUrl = ep.url,
                    token = token,
                    leftVolume = leftVolume,
                    rightVolume = rightVolume,
                    expectedFingerprint = ep.fingerprint
                )
            }
            update(device.id) { it.copy(hardwareAudio = updated) }
            "Speaker channels: Left ${updated.leftVolume}% | Right ${updated.rightVolume}%"
        }
    }

    fun linkChannelVolumes(device: SpeakerDevice) =
        action(device, "Linking speakers...") { ep ->
            val token = checkNotNull(credential(ep)) { "Pair the speaker first" }
            val updated = withContext(Dispatchers.IO) {
                SpeakerControlClient.setHardwareAudio(ep.url, token, channelsLinked = true,
                    expectedFingerprint = ep.fingerprint)
            }
            update(device.id) { it.copy(hardwareAudio = updated) }
            "Linked at ${updated.volume}%"
        }

    fun setHardwareMute(device: SpeakerDevice, muted: Boolean) =
        action(device, if (muted) "Muting speaker..." else "Unmuting speaker...") { ep ->
            val token = checkNotNull(credential(ep)) { "Pair the speaker first" }
            val updated = withContext(Dispatchers.IO) {
                SpeakerControlClient.setHardwareAudio(
                    baseUrl = ep.url,
                    token = token,
                    muted = muted,
                    expectedFingerprint = ep.fingerprint
                )
            }
            update(device.id) { it.copy(hardwareAudio = updated) }
            if (updated.muted) "Speaker muted" else "Speaker unmuted"
        }

    fun setHardwareSource(device: SpeakerDevice, source: String) =
        action(device, "Switching input source...") { ep ->
            val token = checkNotNull(credential(ep)) { "Pair the speaker first" }
            val updated = withContext(Dispatchers.IO) {
                SpeakerControlClient.setHardwareAudio(
                    baseUrl = ep.url,
                    token = token,
                    source = source,
                    expectedFingerprint = ep.fingerprint
                )
            }
            update(device.id) { it.copy(hardwareAudio = updated) }
            "Input switched to ${updated.source}"
        }

    fun setInput(device: SpeakerDevice, input: String, enabled: Boolean) =
        action(device, "Updating $input input...") { ep ->
            val token = checkNotNull(credential(ep)) { "Pair the speaker first" }
            val updatedHw = withContext(Dispatchers.IO) {
                when (input) {
                    "airplay" -> {
                        SpeakerControlClient.submitSpeakerdCommand(
                            ep.url, token, "airplay_available", enabled,
                            expectedFingerprint = ep.fingerprint
                        )
                        null
                    }
                    "cast" -> {
                        SpeakerControlClient.submitSpeakerdCommand(
                            ep.url, token, "cast_available", enabled,
                            expectedFingerprint = ep.fingerprint
                        )
                        null
                    }
                    "bluetooth" -> {
                        if (enabled) {
                            val hw = SpeakerControlClient.fetchHardwareAudio(ep.url, token, ep.fingerprint)
                            check(hw.bluetoothRadioReady != false) { "Bluetooth radio unavailable on this speaker" }
                            // Submit Bluetooth first so a rejected request cannot switch off AUX.
                            SpeakerControlClient.submitSpeakerdCommand(
                                ep.url, token, "bluetooth_available", true,
                                expectedFingerprint = ep.fingerprint
                            )
                            if (hw.bluetoothService != null) {
                                val deadline = SystemClock.elapsedRealtime() + 12_000
                                while (true) {
                                    val status = SpeakerControlClient.fetchHardwareAudio(ep.url, token, ep.fingerprint)
                                    when (status.bluetoothService) {
                                        "ready" -> break
                                        "failed" -> error("Bluetooth audio service failed to start")
                                        "unavailable" -> error("Bluetooth radio unavailable on this speaker")
                                    }
                                    check(SystemClock.elapsedRealtime() < deadline) { "Bluetooth audio service did not become ready" }
                                    delay(250)
                                }
                            }
                            SpeakerControlClient.submitSpeakerdCommand(
                                ep.url, token, "aux_available", false,
                                expectedFingerprint = ep.fingerprint
                            )
                            SpeakerControlClient.setHardwareAudio(
                                baseUrl = ep.url, token = token, source = "bluetooth",
                                expectedFingerprint = ep.fingerprint
                            )
                        } else {
                            SpeakerControlClient.submitSpeakerdCommand(
                                ep.url, token, "bluetooth_available", false,
                                expectedFingerprint = ep.fingerprint
                            )
                            SpeakerControlClient.setHardwareAudio(
                                baseUrl = ep.url, token = token, source = "wifi",
                                expectedFingerprint = ep.fingerprint
                            )
                        }
                    }
                    "aux" -> {
                        if (enabled) {
                            // The daemon suspends wireless receivers centrally and
                            // retains their preferences for when AUX is disabled.
                            SpeakerControlClient.submitSpeakerdCommand(
                                ep.url, token, "aux_available", true,
                                expectedFingerprint = ep.fingerprint
                            )
                            SpeakerControlClient.setHardwareAudio(
                                baseUrl = ep.url, token = token, source = "aux",
                                expectedFingerprint = ep.fingerprint
                            )
                        } else {
                            SpeakerControlClient.submitSpeakerdCommand(
                                ep.url, token, "aux_available", false,
                                expectedFingerprint = ep.fingerprint
                            )
                            SpeakerControlClient.setHardwareAudio(
                                baseUrl = ep.url, token = token, source = "wifi",
                                expectedFingerprint = ep.fingerprint
                            )
                        }
                    }
                    else -> null
                }
            }
            if (updatedHw != null) {
                update(device.id) { it.copy(hardwareAudio = updatedHw) }
            }
            read(device, ep, token)
            when (input) {
                "airplay" -> if (enabled) "AirPlay enabled" else "AirPlay disabled"
                "bluetooth" -> if (enabled) "Bluetooth input selected" else "Bluetooth input off"
                "aux" -> if (enabled) "AUX enabled; AirPlay and Bluetooth suspended" else "AUX input off"
                else -> "Input updated"
            }
        }

    fun setAirPlayPassword(device: SpeakerDevice, password: String) =
        action(device, "Saving AirPlay password...") { ep ->
            val token = checkNotNull(credential(ep)) { "Pair the speaker first" }
            val adminTok = adminToken(ep)
            withContext(Dispatchers.IO) {
                SpeakerControlClient.setSpeakerdAirPlayPassword(
                    baseUrl = ep.url,
                    token = token,
                    password = password,
                    adminToken = adminTok,
                    expectedFingerprint = ep.fingerprint
                )
            }
            read(device, ep, token)
            "AirPlay password saved"
        }

    fun setBluetoothPin(device: SpeakerDevice, pin: String) =
        action(device, "Saving Bluetooth PIN...") { ep ->
            val token = checkNotNull(credential(ep)) { "Pair the speaker first" }
            val adminTok = adminToken(ep)
            withContext(Dispatchers.IO) {
                SpeakerControlClient.setSpeakerdBluetoothPin(
                    baseUrl = ep.url,
                    token = token,
                    pin = pin,
                    adminToken = adminTok,
                    expectedFingerprint = ep.fingerprint
                )
            }
            read(device, ep, token)
            "Bluetooth PIN saved"
        }

    fun setAdminPassword(
        device: SpeakerDevice,
        currentPassword: String,
        newPassword: String,
        disableSsh: Boolean? = null
    ) = action(device, "Saving Admin password...") { ep ->
        val token = checkNotNull(credential(ep)) { "Pair the speaker first" }
        val (adminTok, status) = withContext(Dispatchers.IO) {
            SpeakerControlClient.setAdminPassword(
                baseUrl = ep.url,
                token = token,
                currentPassword = currentPassword,
                newPassword = newPassword,
                disableSsh = disableSsh,
                expectedFingerprint = ep.fingerprint
            )
        }
        if (adminTok.isNotBlank()) {
            prefs.saveSpeakerdAdminToken(ep.identity, adminTok)
        }
        update(device.id) { it.copy(adminStatus = status) }
        read(device, ep, token)
        "Admin password saved; Admin Mode unlocked"
    }

    fun unlockAdmin(device: SpeakerDevice, password: String) =
        action(device, "Unlocking Admin Mode...") { ep ->
            val token = checkNotNull(credential(ep)) { "Pair the speaker first" }
            val adminTok = withContext(Dispatchers.IO) {
                SpeakerControlClient.unlockAdmin(
                    baseUrl = ep.url,
                    token = token,
                    password = password,
                    expectedFingerprint = ep.fingerprint
                )
            }
            prefs.saveSpeakerdAdminToken(ep.identity, adminTok)
            read(device, ep, token)
            "Admin Mode unlocked"
        }

    fun lockAdmin(device: SpeakerDevice) =
        action(device, "Locking Admin Mode...") { ep ->
            val token = checkNotNull(credential(ep)) { "Pair the speaker first" }
            val adminTok = adminToken(ep)
            withContext(Dispatchers.IO) {
                if (!adminTok.isNullOrBlank()) {
                    SpeakerControlClient.lockAdmin(
                        baseUrl = ep.url,
                        token = token,
                        adminToken = adminTok,
                        expectedFingerprint = ep.fingerprint
                    )
                }
            }
            prefs.clearSpeakerdAdminToken(ep.identity)
            read(device, ep, token)
            "Admin Mode locked"
        }

    fun clearPriorityLock(device: SpeakerDevice) =
        action(device, "Clearing playback priority lock...") { ep ->
            val token = checkNotNull(credential(ep)) { "Pair the speaker first" }
            val adminTok = adminToken(ep)
            val updated = withContext(Dispatchers.IO) {
                SpeakerControlClient.clearPlaybackPriority(
                    baseUrl = ep.url,
                    token = token,
                    adminToken = adminTok,
                    expectedFingerprint = ep.fingerprint
                )
            }
            update(device.id) { it.copy(hardwareAudio = updated) }
            "Priority lock cleared"
        }

    fun setSshEnabled(device: SpeakerDevice, enabled: Boolean) =
        action(device, if (enabled) "Enabling SSH..." else "Disabling SSH...") { ep ->
            val token = checkNotNull(credential(ep)) { "Pair the speaker first" }
            val adminTok = adminToken(ep)
            val status = withContext(Dispatchers.IO) {
                SpeakerControlClient.setSpeakerSshEnabled(
                    baseUrl = ep.url,
                    token = token,
                    enabled = enabled,
                    adminToken = adminTok,
                    expectedFingerprint = ep.fingerprint
                )
            }
            update(device.id) { it.copy(adminStatus = status) }
            if (status.sshEnabled) "SSH enabled" else "SSH disabled"
        }

    fun setManagementPin(device: SpeakerDevice, pin: String) =
        action(device, "Updating Management PIN...") { ep ->
            val token = checkNotNull(credential(ep)) { "Pair the speaker first" }
            val adminTok = adminToken(ep)
            withContext(Dispatchers.IO) {
                SpeakerControlClient.setManagementPin(
                    baseUrl = ep.url,
                    token = token,
                    pin = pin,
                    adminToken = adminTok,
                    expectedFingerprint = ep.fingerprint
                )
            }
            "Management PIN updated (applies to new client pairings)"
        }

    fun setDeviceName(device: SpeakerDevice, name: String) =
        action(device, "Renaming speaker...") { ep ->
            val token = checkNotNull(credential(ep)) { "Pair the speaker first" }
            val (updated, net) = withContext(Dispatchers.IO) {
                val renamed = SpeakerControlClient.setSpeakerDeviceName(
                    baseUrl = ep.url,
                    token = token,
                    deviceName = name,
                    expectedFingerprint = ep.fingerprint
                )
                val status = runCatching {
                    SpeakerControlClient.fetchNetworkStatus(ep.url, token, ep.fingerprint)
                }.getOrNull()
                renamed to status
            }
            update(device.id) { prev ->
                prev.copy(
                    networkStatus = net?.copy(deviceName = updated)
                        ?: prev.networkStatus?.copy(deviceName = updated)
                        ?: NetworkStatusSnapshot(
                            mode = "station",
                            wlanIp = device.host,
                            apIp = "",
                            ssid = "",
                            mac = device.mac.orEmpty(),
                            wpaConfigured = true,
                            deviceName = updated
                        )
                )
            }
            "Speaker renamed to \"$updated\" (AirPlay, Bluetooth, Cast & Wi-Fi)"
        }

    fun rebootSpeaker(device: SpeakerDevice) =
        action(device, "Rebooting speaker...") { ep ->
            val token = checkNotNull(credential(ep)) { "Pair the speaker first" }
            val adminTok = adminToken(ep)
            withContext(Dispatchers.IO) {
                SpeakerControlClient.rebootSpeakerd(
                    baseUrl = ep.url,
                    token = token,
                    adminToken = adminTok,
                    expectedFingerprint = ep.fingerprint
                )
            }
            "Reboot command sent; speaker will reconnect shortly"
        }

    fun softwareResetSpeaker(device: SpeakerDevice) =
        action(device, "Resetting audio & restarting speaker software...") { ep ->
            val token = checkNotNull(credential(ep)) { "Pair the speaker first" }
            val adminTok = adminToken(ep)
            withContext(Dispatchers.IO) {
                SpeakerControlClient.softwareResetSpeakerd(
                    baseUrl = ep.url,
                    token = token,
                    adminToken = adminTok,
                    expectedFingerprint = ep.fingerprint
                )
            }
            "Software reset requested; EQ/BT reset to defaults and speakerd restarting"
        }

    fun factoryResetSpeaker(device: SpeakerDevice) =
        action(device, "Factory resetting speaker...") { ep ->
            val token = checkNotNull(credential(ep)) { "Pair the speaker first" }
            val adminTok = adminToken(ep)
            withContext(Dispatchers.IO) {
                SpeakerControlClient.factoryResetSpeakerd(
                    baseUrl = ep.url,
                    token = token,
                    adminToken = adminTok,
                    expectedFingerprint = ep.fingerprint
                )
            }
            prefs.clearManagementPinning(ep.identity)
            prefs.saveSpeakerdToken(ep.identity, "")
            prefs.clearSpeakerdAdminToken(ep.identity)
            update(device.id) { it.copy(paired = false, online = false, adminStatus = null) }
            "Factory reset triggered; speaker erasing configuration and entering Lithe-Setup AP"
        }

    fun togglePtt(device: SpeakerDevice) {
        if (pttStreamer.isStreaming) {
            if (activePttRoomId == device.id) stopPtt(device)
            return
        }
        val room = _rooms.value[device.id] ?: return
        if (!room.online || !room.paired) return
        val adminUnlocked = room.adminStatus?.adminUnlocked == true
        if (room.hardwareAudio?.isHighPriority == true && !adminUnlocked) {
            update(device.id) {
                it.copy(error = "Push-to-Talk is locked during high-priority playback (unlock Admin Mode to override)")
            }
            return
        }
        val started = pttStreamer.start(listOf(device.host to device.aes67Port))
        if (started) activePttRoomId = device.id
        update(device.id) {
            it.copy(
                pttStreaming = started && pttStreamer.isStreaming,
                pttStatus = pttStreamer.status.value
            )
        }
    }

    fun stopPtt(device: SpeakerDevice) {
        if (activePttRoomId != device.id) return
        pttStreamer.stop()
        update(device.id) {
            it.copy(
                pttStreaming = false,
                pttStatus = pttStreamer.status.value
            )
        }
    }

    private fun action(
        device: SpeakerDevice,
        pending: String?,
        onFailureRollback: (() -> Unit)? = null,
        operation: suspend (Endpoint) -> String?
    ) {
        update(device.id) { it.copy(busy = true, notice = pending ?: it.notice, error = null) }
        viewModelScope.launch {
            try {
                locks.computeIfAbsent(device.id) { Mutex() }.withLock {
                    val message = operation(endpoint(device))
                    update(device.id) { it.copy(notice = message) }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                onFailureRollback?.invoke()
                val msg = error.message.orEmpty()
                val isAdmin403 = msg.contains("HTTP 403") && msg.contains("admin", ignoreCase = true)
                if (isAdmin403) {
                    device.speakerdDeviceId?.let { prefs.clearSpeakerdAdminToken(it) }
                }
                update(device.id) {
                    it.copy(
                        adminStatus = if (isAdmin403) it.adminStatus?.copy(adminUnlocked = false) else it.adminStatus,
                        notice = null,
                        error = if (isAdmin403) {
                            "Admin Mode required — unlock Admin Mode in Speaker Settings first."
                        } else {
                            msg.take(180).ifEmpty { "Speaker request failed" }
                        }
                    )
                }
            } finally {
                update(device.id) { it.copy(busy = false) }
            }
        }
    }
}
