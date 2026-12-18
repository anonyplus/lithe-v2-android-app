package com.homeinfra.airplay2caster.ui

import android.app.Application
import android.content.Intent
import android.widget.Toast
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.homeinfra.airplay2caster.control.SpeakerControlClient
import com.homeinfra.airplay2caster.control.SpeakerControlConstants
import com.homeinfra.airplay2caster.control.SpeakerFullState
import com.homeinfra.airplay2caster.control.buildHaEntityUniqueIds
import com.homeinfra.airplay2caster.data.PreferencesStore
import com.homeinfra.airplay2caster.data.SpeakerGroup
import com.homeinfra.airplay2caster.data.mergeReorderedSpeakerOrder
import com.homeinfra.airplay2caster.discovery.ConnectionState
import com.homeinfra.airplay2caster.discovery.SpeakerDevice
import com.homeinfra.airplay2caster.discovery.SpeakerDiscoveryHolder
import com.homeinfra.airplay2caster.engine.CastOrchestrator
import com.homeinfra.airplay2caster.engine.CastService
import com.homeinfra.airplay2caster.engine.QuickNotificationHelper
import com.homeinfra.airplay2caster.intercom.Aes67PttStreamer
import com.homeinfra.airplay2caster.protocol.RtspClient
import com.homeinfra.airplay2caster.sync.MasterClock
import com.homeinfra.airplay2caster.sync.NtpTimingServer
import com.homeinfra.airplay2caster.update.AppUpdateInfo
import com.homeinfra.airplay2caster.update.AppUpdater
import com.homeinfra.airplay2caster.update.InstallLaunchResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.UUID

class CastViewModel(application: Application) : AndroidViewModel(application) {

    private val discoveryManager = SpeakerDiscoveryHolder.get(application)
    private val prefs = PreferencesStore(application)
    private val pttStreamer = Aes67PttStreamer(application.applicationContext)
    private val castAdmission = Mutex()

    private val _pendingConnectDevices = MutableStateFlow<List<SpeakerDevice>>(emptyList())
    private val _pinPromptDevice = MutableStateFlow<SpeakerDevice?>(null)
    val pinPromptDevice: StateFlow<SpeakerDevice?> = _pinPromptDevice.asStateFlow()

    val speakerGroups: StateFlow<List<SpeakerGroup>> = prefs.observeSpeakerGroups()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val autoCheckUpdates = prefs.autoCheckUpdates
    fun setAutoCheckUpdates(enabled: Boolean) {
        viewModelScope.launch { prefs.saveAutoCheckUpdates(enabled) }
    }

    val quickNotificationEnabled: StateFlow<Boolean> = prefs.observeQuickNotificationEnabled()
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    val speakerLayoutColumns: StateFlow<Int> = prefs.observeSpeakerLayoutColumns()
        .stateIn(viewModelScope, SharingStarted.Eagerly, 0)

    private val _speakerOrderOverride = MutableStateFlow<List<String>?>(null)

    val speakerOrder: StateFlow<List<String>> = combine(
        prefs.observeSpeakerOrder(),
        _speakerOrderOverride
    ) { saved, override ->
        override ?: saved
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val currentVersionName: String = AppUpdater.currentVersionName(application)

    private val _updateInfo = MutableStateFlow<AppUpdateInfo?>(null)
    val updateInfo: StateFlow<AppUpdateInfo?> = _updateInfo.asStateFlow()

    private val _updateBusy = MutableStateFlow(false)
    val updateBusy: StateFlow<Boolean> = _updateBusy.asStateFlow()

    private val _updateProgress = MutableStateFlow<Int?>(null)
    val updateProgress: StateFlow<Int?> = _updateProgress.asStateFlow()

    private val _updateMessage = MutableStateFlow<String?>(null)
    val updateMessage: StateFlow<String?> = _updateMessage.asStateFlow()

    private val _localVolumes = MutableStateFlow<Map<String, Float>>(emptyMap())
    private val _localTrims = MutableStateFlow<Map<String, Int>>(emptyMap())
    private val pendingSaves = mutableMapOf<String, Job>()

    // null = All managed speakers selected; non-null emptySet = None selected
    private val _pttTargets = MutableStateFlow<Set<String>?>(null)
    val pttTargets: StateFlow<Set<String>?> = _pttTargets.asStateFlow()

    private val _isPttActive = MutableStateFlow(false)
    val isPttActive: StateFlow<Boolean> = _isPttActive.asStateFlow()

    private val _portProbeResults = MutableStateFlow<Map<String, String>>(emptyMap())
    val portProbeResults: StateFlow<Map<String, String>> = _portProbeResults.asStateFlow()

    private val _speakerStates = MutableStateFlow<Map<String, SpeakerFullState>>(emptyMap())
    val speakerStates: StateFlow<Map<String, SpeakerFullState>> = _speakerStates.asStateFlow()

    private val _controlBusy = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val controlBusy: StateFlow<Map<String, Boolean>> = _controlBusy.asStateFlow()

    private val _controlMessages = MutableStateFlow<Map<String, String>>(emptyMap())
    val controlMessages: StateFlow<Map<String, String>> = _controlMessages.asStateFlow()

    val pttStatus: StateFlow<String> = pttStreamer.status

    val haWebhookUrl: StateFlow<String> = prefs.observeHaWebhookUrl()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "")

