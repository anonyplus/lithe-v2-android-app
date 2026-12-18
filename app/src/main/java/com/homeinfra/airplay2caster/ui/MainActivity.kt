package com.homeinfra.airplay2caster.ui

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Speaker
import androidx.compose.material.icons.filled.SpeakerGroup
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.ViewAgenda
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.homeinfra.airplay2caster.control.HardwareAudioSnapshot
import com.homeinfra.airplay2caster.data.SpeakerGroup
import com.homeinfra.airplay2caster.data.sortSpeakersByCustomOrder
import com.homeinfra.airplay2caster.discovery.ConnectionState
import com.homeinfra.airplay2caster.discovery.SpeakerDevice
import com.homeinfra.airplay2caster.engine.QuickNotificationHelper
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

private enum class HomeTab(val label: String) {
    SPEAKERS("Speakers"),
    GROUPS("Groups"),
    INTERCOM("Intercom")
}

internal fun resolveSpeakerColumns(preferred: Int, screenWidthDp: Int): Int {
    if (preferred in 1..5) return preferred
    return when {
        screenWidthDp >= 1100 -> 5
        screenWidthDp >= 840 -> 4
        screenWidthDp >= 600 -> 3
        else -> 2
    }
}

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
            primary = Color(0xff8be6c8), onPrimary = Color(0xff00382c),
            background = Color(0xff0b1110), surface = Color(0xff0b1110),
            surfaceContainer = Color(0xff141f1d), surfaceContainerHigh = Color(0xff1b2a27),
            primaryContainer = Color(0xff173b32), onPrimaryContainer = Color(0xffb9f0de),
            outlineVariant = Color(0xff233632)
        )
    } else {
        lightColorScheme(
            primary = Color(0xff086250), onPrimary = Color.White,
            background = Color(0xfff4f8f6), surface = Color(0xfff4f8f6),
            surfaceContainer = Color(0xffffffff), surfaceContainerHigh = Color(0xffe9f1ed),
            primaryContainer = Color(0xffd0efe2), onPrimaryContainer = Color(0xff0a362b),
            outlineVariant = Color(0xffd7e3de)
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
    var selectedTabOrdinal by rememberSaveable { mutableIntStateOf(HomeTab.SPEAKERS.ordinal) }
    val selectedTab = HomeTab.entries.getOrElse(selectedTabOrdinal) { HomeTab.SPEAKERS }
    var showRoomSettings by rememberSaveable(roomId) { mutableStateOf(false) }
    var showHomeAssistant by rememberSaveable { mutableStateOf(false) }
    var showAppSettings by rememberSaveable { mutableStateOf(false) }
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
    var hasNotifPermission by remember { mutableStateOf(QuickNotificationHelper.canPostNotifications(context)) }
    val notifLifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(notifLifecycle, context) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasNotifPermission = QuickNotificationHelper.canPostNotifications(context)
                if (hasNotifPermission && cast.quickNotificationEnabled.value) {
                    cast.setQuickNotificationEnabled(true)
                }
            }
        }
        notifLifecycle.addObserver(observer)
        onDispose { notifLifecycle.removeObserver(observer) }
    }
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasNotifPermission = QuickNotificationHelper.canPostNotifications(context)
        if (granted || hasNotifPermission) {
            val posted = cast.setQuickNotificationEnabled(true)
            Toast.makeText(
                context,
                if (posted) "Quick-access notification enabled" else "Enable app notifications in Android Settings",
                Toast.LENGTH_SHORT
            ).show()
        } else {
            Toast.makeText(context, "Notification permission denied", Toast.LENGTH_SHORT).show()
        }
    }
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
    val quickNotifEnabled by cast.quickNotificationEnabled.collectAsStateWithLifecycle()
    val speakerLayoutColumns by cast.speakerLayoutColumns.collectAsStateWithLifecycle()
    val speakerOrder by cast.speakerOrder.collectAsStateWithLifecycle()
    val screenWidthDp = LocalConfiguration.current.screenWidthDp
    val effectiveColumns = resolveSpeakerColumns(speakerLayoutColumns, screenWidthDp)
    val pairedRoomIds by management.pairedRoomIds.collectAsStateWithLifecycle()
    val batchPairingBusy by management.batchPairingBusy.collectAsStateWithLifecycle()
    val batchPairingStatus by management.batchPairingStatus.collectAsStateWithLifecycle()
    val autoCheckUpdates by cast.autoCheckUpdates.collectAsStateWithLifecycle(true)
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
                PackageManager.PERMISSION_GRANTED
            ) {
                val projection = context.getSystemService(MediaProjectionManager::class.java)
                capture.launch(projection.createScreenCaptureIntent())
            } else {
                audioPermission.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
    }
    val activeCount = remember(speakers) { speakers.count { it.state.isSending() } }
    val sortedSpeakers = remember(speakers, speakerOrder) {
        sortSpeakersByCustomOrder(speakers, speakerOrder)
    }
    val managedSpeakersList = remember(sortedSpeakers) {
        sortedSpeakers.filter {
            it.speakerdPort != null && it.speakerdDeviceId != null && it.speakerdFingerprint != null
        }
    }
    val unpairedManagedList = remember(managedSpeakersList, pairedRoomIds) {
        managedSpeakersList.filter { it.id !in pairedRoomIds }
    }

    val isSubScreen = roomId != null || showHomeAssistant
    BackHandler(isSubScreen) {
        if (showHomeAssistant) showHomeAssistant = false else roomId = null
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        when {
                            showHomeAssistant -> "Home Assistant"
                            room != null -> room.name
                            else -> "Lithe Open"
                        },
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                navigationIcon = {
                    if (isSubScreen) {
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
                    } else if (!isSubScreen) {
                        if (selectedTab == HomeTab.SPEAKERS) {
                            IconButton(onClick = {
                                val next = if (effectiveColumns == 1) 0 else 1
                                cast.setSpeakerLayoutColumns(next)
                            }) {
                                Icon(
                                    imageVector = if (effectiveColumns == 1) Icons.Default.GridView else Icons.Default.ViewAgenda,
                                    contentDescription = if (effectiveColumns == 1) "Switch to grid view" else "Switch to list view"
                                )
                            }
                        }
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
                        IconButton(onClick = { showAppSettings = true }) {
                            Icon(Icons.Default.Settings, contentDescription = "App Settings")
                        }
                    }
                }
            )
        },
        bottomBar = {
            if (!isSubScreen) {
                NavigationBar {
                    NavigationBarItem(
                        selected = selectedTab == HomeTab.SPEAKERS,
                        onClick = { selectedTabOrdinal = HomeTab.SPEAKERS.ordinal },
                        icon = { Icon(Icons.Default.Speaker, contentDescription = null) },
                        label = {
                            Text(
                                if (activeCount > 0) "Speakers ($activeCount)" else "Speakers"
                            )
                        }
                    )
                    NavigationBarItem(
                        selected = selectedTab == HomeTab.GROUPS,
                        onClick = { selectedTabOrdinal = HomeTab.GROUPS.ordinal },
                        icon = { Icon(Icons.Default.SpeakerGroup, contentDescription = null) },
                        label = {
                            Text(
                                if (speakerGroups.isNotEmpty()) "Groups (${speakerGroups.size})" else "Groups"
                            )
                        }
                    )
                    NavigationBarItem(
                        selected = selectedTab == HomeTab.INTERCOM,
                        onClick = { selectedTabOrdinal = HomeTab.INTERCOM.ordinal },
                        icon = { Icon(Icons.Default.Mic, contentDescription = null) },
                        label = {
                            Text(if (isPttActive) "Intercom • Live" else "Intercom")
                        }
                    )
                }
            }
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
            selectedTab == HomeTab.SPEAKERS -> SpeakersGridTab(
                insets = insets,
                cast = cast,
                management = management,
                sortedSpeakers = sortedSpeakers,
                columns = effectiveColumns,
                screenWidthDp = screenWidthDp,
                unpairedCount = unpairedManagedList.size,
                activeCount = activeCount,
                isPttActive = isPttActive,
                pttTargets = pttTargets,
                captureDenied = captureDenied,
                updateInfo = updateInfo,
                updateBusy = updateBusy,
                updateProgress = updateProgress,
                updateMessage = updateMessage,
                onRequestNotificationPermission = {
                    if (Build.VERSION.SDK_INT >= 33) {
                        notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                },
                onRequestProjection = requestProjectionCapture,
                onOpenRoom = { roomId = it },
                onOpenBatchPair = {
                    management.clearBatchPairingStatus()
                    showBatchPairDialog = true
                },
                onReorderSpeakers = { cast.saveSpeakerOrder(it) }
            )
            selectedTab == HomeTab.GROUPS -> GroupsTab(
                insets = insets,
                cast = cast,
                sortedSpeakers = sortedSpeakers,
                speakerGroups = speakerGroups,
                onNewGroup = {
                    editingGroup = null
                    showGroupEditor = true
                },
                onEditGroup = { group ->
                    editingGroup = group
                    showGroupEditor = true
                },
                onRequestProjection = requestProjectionCapture
            )
            selectedTab == HomeTab.INTERCOM -> IntercomTab(
                insets = insets,
                cast = cast,
                management = management,
                sortedSpeakers = sortedSpeakers,
                speakerGroups = speakerGroups,
                isPttActive = isPttActive,
                pttTargets = pttTargets,
                pttStatus = pttStatus,
                onRequestMicAndToggle = {
                    if (isPttActive || ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                        PackageManager.PERMISSION_GRANTED
                    ) {
                        cast.togglePtt()
                    } else {
                        pttPermission.launch(Manifest.permission.RECORD_AUDIO)
                    }
                }
            )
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
            results = batchPairingStatus,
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
    if (showAppSettings) {
        AppSettingsDialog(
            versionName = cast.currentVersionName,
            autoCheckUpdates = autoCheckUpdates,
            onAutoCheckUpdates = cast::setAutoCheckUpdates,
            quickNotifEnabled = quickNotifEnabled,
            hasNotifPermission = hasNotifPermission,
            layoutColumns = speakerLayoutColumns,
            screenWidthDp = screenWidthDp,
            hasCustomSpeakerOrder = speakerOrder.isNotEmpty(),
            unpairedCount = unpairedManagedList.size,
            updateBusy = updateBusy,
            updateMessage = updateMessage,
            hasPendingUpdate = updateInfo != null,
            onSelectLayoutColumns = { cast.setSpeakerLayoutColumns(it) },
            onResetSpeakerOrder = { cast.resetSpeakerOrder() },
            onToggleQuickNotif = { enable ->
                if (enable) {
                    hasNotifPermission = QuickNotificationHelper.canPostNotifications(context)
                    if (!hasNotifPermission && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                        PackageManager.PERMISSION_GRANTED
                    ) {
                        notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else {
                        val posted = cast.setQuickNotificationEnabled(true)
                        Toast.makeText(
                            context,
                            if (posted) "Quick-access notification enabled"
                            else "Allow notifications for Lithe Open in Android Settings",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                } else {
                    cast.setQuickNotificationEnabled(false)
                    Toast.makeText(context, "Quick-access notification turned off", Toast.LENGTH_SHORT).show()
                }
            },
            onOpenBatchPair = {
                showAppSettings = false
                management.clearBatchPairingStatus()
                showBatchPairDialog = true
            },
            onOpenHomeAssistant = {
                showAppSettings = false
                showHomeAssistant = true
            },
            onCheckUpdate = { cast.checkForAppUpdate(manual = true) },
            onInstallUpdate = {
                showAppSettings = false
                cast.downloadAndInstallUpdate()
            },
            onDismiss = { showAppSettings = false }
        )
    }
}

@Composable
private fun SpeakersGridTab(
    insets: PaddingValues,
    cast: CastViewModel,
    management: ManagedSpeakerViewModel,
    sortedSpeakers: List<SpeakerDevice>,
    columns: Int,
    screenWidthDp: Int,
    unpairedCount: Int,
    activeCount: Int,
    isPttActive: Boolean,
    pttTargets: Set<String>?,
    captureDenied: Boolean,
    updateInfo: com.homeinfra.airplay2caster.update.AppUpdateInfo?,
    updateBusy: Boolean,
    updateProgress: Int?,
    updateMessage: String?,
    onRequestNotificationPermission: () -> Unit,
    onRequestProjection: () -> Unit,
    onOpenRoom: (String) -> Unit,
    onOpenBatchPair: () -> Unit,
    onReorderSpeakers: (List<String>) -> Unit
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val haptics = LocalHapticFeedback.current
    val horizontalPad = if (columns >= 2) 10.dp else 14.dp
    val gridGap = if (columns >= 3 && screenWidthDp < 600) 6.dp else if (columns >= 2) 8.dp else 10.dp
    val compactGrid = columns >= 3 && screenWidthDp < 600
    val horizontalPadPx = with(density) { horizontalPad.toPx() }
    val gridState = rememberLazyGridState()
    var dragOrderedIds by remember { mutableStateOf<List<String>?>(null) }
    val displaySpeakers = remember(sortedSpeakers, dragOrderedIds) {
        val overrideOrder = dragOrderedIds
        if (overrideOrder == null) sortedSpeakers else sortSpeakersByCustomOrder(sortedSpeakers, overrideOrder)
    }
    val validSpeakerIds = remember(displaySpeakers) { displaySpeakers.map { it.id }.toSet() }
    val currentValidSpeakerIds by rememberUpdatedState(validSpeakerIds)
    val dragDropState = rememberSpeakerGridDragDropState(
        gridState = gridState,
        horizontalContentPaddingPx = horizontalPadPx,
        validSpeakerIds = validSpeakerIds,
        onDragStart = {
            dragOrderedIds = sortedSpeakers.map { it.id }
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        },
        onMove = { fromId, toId ->
            val currentOrder = dragOrderedIds ?: sortedSpeakers.map { it.id }
            val fromIndex = currentOrder.indexOf(fromId)
            val toIndex = currentOrder.indexOf(toId)
            if (fromIndex >= 0 && toIndex >= 0 && fromIndex != toIndex) {
                val mutable = currentOrder.toMutableList()
                val moved = mutable.removeAt(fromIndex)
                mutable.add(toIndex, moved)
                dragOrderedIds = mutable
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            }
        },
        onDragEnd = {
            val reordered = dragOrderedIds
            dragOrderedIds = null
            if (reordered != null && reordered != sortedSpeakers.map { it.id }) {
                onReorderSpeakers(reordered)
            }
        }
    )
    LazyVerticalGrid(
        columns = GridCells.Fixed(columns.coerceIn(1, 5)),
        state = gridState,
        modifier = Modifier
            .padding(insets)
            .pointerInput(dragDropState, columns) {
                detectDragGesturesAfterLongPress(
                    onDragStart = { offset ->
                        dragDropState.onDragStart(offset, currentValidSpeakerIds)
                    },
                    onDrag = { change, dragAmount ->
                        if (dragDropState.isDragging) {
                            change.consume()
                            dragDropState.onDrag(dragAmount, currentValidSpeakerIds)
                        }
                    },
                    onDragEnd = { dragDropState.onDragEndOrCancel() },
                    onDragCancel = { dragDropState.onDragEndOrCancel() }
                )
            },
        contentPadding = PaddingValues(start = horizontalPad, end = horizontalPad, top = 8.dp, bottom = 20.dp),
        horizontalArrangement = Arrangement.spacedBy(gridGap),
        verticalArrangement = Arrangement.spacedBy(gridGap)
    ) {
        updateInfo?.let { info ->
            item(key = "app_update_banner", span = { GridItemSpan(maxLineSpan) }) {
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
                            Text(updateMessage, style = MaterialTheme.typography.bodySmall)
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

        if (activeCount > 0 || captureDenied) {
            item(key = "active_cast_bar", span = { GridItemSpan(maxLineSpan) }) {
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
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
                ) {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(Icons.Default.Cast, contentDescription = null)
                                Text(
                                    if (activeCount == 0) "Audio capture denied"
                                    else "Casting to $activeCount speaker${if (activeCount == 1) "" else "s"}",
                                    style = MaterialTheme.typography.titleMedium
                                )
                            }
                            if (activeCount > 0) {
                                FilledTonalButton(onClick = cast::stopAll) {
                                    Text("Stop All")
                                }
                            }
                        }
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
                        if (captureDenied) {
                            Text(
                                "Audio capture permission is needed to start casting.",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        if (activeCount > 0 && Build.VERSION.SDK_INT >= 33 &&
                            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                            PackageManager.PERMISSION_GRANTED
                        ) {
                            TextButton(onClick = onRequestNotificationPermission) {
                                Text("Enable notification controls")
                            }
                        }
                    }
                }
            }
        }

        if (unpairedCount >= 2) {
            item(key = "batch_pair_card", span = { GridItemSpan(maxLineSpan) }) {
                Card(
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(14.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("Batch Management Pairing", style = MaterialTheme.typography.titleSmall)
                            Text(
                                "$unpairedCount speakers need pairing — enter the PIN once.",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        Button(onClick = onOpenBatchPair) {
                            Text("Pair All")
                        }
                    }
                }
            }
        }

        if (displaySpeakers.isEmpty()) {
            item(key = "looking", span = { GridItemSpan(maxLineSpan) }) {
                Text(
                    "Looking for speakers on this Wi-Fi network...",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(12.dp)
                )
            }
        }

        gridItems(
            displaySpeakers,
            key = { it.id },
            contentType = { if (columns == 1) "speaker_list" else "speaker_grid" }
        ) { speaker ->
            val latestSpeaker by rememberUpdatedState(speaker)
            val isDragged = dragDropState.draggingKey == speaker.id
            val roomOverview = managedRoomOverview(speaker.id, management)
            val hardwareAudio = roomOverview?.hardwareAudio
            val pttLive = isPttActive && speaker.speakerdPort != null &&
                (pttTargets == null || speaker.id in pttTargets)
            val onToggle = remember(speaker.id) {
                { cast.toggleSpeaker(latestSpeaker, onRequestProjection) }
            }
            val onVolume = remember(speaker.id) { { v: Float -> cast.setVolume(speaker.id, v) } }
            val onTrim = remember(speaker.id) { { t: Int -> cast.setSyncTrim(speaker.id, t) } }
            val onManage = remember(speaker.id) { { onOpenRoom(speaker.id) } }
            val onHardwareVolume = remember(speaker.id) {
                { level: Int -> management.setHardwareVolume(latestSpeaker, level) }
            }
            val hwMasterEnabled = hardwareAudio?.outputMode !in listOf(null, 1, 4) ||
                hardwareAudio?.channelsLinked != false
            val itemModifier = if (isDragged) {
                Modifier
                    .zIndex(1f)
                    .graphicsLayer {
                        val off = dragDropState.visualOffsetFor(speaker.id)
                        translationX = off.x
                        translationY = off.y
                        scaleX = 1.03f
                        scaleY = 1.03f
                        shadowElevation = 12.dp.toPx()
                        alpha = 0.96f
                    }
            } else {
                Modifier.animateItem()
            }
            Box(modifier = itemModifier) {
                if (columns == 1) {
                    val btStatusLabel = remember(
                        speaker.name,
                        hardwareAudio?.bluetoothConnected,
                        hardwareAudio?.bluetoothPeerName,
                        hardwareAudio?.bluetoothPeerAddr,
                        hardwareAudio?.bluetoothLocalAddr
                    ) {
                        formatBluetoothConnectionStatus(context, speaker.name, hardwareAudio)
                    }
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
                        hardwareMasterEnabled = hwMasterEnabled,
                        onHardwareVolume = onHardwareVolume,
                        isDragging = isDragged
                    )
                } else {
                    SpeakerGridCard(
                        device = speaker,
                        compact = compactGrid,
                        onToggle = onToggle,
                        onVolume = onVolume,
                        onTrim = onTrim,
                        onManage = onManage,
                        roomOverview = roomOverview,
                        pttLive = pttLive,
                        hardwareAudio = hardwareAudio,
                        hardwareMasterEnabled = hwMasterEnabled,
                        onHardwareVolume = onHardwareVolume,
                        isDragging = isDragged
                    )
                }
            }
        }
    }
}

@Composable
private fun GroupsTab(
    insets: PaddingValues,
    cast: CastViewModel,
    sortedSpeakers: List<SpeakerDevice>,
    speakerGroups: List<SpeakerGroup>,
    onNewGroup: () -> Unit,
    onEditGroup: (SpeakerGroup) -> Unit,
    onRequestProjection: () -> Unit
) {
    LazyColumn(
        modifier = Modifier.padding(insets),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item(key = "groups_header") {
            Card(
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("Saved Speaker Groups", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Cast or stop multiple rooms in one tap.",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    Button(
                        onClick = onNewGroup,
                        enabled = sortedSpeakers.isNotEmpty()
                    ) {
                        Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.padding(end = 4.dp))
                        Text("New")
                    }
                }
            }
        }

        if (speakerGroups.isEmpty()) {
            item(key = "groups_empty") {
                Card(
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
                ) {
                    Column(
                        Modifier.fillMaxWidth().padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text("No groups yet", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "Tap New above to save a room set (for example Downstairs or Whole House). Saved groups also show up in Quick Picker and Intercom presets.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        } else {
            items(speakerGroups, key = { it.id }) { group ->
                val onlineMembers = group.speakerIds.mapNotNull { id ->
                    sortedSpeakers.firstOrNull { it.id == id }
                }
                val allSending = onlineMembers.isNotEmpty() && onlineMembers.all { it.state.isSending() }
                Card(
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
                ) {
                    Column(
                        Modifier.fillMaxWidth().padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(group.name, style = MaterialTheme.typography.titleMedium)
                                val names = onlineMembers.joinToString(", ") { it.name }
                                Text(
                                    if (onlineMembers.isEmpty()) "${group.speakerIds.size} saved speaker(s) (offline)"
                                    else "${onlineMembers.size}/${group.speakerIds.size} online: $names",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            IconButton(onClick = { onEditGroup(group) }) {
                                Icon(Icons.Default.Edit, contentDescription = "Edit ${group.name}")
                            }
                            IconButton(onClick = { cast.deleteSpeakerGroup(group.id) }) {
                                Icon(Icons.Default.Delete, contentDescription = "Delete ${group.name}")
                            }
                        }
                        FilledTonalButton(
                            onClick = { cast.toggleGroupCast(group, onRequestProjection) },
                            enabled = onlineMembers.isNotEmpty(),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(if (allSending) "Stop ${group.name}" else "Cast to ${group.name}")
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun IntercomTab(
    insets: PaddingValues,
    cast: CastViewModel,
    management: ManagedSpeakerViewModel,
    sortedSpeakers: List<SpeakerDevice>,
    speakerGroups: List<SpeakerGroup>,
    isPttActive: Boolean,
    pttTargets: Set<String>?,
    pttStatus: String,
    onRequestMicAndToggle: () -> Unit
) {
    val managedSpeakers = remember(sortedSpeakers) { sortedSpeakers.filter { it.speakerdPort != null } }
    val managedIds = remember(managedSpeakers) { managedSpeakers.map { it.id }.toSet() }
    val connectedPttSpeakers = remember(managedSpeakers, pttTargets) {
        if (pttTargets == null) managedSpeakers else managedSpeakers.filter { it.id in pttTargets }
    }
    val selectedCount = connectedPttSpeakers.size
    val pttSpeakerOverviews = buildList {
        connectedPttSpeakers.forEach { sp ->
            key(sp.id) {
                add(sp to managedRoomOverview(sp.id, management))
            }
        }
    }
    val lockedPttTargets = pttSpeakerOverviews.mapNotNull { (sp, ov) ->
        if (ov?.hardwareAudio?.isHighPriority == true && !ov.adminUnlocked) sp else null
    }
    val pttSpeakerStates = pttSpeakerOverviews.map { (sp, ov) -> sp to ov?.hardwareAudio }

    LazyColumn(
        modifier = Modifier.padding(insets),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (managedSpeakers.isEmpty()) {
            item(key = "ptt_empty") {
                Card(
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
                ) {
                    Text(
                        "No managed Lithe speakers found on Wi-Fi yet.",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(20.dp)
                    )
                }
            }
        } else {
            item(key = "ptt_control_card") {
                val haptics = LocalHapticFeedback.current
                val haloSize by animateDpAsState(if (isPttActive) 98.dp else 84.dp, label = "pttHalo")
                val micBg by animateColorAsState(
                    if (isPttActive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    label = "pttMicBg"
                )
                Card(
                    shape = RoundedCornerShape(22.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
                ) {
                    Column(
                        Modifier.fillMaxWidth().padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text("Multi-Room Intercom", style = MaterialTheme.typography.titleMedium)
                        val talkEnabled = isPttActive || (selectedCount > 0 && lockedPttTargets.isEmpty())
                        Box(
                            modifier = Modifier.size(100.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            if (isPttActive) {
                                Box(
                                    modifier = Modifier
                                        .size(haloSize)
                                        .clip(CircleShape)
                                        .background(MaterialTheme.colorScheme.error.copy(alpha = 0.18f))
                                )
                            }
                            Surface(
                                onClick = {
                                    if (talkEnabled) {
                                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                        onRequestMicAndToggle()
                                    }
                                },
                                enabled = talkEnabled,
                                shape = CircleShape,
                                color = if (talkEnabled) micBg else MaterialTheme.colorScheme.surfaceVariant,
                                contentColor = if (talkEnabled) {
                                    if (isPttActive) MaterialTheme.colorScheme.onError else MaterialTheme.colorScheme.onPrimary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                modifier = Modifier.size(84.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = if (isPttActive) Icons.Default.Stop else Icons.Default.Mic,
                                        contentDescription = if (isPttActive) "Stop Push-to-Talk" else "Start Push-to-Talk",
                                        modifier = Modifier.size(34.dp)
                                    )
                                }
                            }
                        }
                        Text(
                            if (isPttActive) "Live to $selectedCount room${if (selectedCount == 1) "" else "s"} — tap to stop"
                            else "Tap mic to speak to $selectedCount room${if (selectedCount == 1) "" else "s"}",
                            style = MaterialTheme.typography.labelLarge
                        )
                        Text(
                            pttStatus,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (lockedPttTargets.isNotEmpty() && !isPttActive) {
                            Text(
                                "Locked on ${lockedPttTargets.joinToString { it.name }} (High-Priority playback active)",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                }
            }

            item(key = "ptt_microphone") {
                ElevatedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        MicrophoneControls(management)
                    }
                }
            }
            item(key = "ptt_targets_card") {
                Card(
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
                ) {
                    Column(
                        Modifier.fillMaxWidth().padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text("Quick Presets", style = MaterialTheme.typography.labelLarge)
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            FilterChip(
                                selected = pttTargets == null,
                                enabled = !isPttActive,
                                onClick = cast::selectAllPttTargets,
                                label = { Text("All (${managedSpeakers.size})") }
                            )
                            FilterChip(
                                selected = selectedCount == 0,
                                enabled = !isPttActive,
                                onClick = cast::clearPttTargets,
                                label = { Text("None") }
                            )
                            speakerGroups.forEach { group ->
                                val memberManagedIds = group.speakerIds.filter { it in managedIds }.toSet()
                                if (memberManagedIds.isNotEmpty()) {
                                    val matchesGroup = if (pttTargets == null) {
                                        memberManagedIds.containsAll(managedIds)
                                    } else {
                                        pttTargets == memberManagedIds
                                    }
                                    FilterChip(
                                        selected = matchesGroup,
                                        enabled = !isPttActive,
                                        onClick = { cast.setPttTargets(memberManagedIds, managedIds) },
                                        label = { Text(group.name) }
                                    )
                                }
                            }
                        }

                        HorizontalDivider()
                        Text("Rooms ($selectedCount selected)", style = MaterialTheme.typography.labelLarge)

                        val roomRows = remember(managedSpeakers) { managedSpeakers.chunked(2) }
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            roomRows.forEach { pair ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    pair.forEach { sp ->
                                        val selected = pttTargets == null || sp.id in pttTargets
                                        FilterChip(
                                            selected = selected,
                                            enabled = !isPttActive,
                                            onClick = { cast.togglePttTarget(sp.id, managedIds) },
                                            label = {
                                                Text(
                                                    sp.name,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            },
                                            modifier = Modifier.weight(1f)
                                        )
                                    }
                                    if (pair.size == 1) {
                                        Spacer(Modifier.weight(1f))
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (isPttActive && connectedPttSpeakers.isNotEmpty()) {
                val masterPairedPtt = pttSpeakerStates.mapNotNull { (sp, hw) ->
                    if (hw != null && (hw.outputMode !in listOf(null, 1, 4) || hw.channelsLinked)) {
                        sp to hw
                    } else {
                        null
                    }
                }
                if (masterPairedPtt.size >= 2) {
                    item(key = "ptt_group_vol") {
                        Card(
                            shape = RoundedCornerShape(18.dp),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
                        ) {
                            Column(Modifier.padding(14.dp)) {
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
                            }
                        }
                    }
                }

                items(pttSpeakerStates, key = { "ptt_vol_${it.first.id}" }) { (sp, hwAudio) ->
                    Card(
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
                    ) {
                        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            if (hwAudio != null) {
                                val masterEnabled = hwAudio.outputMode !in listOf(null, 1, 4) ||
                                    hwAudio.channelsLinked
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Text(
                                        sp.name,
                                        style = MaterialTheme.typography.bodyMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    OutlinedButton(
                                        onClick = { management.stepHardwareVolume(sp, -5) },
                                        enabled = masterEnabled,
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)
                                    ) { Text("-") }
                                    OutlinedButton(
                                        onClick = { management.stepHardwareVolume(sp, 5) },
                                        enabled = masterEnabled,
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)
                                    ) { Text("+") }
                                }
                                PillVolumeBar(
                                    valuePct = hwAudio.volume,
                                    muted = hwAudio.muted,
                                    enabled = masterEnabled,
                                    onCommit = { target -> management.setHardwareVolume(sp, target) },
                                    height = 36.dp
                                )
                            } else {
                                Text(
                                    "${sp.name}: Pair management to adjust volume",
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AppSettingsDialog(
    autoCheckUpdates: Boolean,
    onAutoCheckUpdates: (Boolean) -> Unit,
    versionName: String,
    quickNotifEnabled: Boolean,
    hasNotifPermission: Boolean,
    layoutColumns: Int,
    screenWidthDp: Int,
    hasCustomSpeakerOrder: Boolean,
    unpairedCount: Int,
    updateBusy: Boolean,
    updateMessage: String?,
    hasPendingUpdate: Boolean,
    onSelectLayoutColumns: (Int) -> Unit,
    onResetSpeakerOrder: () -> Unit,
    onToggleQuickNotif: (Boolean) -> Unit,
    onOpenBatchPair: () -> Unit,
    onOpenHomeAssistant: () -> Unit,
    onCheckUpdate: () -> Unit,
    onInstallUpdate: () -> Unit,
    onDismiss: () -> Unit
) {
    val autoCols = resolveSpeakerColumns(0, screenWidthDp)
    val columnOptions = remember(screenWidthDp) {
        buildList {
            add(0 to "Auto ($autoCols)")
            add(1 to "List")
            add(2 to "2")
            add(3 to "3")
            if (screenWidthDp >= 600) {
                add(4 to "4")
                add(5 to "5")
            }
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Lithe Open Settings") },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.verticalScroll(rememberScrollState())
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Speakers layout", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "Choose List or Grid columns (Auto scales from 2 on phones up to 5 on wide tablets). Long-press and drag any speaker to reorder.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        columnOptions.forEach { (cols, label) ->
                            FilterChip(
                                selected = layoutColumns == cols,
                                onClick = { onSelectLayoutColumns(cols) },
                                label = { Text(label) }
                            )
                        }
                    }
                    if (hasCustomSpeakerOrder) {
                        OutlinedButton(onClick = onResetSpeakerOrder) {
                            Text("Reset speaker order")
                        }
                    }
                }

                HorizontalDivider()

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("Quick-access notification", style = MaterialTheme.typography.titleSmall)
                        Text(
                            if (hasNotifPermission) {
                                "Pin a silent shortcut in your notification shade to pick speakers without keeping the app running."
                            } else {
                                "Notification permission needed — tap the switch to allow and pin the shortcut."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = if (hasNotifPermission) MaterialTheme.colorScheme.onSurfaceVariant
                            else MaterialTheme.colorScheme.error
                        )
                    }
                    Switch(
                        checked = quickNotifEnabled && hasNotifPermission,
                        onCheckedChange = onToggleQuickNotif
                    )
                }

                HorizontalDivider()

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Management Pairing", style = MaterialTheme.typography.titleSmall)
                        Text(
                            if (unpairedCount > 0) "$unpairedCount speaker(s) need pairing"
                            else "All discovered speakers paired",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    OutlinedButton(onClick = onOpenBatchPair) {
                        Text("Manage")
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Home Assistant", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "Manage speaker webhook & entity IDs",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    OutlinedButton(onClick = onOpenHomeAssistant) {
                        Text("Open")
                    }
                }

                HorizontalDivider()

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Check for updates on startup", Modifier.weight(1f))
                        Switch(checked = autoCheckUpdates, onCheckedChange = onAutoCheckUpdates)
                    }
                    Text("Lithe Open v$versionName", style = MaterialTheme.typography.titleSmall)
                    Text(
                        updateMessage ?: "GitHub Releases (anonyplus/lithe-v2-android-app)",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = onCheckUpdate,
                            enabled = !updateBusy
                        ) {
                            Text(if (updateBusy) "Checking..." else "Check Updates")
                        }
                        if (hasPendingUpdate) {
                            Button(onClick = onInstallUpdate, enabled = !updateBusy) {
                                Text("Install")
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        }
    )
}

@Composable
private fun BatchPairDialog(
    managedSpeakers: List<SpeakerDevice>,
    unpairedIds: Set<String>,
    busy: Boolean,
    results: List<PairOutcome>,
    onPairSelected: (List<SpeakerDevice>, String) -> Unit,
    onDismiss: () -> Unit
) {
    val completed = results.isNotEmpty() && results.all { it.paired }
    val failedIds = results.filterNot { it.paired }.map { it.id }.toSet()
    val eligible = if (results.isEmpty()) unpairedIds else unpairedIds.intersect(failedIds)
    var excluded by remember(results) { mutableStateOf(emptySet<String>()) }
    val chosen = managedSpeakers.filter { it.id in eligible && it.id !in excluded }
    var pin by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = {
            Text(when {
                busy -> "Pairing speakers…"
                results.isNotEmpty() -> "Paired ${results.count { it.paired }} of ${results.size}"
                else -> "Speaker setup"
            })
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                results.forEach { result ->
                    Text("${result.name} · ${result.message}",
                        color = if (result.paired) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
                }
                if (!busy && !completed) {
                    if (results.isEmpty()) {
                        Text("New speaker? Join its temporary open Lithe-Setup Wi-Fi, finish network setup, then reconnect to your home Wi-Fi. Only use setup mode in a trusted space.",
                            style = MaterialTheme.typography.bodySmall)
                    }
                    if (eligible.isNotEmpty()) {
                        Text("Choose rooms with the same management PIN. Home Assistant pairs separately.")
                        OutlinedTextField(
                            value = pin,
                            onValueChange = { pin = it.filter { ch -> ch in '0'..'9' }.take(8) },
                            label = { Text("8-digit management PIN") },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                            modifier = Modifier.fillMaxWidth()
                        )
                    } else if (managedSpeakers.isEmpty()) {
                        Text("Waiting for speakers on this network…")
                    } else if (results.isEmpty()) {
                        Text("All discovered speakers are paired.")
                    }
                    managedSpeakers.filter { results.isEmpty() || it.id in eligible }.forEach { sp ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (sp.id in eligible) {
                                Checkbox(checked = sp.id !in excluded, onCheckedChange = {
                                    excluded = if (it) excluded - sp.id else excluded + sp.id
                                })
                            }
                            Text(if (sp.id in unpairedIds) sp.name else "${sp.name} · Paired")
                        }
                    }
                    Text("To unpair, open the room’s controls and choose Unpair this phone.",
                        style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            if (!busy && (completed || eligible.isEmpty())) {
                Button(onClick = onDismiss) { Text("Done") }
            } else {
                Button(enabled = !busy && chosen.isNotEmpty() && pin.length == 8, onClick = {
                    onPairSelected(chosen, pin)
                    pin = ""
                }) { Text(pairingLabel(busy, chosen.size, results)) }
            }
        },
        dismissButton = {
            if (!busy && !completed && eligible.isNotEmpty()) {
                TextButton(onClick = onDismiss) { Text("Close") }
            }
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
    val onlineIds = remember(speakers) { speakers.map { it.id }.toSet() }
    val offlineSelected = selectedIds.filter { it !in onlineIds }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initialGroup == null) "New Speaker Group" else "Edit Speaker Group") },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.verticalScroll(rememberScrollState())
            ) {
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
                    offlineSelected.forEach { offlineId ->
                        FilterChip(
                            selected = true,
                            onClick = { selectedIds = selectedIds - offlineId },
                            label = { Text("Offline ($offlineId)") }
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
            speaker.speakerdFingerprint != null
        ) {
            key(speaker.id) {
                LaunchedEffect(
                    speaker.host, speaker.speakerdPort, speaker.speakerdDeviceId,
                    speaker.speakerdFingerprint, lifecycle
                ) {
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
internal fun PillVolumeBar(
    valuePct: Int,
    enabled: Boolean = true,
    muted: Boolean = false,
    label: String? = null,
    height: Dp = 38.dp,
    onLiveChange: ((Int) -> Unit)? = null,
    onCommit: (Int) -> Unit
) {
    val clamped = valuePct.coerceIn(0, 100)
    var dragging by remember { mutableStateOf(false) }
    var displayPct by remember { mutableIntStateOf(clamped) }
    LaunchedEffect(clamped) {
        if (!dragging) displayPct = clamped
    }
    var widthPx by remember { mutableFloatStateOf(1f) }
    val haptics = LocalHapticFeedback.current
    val fraction = (displayPct / 100f).coerceIn(0f, 1f)
    val trackColor = if (enabled) {
        MaterialTheme.colorScheme.surfaceContainerHigh
    } else {
        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
    }
    val fillColor = when {
        !enabled -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.14f)
        muted -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.25f)
        else -> MaterialTheme.colorScheme.primary.copy(alpha = 0.28f)
    }
    val contentColor = if (enabled) {
        MaterialTheme.colorScheme.onSurface
    } else {
        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f)
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(height)
            .clip(RoundedCornerShape(12.dp))
            .background(trackColor)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(12.dp))
            .onSizeChanged { widthPx = it.width.toFloat().coerceAtLeast(1f) }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                detectTapGestures { offset ->
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    val pct = ((offset.x / widthPx) * 100f).roundToInt().coerceIn(0, 100)
                    displayPct = pct
                    onLiveChange?.invoke(pct)
                    onCommit(pct)
                }
            }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                var currentPct = displayPct
                detectHorizontalDragGestures(
                    onDragStart = { start ->
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        dragging = true
                        currentPct = ((start.x / widthPx) * 100f).roundToInt().coerceIn(0, 100)
                        displayPct = currentPct
                        onLiveChange?.invoke(currentPct)
                    },
                    onDragEnd = {
                        dragging = false
                        onCommit(currentPct)
                    },
                    onDragCancel = {
                        dragging = false
                        onCommit(currentPct)
                    },
                    onHorizontalDrag = { change, _ ->
                        change.consume()
                        currentPct = ((change.position.x / widthPx) * 100f).roundToInt().coerceIn(0, 100)
                        if (currentPct != displayPct) {
                            displayPct = currentPct
                            onLiveChange?.invoke(currentPct)
                        }
                    }
                )
            }
    ) {
        Box(
            modifier = Modifier
                .fillMaxHeight()
                .fillMaxWidth(fraction)
                .background(fillColor)
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight()
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = if (muted || displayPct == 0) Icons.AutoMirrored.Filled.VolumeOff
                else Icons.AutoMirrored.Filled.VolumeUp,
                contentDescription = null,
                tint = contentColor,
                modifier = Modifier.size(16.dp)
            )
            if (label != null) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    color = contentColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
            } else {
                Spacer(Modifier.weight(1f))
            }
            Text(
                text = if (muted) "Muted" else "$displayPct%",
                style = TextStyle(
                    fontSize = MaterialTheme.typography.labelMedium.fontSize,
                    fontWeight = FontWeight.SemiBold,
                    fontFeatureSettings = "tnum"
                ),
                color = contentColor
            )
        }
    }
}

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
    var dragStartAvg by remember { mutableIntStateOf(avg) }
    var dragStartMap by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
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
            OutlinedButton(
                onClick = { onApplyTargets(speakerVolumes.toMap().mapValues { (_, v) -> (v + 5).coerceIn(0, 100) }) },
                enabled = enabled && speakerVolumes.isNotEmpty(),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)
            ) { Text("+") }
        }
        PillVolumeBar(
            valuePct = avg,
            enabled = enabled && speakerVolumes.isNotEmpty(),
            label = "Group",
            onLiveChange = {
                if (dragStartMap.isEmpty()) {
                    dragStartAvg = avg
                    dragStartMap = speakerVolumes.toMap()
                }
            },
            onCommit = { target ->
                val base = if (dragStartMap.isNotEmpty()) dragStartMap else speakerVolumes.toMap()
                val delta = target - if (dragStartMap.isNotEmpty()) dragStartAvg else avg
                dragStartMap = emptyMap()
                onApplyTargets(base.mapValues { (_, v) -> (v + delta).coerceIn(0, 100) })
            }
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
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
        )
    }
}

@Composable
private fun SpeakerGridCard(
    device: SpeakerDevice,
    compact: Boolean = false,
    onToggle: () -> Unit,
    onVolume: (Float) -> Unit,
    onTrim: (Int) -> Unit,
    onManage: (() -> Unit)? = null,
    roomOverview: HomeRoomOverview? = null,
    pttLive: Boolean = false,
    hardwareAudio: HardwareAudioSnapshot? = null,
    hardwareMasterEnabled: Boolean = true,
    onHardwareVolume: ((Int) -> Unit)? = null,
    isDragging: Boolean = false
) {
    val canPlay = device.airplayPort != null || device.raopPort != null
    val auxEnabled = hardwareAudio?.auxEnabled == true
    val managed = device.speakerdPort != null || device.capabilities.isLitheSpeaker
    val isHighPriority = hardwareAudio?.isHighPriority == true
    val airplayActive = hardwareAudio?.airplayActive == true
    val adminUnlocked = roomOverview?.adminUnlocked == true
    val priorityLockedForUser = isHighPriority && !adminUnlocked
    val airplayLockedForTakeover = airplayActive && !isHighPriority && !adminUnlocked && !device.state.isSending()
    val useHardwareMaster = hardwareAudio != null && onHardwareVolume != null
    val haptics = LocalHapticFeedback.current
    var showTiming by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(device.id, device.state, useHardwareMaster) {
        if (useHardwareMaster && device.state == ConnectionState.PLAYING && device.volume < 0.99f) {
            onVolume(1.0f)
        }
    }

    val isPlaying = device.state == ConnectionState.PLAYING
    val targetBg = if (isPlaying) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainer
    }
    val containerColor by animateColorAsState(targetBg, label = "gridCardBg")
    val borderColor by animateColorAsState(
        when {
            isDragging -> MaterialTheme.colorScheme.primary
            isPlaying -> MaterialTheme.colorScheme.primary.copy(alpha = 0.6f)
            else -> MaterialTheme.colorScheme.outlineVariant
        },
        label = "gridCardBorder"
    )
    val dotColor = when {
        device.state == ConnectionState.ERROR || priorityLockedForUser -> MaterialTheme.colorScheme.error
        isPlaying || pttLive -> MaterialTheme.colorScheme.primary
        managed && roomOverview?.online == false -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
        airplayActive || hardwareAudio?.bluetoothConnected == true -> Color(0xff4fc3f7)
        auxEnabled -> Color(0xffffb74d)
        managed && roomOverview?.paired == false -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.primary.copy(alpha = 0.7f)
    }

    val subtitle = when (device.state) {
        ConnectionState.CONNECTING -> "Connecting..."
        ConnectionState.PLAYING -> "Casting live"
        ConnectionState.RECONNECTING -> "Reconnecting..."
        ConnectionState.ERROR -> device.statusDetail.ifBlank { "Connect error" }
        ConnectionState.DISCONNECTED -> when {
            pttLive -> "Intercom live"
            isHighPriority -> hardwareAudio?.priorityOwner?.ifBlank { "Home Assistant" } ?: "High Priority"
            auxEnabled -> "AUX input active"
            airplayActive -> hardwareAudio?.airplayClientName?.takeIf { it.isNotBlank() }?.let { "AirPlay · $it" }
                ?: "AirPlay active"
            hardwareAudio?.bluetoothConnected == true ->
                hardwareAudio.bluetoothPeerName.takeIf { it.isNotBlank() }?.let { "BT · $it" }
                    ?: "Bluetooth"
            managed && roomOverview != null && !roomOverview.online -> "Offline"
            managed && roomOverview != null && !roomOverview.paired -> "Pair needed"
            !canPlay -> "Controls only"
            managed -> "Ready"
            else -> "AirPlay"
        }
    }

    val cardPad = if (compact) 8.dp else 12.dp
    val innerGap = if (compact) 6.dp else 8.dp
    val pillHeight = if (compact) 32.dp else 36.dp
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(if (compact) 16.dp else 20.dp),
        border = BorderStroke(if (isDragging) 2.dp else 1.dp, borderColor),
        colors = CardDefaults.cardColors(containerColor = containerColor)
    ) {
        Column(
            modifier = Modifier.padding(cardPad),
            verticalArrangement = Arrangement.spacedBy(innerGap)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(dotColor)
                )
                Text(
                    text = device.name,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                if (managed && onManage != null) {
                    IconButton(
                        onClick = onManage,
                        modifier = Modifier.size(28.dp)
                    ) {
                        Icon(
                            Icons.Default.Tune,
                            contentDescription = "Controls for ${device.name}",
                            modifier = Modifier.size(17.dp)
                        )
                    }
                }
            }

            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = if (device.state == ConnectionState.ERROR || priorityLockedForUser) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                }
            )

            if (canPlay || device.state.isSending()) {
                val buttonEnabled = if (device.state.isSending()) {
                    !priorityLockedForUser
                } else {
                    !auxEnabled && !priorityLockedForUser && !airplayLockedForTakeover
                }
                FilledTonalButton(
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        onToggle()
                    },
                    enabled = buttonEnabled,
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        when {
                            device.state == ConnectionState.ERROR -> "Retry"
                            device.state.isSending() -> "Disconnect"
                            else -> "Cast"
                        },
                        maxLines = 1
                    )
                }
            } else if (managed && onManage != null) {
                OutlinedButton(
                    onClick = onManage,
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Controls", maxLines = 1)
                }
            }

            if (useHardwareMaster) {
                PillVolumeBar(
                    valuePct = hardwareAudio!!.volume,
                    muted = hardwareAudio.muted,
                    enabled = hardwareMasterEnabled,
                    height = pillHeight,
                    onCommit = { onHardwareVolume!!(it) }
                )
            } else if (isPlaying) {
                PillVolumeBar(
                    valuePct = (device.volume * 100f).roundToInt(),
                    enabled = true,
                    height = pillHeight,
                    onLiveChange = { onVolume(it / 100f) },
                    onCommit = { onVolume(it / 100f) }
                )
            }

            if (isPlaying) {
                TextButton(
                    onClick = { showTiming = !showTiming },
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)
                ) {
                    Text(
                        if (showTiming) "Hide sync (${device.syncTrimMs}ms)" else "Sync ${device.syncTrimMs}ms",
                        style = MaterialTheme.typography.labelSmall
                    )
                }
                if (showTiming) {
                    Slider(
                        value = device.syncTrimMs.toFloat(),
                        onValueChange = { onTrim(it.roundToInt()) },
                        valueRange = -100f..200f
                    )
                }
            }
        }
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
    onHardwareVolume: ((Int) -> Unit)? = null,
    isDragging: Boolean = false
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
        border = if (isDragging) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null,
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
                    Text(
                        detail, style = MaterialTheme.typography.bodySmall,
                        color = if (device.state == ConnectionState.ERROR) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurfaceVariant
                    )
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
                Text(
                    "AUX is enabled. Turn it off to use AirPlay or Bluetooth.",
                    style = MaterialTheme.typography.bodySmall
                )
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
                PillVolumeBar(
                    valuePct = hardwareAudio!!.volume,
                    muted = hardwareAudio.muted,
                    enabled = hardwareMasterEnabled,
                    label = "Master",
                    onCommit = { onHardwareVolume!!(it) }
                )
            } else if (device.state == ConnectionState.PLAYING) {
                PillVolumeBar(
                    valuePct = (device.volume * 100f).roundToInt(),
                    enabled = true,
                    label = "Cast volume",
                    onLiveChange = { onVolume(it / 100f) },
                    onCommit = { onVolume(it / 100f) }
                )
            }
            if (device.state == ConnectionState.PLAYING) {
                TextButton(onClick = { showTiming = !showTiming }) { Text("Speaker timing") }
                if (showTiming) {
                    Text("Offset  ${device.syncTrimMs} ms", style = MaterialTheme.typography.bodySmall)
                    Slider(
                        value = device.syncTrimMs.toFloat(),
                        onValueChange = { onTrim(it.roundToInt()) },
                        valueRange = -100f..200f
                    )
                }
            }
        }
    }
}
