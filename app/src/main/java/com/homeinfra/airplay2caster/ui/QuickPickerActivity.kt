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
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.homeinfra.airplay2caster.discovery.ConnectionState

/**
 * Translucent floating bottom-sheet picker launched from the Quick Settings Tile.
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
                val speakers by viewModel.speakers.collectAsState()
                val visibleSpeakers = speakers.filter {
                    it.airplayPort != null || it.raopPort != null || it.speakerdPort != null || it.state.isSending()
                }
                ObserveManagedRooms(visibleSpeakers, management)
                val pinDevice by viewModel.pinPromptDevice.collectAsState()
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
                                text = "Cast phone audio",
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
                                    SpeakerCard(
                                        device = speaker,
                                        hardwareAudio = managedRoomAudio(speaker.id, management),
                                        onToggle = {
                                            viewModel.toggleSpeaker(speaker) {
                                                if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                                                    PackageManager.PERMISSION_GRANTED) {
                                                    val manager = context.getSystemService(MediaProjectionManager::class.java)
                                                    projectionLauncher.launch(manager.createScreenCaptureIntent())
                                                } else {
                                                    audioPermission.launch(Manifest.permission.RECORD_AUDIO)
                                                }
                                            }
                                        },
                                        onVolume = { viewModel.setVolume(speaker.id, it) },
                                        onTrim = { viewModel.setSyncTrim(speaker.id, it) }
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