    val hasActiveProjection: StateFlow<Boolean> = CastService.hasActiveProjection

    val speakers: StateFlow<List<SpeakerDevice>> = combine(
        discoveryManager.speakers,
        CastOrchestrator.states,
        CastOrchestrator.volumes,
        _localVolumes,
        _localTrims
    ) { discovered, states, activeVols, vols, trims ->
        discovered.map { dev ->
            val st = states[dev.id]
            dev.copy(
                state = st?.first ?: ConnectionState.DISCONNECTED,
                statusDetail = st?.second ?: "",
                volume = activeVols[dev.id] ?: vols[dev.id] ?: dev.volume,
                syncTrimMs = trims[dev.id] ?: dev.syncTrimMs
            )
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    init {
        viewModelScope.launch {
            quickNotificationEnabled.collect { enabled ->
                QuickNotificationHelper.sync(getApplication(), enabled)
            }
        }
        viewModelScope.launch { prefs.micLevel.collect { pttStreamer.micLevel = it } }
        viewModelScope.launch { prefs.micDamping.collect { pttStreamer.micDamping = it } }
        viewModelScope.launch { prefs.micSensitivity.collect { pttStreamer.micSensitivity = it } }
        viewModelScope.launch {
            pttStreamer.status.collect {
                val streaming = pttStreamer.isStreaming
                if (_isPttActive.value && !streaming) {
                    _isPttActive.value = false
                    notifyHaWebhook(active = false, rooms = emptyList())
                }
            }
        }
        discoveryManager.startScanning()
        viewModelScope.launch { if (autoCheckUpdates.first()) checkForAppUpdate(manual = false) }
        viewModelScope.launch(Dispatchers.IO) {
            discoveryManager.speakers.collect { list ->
                val missingIds = list.mapNotNull { dev ->
                    dev.id.takeIf { it !in _localVolumes.value }
                }
                if (missingIds.isNotEmpty()) {
                    val (savedVols, savedTrims) = prefs.readSavedVolumesAndTrims(missingIds)
                    _localVolumes.update { savedVols + it }
                    _localTrims.update { savedTrims + it }
                }
            }
        }
    }

    fun setQuickNotificationEnabled(enabled: Boolean): Boolean {
        viewModelScope.launch {
            prefs.saveQuickNotificationEnabled(enabled)
        }
        return QuickNotificationHelper.sync(getApplication(), enabled)
    }

    fun setSpeakerLayoutColumns(columns: Int) {
        viewModelScope.launch {
            prefs.saveSpeakerLayoutColumns(columns)
        }
    }

    fun saveSpeakerOrder(visibleOrderedIds: List<String>) {
        val merged = mergeReorderedSpeakerOrder(visibleOrderedIds, speakerOrder.value)
        _speakerOrderOverride.value = merged
        viewModelScope.launch {
            prefs.saveSpeakerOrder(merged)
            if (_speakerOrderOverride.value == merged) {
                _speakerOrderOverride.value = null
            }
        }
    }

    fun resetSpeakerOrder() {
        _speakerOrderOverride.value = emptyList()
        viewModelScope.launch {
            prefs.clearSpeakerOrder()
            if (_speakerOrderOverride.value == emptyList<String>()) {
                _speakerOrderOverride.value = null
            }
        }
    }

    fun startScanning() = discoveryManager.startScanning()

    fun rescanSpeakers() {
        discoveryManager.stopScanning(clearSnapshot = true)
        discoveryManager.startScanning()
    }

    fun stepActiveVolumes(delta: Float): Boolean = CastOrchestrator.adjustPlayingVolumes(delta)

    fun toggleSpeaker(device: SpeakerDevice, requestProjection: () -> Unit) {
        val sameHostIds = speakers.value.filter { it.host == device.host }.map { it.id }
        if (device.state == ConnectionState.ERROR) {
            CastOrchestrator.disconnectSpeaker(device.id)
            sameHostIds.forEach { CastOrchestrator.disconnectSpeaker(it) }
        } else if (device.state != ConnectionState.DISCONNECTED) {
            CastOrchestrator.disconnectSpeaker(device.id)
            sameHostIds.forEach { CastOrchestrator.disconnectSpeaker(it) }
            if (!CastOrchestrator.hasActiveWorkers) stopAll()
            return
        }
        if (!hasActiveProjection.value) {
            if (_pendingConnectDevices.value.isNotEmpty()) return
            _pendingConnectDevices.value = listOf(device)
            requestProjection()
        } else {
            connectWithStoredPin(device)
        }
    }

    fun toggleGroupCast(group: SpeakerGroup, requestProjection: () -> Unit) {
        val currentSpeakers = speakers.value
        val members = group.speakerIds.mapNotNull { id -> currentSpeakers.firstOrNull { it.id == id } }
        if (members.isEmpty()) {
            Toast.makeText(getApplication(), "No speakers in \"${group.name}\" are currently online", Toast.LENGTH_SHORT).show()
            return
        }
        val allSending = members.all { it.state.isSending() }
        if (allSending) {
            members.forEach { dev ->
                val sameHostIds = currentSpeakers.filter { it.host == dev.host }.map { it.id }
                CastOrchestrator.disconnectSpeaker(dev.id)
                sameHostIds.forEach { CastOrchestrator.disconnectSpeaker(it) }
            }
            if (!CastOrchestrator.hasActiveWorkers) stopAll()
            return
        }
        val toConnect = members.filter { it.state == ConnectionState.DISCONNECTED || it.state == ConnectionState.ERROR }
        toConnect.filter { it.state == ConnectionState.ERROR }.forEach { CastOrchestrator.disconnectSpeaker(it.id) }
        if (toConnect.isEmpty()) return
        if (!hasActiveProjection.value) {
            if (_pendingConnectDevices.value.isNotEmpty()) return
            _pendingConnectDevices.value = toConnect
            requestProjection()
        } else {
            toConnect.forEach { connectWithStoredPin(it) }
        }
    }

    fun saveSpeakerGroup(id: String?, name: String, speakerIds: List<String>) {
        val cleanName = name.trim()
        val cleanMembers = speakerIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (cleanName.isEmpty() || cleanMembers.isEmpty()) return
        viewModelScope.launch {
            val current = speakerGroups.value.toMutableList()
            val groupId = id?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
            val updated = SpeakerGroup(id = groupId, name = cleanName, speakerIds = cleanMembers)
            val idx = current.indexOfFirst { it.id == groupId }
            if (idx >= 0) current[idx] = updated else current += updated
            prefs.saveSpeakerGroups(current)
        }
    }

    fun deleteSpeakerGroup(id: String) {
        viewModelScope.launch {
            prefs.saveSpeakerGroups(speakerGroups.value.filterNot { it.id == id })
        }
    }

    fun onProjectionGranted(resultCode: Int, data: Intent) {
        CastService.startProjection(getApplication(), resultCode, data)
        val pending = _pendingConnectDevices.value
        _pendingConnectDevices.value = emptyList()
        if (pending.isNotEmpty()) {
            viewModelScope.launch {
                val readyQueue = mutableListOf<Pair<SpeakerDevice, String>>()
                for (dev in pending) {
                    val savedPin = prefs.observePin(dev.id).first()
                    if (dev.capabilities.requiresPinOrPassword && savedPin == null) {
                        _pinPromptDevice.value = dev
                    } else {
                        val vol = _localVolumes.value[dev.id] ?: dev.volume
                        val trim = _localTrims.value[dev.id] ?: dev.syncTrimMs
                        readyQueue += dev.copy(volume = vol, syncTrimMs = trim) to (savedPin ?: "3939")
                    }
                }
                if (readyQueue.isNotEmpty()) {
                    CastOrchestrator.queuePendingConnects(readyQueue)
                }
            }
        }
    }

    fun onProjectionDenied() {
        _pendingConnectDevices.value = emptyList()
    }

    private fun connectWithStoredPin(device: SpeakerDevice) {
        viewModelScope.launch {
            val savedPin = prefs.observePin(device.id).first()
            if (device.capabilities.requiresPinOrPassword && savedPin == null) {
                _pinPromptDevice.value = device
            } else {
                val vol = _localVolumes.value[device.id] ?: device.volume
                val trim = _localTrims.value[device.id] ?: device.syncTrimMs
                connectQualifiedSpeaker(device.copy(volume = vol, syncTrimMs = trim), savedPin ?: "3939")
            }
        }
    }

    fun submitPin(device: SpeakerDevice, pin: String) {
        _pinPromptDevice.value = null
        viewModelScope.launch {
            prefs.savePin(device.id, pin)
            connectQualifiedSpeaker(device, pin)
        }
    }

    private suspend fun connectQualifiedSpeaker(device: SpeakerDevice, pin: String) {
        castAdmission.withLock {
            val participants = speakers.value.filter { it.id != device.id && it.host != device.host && it.state.isSending() }
            if (participants.isNotEmpty()) {
                val releases = withContext(Dispatchers.IO) {
                    coroutineScope {
                        (participants + device).map { room ->
                            async {
                                try {
                                    verifiedRuntime(room)
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) {
                                    null
                                }
                            }
                        }.awaitAll()
                    }
                }
                if (releases.firstOrNull() == null || releases.any { it != releases.first() }) {
                    Toast.makeText(getApplication(), "Multiroom needs paired speakers running the same audio software", Toast.LENGTH_LONG).show()
                    return
                }
            }
            CastOrchestrator.connectSpeaker(device, pin)
        }
    }

    private suspend fun verifiedRuntime(room: SpeakerDevice): String? {
        val id = room.speakerdDeviceId ?: return null
        val port = room.speakerdPort ?: return null
        val pin = room.speakerdFingerprint?.replace(":", "")?.lowercase() ?: return null
        if (prefs.observeManagementPinning(id).first() != pin) return null
        val token = prefs.observeSpeakerdToken(id).first().takeIf { it.isNotBlank() } ?: return null
        val host = if (':' in room.host) "[${room.host}]" else room.host
        return SpeakerControlClient.fetchRuntimeFingerprint("https://$host:$port", token, pin)
    }

    fun dismissPinPrompt() {
        _pinPromptDevice.value = null
    }

    fun setVolume(deviceId: String, volume: Float) {
        _localVolumes.update { it + (deviceId to volume) }
        CastOrchestrator.setVolume(deviceId, volume)
        scheduleSave("volume:$deviceId") { prefs.saveVolume(deviceId, volume) }
    }

    fun setSyncTrim(deviceId: String, trimMs: Int) {
        _localTrims.update { it + (deviceId to trimMs) }
        CastOrchestrator.setSyncTrim(deviceId, trimMs)
        scheduleSave("trim:$deviceId") { prefs.saveTrimMs(deviceId, trimMs) }
    }

    private fun scheduleSave(key: String, save: suspend () -> Unit) {
        pendingSaves.remove(key)?.cancel()
        pendingSaves[key] = viewModelScope.launch {
            delay(250)
            pendingSaves.remove(key)
            save()
        }
    }

    fun stopAll() {
        CastService.stopAll(getApplication())
    }

    fun saveHaWebhookUrl(url: String) {
        viewModelScope.launch {
            prefs.saveHaWebhookUrl(url)
        }
    }

    fun checkForAppUpdate(manual: Boolean = true) {
        if (_updateBusy.value) return
        viewModelScope.launch {
            _updateBusy.value = true
            _updateProgress.value = null
            if (manual) _updateMessage.value = "Checking GitHub for updates..."
            try {
                val found = AppUpdater.checkForUpdate(currentVersionName)
                _updateInfo.value = found
                _updateMessage.value = when {
                    found != null -> "Update v${found.versionName} available"
                    manual -> "You are on the latest version (v$currentVersionName)"
                    else -> null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (manual) {
                    _updateMessage.value = "Update check failed: ${e.message ?: e.javaClass.simpleName}"
                }
            } finally {
                _updateBusy.value = false
            }
        }
    }

    fun downloadAndInstallUpdate() {
        val info = _updateInfo.value ?: return
        if (_updateBusy.value) return
        viewModelScope.launch {
            _updateBusy.value = true
            _updateProgress.value = 0
            _updateMessage.value = "Downloading v${info.versionName}..."
            try {
                val apkFile = AppUpdater.downloadApk(getApplication(), info) { pct ->
                    _updateProgress.value = pct
                }
                val launched = AppUpdater.installApk(getApplication(), apkFile)
                _updateMessage.value = when (launched) {
                    InstallLaunchResult.InstallerOpened ->
                        "Installer opened for v${info.versionName}"
                    InstallLaunchResult.PermissionSettingsOpened ->
                        "Enable 'Allow from this source' in Settings, then tap Update again"
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _updateMessage.value = "Update download failed: ${e.message ?: e.javaClass.simpleName}"
            } finally {
                _updateBusy.value = false
                _updateProgress.value = null
            }
        }
    }

    fun dismissUpdate() {
        _updateInfo.value = null
        _updateMessage.value = null
    }

    // -------------------------------------------------------------------------
    // Full Speaker & Home Assistant (`lithe_v2` + `speakerd`) Controls
    // -------------------------------------------------------------------------

    fun defaultStateFor(device: SpeakerDevice): SpeakerFullState {
        val mac = device.mac ?: device.speakerdDeviceId ?: device.id
        return SpeakerFullState(
            ip = device.host,
            mac = mac,
            name = device.name,
            volume = ((device.volume) * 100f).toInt().coerceIn(0, 100),
            backend = device.speakerdBackend ?: if (device.isShairportSync) "shairport" else "legacy-luci",
            haEntityIds = buildHaEntityUniqueIds(mac)
        )
    }

    fun refreshAllSpeakerControls() {
        speakers.value.forEach { refreshSpeakerControls(it) }
    }

    fun refreshSpeakerControls(device: SpeakerDevice) {
        launchSpeakerAction(device, "Refreshing status...") { url, token ->
            val prev = _speakerStates.value[device.id]
            val refreshed = SpeakerControlClient.refreshSpeaker(device, url, token).copy(
                restartStatus = prev?.restartStatus ?: "never_requested",
                restartDetail = prev?.restartDetail ?: "No speaker restart has been requested."
            )
            _speakerStates.value = _speakerStates.value + (device.id to refreshed)
            "Updated (${refreshed.mcuStatus})"
        }
    }

    fun setSpeakerMasterVolume(device: SpeakerDevice, volumePercent: Int) {
        val clamped = volumePercent.coerceIn(0, 100)
        setVolume(device.id, clamped / 100f)
        launchSpeakerAction(device, "Setting master volume $clamped%...") { _, _ ->
            SpeakerControlClient.setLuciVolume(device.host, clamped)
            val prev = _speakerStates.value[device.id] ?: defaultStateFor(device)
            _speakerStates.value = _speakerStates.value + (device.id to prev.copy(volume = clamped))
            "Master volume set to $clamped%"
        }
    }

    fun renameSpeaker(device: SpeakerDevice, newName: String) {
        launchSpeakerAction(device, "Renaming speaker...") { _, _ ->
            val clean = SpeakerControlClient.validateSpeakerName(newName)
            SpeakerControlClient.renameSpeaker(device.host, clean)
            val prev = _speakerStates.value[device.id] ?: defaultStateFor(device)
            _speakerStates.value = _speakerStates.value + (device.id to prev.copy(name = clean))
            "Renamed to \"$clean\""
        }
    }

    fun setMcuSwitch(device: SpeakerDevice, fieldName: String, enabled: Boolean) {
        setMcuSetting(device, fieldName, if (enabled) 1 else 0, enabled)
    }

    fun setMcuPreset(device: SpeakerDevice, presetIndex: Int) {
        setMcuSetting(device, "preset_index", presetIndex, presetIndex)
    }

    fun setMcuOutputMode(device: SpeakerDevice, outputIndex: Int) {
        setMcuSetting(device, "output", outputIndex, outputIndex)
    }

    fun setMcuToneOrBalance(device: SpeakerDevice, fieldName: String, value: Int) {
        setMcuSetting(device, fieldName, value.coerceIn(-6, 6), value.coerceIn(-6, 6))
    }

    private fun setMcuSetting(device: SpeakerDevice, fieldName: String, intValue: Int, speakerdValue: Any) {
        val current = _speakerStates.value[device.id] ?: defaultStateFor(device)
        if (fieldName in SpeakerControlConstants.TONE_LOCKED_FIELDS && current.mcu.presetIndex != 0) {
            _controlMessages.value = _controlMessages.value + (
                device.id to "Switch EQ Preset to Normal before changing $fieldName"
            )
            return
        }
        launchSpeakerAction(device, "Updating $fieldName...") { url, token ->
            if (current.softwareAvailable && url.isNotBlank() && !token.isNullOrBlank()) {
                val cmdVal = if (fieldName in setOf("bluetooth_available", "aux_available", "loudness", "night_mode")) {
                    intValue != 0
                } else {
                    intValue
                }
                SpeakerControlClient.submitSpeakerdCommand(
                    baseUrl = url,
                    token = token,
                    field = fieldName,
                    value = cmdVal,
                    expectedFingerprint = device.speakerdFingerprint
                )
            } else {
                SpeakerControlClient.setMcuField(
                    host = device.host,
                    port = current.mcuPort,
                    fieldName = fieldName,
                    value = intValue,
                    currentPresetIndex = current.mcu.presetIndex
                )
            }
            val updated = SpeakerControlClient.refreshSpeaker(device, url, token).copy(
                restartStatus = current.restartStatus,
                restartDetail = current.restartDetail
            )
            _speakerStates.value = _speakerStates.value + (device.id to updated)
            "$fieldName updated ($speakerdValue)"
        }
    }

    fun setSoftwareSwitch(device: SpeakerDevice, fieldName: String, enabled: Boolean) {
        launchSpeakerAction(device, "Updating $fieldName...") { url, token ->
            require(url.isNotBlank() && !token.isNullOrBlank()) {
                "Pair with speakerd first to control $fieldName"
            }
            SpeakerControlClient.submitSpeakerdCommand(
                baseUrl = url,
                token = token,
                field = fieldName,
                value = enabled,
                expectedFingerprint = device.speakerdFingerprint
            )
            val prev = _speakerStates.value[device.id] ?: defaultStateFor(device)
            val updated = SpeakerControlClient.refreshSpeaker(device, url, token).copy(
                restartStatus = prev.restartStatus,
                restartDetail = prev.restartDetail
            )
            _speakerStates.value = _speakerStates.value + (device.id to updated)
            "$fieldName = $enabled"
        }
    }

    fun setSoftwareVolume(device: SpeakerDevice, fieldName: String, volume: Int) {
        val clamped = volume.coerceIn(0, 100)
        launchSpeakerAction(device, "Setting $fieldName $clamped%...") { url, token ->
            require(url.isNotBlank() && !token.isNullOrBlank()) {
                "Pair with speakerd first to adjust $fieldName"
            }
            SpeakerControlClient.submitSpeakerdCommand(
                baseUrl = url,
                token = token,
                field = fieldName,
                value = clamped,
                expectedFingerprint = device.speakerdFingerprint
            )
            val prev = _speakerStates.value[device.id] ?: defaultStateFor(device)
            val updated = SpeakerControlClient.refreshSpeaker(device, url, token).copy(
                restartStatus = prev.restartStatus,
                restartDetail = prev.restartDetail
            )
            _speakerStates.value = _speakerStates.value + (device.id to updated)
            "$fieldName = $clamped%"
        }
    }

    fun setSpeakerAirPlayPassword(device: SpeakerDevice, password: String) {
        launchSpeakerAction(device, "Updating AirPlay 2 password...") { url, token ->
            val valid = SpeakerControlClient.validateAirPlayPassword(password)
            prefs.savePin(device.id, valid)
            if (url.isNotBlank() && !token.isNullOrBlank()) {
                SpeakerControlClient.setSpeakerdAirPlayPassword(
                    baseUrl = url,
                    token = token,
                    password = valid,
                    expectedFingerprint = device.speakerdFingerprint
                )
                val prev = _speakerStates.value[device.id] ?: defaultStateFor(device)
                val updated = SpeakerControlClient.refreshSpeaker(device, url, token).copy(
                    restartStatus = prev.restartStatus,
                    restartDetail = prev.restartDetail
                )
                _speakerStates.value = _speakerStates.value + (device.id to updated)
                "AirPlay 2 password updated on speakerd and saved for casting"
            } else {
                "Saved AirPlay 2 cast password locally (pair speakerd to push to Shairport Sync)"
            }
        }
    }

    fun pairSpeakerd(device: SpeakerDevice, baseUrl: String, pin: String, deviceIdOverride: String = "") {
        launchSpeakerAction(device, "Pairing with speakerd...") { _, _ ->
            val cleanUrl = baseUrl.trim().trimEnd('/')
            require(cleanUrl.startsWith("http://") || cleanUrl.startsWith("https://")) {
                "speakerd URL must start with http:// or https://"
            }
            val devId = deviceIdOverride.trim().ifBlank {
                device.speakerdDeviceId ?: device.mac ?: device.id
            }
            val paired = SpeakerControlClient.pairWithSpeakerd(
                baseUrl = cleanUrl,
                deviceId = devId,
                pin = pin,
                expectedFingerprint = device.speakerdFingerprint
            )
            val credKey = device.speakerdDeviceId ?: device.id
            prefs.saveSpeakerdUrl(credKey, cleanUrl)
            prefs.saveSpeakerdToken(credKey, paired.token)
            val prev = _speakerStates.value[device.id] ?: defaultStateFor(device)
            val updated = SpeakerControlClient.refreshSpeaker(device, cleanUrl, paired.token).copy(
                restartStatus = prev.restartStatus,
                restartDetail = prev.restartDetail
            )
            _speakerStates.value = _speakerStates.value + (device.id to updated)
            "Paired speakerd (token ${paired.tokenId.ifBlank { "active" }})"
        }
    }

    fun triggerSourceCommand(
        device: SpeakerDevice,
        operation: String,
        source: String = "",
        takeover: Boolean = false
    ) {
        launchSpeakerAction(device, "Sending source $operation...") { url, token ->
            require(url.isNotBlank() && !token.isNullOrBlank()) {
                "Pair with speakerd first to control source arbitration"
            }
            val current = _speakerStates.value[device.id] ?: defaultStateFor(device)
            SpeakerControlClient.submitSpeakerdSourceCommand(
                baseUrl = url,
                token = token,
                operation = operation,
                source = source,
                sessionId = if (operation == "select") "android-${device.id.take(8)}" else current.software.activeSessionId,
                takeover = takeover,
                expectedFingerprint = device.speakerdFingerprint
            )
            val updated = SpeakerControlClient.refreshSpeaker(device, url, token).copy(
                restartStatus = current.restartStatus,
                restartDetail = current.restartDetail
            )
            _speakerStates.value = _speakerStates.value + (device.id to updated)
            "Source $operation completed"
        }
    }

    fun restartSpeaker(device: SpeakerDevice) {
        launchSpeakerAction(device, "Sending guarded restart...") { _, _ ->
            val targetKey = device.mac ?: device.host
            val res = SpeakerControlClient.restartSpeaker(device.host, targetKey)
            val prev = _speakerStates.value[device.id] ?: defaultStateFor(device)
            _speakerStates.value = _speakerStates.value + (
                device.id to prev.copy(
                    restartStatus = res.status,
                    restartDetail = res.detail
                )
            )
            "Restart: ${res.status} - ${res.detail}"
        }
    }

    private fun launchSpeakerAction(
        device: SpeakerDevice,
        startMessage: String,
        block: suspend (speakerdUrl: String, speakerdToken: String?) -> String
    ) {
        _controlBusy.value = _controlBusy.value + (device.id to true)
        _controlMessages.value = _controlMessages.value + (device.id to startMessage)
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val credKey = device.speakerdDeviceId ?: device.id
                val savedUrl = prefs.observeSpeakerdUrl(credKey).first().ifBlank {
                    prefs.observeSpeakerdUrl(device.id).first()
                }
                val savedToken = prefs.observeSpeakerdToken(credKey).first().ifBlank {
                    prefs.observeSpeakerdToken(device.id).first()
                }
                val effectiveUrl = savedUrl.ifBlank {
                    device.speakerdPort?.takeIf { it > 0 }?.let { port ->
                        if (!device.speakerdFingerprint.isNullOrBlank() || port == 443 || port == 8443) {
                            "https://${device.host}:$port"
                        } else {
                            "http://${device.host}:$port"
                        }
                    }.orEmpty()
                }
                val resultMsg = block(effectiveUrl, savedToken.ifBlank { null })
                _controlMessages.value = _controlMessages.value + (device.id to resultMsg)
            } catch (exc: Exception) {
                _controlMessages.value = _controlMessages.value + (
                    device.id to "Error: ${exc.message ?: exc.javaClass.simpleName}"
                )
            } finally {
                _controlBusy.value = _controlBusy.value + (device.id to false)
            }
        }
    }

    // -------------------------------------------------------------------------
    // Diagnostics & AES67 PTT Intercom
    // -------------------------------------------------------------------------

    fun probeSpeakerPorts(device: SpeakerDevice) {
        _portProbeResults.value = _portProbeResults.value + (device.id to "Probing ${device.host}...")
        viewModelScope.launch(Dispatchers.IO) {
            val ports = buildList {
                add(7000)
                add(5000)
                add(7777)
                add(50007)
                add(8008)
                add(8443)
                device.speakerdPort?.takeIf { it > 0 && it !in this }?.let { add(it) }
            }
            val summary = ports.joinToString("  ") { p ->
                val status = try {
                    Socket().use { s ->
                        s.connect(InetSocketAddress(device.host, p), 1200)
                        "OPEN"
                    }
                } catch (e: Exception) {
                    val m = e.message ?: e.javaClass.simpleName
                    when {
                        m.contains("ECONNREFUSED") -> "REFUSED"
                        m.contains("timed out", ignoreCase = true) -> "TIMEOUT"
                        else -> e.javaClass.simpleName
                    }
                }
                "$p:$status"
            }
            _portProbeResults.value = _portProbeResults.value + (device.id to summary)
        }
    }

    fun probeAirPlay2Handshake(device: SpeakerDevice) {
        val port = device.airplayPort?.takeIf { it > 0 } ?: 7000
        _portProbeResults.value = _portProbeResults.value + (device.id to "Running AP2 diag on ${device.host}:$port...")
        viewModelScope.launch(Dispatchers.IO) {
            val lines = mutableListOf<String>()
            val ntp = NtpTimingServer(MasterClock()).apply { start() }
            val savedPin = prefs.observePin(device.id).first() ?: "3939"
            val c = RtspClient(device.host, port)
            try {
                c.connect(3000, readTimeoutMs = 8000)
                val info = c.getInfo()
                val feat = info?.get("features")?.toString() ?: "-"
                val srcv = info?.get("sourceVersion")?.toString() ?: "-"
                lines += "info: src=$srcv feat=$feat"
                c.pairAndUpgradeControlChannel(savedPin, transient = savedPin == "3939")
                lines += "pair: M1-M4 OK"
                val setup = c.setupNtpAndRealtimeAudio(ntp.localPort, 49152)
                lines += "setup(ct=${setup.codecType}): data=${setup.serverAudioDataPort} ctrl=${setup.serverControlPort}"
                c.record()
                lines += "record: OK"
                c.teardown()
            } catch (exc: Exception) {
                lines += "${c.lastStep}: ${exc.message ?: exc.javaClass.simpleName}"
            } finally {
                runCatching { c.close() }
                runCatching { ntp.stop() }
            }
            _portProbeResults.value = _portProbeResults.value + (device.id to lines.joinToString("\n"))
        }
    }

    fun togglePttTarget(deviceId: String, allManagedIds: Set<String> = emptySet()) {
        val cur = _pttTargets.value ?: allManagedIds
        val next = if (deviceId in cur) cur - deviceId else cur + deviceId
        _pttTargets.value = if (allManagedIds.isNotEmpty() && next.containsAll(allManagedIds)) null else next
    }

    fun selectAllPttTargets() {
        _pttTargets.value = null
    }

    fun clearPttTargets() {
        _pttTargets.value = emptySet()
    }

    fun setPttTargets(targetIds: Set<String>, allManagedIds: Set<String> = emptySet()) {
        val validTargets = if (allManagedIds.isNotEmpty()) targetIds.intersect(allManagedIds) else targetIds
        _pttTargets.value = if (allManagedIds.isNotEmpty() && validTargets.containsAll(allManagedIds)) {
            null
        } else {
            validTargets
        }
    }

    fun startPtt() {
        val selected = _pttTargets.value
        val managed = speakers.value.filter { it.speakerdPort != null }
        val chosen = if (selected == null) managed else managed.filter { it.id in selected }
        val targets = chosen.map { it.host to it.aes67Port }
        val started = pttStreamer.start(targets)
        _isPttActive.value = started
        if (started) {
            notifyHaWebhook(active = true, rooms = chosen.map { it.name })
        }
    }

    fun togglePtt() {
        if (_isPttActive.value || pttStreamer.isStreaming) {
            stopPtt()
        } else {
            startPtt()
        }
    }

    fun stopPtt() {
        val wasActive = _isPttActive.value
        pttStreamer.stop()
        _isPttActive.value = false
        if (wasActive) {
            notifyHaWebhook(active = false, rooms = emptyList())
        }
    }

    private fun notifyHaWebhook(active: Boolean, rooms: List<String>) {
        val urlStr = haWebhookUrl.value.trim()
        if (urlStr.isBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 2000
                    readTimeout = 2000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                }
                val payload = JSONObject().apply {
                    put("active", active)
                    put("rooms", JSONArray(rooms))
                }.toString()
                conn.outputStream.use { it.write(payload.toByteArray()) }
                conn.responseCode
                conn.disconnect()
            }
        }
    }

    override fun onCleared() {
        pttStreamer.stop()
        super.onCleared()
    }
}
