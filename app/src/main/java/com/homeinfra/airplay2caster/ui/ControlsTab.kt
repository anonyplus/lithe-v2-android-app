package com.homeinfra.airplay2caster.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.homeinfra.airplay2caster.control.confirmedOutput
import com.homeinfra.airplay2caster.control.AdminStatusSnapshot
import com.homeinfra.airplay2caster.control.HardwareAudioSnapshot
import com.homeinfra.airplay2caster.control.ManagedSetting
import com.homeinfra.airplay2caster.control.NetworkStatusSnapshot
import com.homeinfra.airplay2caster.control.SpeakerControlConstants
import com.homeinfra.airplay2caster.discovery.SpeakerDevice
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

private val PRESET_BANDS = mapOf(
    1 to Triple(3, 1, 4),  // Acoustic
    2 to Triple(3, -1, 3), // Jazz
    3 to Triple(4, 2, 3),  // Pop
    4 to Triple(7, 0, 3)   // Hip Hop
)

private fun toneValues(settings: Map<String, ManagedSetting>, prefix: String = "") =
    listOf("bass", "mid", "treble").map { field ->
        val observation = settings[prefix + field]?.takeIf { it.fresh }
        (observation?.reported as? Number)?.toInt()?.takeIf { it in -6..6 }
    }

