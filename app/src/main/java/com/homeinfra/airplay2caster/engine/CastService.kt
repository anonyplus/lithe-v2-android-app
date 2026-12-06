package com.homeinfra.airplay2caster.engine

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaMetadata
import android.media.VolumeProvider
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.service.quicksettings.TileService
import android.widget.Toast
import androidx.core.content.IntentCompat
import com.homeinfra.airplay2caster.R
import com.homeinfra.airplay2caster.discovery.ConnectionState
import com.homeinfra.airplay2caster.ui.QuickPickerActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * Foreground capture and the Android media session for the active AirPlay group.
 * Automatically tears itself down when the last active speaker disconnects so zero
 * background work runs while idle.
 */
class CastService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var mediaSession: MediaSession
    private var groupSize = 0
    private var hadPlayingSpeakers = false

    private val remoteVolume = object : VolumeProvider(VOLUME_CONTROL_ABSOLUTE, 100, 0) {
        override fun onAdjustVolume(direction: Int) {
            if (direction == 1 || direction == -1) {
                serviceScope.launch { CastOrchestrator.adjustPlayingVolumes(direction * 0.05f) }
            }
        }

        override fun onSetVolumeTo(volume: Int) {
            serviceScope.launch { CastOrchestrator.setGroupVolume(volume / 100f) }
        }
    }
    private var mediaProjection: MediaProjection? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private fun acquirePerformanceLocks() {
        runCatching {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AirPlay2Caster::CastWakeLock").apply {
                    setReferenceCounted(false)
                }
            }
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire(4 * 60 * 60 * 1000L)
            }
        }
        runCatching {
            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "AirPlay2Caster::WifiLowLatency").apply {
                    setReferenceCounted(false)
                }
            }
            if (wifiLock?.isHeld == false) {
                wifiLock?.acquire()
            }
        }
    }

    private fun releasePerformanceLocks() {
        runCatching {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        }
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            shutdownSession()
        }
    }

    private fun shutdownSession(clearStates: Boolean = true) {
        hadPlayingSpeakers = false
        groupSize = 0
        if (clearStates) {
            CastOrchestrator.stopAll()
        } else {
            CastOrchestrator.stopCaptureOnly()
        }
        releasePerformanceLocks()
        val oldProj = mediaProjection
        mediaProjection = null
        if (oldProj != null) {
            runCatching { oldProj.unregisterCallback(projectionCallback) }
            runCatching { oldProj.stop() }
        }
        _hasActiveProjection.value = false
        mediaSession.isActive = false
        requestTileRefresh()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        mediaSession = MediaSession(this, "Lithe Open speakers").apply {
            setPlaybackToRemote(remoteVolume)
            setSessionActivity(speakerPicker())
            setCallback(object : MediaSession.Callback() {
                override fun onStop() { stopAll(this@CastService) }
            })
        }
        serviceScope.launch {
            combine(CastOrchestrator.states, CastOrchestrator.volumes) { states, volumes ->
                val activeCount = states.values.count { (st, _) ->
                    st == ConnectionState.PLAYING || st == ConnectionState.CONNECTING || st == ConnectionState.RECONNECTING
                }
                val errorCount = states.values.count { (st, _) -> st == ConnectionState.ERROR }
                val playingVols = volumes.filterKeys { states[it]?.first == ConnectionState.PLAYING }
                Triple(activeCount, errorCount, playingVols)
            }.collect { (activeWorkers, errorCount, playing) ->
                if (playing.isNotEmpty()) {
                    hadPlayingSpeakers = true
                    remoteVolume.setCurrentVolume((playing.values.average() * 100).roundToInt())
                }
                if (groupSize != playing.size) {
                    groupSize = playing.size
                    mediaSession.setMetadata(
                        MediaMetadata.Builder()
                            .putString(MediaMetadata.METADATA_KEY_TITLE, getString(R.string.app_name))
                            .putString(MediaMetadata.METADATA_KEY_ARTIST, groupDescription())
                            .build()
                    )
                    mediaSession.setPlaybackState(
                        PlaybackState.Builder()
                            .setActions(PlaybackState.ACTION_STOP)
                            .setState(
                                if (groupSize > 0) PlaybackState.STATE_PLAYING else PlaybackState.STATE_STOPPED,
                                PlaybackState.PLAYBACK_POSITION_UNKNOWN,
                                1f
                            )
                            .build()
                    )
                    mediaSession.isActive = groupSize > 0
                    if (mediaProjection != null && activeWorkers > 0) {
                        getSystemService(NotificationManager::class.java)
                            .notify(NOTIFICATION_ID, buildNotification(groupDescription()))
                    }
                    requestTileRefresh()
                }
                if (hadPlayingSpeakers && activeWorkers == 0 && errorCount == 0 && mediaProjection != null) {
                    shutdownSession(clearStates = true)
                } else if (!hadPlayingSpeakers && activeWorkers == 0 && errorCount > 0 && mediaProjection != null) {
                    shutdownSession(clearStates = false)
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_PROJECTION -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData = IntentCompat.getParcelableExtra(intent, EXTRA_RESULT_DATA, Intent::class.java)
                if (resultCode != Activity.RESULT_OK || resultData == null) {
                    if (mediaProjection == null) stopSelf()
                    return START_NOT_STICKY
                }
                startProjectionForeground(buildNotification("Casting audio to speakers"))
                val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                mediaProjection?.unregisterCallback(projectionCallback)
                val proj = try {
                    mgr.getMediaProjection(resultCode, resultData)
                } catch (sec: SecurityException) {
                    android.util.Log.e("CastService", "MediaProjection token rejected", sec)
                    null
                } catch (err: RuntimeException) {
                    android.util.Log.e("CastService", "MediaProjection acquisition failed", err)
                    null
                }
                if (proj == null) {
                    CastOrchestrator.clearPendingConnects()
                    releasePerformanceLocks()
                    _hasActiveProjection.value = false
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    Toast.makeText(this, "Audio capture permission expired — please retry Cast", Toast.LENGTH_SHORT).show()
                    return START_NOT_STICKY
                }
                proj.registerCallback(projectionCallback, null)
                mediaProjection = proj
                try {
                    CastOrchestrator.setProjection(proj) { captureErr ->
                        android.util.Log.e("CastService", "Playback capture ended with error", captureErr)
                        serviceScope.launch { shutdownSession(clearStates = true) }
                    }
                } catch (error: RuntimeException) {
                    android.util.Log.e("CastService", "Playback capture could not start", error)
                    Toast.makeText(this, "Audio capture failed to start: ${error.message ?: "error"}", Toast.LENGTH_SHORT).show()
                    shutdownSession(clearStates = false)
                    return START_NOT_STICKY
                }
                acquirePerformanceLocks()
                _hasActiveProjection.value = true
                requestTileRefresh()
            }

            ACTION_UPDATE_STATUS -> {
                val count = CastOrchestrator.states.value.count {
                    it.value.first == ConnectionState.PLAYING ||
                        it.value.first == ConnectionState.CONNECTING ||
                        it.value.first == ConnectionState.RECONNECTING
                }
                if (count == 0 || mediaProjection == null) {
                    shutdownSession()
                } else {
                    acquirePerformanceLocks()
                    val text = "Casting to $count speaker${if (count == 1) "" else "s"}"
                    startProjectionForeground(buildNotification(text))
                    requestTileRefresh()
                }
            }

            ACTION_STOP_ALL -> shutdownSession()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        serviceScope.cancel()
        releasePerformanceLocks()
        mediaSession.release()
        mediaProjection?.unregisterCallback(projectionCallback)
        mediaProjection?.stop()
        mediaProjection = null
        _hasActiveProjection.value = false
        super.onDestroy()
    }

    private fun startProjectionForeground(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "Speaker Casting",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Active audio casting status"
                    setShowBadge(false)
                }
                nm.createNotificationChannel(channel)
            }
        }
    }

    private fun groupDescription(): String =
        if (groupSize == 0) "Audio capture ready" else "Casting to $groupSize speaker${if (groupSize == 1) "" else "s"}"

    private fun speakerPicker(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, QuickPickerActivity::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun buildNotification(contentText: String): Notification {
        val openIntent = speakerPicker()
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, CastService::class.java).apply { action = ACTION_STOP_ALL },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_speaker_cast)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setStyle(Notification.MediaStyle().setMediaSession(mediaSession.sessionToken))
            .setContentIntent(openIntent)
            .addAction(Notification.Action.Builder(null, "Speakers", openIntent).build())
            .addAction(Notification.Action.Builder(null, "Stop All", stopIntent).build())
            .build()
    }

    private fun requestTileRefresh() {
        try {
            TileService.requestListeningState(
                this,
                ComponentName(this, CastQuickTileService::class.java)
            )
        } catch (_: Throwable) {
        }
    }

    companion object {
        const val ACTION_START_PROJECTION = "com.homeinfra.airplay2caster.START_PROJECTION"
        const val ACTION_UPDATE_STATUS = "com.homeinfra.airplay2caster.UPDATE_STATUS"
        const val ACTION_STOP_ALL = "com.homeinfra.airplay2caster.STOP_ALL"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"

        private const val CHANNEL_ID = "airplay2_cast_channel"
        private const val NOTIFICATION_ID = 2001

        private val _hasActiveProjection = MutableStateFlow(false)
        val hasActiveProjection: StateFlow<Boolean> = _hasActiveProjection.asStateFlow()

        fun startProjection(context: Context, resultCode: Int, resultData: Intent) {
            val intent = Intent(context, CastService::class.java).apply {
                action = ACTION_START_PROJECTION
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, resultData)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stopAll(context: Context) {
            CastOrchestrator.stopAll()
            if (!_hasActiveProjection.value) return
            val intent = Intent(context, CastService::class.java).apply {
                action = ACTION_STOP_ALL
            }
            runCatching { context.startService(intent) }
        }
    }
}
