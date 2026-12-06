package com.homeinfra.airplay2caster.engine

import android.media.projection.MediaProjection
import com.homeinfra.airplay2caster.audio.PlaybackCaptureSource
import com.homeinfra.airplay2caster.audio.SharedAudioRingBuffer
import com.homeinfra.airplay2caster.discovery.ConnectionState
import com.homeinfra.airplay2caster.discovery.SpeakerDevice
import com.homeinfra.airplay2caster.sync.MasterClock
import com.homeinfra.airplay2caster.sync.NtpTimingServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

object CastOrchestrator {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val ringBuffer = SharedAudioRingBuffer()
    private val masterClock = MasterClock()
    private var ntpServer: NtpTimingServer? = null
    private var captureSource: PlaybackCaptureSource? = null
    private var projection: MediaProjection? = null

    private val workers = ConcurrentHashMap<String, SpeakerWorker>()
    private val pendingLock = Any()
    private val pendingQueue = mutableListOf<Pair<SpeakerDevice, String>>()

    private val _states = MutableStateFlow<Map<String, Pair<ConnectionState, String>>>(emptyMap())
    val states: StateFlow<Map<String, Pair<ConnectionState, String>>> = _states.asStateFlow()

    private val _volumes = MutableStateFlow<Map<String, Float>>(emptyMap())
    val volumes = _volumes.asStateFlow()

    val hasActiveWorkers: Boolean get() = workers.isNotEmpty()
    val activeSpeakerIds: Set<String> get() = workers.keys.toSet()

    fun setProjection(
        mediaProjection: MediaProjection,
        onCaptureError: ((Throwable) -> Unit)? = null
    ) {
        if (projection === mediaProjection) return
        captureSource?.stop()
        captureSource = null
        projection = mediaProjection
        if (ntpServer == null) {
            ntpServer = NtpTimingServer(masterClock).apply { start() }
        }
        captureSource = PlaybackCaptureSource(mediaProjection, ringBuffer, onCaptureError).apply { start() }

        val queued = synchronized(pendingLock) {
            val copy = pendingQueue.toList()
            pendingQueue.clear()
            copy
        }
        queued.forEach { (dev, pin) -> connectSpeaker(dev, pin) }
    }

    fun queuePendingConnects(items: List<Pair<SpeakerDevice, String>>) {
        if (items.isEmpty()) return
        if (projection != null) {
            items.forEach { (dev, pin) -> connectSpeaker(dev, pin) }
            return
        }
        synchronized(pendingLock) {
            pendingQueue.clear()
            pendingQueue.addAll(items)
        }
    }

    fun clearPendingConnects() {
        synchronized(pendingLock) { pendingQueue.clear() }
    }

    fun connectSpeaker(device: SpeakerDevice, pin: String = "3939") {
        if (ntpServer == null) {
            ntpServer = NtpTimingServer(masterClock).apply { start() }
        }
        val ntpPort = ntpServer?.localPort ?: 0
        lateinit var worker: SpeakerWorker
        worker = SpeakerWorker(device, ringBuffer, masterClock, ntpPort) { id, st, detail ->
            _states.update { states ->
                if (workers[id] === worker) states + (id to (st to detail)) else states
            }
        }
        _volumes.update { it + (device.id to device.volume) }
        workers.put(device.id, worker)?.stop()
        worker.start(scope, pin)
    }

    fun disconnectSpeaker(deviceId: String) {
        workers.remove(deviceId)?.stop()
        _states.update { it - deviceId }
        _volumes.update { it - deviceId }
    }

    fun removeFailedWorker(deviceId: String) {
        workers.remove(deviceId)
    }

    fun setVolume(deviceId: String, volume: Float) {
        val worker = workers[deviceId] ?: return
        val clamped = volume.coerceIn(0f, 1f)
        _volumes.update { it + (deviceId to clamped) }
        worker.updateVolume(clamped)
    }

    private fun playingVolumes(): Map<String, Float> {
        val states = _states.value
        return _volumes.value.filterKeys { states[it]?.first == ConnectionState.PLAYING }
    }

    fun adjustPlayingVolumes(delta: Float): Boolean {
        val targets = playingVolumes().mapValues { (_, level) -> (level + delta).coerceIn(0f, 1f) }
        return setPlayingLevels(targets)
    }

    fun setGroupVolume(volume: Float) {
        setPlayingLevels(levelsForGroupVolume(playingVolumes(), volume))
    }

    private fun setPlayingLevels(targets: Map<String, Float>): Boolean {
        if (targets.isEmpty()) return false
        _volumes.update { current -> current + targets.filterKeys { it in current } }
        targets.forEach { (id, level) -> workers[id]?.updateVolume(level) }
        return true
    }

    fun setSyncTrim(deviceId: String, trimMs: Int) {
        workers[deviceId]?.updateSyncTrim(trimMs)
    }

    fun stopCaptureOnly() {
        clearPendingConnects()
        val oldCapture = captureSource
        captureSource = null
        val oldProj = projection
        projection = null
        val oldNtp = ntpServer
        ntpServer = null

        scope.launch(Dispatchers.IO) {
            oldCapture?.let { runCatching { it.stop() } }
            oldProj?.let { runCatching { it.stop() } }
            oldNtp?.let { runCatching { it.stop() } }
        }
    }

    fun stopAll() {
        clearPendingConnects()
        val oldWorkers = workers.values.toList()
        workers.clear()
        _states.value = emptyMap()
        _volumes.value = emptyMap()
        val oldCapture = captureSource
        captureSource = null
        val oldProj = projection
        projection = null
        val oldNtp = ntpServer
        ntpServer = null

        scope.launch(Dispatchers.IO) {
            oldWorkers.forEach { runCatching { it.stop() } }
            oldCapture?.let { runCatching { it.stop() } }
            oldProj?.let { runCatching { it.stop() } }
            oldNtp?.let { runCatching { it.stop() } }
        }
    }
}

internal fun levelsForGroupVolume(levels: Map<String, Float>, requested: Float): Map<String, Float> {
    if (levels.isEmpty()) return emptyMap()
    val target = requested.coerceIn(0f, 1f)
    if (target == 0f || target == 1f) return levels.mapValues { target }

    // Find the shared offset that achieves the requested average after one
    // or more speakers hit a volume limit. Rooms retain their trim where possible.
    var low = -1f
    var high = 1f
    repeat(22) {
        val offset = (low + high) / 2f
        val average = levels.values.sumOf { (it + offset).coerceIn(0f, 1f).toDouble() } / levels.size
        if (average < target) low = offset else high = offset
    }
    val offset = (low + high) / 2f
    return levels.mapValues { (_, level) -> (level + offset).coerceIn(0f, 1f) }
}