private val EQ_OPTIONS = (-6..6).associateWith { "%+d".format(it) }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ManagedRoomScreen(
    device: SpeakerDevice,
    model: ManagedSpeakerViewModel,
    showSettingsSheet: Boolean = false,
    onDismissSettings: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val roomState by remember(device.id) {
        model.rooms.map { it[device.id] }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = null)
    val state = roomState
    val hasMcuReadback = remember(state?.snapshot?.revision, state?.snapshot?.bootId) {
        val snap = state?.snapshot
        snap != null && SpeakerControlConstants.MCU_FIELDS.any { field ->
            snap.settings[field.name]?.let {
                it.reported != null && !it.provenance.contains("simulat")
            } == true
        }
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var soundExpanded by remember(device.id) { mutableStateOf(false) }
    val micPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            model.togglePtt(device)
        }
    }
    DisposableEffect(device.id, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) model.stopPtt(device)
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            model.stopPtt(device)
        }
    }
    LaunchedEffect(device.id, device.host, device.speakerdPort, device.speakerdDeviceId, device.speakerdFingerprint, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            var includeNetwork = state?.networkStatus == null
            while (true) {
                model.refresh(device, includeNetwork = includeNetwork)
                includeNetwork = false
                delay(30_000)
            }
        }
    }
    val btConnectionLabel = remember(
        device.name,
        state?.hardwareAudio?.bluetoothConnected,
        state?.hardwareAudio?.bluetoothPeerName,
        state?.hardwareAudio?.bluetoothLocalAddr
    ) {
        formatBluetoothConnectionStatus(context, device.name, state?.hardwareAudio)
    }
    val hw = state?.hardwareAudio
    val adminUnlocked = state?.adminStatus?.adminUnlocked == true
    val highPriorityActive = hw?.isHighPriority == true
    val airplayActive = hw?.airplayActive == true
    val highPriorityLocked = highPriorityActive && !adminUnlocked
    val airplaySessionLocked = airplayActive && !highPriorityActive && !adminUnlocked
    val airplayNowPlayingLabel = remember(
        hw?.airplayActive,
        hw?.airplayClientName,
        hw?.airplayTitle,
        hw?.airplayArtist
    ) {
        formatAirPlayNowPlayingLabel(hw)
    }
    val priorityLockLabel = remember(
        hw?.priorityLevel,
        hw?.priorityOwner,
        hw?.priorityLabel
    ) {
        formatPriorityLockLabel(hw)
    }
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        if (state == null) {
            item { Text("Checking speaker (${device.host})...", color = MaterialTheme.colorScheme.onSurfaceVariant) }
        } else {
            if (state.paired) state.error?.let { error ->
                item { Text(error, color = MaterialTheme.colorScheme.error) }
            }
            if (state.paired) state.notice?.let { notice -> item { Text(notice) } }
            if (!state.paired) {
                item {
                    PairingCard(
                        device = device,
                        enabled = !state.busy,
                        error = state.error,
                        notice = state.notice,
                        onPair = { model.pair(device, it) }
                    )
                }
            }
            val snapshot = state.snapshot
            if (snapshot == null && state.paired) {
                item(key = "loading_controls") {
                    ElevatedCard(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                "Paired — loading speaker controls (${device.host})...",
                                style = MaterialTheme.typography.bodyMedium
                            )
                            OutlinedButton(
                                onClick = { scope.launch { model.refresh(device, includeNetwork = true) } },
                                enabled = !state.busy
                            ) { Text("Retry") }
                        }
                    }
                }
            }
            if (state.paired && snapshot != null) {
                item(key = "status", contentType = "status") {
                    val statusLine = when {
                        !state.online -> "Offline | last known values"
                        snapshot.hardwareConnected && hasMcuReadback -> "Connected | MCU synced"
                        snapshot.hardwareConnected -> "UART open | awaiting MCU reply"
                        else -> "MCU readback unavailable"
                    }
                    val activeSource = (snapshot.source ?: state.hardwareAudio?.source ?: "wifi").lowercase()
                    val ledColor = when {
                        !state.online -> Color(0xFF9E9E9E)
                        state.pttStreaming -> Color(0xFFFFB300) // Amber: Push-to-Talk
                        activeSource.contains("bluetooth") -> Color(0xFF2979FF) // Blue: Bluetooth
                        activeSource.contains("cast") -> Color(0xFF00BCD4) // Cyan: Google Cast
                        activeSource.contains("aux") || activeSource.contains("optical") -> Color(0xFF4CAF50) // Green: AUX
                        else -> Color(0xFFF5F5F5) // White: AirPlay / Wi-Fi
                    }
                    val src = snapshot.source?.takeIf { state.online }?.replace('_', ' ')
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Box(
                                Modifier
                                    .size(12.dp)
                                    .clip(CircleShape)
                                    .background(ledColor)
                                    .border(1.dp, MaterialTheme.colorScheme.outline, CircleShape)
                            )
                            Text(
                                if (src != null) "${device.host} | $statusLine | $src" else "${device.host} | $statusLine",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (state.online && priorityLockLabel != null) {
                            Text(
                                priorityLockLabel,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                            if (adminUnlocked) {
                                OutlinedButton(
                                    onClick = { model.clearPriorityLock(device) },
                                    enabled = !state.busy
                                ) {
                                    Text("Admin Override: Clear Priority Lock")
                                }
                            } else {
                                Text(
                                    "Playback controls locked while High Priority is active (unlock Admin Mode to override)",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        if (state.online && airplayNowPlayingLabel != null) {
                            Text(
                                airplayNowPlayingLabel,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        if (state.online && btConnectionLabel != null) {
                            Text(
                                btConnectionLabel,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        state.hardwareAudio?.wifiRssiDbm?.let { rssi ->
                            val pct = state.hardwareAudio.wifiSignalPct
                            val quality = wifiSignalQualityLabel(rssi)
                            val color = when {
                                rssi >= -67 -> MaterialTheme.colorScheme.onSurfaceVariant
                                rssi >= -75 -> MaterialTheme.colorScheme.tertiary
                                else -> MaterialTheme.colorScheme.error
                            }
                            Text(
                                if (pct != null) "Wi-Fi Signal: $rssi dBm ($pct% · $quality)" else "Wi-Fi Signal: $rssi dBm ($quality)",
                                style = MaterialTheme.typography.bodySmall,
                                color = color
                            )
                        }
                    }
                }
                val enabled = state.online && !state.busy
                val settings = snapshot.settings
                val presetIdx = (settings["preset_index"]?.reported as? Number)?.toInt() ?: 0
                val toneLocked = presetIdx != 0
                val presetName = SpeakerControlConstants.PRESET_OPTIONS[presetIdx] ?: "Preset"
                item(key = "master_volume", contentType = "card") {
                    val outputMode = confirmedOutput(settings["output"], snapshot.hardwareConnected, hw?.outputMode)
                    if (outputMode == null) {
                        Text("Playback output unconfirmed. Waiting for matching speaker and amplifier readings. Announcement output is separate.",
                            style = MaterialTheme.typography.bodySmall)
                    }
                    SpeakerVolumeSection(
                        device = device,
                        hw = state.hardwareAudio,
                        outputMode = outputMode,
                        enabled = enabled,
                        pttStreaming = state.pttStreaming,
                        onVolume = { model.setHardwareVolume(device, it) },
                        onLink = { model.linkChannelVolumes(device) },
                        onChannelVolumes = { left, right -> model.setChannelVolumes(device, leftVolume = left, rightVolume = right) },
                        onMute = { model.setHardwareMute(device, it) }
                    )
                }
                item(key = "inputs", contentType = "card") {
                    InputsBarSection(
                        settings = settings,
                        bluetoothRadioReady = state.hardwareAudio?.bluetoothRadioReady,
                        bluetoothService = state.hardwareAudio?.bluetoothService,
                        btStatusLabel = btConnectionLabel,
                        airplayNowPlayingLabel = airplayNowPlayingLabel,
                        highPriorityLocked = highPriorityLocked,
                        airplaySessionLocked = airplaySessionLocked,
                        enabled = enabled,
                        onToggleAirPlay = { on -> model.setInput(device, "airplay", on) },
                        onToggleCast = { on -> model.setInput(device, "cast", on) },
                        onToggleBluetooth = { on -> model.setInput(device, "bluetooth", on) },
                        onToggleAux = { on -> model.setInput(device, "aux", on) },
                        onTogglePairingMode = { on -> model.set(device, "bluetooth_pairable", on) }
                    )
                }
                item(key = "ptt", contentType = "card") {
                    IntercomSection(
                        model = model,
                        device = device,
                        pttStreaming = state.pttStreaming,
                        pttStatus = state.pttStatus,
                        settings = settings,
                        lockedByPriority = highPriorityLocked,
                        enabled = enabled,
                        online = state.online,
                        onTogglePtt = {
                            if (state.pttStreaming ||
                                ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                                PackageManager.PERMISSION_GRANTED
                            ) {
                                model.togglePtt(device)
                            } else {
                                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            }
                        },
                        onSetVolume = { field, value -> model.set(device, field, value) }
                    )
                }
                item(key = "sound_eq", contentType = "card") {
                    val loudnessOn = settings["loudness"]?.reported == true
                    val nightOn = settings["night_mode"]?.reported == true
                    ElevatedCard(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text("Sound & EQ", style = MaterialTheme.typography.titleMedium)
                                    val summary = buildList {
                                        add(presetName)
                                        if (loudnessOn) add("Loudness")
                                        if (nightOn) add("Night mode")
                                    }.joinToString(" | ")
                                    Text(summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    val effective = listOf("Bass" to "eq_bass_effective", "Mid" to "eq_mid_effective", "Treble" to "eq_treble_effective")
                                    if (effective.all { settings[it.second]?.fresh == true }) {
                                        Text(
                                            effective.joinToString(" · ") { (label, field) -> "$label ${"%+d".format((settings[field]?.reported as? Number)?.toInt() ?: 0)} dB" },
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                                TextButton(onClick = { soundExpanded = !soundExpanded }) {
                                    Text(if (soundExpanded) "Hide EQ" else "Edit EQ")
                                }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                FilterChip(
                                    selected = loudnessOn,
                                    onClick = { model.set(device, "loudness", !loudnessOn) },
                                    label = { Text("Loudness") },
                                    enabled = enabled
                                )
                                FilterChip(
                                    selected = nightOn,
                                    onClick = { model.set(device, "night_mode", !nightOn) },
                                    label = { Text("Night mode") },
                                    enabled = enabled
                                )
                            }
                            if (soundExpanded) {
                                SettingMenu("EQ preset", settings["preset_index"], SpeakerControlConstants.PRESET_OPTIONS, enabled) {
                                    model.set(device, "preset_index", it)
                                }
                                if (toneLocked) {
                                    val (pb, pm, pt) = PRESET_BANDS[presetIdx] ?: Triple(0, 0, 0)
                                    Text("Using $presetName EQ (Bass ${"%+d".format(pb)}, Mid ${"%+d".format(pm)}, Treble ${"%+d".format(pt)}). Select Normal to customize.", style = MaterialTheme.typography.bodySmall)
                                    SettingRow("Bass", "${"%+d".format(pb)} ($presetName)") {}
                                    SettingRow("Mid", "${"%+d".format(pm)} ($presetName)") {}
                                    SettingRow("Treble", "${"%+d".format(pt)} ($presetName)") {}
                                } else {
                                    Text("Saved EQ", style = MaterialTheme.typography.labelLarge)
                                    Text("Loudness adds its profile below. Night mode takes priority. Turning a mode off restores this EQ.", style = MaterialTheme.typography.bodySmall)
                                    ToneEditor(toneValues(settings), enabled) { field, value ->
                                        model.set(device, field, value)
                                    }
                                }
                                if (settings.containsKey("loudness_bass")) {
                                    Text("Loudness profile", style = MaterialTheme.typography.labelLarge)
                                    ToneEditor(toneValues(settings, "loudness_"), enabled) { field, value ->
                                        model.set(device, "loudness_$field", value)
                                    }
                                }
                                SettingMenu("Balance", settings["balance"], EQ_OPTIONS, enabled) { model.set(device, "balance", it) }
                                SettingMenu("Playback output", settings["output"]?.let { setting ->
                                    val verified = confirmedOutput(setting, snapshot.hardwareConnected, hw?.outputMode)
                                    setting.copy(reported = verified, fresh = verified != null)
                                }, SpeakerControlConstants.OUTPUT_OPTIONS, enabled && !state.pttStreaming) {
                                    model.set(device, "output", it)
                                }
                            }
                        }
                    }
                }
            }
            if (state.paired) {
                item(key = "unpair") {
                    var confirming by remember(device.id) { mutableStateOf(false) }
                    OutlinedButton(onClick = { confirming = true }, enabled = !state.busy && !state.pttStreaming) {
                        Text("Unpair this phone")
                    }
                    if (confirming) {
                        AlertDialog(
                            onDismissRequest = { confirming = false },
                            title = { Text("Unpair from ${device.name}?") },
                            text = {
                                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Text("Unpair revokes this phone’s management access on the speaker. Home Assistant, Wi-Fi and other clients stay connected.")
                                    Text("For older pairings or an offline speaker, forgetting deletes only this phone’s login. Its grant may still work on the speaker.")
                                    TextButton(onClick = {
                                        confirming = false
                                        model.unpair(device, localOnly = true)
                                    }) { Text("Forget on phone") }
                                }
                            },
                            confirmButton = {
                                Button(onClick = {
                                    confirming = false
                                    model.unpair(device, localOnly = false)
                                }) { Text("Unpair") }
                            },
                            dismissButton = { TextButton(onClick = { confirming = false }) { Text("Cancel") } }
                        )
                    }
                }
            }
        }
    }

    LaunchedEffect(device.id, showSettingsSheet) {
        if (showSettingsSheet) {
            model.refresh(device, includeNetwork = true)
        }
    }

    if (showSettingsSheet && state?.snapshot != null) {
        val enabled = state.online && !state.busy
        val settings = state.snapshot.settings
        ModalBottomSheet(onDismissRequest = onDismissSettings) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Text("Speaker Settings", style = MaterialTheme.typography.headlineSmall)
                state.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                state.notice?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                SpeakerNameSection(
                    device = device,
                    net = state.networkStatus,
                    enabled = enabled,
                    onSaveName = { nextName -> model.setDeviceName(device, nextName) }
                )
                AdminAndSshSection(
                    device = device,
                    admin = state.adminStatus,
                    enabled = enabled,
                    notice = state.notice,
                    error = state.error,
                    onUnlock = { pw -> model.unlockAdmin(device, pw) },
                    onLock = { model.lockAdmin(device) },
                    onSetPassword = { cur, next, disableSsh -> model.setAdminPassword(device, cur, next, disableSsh) },
                    onSetSsh = { on -> model.setSshEnabled(device, on) },
                    onSetManagementPin = { pin -> model.setManagementPin(device, pin) }
                )
                AirPlayAuthSection(
                    device = device,
                    settings = settings,
                    enabled = enabled,
                    onSetBool = { field, value -> model.set(device, field, value) },
                    onSaveAirPlayPassword = { pw -> model.setAirPlayPassword(device, pw) }
                )
                BluetoothSecuritySection(
                    device = device,
                    settings = settings,
                    enabled = enabled,
                    onSetBool = { field, value -> model.set(device, field, value) },
                    onSaveBluetoothPin = { pin -> model.setBluetoothPin(device, pin) }
                )
                WifiOnboardingSection(
                    device = device,
                    net = state.networkStatus,
                    enabled = enabled,
                    onSaveWifi = { ssid, psk, roomName -> model.configureWifi(device, ssid, psk, roomName) },
                    onResetSoftAp = { model.resetWifi(device) }
                )
                SystemActionsSection(
                    enabled = enabled,
                    onReboot = { model.rebootSpeaker(device) },
                    onSoftwareReset = { model.softwareResetSpeaker(device) },
                    onFactoryReset = { model.factoryResetSpeaker(device) }
                )
                ElevatedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Hardware & Protocol Status", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Google Cast: Isolated cast_shell runner wired (toggleable via Google Cast input chip).",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        val btLabel = state.hardwareAudio?.bluetoothService?.takeIf { it.isNotBlank() }
                            ?: if (state.hardwareAudio?.bluetoothRadioReady == true) "ready" else "unavailable"
                        val btPinMode = if (settings["bluetooth_pin_enabled"]?.reported == true &&
                            settings["bluetooth_pin_set"]?.reported == true
                        ) "PIN lock" else "SSP/SC"
                        Text(
                            "Bluetooth A2DP: $btLabel ($btPinMode + AVRCP volume sync on hci0).",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SpeakerVolumeSection(
    device: SpeakerDevice,
    hw: HardwareAudioSnapshot?,
    outputMode: Int?,
    enabled: Boolean,
    pttStreaming: Boolean = false,
    onVolume: (Int) -> Unit,
    onChannelVolumes: (Int?, Int?) -> Unit,
    onLink: () -> Unit,
    onMute: (Boolean) -> Unit
) {
    val current = hw ?: HardwareAudioSnapshot()
    val mode = outputMode
    val stereo = mode == 1 || mode == 4
    val stereoTrimsEnabled = stereo && !current.bluetoothConnected
    val masterEnabled = enabled && hw != null && (mode != null || current.channelsLinked) && (!stereo || current.channelsLinked)
    val outputName = SpeakerControlConstants.OUTPUT_OPTIONS[mode] ?: "Unconfirmed"
    SettingSection("Speaker Volume") {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "Output: $outputName",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (hw != null && stereo && !current.channelsLinked) {
                TextButton(onClick = onLink, enabled = enabled) {
                    Text("Link L/R at ${(current.leftVolume + current.rightVolume) / 2}%")
                }
            }
        }
        if (pttStreaming) {
            Text(
                "PTT active — volume changes here are remembered for Push-to-Talk, and playback volume restores automatically afterward.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            FilledTonalIconToggleButton(
                checked = current.muted,
                onCheckedChange = onMute,
                enabled = enabled && hw != null
            ) {
                Icon(
                    if (current.muted) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeUp,
                    contentDescription = if (current.muted) "Unmute speaker" else "Mute speaker"
                )
            }
            Box(Modifier.weight(1f)) {
                PillVolumeBar(
                    valuePct = current.volume,
                    muted = current.muted,
                    enabled = masterEnabled,
                    label = "Master",
                    height = 42.dp,
                    onCommit = onVolume
                )
            }
        }
        if (mode != 0) {
            ChannelVolumeSlider(
                deviceId = device.id,
                label = "Left Speaker",
                currentPct = current.leftVolume,
                enabled = enabled && hw != null && (stereoTrimsEnabled || mode == 2)
            ) { left -> onChannelVolumes(left, null) }
            ChannelVolumeSlider(
                deviceId = device.id,
                label = "Right Speaker",
                currentPct = current.rightVolume,
                enabled = enabled && hw != null && (stereoTrimsEnabled || mode == 3)
            ) { right -> onChannelVolumes(null, right) }
        }
    }
}

@Composable
private fun ChannelVolumeSlider(
    deviceId: String,
    label: String,
    currentPct: Int,
    enabled: Boolean,
    onCommit: (Int) -> Unit
) {
    PillVolumeBar(
        valuePct = currentPct.coerceIn(0, 100),
        enabled = enabled,
        label = label,
        height = 36.dp,
        onCommit = onCommit
    )
}

@Composable
private fun InputsBarSection(
    settings: Map<String, ManagedSetting>,
    bluetoothRadioReady: Boolean?,
    bluetoothService: String?,
    btStatusLabel: String?,
    airplayNowPlayingLabel: String?,
    highPriorityLocked: Boolean,
    airplaySessionLocked: Boolean,
    enabled: Boolean,
    onToggleAirPlay: (Boolean) -> Unit,
    onToggleCast: (Boolean) -> Unit,
    onToggleBluetooth: (Boolean) -> Unit,
    onToggleAux: (Boolean) -> Unit,
    onTogglePairingMode: (Boolean) -> Unit
) {
    val airplayOn = settings["airplay_available"]?.reported == true
    val castOn = settings["cast_available"]?.reported == true
    val btOn = settings["bluetooth_available"]?.reported == true
    val auxOn = settings["aux_available"]?.reported == true
    val pairableOn = settings["bluetooth_pairable"]?.reported == true
    val btPinActive = settings["bluetooth_pin_enabled"]?.reported == true &&
        settings["bluetooth_pin_set"]?.reported == true
    val inputsUnlocked = enabled && !highPriorityLocked && !airplaySessionLocked
    SettingSection("Inputs") {
        if (highPriorityLocked) {
            Text(
                "Input switching locked during High-Priority playback (unlock Admin Mode to override)",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        } else if (airplaySessionLocked) {
            Text(
                "${airplayNowPlayingLabel ?: "AirPlay session active"} — takeover locked (unlock Admin Mode to override)",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            FilterChip(
                selected = airplayOn,
                onClick = { onToggleAirPlay(!airplayOn) },
                label = { Text("AirPlay") },
                enabled = inputsUnlocked && !auxOn,
                modifier = Modifier.weight(1f)
            )
            FilterChip(
                selected = castOn,
                onClick = { onToggleCast(!castOn) },
                label = { Text("Google Cast") },
                enabled = inputsUnlocked && !auxOn,
                modifier = Modifier.weight(1f)
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            FilterChip(
                selected = btOn,
                onClick = { onToggleBluetooth(!btOn) },
                label = { Text("Bluetooth") },
                enabled = inputsUnlocked && !auxOn && (bluetoothRadioReady != false || btOn),
                modifier = Modifier.weight(1f)
            )
            FilterChip(
                selected = auxOn,
                onClick = { onToggleAux(!auxOn) },
                label = { Text("AUX") },
                enabled = inputsUnlocked,
                modifier = Modifier.weight(1f)
            )
        }
        if (castOn && !auxOn) {
            Text(
                "Google Cast enabled | AirPlay 2 handles multi-room groups",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (btOn) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Bluetooth Pairing Mode", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        if (pairableOn) {
                            if (btPinActive) "Discoverable | PIN required" else "Discoverable | open to new devices"
                        } else {
                            "Paired devices only"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = pairableOn,
                    onCheckedChange = onTogglePairingMode,
                    enabled = enabled
                )
            }
        }
        Text(
            when {
                bluetoothRadioReady == false || bluetoothService == "unavailable" -> "Bluetooth radio unavailable"
                bluetoothService == "starting" -> "Starting Bluetooth audio service..."
                bluetoothService == "failed" -> "Bluetooth audio service failed to start"
                btOn && btStatusLabel != null -> btStatusLabel
                btOn && bluetoothService == "ready" -> "Bluetooth ready | volume sync active"
                btOn -> "Bluetooth enabled"
                else -> "Bluetooth off | AUX overrides Bluetooth"
            },
            style = MaterialTheme.typography.bodySmall,
            color = if (btOn && btStatusLabel != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun AirPlayAuthSection(
    device: SpeakerDevice,
    settings: Map<String, ManagedSetting>,
    enabled: Boolean,
    onSetBool: (String, Boolean) -> Unit,
    onSaveAirPlayPassword: (String) -> Unit
) {
    var airplayPw by remember(device.id) { mutableStateOf("") }
    val pwSet = settings["airplay_password_set"]?.reported == true
    SettingSection("AirPlay Password") {
        SettingToggle("Require AirPlay password", settings["airplay_auth_enabled"], enabled) { onSetBool("airplay_auth_enabled", it) }
        Text(
            if (pwSet) "AirPlay password: configured" else "AirPlay password: not set",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        OutlinedTextField(
            value = airplayPw,
            onValueChange = { airplayPw = it },
            label = { Text("AirPlay password (4-64 chars)") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            enabled = enabled,
            modifier = Modifier.fillMaxWidth()
        )
        Button(
            onClick = { onSaveAirPlayPassword(airplayPw); airplayPw = "" },
            enabled = enabled && airplayPw.length in 4..64,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Save AirPlay Password")
        }
    }
}

@Composable
private fun BluetoothSecuritySection(
    device: SpeakerDevice,
    settings: Map<String, ManagedSetting>,
    enabled: Boolean,
    onSetBool: (String, Boolean) -> Unit,
    onSaveBluetoothPin: (String) -> Unit
) {
    var btPin by remember(device.id) { mutableStateOf("") }
    val pinSet = settings["bluetooth_pin_set"]?.reported == true
    SettingSection("Bluetooth Pairing & PIN") {
        SettingToggle("Pairing mode (allow new devices)", settings["bluetooth_pairable"], enabled) {
            onSetBool("bluetooth_pairable", it)
        }
        SettingToggle("Require Bluetooth PIN", settings["bluetooth_pin_enabled"], enabled) {
            onSetBool("bluetooth_pin_enabled", it)
        }
        Text(
            if (pinSet) "Bluetooth PIN: configured" else "Bluetooth PIN: not set (set 4-16 char PIN below)",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        OutlinedTextField(
            value = btPin,
            onValueChange = { btPin = it },
            label = { Text("Bluetooth PIN (4-16 chars)") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            enabled = enabled,
            modifier = Modifier.fillMaxWidth()
        )
        Button(
            onClick = { onSaveBluetoothPin(btPin); btPin = "" },
            enabled = enabled && btPin.length in 4..16,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Save Bluetooth PIN")
        }
    }
}

@Composable
private fun IntercomSection(
    model: ManagedSpeakerViewModel,
    device: SpeakerDevice,
    pttStreaming: Boolean,
    pttStatus: String,
    settings: Map<String, ManagedSetting>,
    lockedByPriority: Boolean,
    enabled: Boolean,
    online: Boolean,
    onTogglePtt: () -> Unit,
    onSetVolume: (String, Int) -> Unit
) {
    SettingSection("Push-to-Talk & AES67") {
        MicrophoneControls(model)
        Text(
            pttStatus,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (lockedByPriority && !pttStreaming) {
            Text(
                "Push-to-Talk locked during High-Priority playback (unlock Admin Mode to override)",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        }
        Button(
            onClick = onTogglePtt,
            enabled = pttStreaming || (enabled && online && !lockedByPriority),
            colors = if (pttStreaming) {
                ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
            } else {
                ButtonDefaults.buttonColors()
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(if (pttStreaming) "Stop Push-to-Talk" else "Push-to-Talk (Speak to Speakers)")
        }
        if (settings.containsKey("announcement_output")) {
            SettingMenu("Announcement output", settings["announcement_output"],
                SpeakerControlConstants.OUTPUT_OPTIONS + (1 to "Stereo linked"), enabled) {
                onSetVolume("announcement_output", it)
            }
        }
        SoftwareVolumeRow(device.id, "Phone push-to-talk volume", settings["volume_phone_ptt"], enabled && !pttStreaming) {
            onSetVolume("volume_phone_ptt", it)
        }
        Text("Phone push-to-talk uses the first level when you start talking. The external AES67 level is for a separate network microphone. During a call, use speaker volume to adjust the live announcement.",
            style = MaterialTheme.typography.bodySmall)
        SoftwareVolumeRow(device.id, "External AES67 microphone", settings["volume_aes67_mic"], enabled) {
            onSetVolume("volume_aes67_mic", it)
        }
    }
}

@Composable
private fun SoftwareVolumeRow(
    deviceId: String,
    label: String,
    setting: ManagedSetting?,
    enabled: Boolean,
    onCommit: (Int) -> Unit
) {
    if (setting == null) return
    val current = (setting.reported as? Number)?.toInt()?.coerceIn(0, 100) ?: 100
    var pos by remember(deviceId, label) { mutableStateOf(current.toFloat()) }
    var dragging by remember(deviceId, label) { mutableStateOf(false) }
    LaunchedEffect(current) { if (!dragging) pos = current.toFloat() }
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, style = MaterialTheme.typography.bodyMedium)
            Text("${pos.roundToInt()}%", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Slider(
            value = pos,
            onValueChange = {
                dragging = true
                pos = it
            },
            onValueChangeFinished = {
                dragging = false
                if (enabled) onCommit(pos.roundToInt())
            },
            valueRange = 0f..100f,
            enabled = enabled
        )
    }
}

@Composable
private fun WifiOnboardingSection(
    device: SpeakerDevice,
    net: NetworkStatusSnapshot?,
    enabled: Boolean,
    onSaveWifi: (String, String, String) -> Unit,
    onResetSoftAp: () -> Unit
) {
    var ssid by remember(device.id) { mutableStateOf(net?.ssid.orEmpty()) }
    var psk by remember(device.id) { mutableStateOf("") }
    var roomName by remember(device.id) { mutableStateOf(net?.deviceName.orEmpty()) }
    LaunchedEffect(net?.ssid, net?.deviceName) {
        if (ssid.isBlank() && !net?.ssid.isNullOrBlank()) {
            ssid = net?.ssid.orEmpty()
        }
        if (roomName.isBlank() && !net?.deviceName.isNullOrBlank()) {
            roomName = net?.deviceName.orEmpty()
        }
    }
    SettingSection("Wi-Fi & Onboarding") {
        if (net != null) {
            Text(
                "Mode: ${net.mode} | SSID: ${net.ssid.ifBlank { "(none)" }}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                "IP: ${net.wlanIp.ifBlank { net.apIp.ifBlank { device.host } }} | MAC: ${net.mac.ifBlank { device.mac.orEmpty() }}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            net.wifiRssiDbm?.let { rssi ->
                val pct = net.wifiSignalPct
                val noise = net.wifiNoiseDbm
                val quality = wifiSignalQualityLabel(rssi)
                val noisePart = if (noise != null) " | Noise $noise dBm" else ""
                Text(
                    if (pct != null) "Signal: $rssi dBm ($pct% · $quality)$noisePart" else "Signal: $rssi dBm ($quality)$noisePart",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (rssi < -75) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        OutlinedTextField(
            value = ssid,
            onValueChange = { ssid = it },
            label = { Text("Wi-Fi SSID") },
            singleLine = true,
            enabled = enabled,
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = psk,
            onValueChange = { psk = it },
            label = { Text("Change Wi-Fi Password (optional)") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            enabled = enabled,
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = roomName,
            onValueChange = { roomName = it },
            label = { Text("Speaker Name (optional)") },
            singleLine = true,
            enabled = enabled,
            modifier = Modifier.fillMaxWidth()
        )
        Button(
            onClick = { onSaveWifi(ssid, psk, roomName) },
            enabled = enabled && ssid.trim().isNotEmpty(),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Save & Connect Wi-Fi")
        }
        OutlinedButton(
            onClick = onResetSoftAp,
            enabled = enabled,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Reset to Onboarding SoftAP")
        }
    }
}

@Composable
private fun SpeakerNameSection(
    device: SpeakerDevice,
    net: NetworkStatusSnapshot?,
    enabled: Boolean,
    onSaveName: (String) -> Unit
) {
    val initial = net?.deviceName?.ifBlank { device.name } ?: device.name
    var nameInput by remember(device.id) { mutableStateOf(initial) }
    var edited by remember(device.id) { mutableStateOf(false) }
    LaunchedEffect(initial) {
        if (!edited && initial.isNotBlank()) {
            nameInput = initial
        }
    }
    SettingSection("Speaker Name") {
        Text(
            "Updates one universal name across AirPlay, Bluetooth, Google Cast, and Wi-Fi.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        OutlinedTextField(
            value = nameInput,
            onValueChange = {
                edited = true
                nameInput = it
            },
            label = { Text("Universal Speaker Name") },
            singleLine = true,
            enabled = enabled,
            modifier = Modifier.fillMaxWidth()
        )
        val trimmed = nameInput.trim()
        Button(
            onClick = {
                edited = false
                onSaveName(trimmed)
            },
            enabled = enabled && trimmed.isNotEmpty() && trimmed.length <= 48,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Save Speaker Name")
        }
    }
}

@Composable
private fun AdminAndSshSection(
    device: SpeakerDevice,
    admin: AdminStatusSnapshot?,
    enabled: Boolean,
    notice: String? = null,
    error: String? = null,
    onUnlock: (String) -> Unit,
    onLock: () -> Unit,
    onSetPassword: (String, String, Boolean?) -> Unit,
    onSetSsh: (Boolean) -> Unit,
    onSetManagementPin: (String) -> Unit
) {
    var unlockPw by remember(device.id) { mutableStateOf("") }
    var currentPw by remember(device.id) { mutableStateOf("") }
    var newPw by remember(device.id) { mutableStateOf("") }
    var newManagementPin by remember(device.id) { mutableStateOf("") }
    var disableSshOnSetup by remember(device.id) { mutableStateOf(false) }
    var showPasswordForm by remember(device.id) { mutableStateOf(false) }
    LaunchedEffect(notice) {
        if (notice?.startsWith("Management PIN updated") == true) {
            newManagementPin = ""
        }
    }

    SettingSection("Admin Mode & SSH") {
        if (admin == null) {
            Text(
                "Admin status unavailable (speaker may need latest firmware).",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            val adminStateLabel = when {
                !admin.passwordSet -> "Not configured (unrestricted)"
                admin.adminUnlocked -> "Unlocked"
                else -> "Locked"
            }
            val sshLabel = when {
                !admin.sshEnabled -> "Disabled"
                admin.sshRunning -> "Enabled & running"
                else -> "Enabled (stopped)"
            }
            Text(
                "Admin Mode: $adminStateLabel | SSH: $sshLabel",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            SettingRow("SSH access", sshLabel) {
                Switch(
                    checked = admin.sshEnabled,
                    onCheckedChange = onSetSsh,
                    enabled = enabled && (!admin.passwordSet || admin.adminUnlocked)
                )
            }
            if (admin.passwordSet) {
                if (admin.adminUnlocked) {
                    OutlinedButton(
                        onClick = onLock,
                        enabled = enabled,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Lock Admin Mode")
                    }
                } else {
                    OutlinedTextField(
                        value = unlockPw,
                        onValueChange = { unlockPw = it },
                        label = { Text("Admin password") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        enabled = enabled,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Button(
                        onClick = { onUnlock(unlockPw); unlockPw = "" },
                        enabled = enabled && unlockPw.isNotEmpty(),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Unlock Admin Mode")
                    }
                }
            }
            TextButton(
                onClick = { showPasswordForm = !showPasswordForm },
                enabled = enabled
            ) {
                Text(
                    when {
                        showPasswordForm -> "Hide Admin Password Setup"
                        admin.passwordSet -> "Change Admin Password"
                        else -> "Set Admin Password"
                    }
                )
            }
            if (showPasswordForm) {
                if (admin.passwordSet) {
                    OutlinedTextField(
                        value = currentPw,
                        onValueChange = { currentPw = it },
                        label = { Text("Current admin password") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        enabled = enabled,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                OutlinedTextField(
                    value = newPw,
                    onValueChange = { newPw = it },
                    label = { Text("New admin password (6-64 chars)") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    enabled = enabled,
                    modifier = Modifier.fillMaxWidth()
                )
                if (!admin.passwordSet) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(
                            checked = disableSshOnSetup,
                            onCheckedChange = { disableSshOnSetup = it },
                            enabled = enabled
                        )
                        Text("Also disable SSH", style = MaterialTheme.typography.bodySmall)
                    }
                }
                Button(
                    onClick = {
                        onSetPassword(
                            if (admin.passwordSet) currentPw else "",
                            newPw,
                            if (!admin.passwordSet && disableSshOnSetup) true else null
                        )
                        currentPw = ""
                        newPw = ""
                        showPasswordForm = false
                    },
                    enabled = enabled && newPw.length in 6..64 && (!admin.passwordSet || currentPw.isNotEmpty()),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(if (admin.passwordSet) "Save New Admin Password" else "Enable Admin Password")
                }
            }
            if (admin.passwordSet && admin.adminUnlocked) {
                Text(
                    "Management PIN (for pairing new clients)",
                    style = MaterialTheme.typography.labelLarge
                )
                OutlinedTextField(
                    value = newManagementPin,
                    onValueChange = { newManagementPin = it.filter { ch -> ch in '0'..'9' }.take(8) },
                    label = { Text("New Management PIN (8 digits)") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                        keyboardType = androidx.compose.ui.text.input.KeyboardType.NumberPassword
                    ),
                    enabled = enabled,
                    modifier = Modifier.fillMaxWidth()
                )
                if (newManagementPin.isNotEmpty() && newManagementPin.length < 8) {
                    Text(
                        "Enter all 8 digits (${newManagementPin.length}/8)",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                error?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                notice?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                }
                Button(
                    onClick = { onSetManagementPin(newManagementPin) },
                    enabled = enabled && newManagementPin.length == 8,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Save Management PIN")
                }
            } else if (!admin.passwordSet) {
                Text(
                    "Set an Admin password above to unlock changing the 8-digit Management PIN.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun SystemActionsSection(
    enabled: Boolean,
    onReboot: () -> Unit,
    onSoftwareReset: () -> Unit,
    onFactoryReset: () -> Unit
) {
    var pendingConfirm by remember { mutableStateOf<String?>(null) }

    SettingSection("System") {
        Text(
            "Reboot (or hold physical button 3s) cleanly restarts the speaker OS while keeping Wi-Fi and settings. " +
                "Software Reset (app/HA only) restores default audio/EQ/Bluetooth settings and restarts speakerd while keeping Wi-Fi and pairing. " +
                "Factory Reset (or hold physical button 10s) erases Wi-Fi, pairing, Admin password, and audio config and enters Lithe-Setup AP.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = { pendingConfirm = "reboot" },
                enabled = enabled,
                modifier = Modifier.weight(1f)
            ) {
                Text("Reboot")
            }
            OutlinedButton(
                onClick = { pendingConfirm = "software_reset" },
                enabled = enabled,
                modifier = Modifier.weight(1f)
            ) {
                Text("Software Reset")
            }
        }
        Button(
            onClick = { pendingConfirm = "factory_reset" },
            enabled = enabled,
            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Factory Reset (Wipe & Onboarding AP)")
        }
    }

    pendingConfirm?.let { action ->
        val title = when (action) {
            "factory_reset" -> "Confirm Destructive Factory Reset"
            "software_reset" -> "Confirm Software Reset"
            else -> "Confirm Reboot"
        }
        val body = when (action) {
            "factory_reset" -> "Erase Wi-Fi credentials, room name, client pairing tokens, Admin password, and all audio/Bluetooth settings, then enter Lithe-Setup onboarding AP? You will need to onboard and re-pair this speaker."
            "software_reset" -> "Reset audio, EQ, balance, Cast, and Bluetooth settings to defaults and restart speaker audio services? Saved Wi-Fi and pairing remain intact."
            else -> "Reboot this speaker now? Audio will pause for roughly 20–30 seconds while Linux restarts."
        }
        val confirmLabel = when (action) {
            "factory_reset" -> "Wipe & Factory Reset"
            "software_reset" -> "Software Reset"
            else -> "Reboot"
        }
        AlertDialog(
            onDismissRequest = { pendingConfirm = null },
            title = { Text(title) },
            text = { Text(body) },
            confirmButton = {
                TextButton(onClick = {
                    pendingConfirm = null
                    when (action) {
                        "factory_reset" -> onFactoryReset()
                        "software_reset" -> onSoftwareReset()
                        else -> onReboot()
                    }
                }) {
                    Text(confirmLabel)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingConfirm = null }) {
                    Text("Cancel")
                }
            }
        )
    }
}

@Composable
private fun PairingCard(
    device: SpeakerDevice,
    enabled: Boolean,
    error: String? = null,
    notice: String? = null,
    onPair: (String) -> Unit
) {
    var pin by remember(device.id) { mutableStateOf("") }
    SettingSection("Pair speaker controls") {
        Text("Enter the speaker's eight-digit management PIN. Home Assistant pairs separately.")
        OutlinedTextField(
            value = pin,
            onValueChange = { pin = it.filter { digit -> digit in '0'..'9' }.take(8) },
            label = { Text("Management PIN") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.NumberPassword),
            modifier = Modifier.fillMaxWidth()
        )
        if (pin.isNotEmpty() && pin.length < 8) {
            Text(
                "Enter all 8 digits (${pin.length}/8)",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        error?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
        notice?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
        }
        Button(enabled = enabled && pin.length == 8, onClick = { onPair(pin); pin = "" }) {
            Text(if (!enabled) "Pairing…" else if (error != null) "Retry" else "Pair")
        }
    }
}

@Composable
private fun SettingSection(title: String, content: @Composable () -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleLarge)
            content()
        }
    }
}

@Composable
private fun SettingMenu(name: String, setting: ManagedSetting?, values: Map<Int, String>, enabled: Boolean, set: (Int) -> Unit) {
    if (setting == null) return
    var expanded by remember { mutableStateOf(false) }
    val reported = (setting.reported as? Number)?.toInt()
    val desired = (setting.desired as? Number)?.toInt()
    SettingRow(name, settingSummary(setting, values[reported], values[desired])) {
        OutlinedButton(onClick = { expanded = true }, enabled = enabled) { Text("Change") }
        DropdownMenu(expanded = expanded && enabled, onDismissRequest = { expanded = false }) {
            values.forEach { (value, label) ->
                DropdownMenuItem(text = { Text(label) }, onClick = { expanded = false; set(value) })
            }
        }
    }
}

@Composable
private fun SettingToggle(name: String, setting: ManagedSetting?, enabled: Boolean, set: (Boolean) -> Unit) {
    if (setting == null) return
    fun label(value: Any?) = (value as? Boolean)?.let { if (it) "On" else "Off" }
    SettingRow(name, settingSummary(setting, label(setting.reported), label(setting.desired))) {
        if (setting.fresh && setting.reported is Boolean) {
            Switch(checked = setting.reported, onCheckedChange = set, enabled = enabled)
        } else {
            TextButton(onClick = { set(false) }, enabled = enabled) { Text("Off") }
            TextButton(onClick = { set(true) }, enabled = enabled) { Text("On") }
        }
    }
}

private fun settingSummary(setting: ManagedSetting, reported: String?, desired: String?): String {
    val observation = when {
        reported == null || !setting.fresh -> "Awaiting readback"
        setting.provenance.contains("simulat") -> "$reported | simulated"
        else -> reported
    }
    return if (desired != null && (reported != desired || !setting.fresh)) {
        "$observation | Requested $desired"
    } else {
        observation
    }
}

@Composable
private fun SettingRow(name: String, detail: String, controls: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(name)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        controls()
    }
}

@Composable
fun StockSpeakerRoomScreen(
    device: SpeakerDevice,
    cast: CastViewModel,
    modifier: Modifier = Modifier
) {
    val states by cast.speakerStates.collectAsStateWithLifecycle()
    val controlMessages by cast.controlMessages.collectAsStateWithLifecycle()
    val controlMsg = controlMessages[device.id]
    val full = states[device.id] ?: cast.defaultStateFor(device)
    val mcu = full.mcu
    var soundExpanded by remember(device.id) { mutableStateOf(false) }
    var renameText by remember(device.id) { mutableStateOf(full.name) }
    var sliderVal by remember(device.id) { mutableStateOf(full.volume.toFloat()) }
    var dragging by remember(device.id) { mutableStateOf(false) }

    LaunchedEffect(device.id) {
        cast.refreshSpeakerControls(device)
    }
    LaunchedEffect(full.volume) {
        if (!dragging) sliderVal = full.volume.toFloat().coerceIn(0f, 100f)
    }
    LaunchedEffect(full.name) {
        if (renameText.isBlank()) renameText = full.name
    }

    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item(key = "stock_status") {
            Text(
                "${device.host} | Stock Lithe | LUCI ${if (full.luciAvailable) "OK" else "offline"} | MCU ${full.mcuStatus}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (!controlMsg.isNullOrBlank()) {
            item(key = "stock_control_msg") {
                Text(
                    controlMsg,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (controlMsg.startsWith("Error", ignoreCase = true)) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.primary
                    }
                )
            }
        }
        item(key = "stock_volume") {
            SettingSection("Master Volume") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Slider(
                        value = sliderVal,
                        onValueChange = {
                            dragging = true
                            sliderVal = it
                        },
                        onValueChangeFinished = {
                            dragging = false
                            cast.setSpeakerMasterVolume(device, sliderVal.roundToInt())
                        },
                        valueRange = 0f..100f,
                        modifier = Modifier.weight(1f)
                    )
                    Text("${sliderVal.roundToInt()}%", style = MaterialTheme.typography.titleSmall)
                }
            }
        }
        item(key = "stock_inputs") {
            SettingSection("Inputs (Stock MCU)") {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = mcu.bluetoothAvailable,
                        onClick = { cast.setMcuSwitch(device, "bluetooth_available", !mcu.bluetoothAvailable) },
                        label = { Text("Bluetooth") },
                        modifier = Modifier.weight(1f)
                    )
                    FilterChip(
                        selected = mcu.auxAvailable,
                        onClick = { cast.setMcuSwitch(device, "aux_available", !mcu.auxAvailable) },
                        label = { Text("AUX") },
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
        item(key = "stock_sound") {
            ElevatedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Sound & EQ", style = MaterialTheme.typography.titleMedium)
                            val summary = buildList {
                                add(mcu.presetName)
                                if (mcu.loudness) add("Loudness")
                                if (mcu.nightMode) add("Night mode")
                            }.joinToString(" | ")
                            Text(summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        TextButton(onClick = { soundExpanded = !soundExpanded }) {
                            Text(if (soundExpanded) "Hide EQ" else "Edit EQ")
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = mcu.loudness,
                            onClick = { cast.setMcuSwitch(device, "loudness", !mcu.loudness) },
                            label = { Text("Loudness") }
                        )
                        FilterChip(
                            selected = mcu.nightMode,
                            onClick = { cast.setMcuSwitch(device, "night_mode", !mcu.nightMode) },
                            label = { Text("Night mode") }
                        )
                    }
                    if (soundExpanded) {
                        SimpleChoiceRow("EQ preset", mcu.presetName, SpeakerControlConstants.PRESET_OPTIONS) {
                            cast.setMcuPreset(device, it)
                        }
                        if (mcu.isToneLockedByPreset) {
                            val (pb, pm, pt) = PRESET_BANDS[mcu.presetIndex] ?: Triple(0, 0, 0)
                            Text("Using ${mcu.presetName} EQ (Bass ${"%+d".format(pb)}, Mid ${"%+d".format(pm)}, Treble ${"%+d".format(pt)}).", style = MaterialTheme.typography.bodySmall)
                        } else {
                            ToneEditor(listOf(mcu.bass, mcu.mid, mcu.treble), true) { field, value ->
                                cast.setMcuToneOrBalance(device, field, value)
                            }
                        }
                        SimpleChoiceRow("Balance", "%+d".format(mcu.balance), EQ_OPTIONS) { cast.setMcuToneOrBalance(device, "balance", it) }
                        SimpleChoiceRow("Output", mcu.outputName, SpeakerControlConstants.OUTPUT_OPTIONS) { cast.setMcuOutputMode(device, it) }
                    }
                }
            }
        }
        item(key = "stock_device") {
            SettingSection("Device") {
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    label = { Text("Speaker Name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { cast.renameSpeaker(device, renameText) },
                        enabled = renameText.isNotBlank(),
                        modifier = Modifier.weight(1f)
                    ) { Text("Rename") }
                    OutlinedButton(
                        onClick = { cast.restartSpeaker(device) },
                        modifier = Modifier.weight(1f)
                    ) { Text("Restart") }
                }
            }
        }
    }
}

@Composable
private fun SimpleChoiceRow(label: String, current: String, options: Map<Int, String>, onSelect: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    SettingRow(label, current) {
        TextButton(onClick = { open = true }) { Text("Change") }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEach { (value, text) ->
                DropdownMenuItem(text = { Text(text) }, onClick = { open = false; onSelect(value) })
            }
        }
    }
}

@Composable
fun HomeAssistantScreen(modifier: Modifier = Modifier) {
    LazyColumn(modifier = modifier, contentPadding = PaddingValues(20.dp)) {
        item {
            SettingSection("Connect from Home Assistant") {
                Text("Install the Lithe Speaker Controls integration on your Home Assistant server.")
                Text("Open Settings -> Devices & services and select the discovered speaker.")
                Text("Pair with the speaker's management PIN. Settings are read from the same speaker service used here.")
                Text("Casting phone audio stays on your Wi-Fi network.")
            }
        }
    }
}

internal fun formatBluetoothConnectionStatus(
    context: Context,
    speakerName: String,
    hw: HardwareAudioSnapshot?
): String? {
    if (hw == null || !hw.bluetoothConnected) return null
    val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    val targetMac = hw.bluetoothLocalAddr.trim()
    val targetName = speakerName.trim()
    val isThisDevice = runCatching {
        audioManager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)?.any { dev ->
            if (dev.type != AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) return@any false
            val devAddr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) dev.address else ""
            val devName = dev.productName?.toString()?.trim().orEmpty()
            (targetMac.isNotEmpty() && devAddr.equals(targetMac, ignoreCase = true)) ||
                (targetName.isNotEmpty() && devName.equals(targetName, ignoreCase = true))
        } == true
    }.getOrDefault(false)
    return formatBluetoothConnectionLabel(isThisDevice, hw)
}

internal fun formatBluetoothConnectionLabel(
    isThisDevice: Boolean,
    hw: HardwareAudioSnapshot?
): String? {
    if (hw == null || !hw.bluetoothConnected) return null
    if (isThisDevice) return "Connected via Bluetooth"
    val peer = hw.bluetoothPeerName.trim()
    return if (peer.isNotEmpty()) {
        "Connected via Bluetooth to $peer"
    } else {
        "Connected via Bluetooth"
    }
}

internal fun formatAirPlayNowPlayingLabel(hw: HardwareAudioSnapshot?): String? {
    if (hw == null) return null
    val client = hw.airplayClientName.trim()
    val track = listOf(hw.airplayTitle.trim(), hw.airplayArtist.trim())
        .filter { it.isNotEmpty() }
        .joinToString(" - ")
    if (!hw.airplayActive && client.isEmpty() && track.isEmpty()) return null
    return when {
        client.isNotEmpty() && track.isNotEmpty() -> "AirPlay: $client — $track"
        client.isNotEmpty() -> "AirPlay: $client connected"
        track.isNotEmpty() -> "AirPlay: $track"
        else -> "AirPlay session active"
    }
}

internal fun formatPriorityLockLabel(hw: HardwareAudioSnapshot?): String? {
    if (hw == null || !hw.isHighPriority) return null
    val owner = hw.priorityOwner.trim().ifEmpty { "Home Assistant" }
    val label = hw.priorityLabel.trim()
    return if (label.isNotEmpty()) {
        "High Priority: $owner — $label"
    } else {
        "High Priority: $owner"
    }
}

internal fun wifiSignalQualityLabel(rssiDbm: Int): String = when {
    rssiDbm >= -55 -> "Excellent"
    rssiDbm >= -67 -> "Good"
    rssiDbm >= -75 -> "Fair"
    else -> "Weak"
}
