package com.homeinfra.airplay2caster.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Speaker
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.homeinfra.airplay2caster.control.HardwareAudioSnapshot
import com.homeinfra.airplay2caster.data.SpeakerGroup
import com.homeinfra.airplay2caster.discovery.ConnectionState
import com.homeinfra.airplay2caster.discovery.SpeakerDevice
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val cast: CastViewModel by viewModels()
    private val management: ManagedSpeakerViewModel by viewModels()
    private var activeManagedRoom: SpeakerDevice? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            CasterTheme {
                SpeakerHome(
                    cast = cast,
                    management = management,
                    onActiveRoomChanged = { activeManagedRoom = it }
                )
            }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            val delta = when (event.keyCode) {
                KeyEvent.KEYCODE_VOLUME_UP -> 5
                KeyEvent.KEYCODE_VOLUME_DOWN -> -5
                else -> 0
            }
            if (delta != 0) {
                val room = activeManagedRoom
                if (room != null) {
                    if (room.speakerdPort != null) {
                        management.stepHardwareVolume(room, delta)
                    } else {
                        val cur = cast.speakerStates.value[room.id]?.volume ?: ((room.volume * 100f).roundToInt())
                        cast.setSpeakerMasterVolume(room, (cur + delta).coerceIn(0, 100))
                    }
                    return true
                }
                val playing = cast.speakers.value.filter { it.state == ConnectionState.PLAYING }
                if (playing.isNotEmpty()) {
                    var handled = false
                    for (sp in playing) {
                        if (sp.speakerdPort != null && management.rooms.value[sp.id]?.hardwareAudio != null) {
                            management.stepHardwareVolume(sp, delta)
                            handled = true
                        }
                    }
                    if (playing.any { it.speakerdPort == null || management.rooms.value[it.id]?.hardwareAudio == null }) {
                        cast.stepActiveVolumes(delta / 100f)
                        handled = true
                    }
                    if (handled) return true
                }
                if (cast.isPttActive.value) {
                    val selected = cast.pttTargets.value
                    val pttManaged = cast.speakers.value.filter {
                        it.speakerdPort != null && management.rooms.value[it.id]?.hardwareAudio != null &&
                            (selected == null || it.id in selected)
                    }
                    if (pttManaged.isNotEmpty()) {
                        pttManaged.forEach { management.stepHardwareVolume(it, delta) }
                        return true
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }
}

@Composable
fun CasterTheme(content: @Composable () -> Unit) {
    val colors = if (isSystemInDarkTheme()) {
        darkColorScheme(
            primary = Color(0xff99e4cc), onPrimary = Color(0xff00382d),
            background = Color(0xff101917), surface = Color(0xff101917),
            surfaceContainer = Color(0xff1b2824), primaryContainer = Color(0xff213e35),
            onPrimaryContainer = Color(0xffb9f0de)
        )
    } else {
        lightColorScheme(
            primary = Color(0xff086250), onPrimary = Color.White,
            background = Color(0xfff5f9f6), surface = Color(0xfff5f9f6),
            surfaceContainer = Color(0xffe9f1ed), primaryContainer = Color(0xffd0efe2),
            onPrimaryContainer = Color(0xff0a362b)
        )
    }
    MaterialTheme(colorScheme = colors, content = content)
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun SpeakerHome(
    cast: CastViewModel,
    management: ManagedSpeakerViewModel,
    onActiveRoomChanged: (SpeakerDevice?) -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val speakers by cast.speakers.collectAsStateWithLifecycle()
    ObserveManagedRooms(speakers, management)
    val pinDevice by cast.pinPromptDevice.collectAsStateWithLifecycle()
    var roomId by rememberSaveable { mutableStateOf<String?>(null) }
    val room = speakers.firstOrNull { it.id == roomId }
    LaunchedEffect(room) { onActiveRoomChanged(room) }
    var showRoomSettings by rememberSaveable(roomId) { mutableStateOf(false) }
    var showHomeAssistant by rememberSaveable { mutableStateOf(false) }
    var captureDenied by rememberSaveable { mutableStateOf(false) }
    val capture = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            cast.onProjectionGranted(result.resultCode, data)
        } else {
            cast.onProjectionDenied()
            captureDenied = true
        }
    }
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    val audioPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            val projection = context.getSystemService(MediaProjectionManager::class.java)
            capture.launch(projection.createScreenCaptureIntent())
        } else {
            cast.onProjectionDenied()
            captureDenied = true
        }
    }
    val pttTargets by cast.pttTargets.collectAsStateWithLifecycle()
    val isPttActive by cast.isPttActive.collectAsStateWithLifecycle()
    val pttStatus by cast.pttStatus.collectAsStateWithLifecycle()
    val speakerGroups by cast.speakerGroups.collectAsStateWithLifecycle()
    val allRooms by management.rooms.collectAsStateWithLifecycle()
    val batchPairingBusy by management.batchPairingBusy.collectAsStateWithLifecycle()
    val batchPairingStatus by management.batchPairingStatus.collectAsStateWithLifecycle()
    val updateInfo by cast.updateInfo.collectAsStateWithLifecycle()
    val updateBusy by cast.updateBusy.collectAsStateWithLifecycle()
    val updateProgress by cast.updateProgress.collectAsStateWithLifecycle()
    val updateMessage by cast.updateMessage.collectAsStateWithLifecycle()
    var showBatchPairDialog by rememberSaveable { mutableStateOf(false) }
    var showGroupEditor by rememberSaveable { mutableStateOf(false) }
    var editingGroup by remember { mutableStateOf<SpeakerGroup?>(null) }
    val pttPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) cast.togglePtt()
    }
    val requestProjectionCapture = remember {
        {
            captureDenied = false
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED) {
                val projection = context.getSystemService(MediaProjectionManager::class.java)
                capture.launch(projection.createScreenCaptureIntent())
            } else {
                audioPermission.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
    }
    val activeCount = remember(speakers) { speakers.count { it.state.isSending() } }
    val sortedSpeakers = remember(speakers) {
        speakers.sortedWith(compareBy<SpeakerDevice> { it.name.lowercase() }.thenBy { it.id })
    }
    val managedSpeakersList = remember(sortedSpeakers) {
        sortedSpeakers.filter {
            it.speakerdPort != null && it.speakerdDeviceId != null && it.speakerdFingerprint != null
        }
    }
    val unpairedManagedList = remember(managedSpeakersList, allRooms) {
        managedSpeakersList.filter { allRooms[it.id]?.paired != true }
    }

    BackHandler(roomId != null || showHomeAssistant) {
        if (showHomeAssistant) showHomeAssistant = false else roomId = null
    }
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(if (showHomeAssistant) "Home Assistant" else room?.name ?: "Speakers",
                        fontWeight = FontWeight.SemiBold)
                },
                navigationIcon = {
                    if (roomId != null || showHomeAssistant) {
                        IconButton(onClick = {
                            if (showHomeAssistant) showHomeAssistant = false else roomId = null
                        }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back to speakers") }
                    }
                },
                actions = {
                    if (room != null && !showHomeAssistant) {
                        IconButton(onClick = {
                            if (room.speakerdPort != null) {
                                scope.launch { management.refresh(room) }
                            } else {
                                cast.refreshSpeakerControls(room)
                            }
                        }) {
                            Icon(Icons.Default.Refresh, contentDescription = "Refresh speaker")
                        }
                        if (room.speakerdPort != null) {
                            IconButton(onClick = { showRoomSettings = true }) {
                                Icon(Icons.Default.Settings, contentDescription = "Speaker Settings")
                            }
                        }
                    } else if (roomId == null && !showHomeAssistant) {
                        if (managedSpeakersList.isNotEmpty()) {
                            IconButton(onClick = {
                                management.clearBatchPairingStatus()
                                showBatchPairDialog = true
                            }) {
                                Icon(Icons.Default.Key, contentDescription = "Pair multiple speakers")
                            }
                        }
                        IconButton(onClick = { cast.rescanSpeakers() }) {
                            Icon(Icons.Default.Refresh, contentDescription = "Refresh speakers")
                        }
                        TextButton(onClick = { showHomeAssistant = true }) { Text("Home Assistant") }
                    }
                }
            )
        }
    ) { insets ->
        when {
            showHomeAssistant -> HomeAssistantScreen(Modifier.padding(insets))
            room != null && room.speakerdPort != null -> ManagedRoomScreen(
                device = room,
                model = management,
                showSettingsSheet = showRoomSettings,
                onDismissSettings = { showRoomSettings = false },
                modifier = Modifier.padding(insets)
            )
            room != null -> StockSpeakerRoomScreen(
                device = room,
                cast = cast,
                modifier = Modifier.padding(insets)
            )
            roomId != null -> Text("Speaker is offline", Modifier.padding(insets).padding(24.dp))
            else -> LazyColumn(
                modifier = Modifier.padding(insets),
                contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                updateInfo?.let { info ->
                    item(key = "app_update_banner", contentType = "update") {
                        Card(
                            shape = RoundedCornerShape(20.dp),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer)
                        ) {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    "App Update Available (v${info.versionName})",
                                    style = MaterialTheme.typography.titleMedium
                                )
                                if (info.releaseNotes.isNotBlank()) {
                                    Text(
                                        info.releaseNotes.lineSequence().take(3).joinToString("\n"),
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }
                                updateProgress?.let { pct ->
                                    LinearProgressIndicator(
                                        progress = { (pct / 100f).coerceIn(0f, 1f) },
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    Text("Downloading APK: $pct%", style = MaterialTheme.typography.bodySmall)
                                }
                                if (!updateMessage.isNullOrBlank() && updateProgress == null) {
                                    Text(updateMessage!!, style = MaterialTheme.typography.bodySmall)
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(
                                        onClick = cast::downloadAndInstallUpdate,
                                        enabled = !updateBusy
                                    ) {
                                        Text(if (updateBusy) "Updating..." else "Download & Install")
                                    }
                                    TextButton(
                                        onClick = cast::dismissUpdate,
                                        enabled = !updateBusy
                                    ) {
                                        Text("Later")
                                    }
                                }
                            }
                        }
                    }
                }
                item(key = "phone_audio_card", contentType = "header") {
                    val sendingSpeakers = remember(sortedSpeakers) { sortedSpeakers.filter { it.state.isSending() } }
                    val activeGroup = buildList {
                        sendingSpeakers.forEach { sp ->
                            key(sp.id) {
                                val hw = if (sp.speakerdPort != null) managedRoomOverview(sp.id, management)?.hardwareAudio else null
                                val masterLinked = hw != null && (hw.outputMode !in listOf(null, 1, 4) || hw.channelsLinked)
                                val currentVol = if (masterLinked) hw!!.volume else (sp.volume * 100f).roundToInt()
                                add(Triple(sp, masterLinked, currentVol))
                            }
                        }
                    }
                    Card(
                        shape = RoundedCornerShape(24.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
                    ) {
                        Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Icon(Icons.Default.Cast, contentDescription = null)
                            Text("Phone audio", style = MaterialTheme.typography.headlineMedium)
                            Text(if (activeCount == 0) "Choose a speaker to listen."
                                else "$activeCount selected | Add another speaker to join the session.")
                            if (activeGroup.size >= 2) {
                                GroupVolumeControl(
                                    title = "Group volume",
                                    speakerVolumes = activeGroup.map { it.first.id to it.third },
                                    enabled = true,
                                    onApplyTargets = { targets ->
                                        activeGroup.forEach { (sp, useHw, _) ->
                                            val target = targets[sp.id] ?: return@forEach
                                            if (useHw) {
                                                management.setHardwareVolume(sp, target)
                                            } else {
                                                cast.setVolume(sp.id, target / 100f)
                                            }
                                        }
                                    }
                                )
                            }
                            if (activeCount > 0) Button(onClick = cast::stopAll) { Text("Stop casting") }
                            if (captureDenied) Text("Audio capture permission is needed to start casting.")
                            if (activeCount > 0 && Build.VERSION.SDK_INT >= 33 &&
                                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                                    android.content.pm.PackageManager.PERMISSION_GRANTED) {
                                TextButton(onClick = { notifications.launch(Manifest.permission.POST_NOTIFICATIONS) }) {
                                    Text("Enable notification controls")
                                }
                            }
                        }
                    }
                }
                if (sortedSpeakers.any { it.speakerdPort != null }) {
                    item(key = "multi_ptt_card", contentType = "ptt") {
                        val managedSpeakers = remember(sortedSpeakers) { sortedSpeakers.filter { it.speakerdPort != null } }
                        val managedIds = remember(managedSpeakers) { managedSpeakers.map { it.id }.toSet() }
                        val connectedPttSpeakers = remember(managedSpeakers, pttTargets) {
                            if (pttTargets == null) managedSpeakers else managedSpeakers.filter { it.id in pttTargets!! }
                        }
                        val selectedCount = connectedPttSpeakers.size
                        Card(
                            shape = RoundedCornerShape(20.dp),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
                        ) {
                            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text("Multi-Room Push-to-Talk", style = MaterialTheme.typography.titleMedium)
                                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                        TextButton(
                                            onClick = cast::selectAllPttTargets,
                                            enabled = !isPttActive && pttTargets != null,
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                                        ) { Text("All") }
                                        TextButton(
                                            onClick = cast::clearPttTargets,
                                            enabled = !isPttActive && selectedCount > 0,
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                                        ) { Text("Clear") }
                                    }
                                }
                                Text(
                                    pttStatus,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                FlowRow(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    managedSpeakers.forEach { sp ->
                                        val selected = pttTargets == null || sp.id in pttTargets!!
                                        FilterChip(
                                            selected = selected,
                                            onClick = { if (!isPttActive) cast.togglePttTarget(sp.id, managedIds) },
                                            enabled = !isPttActive,
                                            label = { Text(sp.name) }
                                        )
                                    }
                                }
                                val lockedPttTargets = buildList {
                                    connectedPttSpeakers.forEach { sp ->
                                        key(sp.id) {
                                            val ov = managedRoomOverview(sp.id, management)
                                            if (ov?.hardwareAudio?.isHighPriority == true && !ov.adminUnlocked) {
                                                add(sp)
                                            }
                                        }
                                    }
                                }
                                if (lockedPttTargets.isNotEmpty() && !isPttActive) {
                                    Text(
                                        "Push-to-Talk locked on ${lockedPttTargets.joinToString { it.name }} (High-Priority playback active)",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.error
                                    )
                                }
                                Button(
                                    onClick = {
                                        if (isPttActive || ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                                            android.content.pm.PackageManager.PERMISSION_GRANTED
                                        ) {
                                            cast.togglePtt()
                                        } else {
                                            pttPermission.launch(Manifest.permission.RECORD_AUDIO)
                                        }
                                    },
                                    enabled = isPttActive || (selectedCount > 0 && lockedPttTargets.isEmpty()),
                                    colors = if (isPttActive) {
                                        ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                                    } else {
                                        ButtonDefaults.buttonColors()
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(if (isPttActive) "Stop Push-to-Talk" else "Push-to-Talk ($selectedCount speaker(s))")
                                }
                                if (isPttActive && connectedPttSpeakers.isNotEmpty()) {
                                    val pttSpeakerStates = buildList {
                                        connectedPttSpeakers.forEach { sp ->
                                            key(sp.id) {
                                                add(sp to managedRoomOverview(sp.id, management)?.hardwareAudio)
                                            }
                                        }
                                    }
                                    val masterPairedPtt = pttSpeakerStates.mapNotNull { (sp, hw) ->
                                        if (hw != null && (hw.outputMode !in listOf(null, 1, 4) || hw.channelsLinked)) {
                                            sp to hw
                                        } else {
                                            null
                                        }
                                    }
                                    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                                    if (masterPairedPtt.size >= 2) {
                                        GroupVolumeControl(
                                            title = "Group PTT volume",
                                            speakerVolumes = masterPairedPtt.map { (sp, hw) -> sp.id to hw.volume },
                                            enabled = true,
                                            onApplyTargets = { targets ->
                                                masterPairedPtt.forEach { (sp, _) ->
                                                    targets[sp.id]?.let { management.setHardwareVolume(sp, it) }
                                                }
                                            }
                                        )
                                        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                                    }
                                    Text("Connected speaker volumes", style = MaterialTheme.typography.labelLarge)
                                    pttSpeakerStates.forEach { (sp, hwAudio) ->
                                        key(sp.id) {
                                            if (hwAudio != null) {
                                                val masterEnabled = hwAudio.outputMode !in listOf(null, 1, 4) ||
                                                    hwAudio.channelsLinked
                                                var level by remember(sp.id) { mutableFloatStateOf(hwAudio.volume.toFloat()) }
                                                var dragging by remember(sp.id) { mutableStateOf(false) }
                                                LaunchedEffect(hwAudio.volume) {
                                                    if (!dragging) level = hwAudio.volume.toFloat()
                                                }
                                                Column(
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                    modifier = Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState())
                ) {
                                                    Row(
                                                        modifier = Modifier.fillMaxWidth(),
                                                        verticalAlignment = Alignment.CenterVertically,
                                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                                    ) {
                                                        Text(
                                                            sp.name,
                                                            style = MaterialTheme.typography.bodyMedium,
                                                            modifier = Modifier.weight(1f)
                                                        )
                                                        OutlinedButton(
                                                            onClick = { management.stepHardwareVolume(sp, -5) },
                                                            enabled = masterEnabled,
                                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)
                                                        ) { Text("-") }
                                                        Text("${level.roundToInt()}%", style = MaterialTheme.typography.bodyMedium)
                                                        OutlinedButton(
                                                            onClick = { management.stepHardwareVolume(sp, 5) },
                                                            enabled = masterEnabled,
                                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)
                                                        ) { Text("+") }
                                                    }
                                                    Slider(
                                                        value = level,
                                                        onValueChange = {
                                                            dragging = true
                                                            level = it
                                                        },
                                                        onValueChangeFinished = {
                                                            dragging = false
                                                            management.setHardwareVolume(sp, level.roundToInt())
                                                        },
                                                        valueRange = 0f..100f,
                                                        enabled = masterEnabled
                                                    )
                                                }
                                            } else {
                                                Text(
                                                    "${sp.name}: Open Controls to pair for volume",
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                if (unpairedManagedList.size >= 2) {
                    item(key = "batch_pair_card", contentType = "batch_pair") {
                        Card(
                            shape = RoundedCornerShape(20.dp),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(16.dp),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text("Batch Management Pairing", style = MaterialTheme.typography.titleMedium)
                                    Text(
                                        "${unpairedManagedList.size} speakers need management pairing — enter the PIN once to pair them together.",
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }
                                Button(onClick = {
                                    management.clearBatchPairingStatus()
                                    showBatchPairDialog = true
                                }) {
                                    Text("Pair All")
                                }
                            }
                        }
                    }
                }
                if (sortedSpeakers.isNotEmpty() || speakerGroups.isNotEmpty()) {
                    item(key = "speaker_groups_card", contentType = "groups") {
                        Card(
                            shape = RoundedCornerShape(20.dp),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
                        ) {
                            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text("Speaker Groups", style = MaterialTheme.typography.titleMedium)
                                    TextButton(
                                        onClick = {
                                            editingGroup = null
                                            showGroupEditor = true
                                        },
                                        enabled = sortedSpeakers.isNotEmpty(),
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                                    ) {
                                        Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.padding(end = 4.dp))
                                        Text("New Group")
                                    }
                                }
                                if (speakerGroups.isEmpty()) {
                                    Text(
                                        "Create saved room groups to cast or stop multiple speakers with one tap.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                } else {
                                    speakerGroups.forEach { group ->
                                        key(group.id) {
                                            val onlineMembers = group.speakerIds.mapNotNull { id ->
                                                sortedSpeakers.firstOrNull { it.id == id }
                                            }
                                            val allSending = onlineMembers.isNotEmpty() &&
                                                onlineMembers.all { it.state.isSending() }
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Column(Modifier.weight(1f)) {
                                                    Text(group.name, style = MaterialTheme.typography.titleSmall)
                                                    val names = onlineMembers.joinToString(", ") { it.name }
                                                    Text(
                                                        if (onlineMembers.isEmpty()) "${group.speakerIds.size} saved speaker(s) (offline)"
                                                        else "${onlineMembers.size}/${group.speakerIds.size} online: $names",
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                                    )
                                                }
                                                IconButton(onClick = {
                                                    editingGroup = group
                                                    showGroupEditor = true
                                                }) {
                                                    Icon(Icons.Default.Edit, contentDescription = "Edit ${group.name}")
                                                }
                                                IconButton(onClick = { cast.deleteSpeakerGroup(group.id) }) {
                                                    Icon(Icons.Default.Delete, contentDescription = "Delete ${group.name}")
                                                }
                                                FilledTonalButton(
                                                    onClick = { cast.toggleGroupCast(group, requestProjectionCapture) },
                                                    enabled = onlineMembers.isNotEmpty()
                                                ) {
                                                    Text(if (allSending) "Stop" else "Cast")
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                if (sortedSpeakers.isEmpty()) {
                    item(key = "looking", contentType = "empty") { Text("Looking for speakers on this Wi-Fi network", Modifier.padding(4.dp)) }
                }
                items(
                    sortedSpeakers,
                    key = { it.id },
                    contentType = { "speaker" }
                ) { speaker ->
                    val latestSpeaker by rememberUpdatedState(speaker)
                    val roomOverview = managedRoomOverview(speaker.id, management)
                    val hardwareAudio = roomOverview?.hardwareAudio
                    val pttLive = isPttActive && speaker.speakerdPort != null &&
                        (pttTargets == null || speaker.id in pttTargets!!)
                    val btStatusLabel = remember(speaker.name, hardwareAudio?.bluetoothConnected,
                        hardwareAudio?.bluetoothPeerName, hardwareAudio?.bluetoothPeerAddr,
                        hardwareAudio?.bluetoothLocalAddr) {
                        formatBluetoothConnectionStatus(context, speaker.name, hardwareAudio)
                    }
                    val onToggle = remember(speaker.id) {
                        {
                            captureDenied = false
                            cast.toggleSpeaker(latestSpeaker) {
                                if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                                    android.content.pm.PackageManager.PERMISSION_GRANTED) {
                                    val projection = context.getSystemService(MediaProjectionManager::class.java)
                                    capture.launch(projection.createScreenCaptureIntent())
                                } else {
                                    audioPermission.launch(Manifest.permission.RECORD_AUDIO)
                                }
                            }
                        }
                    }
                    val onVolume = remember(speaker.id) { { v: Float -> cast.setVolume(speaker.id, v) } }
                    val onTrim = remember(speaker.id) { { t: Int -> cast.setSyncTrim(speaker.id, t) } }
                    val onManage = remember(speaker.id) { { roomId = speaker.id } }
                    val onHardwareVolume = remember(speaker.id) { { level: Int -> management.setHardwareVolume(latestSpeaker, level) } }
                    SpeakerCard(
                        device = speaker,
                        btStatusLabel = btStatusLabel,
                        onToggle = onToggle,
                        onVolume = onVolume,
                        onTrim = onTrim,
                        onManage = onManage,
                        roomOverview = roomOverview,
                        pttLive = pttLive,
                        hardwareAudio = hardwareAudio,
                        hardwareMasterEnabled = hardwareAudio?.outputMode !in listOf(null, 1, 4) ||
                            hardwareAudio?.channelsLinked != false,
                        onHardwareVolume = onHardwareVolume
                    )
                }
                item(key = "app_update_footer", contentType = "footer") {
                    Card(
                        shape = RoundedCornerShape(20.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(16.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    "LiFi V2 Controller v${cast.currentVersionName}",
                                    style = MaterialTheme.typography.titleSmall
                                )
                                Text(
                                    updateMessage ?: "Updates from GitHub (anonyplus/lithe-v2-android-app)",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            OutlinedButton(
                                onClick = { cast.checkForAppUpdate(manual = true) },
                                enabled = !updateBusy
                            ) {
                                Text(if (updateBusy) "Checking..." else "Check Updates")
                            }
                        }
                    }
                }
            }
        }
    }
    pinDevice?.let { device ->
        PinEntryDialog(device, onSubmit = { cast.submitPin(device, it) }, onDismiss = cast::dismissPinPrompt)
    }
    if (showBatchPairDialog) {
        BatchPairDialog(
            managedSpeakers = managedSpeakersList,
            unpairedIds = unpairedManagedList.map { it.id }.toSet(),
            busy = batchPairingBusy,
            statusMessage = batchPairingStatus,
            onPairSelected = { selected, pin -> management.pairMultiple(selected, pin) },
            onDismiss = { showBatchPairDialog = false }
        )
    }
    if (showGroupEditor) {
        SpeakerGroupDialog(
            initialGroup = editingGroup,
            speakers = sortedSpeakers,
            onSave = { name, ids ->
                cast.saveSpeakerGroup(editingGroup?.id, name, ids)
                showGroupEditor = false
                editingGroup = null
            },
            onDismiss = {
                showGroupEditor = false
                editingGroup = null
            }
        )
    }
}

@Composable
private fun BatchPairDialog(
    managedSpeakers: List<SpeakerDevice>,
    unpairedIds: Set<String>,
    busy: Boolean,
    statusMessage: String?,
    onPairSelected: (List<SpeakerDevice>, String) -> Unit,
    onDismiss: () -> Unit
) {
    var selectedIds by remember(managedSpeakers) {
        mutableStateOf(
            if (unpairedIds.isNotEmpty()) unpairedIds else managedSpeakers.map { it.id }.toSet()
        )
    }
    var pin by rememberSaveable { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("Pair Multiple Speakers") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Enter the 8-digit Management PIN once to pair all checked speakers (factory default: 12345678).",
                    style = MaterialTheme.typography.bodySmall
                )
                OutlinedTextField(
                    value = pin,
                    onValueChange = { pin = it.filter { ch -> ch in '0'..'9' }.take(8) },
                    label = { Text("8-digit Management PIN") },
                    singleLine = true,
                    enabled = !busy,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    modifier = Modifier.fillMaxWidth()
                )
                Column(
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                    modifier = Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState())
                ) {
                    managedSpeakers.forEach { sp ->
                        val checked = sp.id in selectedIds
                        val needsPair = sp.id in unpairedIds
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(
                                checked = checked,
                                enabled = !busy,
                                onCheckedChange = { isChecked ->
                                    selectedIds = if (isChecked) selectedIds + sp.id else selectedIds - sp.id
                                }
                            )
                            Text(
                                text = if (needsPair) "${sp.name} (Pair needed)" else "${sp.name} (Paired)",
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }
                    }
                }
                if (!statusMessage.isNullOrBlank()) {
                    Text(
                        text = statusMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val chosen = managedSpeakers.filter { it.id in selectedIds }
                    onPairSelected(chosen, pin)
                },
                enabled = !busy && selectedIds.isNotEmpty() && pin.length == 8
            ) {
                Text(if (busy) "Pairing..." else "Pair (${selectedIds.size})")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text("Close") }
        }
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SpeakerGroupDialog(
    initialGroup: SpeakerGroup?,
    speakers: List<SpeakerDevice>,
    onSave: (String, List<String>) -> Unit,
    onDismiss: () -> Unit
) {
    var name by rememberSaveable(initialGroup?.id) { mutableStateOf(initialGroup?.name ?: "") }
    var selectedIds by remember(initialGroup?.id) {
        mutableStateOf(initialGroup?.speakerIds?.toSet() ?: emptySet())
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initialGroup == null) "New Speaker Group" else "Edit Speaker Group") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Group name (e.g. Downstairs)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Text("Select speakers:", style = MaterialTheme.typography.labelLarge)
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    speakers.forEach { sp ->
                        val selected = sp.id in selectedIds
                        FilterChip(
                            selected = selected,
                            onClick = {
                                selectedIds = if (selected) selectedIds - sp.id else selectedIds + sp.id
                            },
                            label = { Text(sp.name) }
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onSave(name, selectedIds.toList()) },
                enabled = name.isNotBlank() && selectedIds.isNotEmpty()
            ) {
                Text("Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

internal fun ConnectionState.isSending() =
    this == ConnectionState.CONNECTING || this == ConnectionState.PLAYING || this == ConnectionState.RECONNECTING

@Composable
internal fun ObserveManagedRooms(speakers: List<SpeakerDevice>, management: ManagedSpeakerViewModel) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    speakers.forEach { speaker ->
        if (speaker.speakerdPort != null && speaker.speakerdDeviceId != null &&
            speaker.speakerdFingerprint != null) {
            key(speaker.id) {
                LaunchedEffect(speaker.host, speaker.speakerdPort, speaker.speakerdDeviceId,
                    speaker.speakerdFingerprint, lifecycle) {
                    lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                        management.observeEvents(speaker)
                    }
                }
            }
        }
    }
}

@Immutable
internal data class HomeRoomOverview(
    val online: Boolean = false,
    val paired: Boolean = false,
    val hardwareAudio: HardwareAudioSnapshot? = null,
    val activeSource: String? = null,
    val adminUnlocked: Boolean = false
)

private fun ManagementState?.toHomeOverview(): HomeRoomOverview? {
    val room = this ?: return null
    val audio = if (room.online) {
        room.hardwareAudio?.let { hw ->
            val setting = room.snapshot?.settings?.get("aux_available")?.takeIf { it.fresh }
            val aux = setting?.reported as? Boolean
            hw.copy(auxEnabled = aux ?: hw.auxEnabled)
        }
    } else {
        null
    }
    val activeSource = (room.snapshot?.source ?: audio?.source)?.takeIf { room.online }
    return HomeRoomOverview(
        online = room.online,
        paired = room.paired,
        hardwareAudio = audio,
        activeSource = activeSource,
        adminUnlocked = room.adminStatus?.adminUnlocked == true
    )
}

@Composable
internal fun managedRoomOverview(id: String, management: ManagedSpeakerViewModel): HomeRoomOverview? {
    val roomUpdates = remember(id, management) {
        management.rooms.map { rooms -> rooms[id].toHomeOverview() }.distinctUntilChanged()
    }
    return roomUpdates.collectAsStateWithLifecycle(
        initialValue = management.rooms.value[id].toHomeOverview()
    ).value
}

@Composable
internal fun managedRoomAudio(id: String, management: ManagedSpeakerViewModel): HardwareAudioSnapshot? =
    managedRoomOverview(id, management)?.hardwareAudio

@Composable
private fun GroupVolumeControl(
    title: String,
    speakerVolumes: List<Pair<String, Int>>,
    enabled: Boolean,
    onApplyTargets: (Map<String, Int>) -> Unit
) {
    val avg = remember(speakerVolumes) {
        if (speakerVolumes.isEmpty()) 0 else speakerVolumes.sumOf { it.second }.toFloat()
            .div(speakerVolumes.size).roundToInt()
    }
    var dragging by remember { mutableStateOf(false) }
    var sliderValue by remember { mutableFloatStateOf(avg.toFloat()) }
    var dragStartAvg by remember { mutableFloatStateOf(avg.toFloat()) }
    var dragStartMap by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }
    LaunchedEffect(avg) {
        if (!dragging) sliderValue = avg.toFloat()
    }
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(title, style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
            OutlinedButton(
                onClick = { onApplyTargets(speakerVolumes.toMap().mapValues { (_, v) -> (v - 5).coerceIn(0, 100) }) },
                enabled = enabled && speakerVolumes.isNotEmpty(),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)
            ) { Text("-") }
            Text("${sliderValue.roundToInt()}%", style = MaterialTheme.typography.bodyMedium)
            OutlinedButton(
                onClick = { onApplyTargets(speakerVolumes.toMap().mapValues { (_, v) -> (v + 5).coerceIn(0, 100) }) },
                enabled = enabled && speakerVolumes.isNotEmpty(),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)
            ) { Text("+") }
        }
        Slider(
            value = sliderValue,
            onValueChange = { next ->
                if (!dragging) {
                    dragging = true
                    dragStartAvg = avg.toFloat()
                    dragStartMap = speakerVolumes.toMap()
                }
                sliderValue = next
            },
            onValueChangeFinished = {
                dragging = false
                val delta = (sliderValue - dragStartAvg).roundToInt()
                val base = if (dragStartMap.isNotEmpty()) dragStartMap else speakerVolumes.toMap()
                onApplyTargets(base.mapValues { (_, v) -> (v + delta).coerceIn(0, 100) })
            },
            valueRange = 0f..100f,
            enabled = enabled && speakerVolumes.isNotEmpty()
        )
    }
}

@Composable
private fun StatusBadge(
    text: String,
    containerColor: Color,
    contentColor: Color
) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = containerColor,
        contentColor = contentColor
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SpeakerCard(
    device: SpeakerDevice,
    btStatusLabel: String? = null,
    onToggle: () -> Unit,
    onVolume: (Float) -> Unit,
    onTrim: (Int) -> Unit,
    onManage: (() -> Unit)? = null,
    roomOverview: HomeRoomOverview? = null,
    pttLive: Boolean = false,
    hardwareAudio: HardwareAudioSnapshot? = null,
    hardwareMasterEnabled: Boolean = true,
    onHardwareVolume: ((Int) -> Unit)? = null
) {
    val canPlay = device.airplayPort != null || device.raopPort != null
    val auxEnabled = hardwareAudio?.auxEnabled == true
    val managed = device.speakerdPort != null || device.capabilities.isLitheSpeaker
    val isHighPriority = hardwareAudio?.isHighPriority == true
    val airplayActive = hardwareAudio?.airplayActive == true
    val adminUnlocked = roomOverview?.adminUnlocked == true
    val priorityLockedForUser = isHighPriority && !adminUnlocked
    val airplayLockedForTakeover = airplayActive && !isHighPriority && !adminUnlocked && !device.state.isSending()
    val airplayLabel = remember(
        hardwareAudio?.airplayActive,
        hardwareAudio?.airplayClientName,
        hardwareAudio?.airplayTitle,
        hardwareAudio?.airplayArtist
    ) {
        formatAirPlayNowPlayingLabel(hardwareAudio)
    }
    val priorityLabel = remember(
        hardwareAudio?.priorityLevel,
        hardwareAudio?.priorityOwner,
        hardwareAudio?.priorityLabel
    ) {
        formatPriorityLockLabel(hardwareAudio)
    }
    var showTiming by rememberSaveable { mutableStateOf(false) }
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(Icons.Default.Speaker, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Column(Modifier.weight(1f)) {
                    Text(device.name, style = MaterialTheme.typography.titleMedium)
                    val detail = when (device.state) {
                        ConnectionState.DISCONNECTED -> if (!canPlay) "Management available" else if (managed) "Lithe | AirPlay" else "AirPlay"
                        ConnectionState.CONNECTING -> "Connecting..."
                        ConnectionState.PLAYING -> "Audio session connected"
                        ConnectionState.RECONNECTING -> "Reconnecting..."
                        ConnectionState.ERROR -> device.statusDetail.ifBlank { "Couldn't connect" }
                    }
                    Text(detail, style = MaterialTheme.typography.bodySmall,
                        color = if (device.state == ConnectionState.ERROR) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurfaceVariant)
                    if (priorityLabel != null) {
                        Text(
                            priorityLabel,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                    if (airplayLabel != null) {
                        Text(
                            airplayLabel,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    if (btStatusLabel != null) {
                        Text(
                            btStatusLabel,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
                if (managed && onManage != null) {
                    IconButton(onClick = onManage) { Icon(Icons.Default.Tune, "Settings for ${device.name}") }
                }
            }
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                if (managed) {
                    if (roomOverview != null) {
                        when {
                            !roomOverview.online -> StatusBadge(
                                "Offline",
                                MaterialTheme.colorScheme.surfaceVariant,
                                MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            !roomOverview.paired -> StatusBadge(
                                "Pair needed",
                                MaterialTheme.colorScheme.secondaryContainer,
                                MaterialTheme.colorScheme.onSecondaryContainer
                            )
                            else -> StatusBadge(
                                "Online",
                                MaterialTheme.colorScheme.secondaryContainer,
                                MaterialTheme.colorScheme.onSecondaryContainer
                            )
                        }
                    }
                    if (auxEnabled) {
                        StatusBadge(
                            "AUX On",
                            MaterialTheme.colorScheme.errorContainer,
                            MaterialTheme.colorScheme.onErrorContainer
                        )
                    }
                    if (pttLive) {
                        StatusBadge(
                            "PTT Live",
                            MaterialTheme.colorScheme.tertiaryContainer,
                            MaterialTheme.colorScheme.onTertiaryContainer
                        )
                    }
                    if (isHighPriority) {
                        StatusBadge(
                            "High Priority",
                            MaterialTheme.colorScheme.errorContainer,
                            MaterialTheme.colorScheme.onErrorContainer
                        )
                    }
                    if (airplayActive && device.state != ConnectionState.PLAYING) {
                        StatusBadge(
                            "AirPlay",
                            MaterialTheme.colorScheme.primaryContainer,
                            MaterialTheme.colorScheme.onPrimaryContainer
                        )
                    }
                    if (hardwareAudio?.bluetoothConnected == true) {
                        StatusBadge(
                            "BT",
                            MaterialTheme.colorScheme.primaryContainer,
                            MaterialTheme.colorScheme.onPrimaryContainer
                        )
                    }
                    if (device.state == ConnectionState.PLAYING) {
                        StatusBadge(
                            "Casting",
                            MaterialTheme.colorScheme.primaryContainer,
                            MaterialTheme.colorScheme.onPrimaryContainer
                        )
                    }
                    if (hardwareAudio?.outputMode == 1 && !hardwareAudio.channelsLinked) {
                        StatusBadge(
                            "Split L/R",
                            MaterialTheme.colorScheme.surfaceVariant,
                            MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    hardwareAudio?.wifiRssiDbm?.let { rssi ->
                        val (bg, fg) = when {
                            rssi >= -67 -> MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer
                            rssi >= -75 -> MaterialTheme.colorScheme.tertiaryContainer to MaterialTheme.colorScheme.onTertiaryContainer
                            else -> MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
                        }
                        StatusBadge("Wi-Fi $rssi dBm", bg, fg)
                    }
                } else {
                    StatusBadge(
                        "Stock",
                        MaterialTheme.colorScheme.surfaceVariant,
                        MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (device.state == ConnectionState.PLAYING) {
                        StatusBadge(
                            "Casting",
                            MaterialTheme.colorScheme.primaryContainer,
                            MaterialTheme.colorScheme.onPrimaryContainer
                        )
                    }
                }
            }
            if (auxEnabled) {
                Text("AUX is enabled. Turn it off to use AirPlay or Bluetooth.",
                    style = MaterialTheme.typography.bodySmall)
            } else if (priorityLockedForUser) {
                Text(
                    "High-priority playback active — locked for everyone (unlock Admin Mode in Controls to override).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            } else if (airplayLockedForTakeover) {
                Text(
                    "AirPlay session active on another device — unlock Admin Mode in Controls to take over.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            val useHardwareMaster = hardwareAudio != null && onHardwareVolume != null
            LaunchedEffect(device.id, device.state, useHardwareMaster) {
                if (useHardwareMaster && device.state == ConnectionState.PLAYING && device.volume < 0.99f) {
                    onVolume(1.0f)
                }
            }
            if (canPlay || device.state.isSending()) {
                val buttonEnabled = if (device.state.isSending()) {
                    !priorityLockedForUser
                } else {
                    !auxEnabled && !priorityLockedForUser && !airplayLockedForTakeover
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    FilledTonalButton(onClick = onToggle, enabled = buttonEnabled) {
                        Text(when {
                            device.state == ConnectionState.ERROR -> "Retry"
                            device.state.isSending() -> "Disconnect"
                            else -> "Cast here"
                        })
                    }
                    if (managed && onManage != null) {
                        OutlinedButton(onClick = onManage) {
                            Text("Controls")
                        }
                    }
                    if (device.state == ConnectionState.PLAYING && !useHardwareMaster) {
                        Slider(value = device.volume, onValueChange = onVolume, modifier = Modifier.weight(1f))
                        Text("${(device.volume * 100).roundToInt()}%")
                    }
                }
            } else if (managed && onManage != null) {
                OutlinedButton(onClick = onManage) {
                    Text("Open Controls")
                }
            }
            if (useHardwareMaster) {
                val hwVol = hardwareAudio!!.volume
                var level by remember(device.id) { mutableFloatStateOf(hwVol.toFloat()) }
                var dragging by remember(device.id) { mutableStateOf(false) }
                LaunchedEffect(hwVol) {
                    if (!dragging) level = hwVol.toFloat()
                }
                Text("Master volume ${level.roundToInt()}%", style = MaterialTheme.typography.bodySmall)
                Slider(
                    value = level,
                    onValueChange = {
                        dragging = true
                        level = it
                    },
                    onValueChangeFinished = {
                        dragging = false
                        onHardwareVolume!!(level.roundToInt())
                    },
                    valueRange = 0f..100f,
                    enabled = hardwareMasterEnabled
                )
            }
            if (device.state == ConnectionState.PLAYING) {
                TextButton(onClick = { showTiming = !showTiming }) { Text("Speaker timing") }
                if (showTiming) {
                    Text("Offset  ${device.syncTrimMs} ms", style = MaterialTheme.typography.bodySmall)
                    Slider(value = device.syncTrimMs.toFloat(), onValueChange = { onTrim(it.roundToInt()) },
                        valueRange = -100f..200f)
                }
            }
        }
    }
}
