package com.homeinfra.airplay2caster.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.homeinfra.airplay2caster.data.sortSpeakersByCustomOrder
import com.homeinfra.airplay2caster.discovery.ConnectionState
import com.homeinfra.airplay2caster.discovery.SpeakerDevice

/**
 * Translucent floating bottom-sheet speaker & group picker launched from the
 * Quick Settings Tile, passive Quick Notification, or active Cast notification.
 */
class QuickPickerActivity : ComponentActivity() {

    private val viewModel: CastViewModel by viewModels()
    private val management: ManagedSpeakerViewModel by viewModels()

    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            CasterTheme {
                val context = LocalContext.current
                val speakers by viewModel.speakers.collectAsStateWithLifecycle()
                val speakerGroups by viewModel.speakerGroups.collectAsStateWithLifecycle()
                val speakerOrder by viewModel.speakerOrder.collectAsStateWithLifecycle()
                val sortedSpeakers = remember(speakers, speakerOrder) {
                    sortSpeakersByCustomOrder(speakers, speakerOrder)
                }
                val visibleSpeakers = remember(sortedSpeakers) {
                    sortedSpeakers.filter {
                        it.airplayPort != null || it.raopPort != null || it.speakerdPort != null || it.state.isSending()
                    }
                }
                ObserveManagedRooms(visibleSpeakers, management)
                val pinDevice by viewModel.pinPromptDevice.collectAsStateWithLifecycle()
                val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

                val projectionLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.StartActivityForResult()
                ) { result ->
                    val data = result.data
                    if (result.resultCode == Activity.RESULT_OK && data != null) {
                        viewModel.onProjectionGranted(result.resultCode, data)
                    } else {
                        viewModel.onProjectionDenied()
                    }
                }
                val audioPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
                    if (granted) {
                        val manager = context.getSystemService(MediaProjectionManager::class.java)
                        projectionLauncher.launch(manager.createScreenCaptureIntent())
                    } else {
                        viewModel.onProjectionDenied()
                    }
                }
                val requestProjection = remember {
                    {
                        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                            PackageManager.PERMISSION_GRANTED
                        ) {
                            val manager = context.getSystemService(MediaProjectionManager::class.java)
                            projectionLauncher.launch(manager.createScreenCaptureIntent())
                        } else {
                            audioPermission.launch(Manifest.permission.RECORD_AUDIO)
                        }
                    }
                }

                ModalBottomSheet(
                    onDismissRequest = { finish() },
                    sheetState = sheetState
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Lithe Speakers",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            Row {
                                if (speakers.any { it.state != ConnectionState.DISCONNECTED }) {
                                    TextButton(onClick = { viewModel.stopAll() }) {
                                        Text("Stop All")
                                    }
                                }
                                TextButton(onClick = {
                                    startActivity(
                                        Intent(context, MainActivity::class.java).apply {
                                            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
                                        }
                                    )
                                    finish()
                                }) {
                                    Text("Full App")
                                }
                            }
                        }

                        if (speakerGroups.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(6.dp))
                            LazyRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                contentPadding = PaddingValues(vertical = 2.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                items(speakerGroups, key = { it.id }) { group ->
                                    val onlineMembers = group.speakerIds.mapNotNull { id ->
                                        sortedSpeakers.firstOrNull { it.id == id }
                                    }
                                    val allSending = onlineMembers.isNotEmpty() &&
                                        onlineMembers.all { it.state.isSending() }
                                    FilterChip(
                                        selected = allSending,
                                        enabled = onlineMembers.isNotEmpty(),
                                        onClick = {
                                            viewModel.toggleGroupCast(group, requestProjection)
                                        },
                                        label = {
                                            Text(
                                                if (allSending) "${group.name} • Stop"
                                                else "${group.name} (${onlineMembers.size})"
                                            )
                                        }
                                    )
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(8.dp))

                        if (visibleSpeakers.isEmpty()) {
                            Text(
                                text = "Scanning for speakers...",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(vertical = 20.dp)
                            )
                        } else {
                            LazyColumn(
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.padding(bottom = 16.dp)
                            ) {
                                items(visibleSpeakers, key = { it.id }) { speaker ->
                                    val latestSpeaker by rememberUpdatedState(speaker)
                                    val roomOverview = managedRoomOverview(speaker.id, management)
                                    val hardwareAudio = roomOverview?.hardwareAudio
                                    val onToggle = remember(speaker.id) {
                                        { viewModel.toggleSpeaker(latestSpeaker, requestProjection) }
                                    }
                                    val onVolume = remember(speaker.id) {
                                        { v: Float -> viewModel.setVolume(speaker.id, v) }
                                    }
                                    val onTrim = remember(speaker.id) {
                                        { t: Int -> viewModel.setSyncTrim(speaker.id, t) }
                                    }
                                    val onHardwareVolume = remember(speaker.id) {
                                        { level: Int -> management.setHardwareVolume(latestSpeaker, level) }
                                    }
                                    SpeakerCard(
                                        device = speaker,
                                        roomOverview = roomOverview,
                                        hardwareAudio = hardwareAudio,
                                        hardwareMasterEnabled = hardwareAudio?.outputMode !in listOf(null, 1, 4) ||
                                            hardwareAudio?.channelsLinked != false,
                                        onHardwareVolume = onHardwareVolume,
                                        onToggle = onToggle,
                                        onVolume = onVolume,
                                        onTrim = onTrim
                                    )
                                }
                            }
                        }
                    }
                }

                pinDevice?.let { dev ->
                    PinEntryDialog(
                        device = dev,
                        onSubmit = { pin -> viewModel.submitPin(dev, pin) },
                        onDismiss = { viewModel.dismissPinPrompt() }
                    )
                }
            }
        }
    }
}
