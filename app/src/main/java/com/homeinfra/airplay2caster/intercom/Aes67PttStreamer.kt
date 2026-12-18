package com.homeinfra.airplay2caster.intercom

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.os.Process
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.math.tanh
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Streams the phone microphone as 44.1 kHz stereo L16 RTP (PT=96) to
 * selected speakers using the replacement receiver's phone intercom format.
 * Emits a 320ms paced silent pre-roll followed by an RTP Marker packet so
 * receivers can prime their local buffers before speech begins.
 */
class Aes67PttStreamer(private val appContext: Context? = null) {
    private val active = AtomicBoolean(false)
    @Volatile var micSensitivity: Int = 50
        set(value) { field = value.coerceIn(0, 100) }
    @Volatile var micLevel: Int = 100
    @Volatile var micDamping: Int = 95
    private var thread: Thread? = null

    private val _status = MutableStateFlow("Ready - tap to talk")
    val status: StateFlow<String> = _status.asStateFlow()

    private val _packetsSent = MutableStateFlow(0L)
    val packetsSent: StateFlow<Long> = _packetsSent.asStateFlow()

    val isStreaming: Boolean get() = active.get()

    @Synchronized
    @SuppressLint("MissingPermission")
    fun start(targets: List<Pair<String, Int>>): Boolean {
        if (targets.isEmpty()) {
            _status.value = "Select at least one speaker"
            return false
        }
        if (active.get()) return true
        if (thread?.isAlive == true) {
            _status.value = "Microphone is stopping..."
            return false
        }
        active.set(true)

        val sampleRate = 44100
        val samplesPerPacket = 352 // ~7.98 ms packet time (1420B total UDP payload, fits 1472B MTU)
        val pcmBytes = samplesPerPacket * 2

        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            active.set(false)
            _status.value = "Mic buffer unsupported (code=$minBuf)"
            return false
        }

        val record = try {
            AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(sampleRate)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minBuf, pcmBytes * 8))
                .build()
        } catch (exc: Exception) {
            active.set(false)
            _status.value = "Mic init failed: ${exc.message}"
            return false
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { record.release() }
            active.set(false)
            _status.value = "Mic not initialized (check RECORD_AUDIO permission)"
            return false
        }

        // Attach hardware DSP echo cancellation, noise suppression, and AGC to suppress room feedback/reverb.
        val sessionId = record.audioSessionId
        val aec = runCatching {
            if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(sessionId)?.apply { enabled = true } else null
        }.getOrNull()
        val ns = runCatching {
            if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(sessionId)?.apply { enabled = true } else null
        }.getOrNull()
        val agc = runCatching {
            if (AutomaticGainControl.isAvailable()) AutomaticGainControl.create(sessionId)?.apply { enabled = true } else null
        }.getOrNull()

        _packetsSent.value = 0L
        _status.value = "Starting microphone..."

        thread = Thread({
            var udp: DatagramSocket? = null
            var wakeLock: PowerManager.WakeLock? = null
            var wifiLock: WifiManager.WifiLock? = null
            var finalStatus = "Ready - tap to talk"
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                appContext?.let { ctx ->
                    runCatching {
                        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
                        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AirPlay2Caster::PttWake").apply {
                            setReferenceCounted(false)
                            acquire(30 * 60 * 1000L)
                        }
                    }
                    runCatching {
                        val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                        } else {
                            @Suppress("DEPRECATION")
                            WifiManager.WIFI_MODE_FULL_HIGH_PERF
                        }
                        wifiLock = wm.createWifiLock(mode, "AirPlay2Caster::PttWifiLowLatency").apply {
                            setReferenceCounted(false)
                            acquire()
                        }
                    }
                }
                udp = DatagramSocket().apply {
                    runCatching { sendBufferSize = 131072 }
                    runCatching { trafficClass = 0xB8 } // Expedited Forwarding / WMM Voice
                }
                val resolved = targets.mapNotNull { (host, port) ->
                    runCatching { InetAddress.getByName(host) to port }.getOrNull()
                }
                if (resolved.isEmpty()) {
                    finalStatus = "Could not resolve target speaker IPs"
                    return@Thread
                }

                val readBuf = ByteArray(pcmBytes)
                val rtpBuf = ByteArray(12 + pcmBytes * 2) // 44.1 kHz stereo S16BE (1420 bytes)
                val targetPackets = resolved.distinct().map { (addr, port) ->
                    DatagramPacket(rtpBuf, rtpBuf.size, addr, port)
                }
                val headerBb = ByteBuffer.wrap(rtpBuf, 0, 12).order(ByteOrder.BIG_ENDIAN)
                var seq = 1
                var ts = 0
                val ssrc = 0x41503250 // "AP2P"

                // Start mic capture before silent pre-roll so the first live packet has zero warm-up stall.
                record.startRecording()
                _status.value = "Syncing ${resolved.size} speaker(s)..."

                // Send 40 paced silent pre-roll packets (~320 ms) so all rooms finish tearing down
                // AirPlay/Bluetooth/Cast and enter AES67 standby before live voice begins.
                java.util.Arrays.fill(rtpBuf, 12, rtpBuf.size, 0.toByte())
                val pace = PacketPacer(samplesPerPacket, sampleRate)
                fun waitForPacket() {
                    val remaining = pace.next(System.nanoTime()) - System.nanoTime()
                    if (remaining > 0) {
                        Thread.sleep(remaining / 1_000_000, (remaining % 1_000_000).toInt())
                    }
                }
                for (preIdx in 0 until 40) {
                    waitForPacket()
                    if (!active.get()) break
                    headerBb.position(0)
                    headerBb.put(0x80.toByte())
                    headerBb.put(96.toByte()) // PT=96, Marker=0 (silent pre-roll)
                    headerBb.putShort((seq++ and 0xFFFF).toShort())
                    headerBb.putInt(ts)
                    headerBb.putInt(ssrc)
                    ts += samplesPerPacket
                    for (pkt in targetPackets) {
                        runCatching { udp.send(pkt) }
                    }

                }

                // Drain any mic samples accumulated during pre-roll so live voice has zero extra latency.
                while (active.get()) {
                    val avail = runCatching {
                        record.read(readBuf, 0, pcmBytes, AudioRecord.READ_NON_BLOCKING)
                    }.getOrDefault(0)
                    if (avail <= 0) break
                }

                // Voice anti-feedback DSP state: 120 Hz HPF + smooth noise gate + soft-knee limiter.
                var hpfPrevIn = 0.0
                var hpfPrevOut = 0.0
                val voiceGate = VoiceGate()
                val monoSamples = DoubleArray(samplesPerPacket)
                var needSyncMarker = true
                _status.value = "Speak now — ${resolved.size} speaker(s)"

                while (active.get()) {
                    var read = 0
                    while (read < pcmBytes && active.get()) {
                        val n = record.read(readBuf, read, pcmBytes - read)
                        if (n <= 0) {
                            if (!active.get()) break
                            throw IllegalStateException("Microphone read failed (code=$n)")
                        }
                        read += n
                    }
                    if (read == pcmBytes) {
                        // 1. Decode mono S16LE + 120 Hz high-pass filter + frame RMS.
                        var sumSq = 0.0
                        for (s in 0 until samplesPerPacket) {
                            val lo = readBuf[s * 2].toInt() and 0xFF
                            val hi = readBuf[s * 2 + 1].toInt()
                            val x = ((hi shl 8) or lo).toDouble()
                            val y = 0.983 * (hpfPrevOut + x - hpfPrevIn)
                            hpfPrevIn = x
                            hpfPrevOut = y
                            monoSamples[s] = y
                            sumSq += y * y
                        }
                        val rms = sqrt(sumSq / samplesPerPacket)
                        // 2. Smooth noise gate: close between words to stop room reverb loop.
                        val gateGain = voiceGate.gainFor(rms, micSensitivity,
                            samplesPerPacket * 1000.0 / sampleRate, micDamping) * micLevel.coerceIn(0, 200) / 100.0

                        val ptByte = if (needSyncMarker) {
                            needSyncMarker = false
                            (0x80 or 96).toByte() // End of pre-roll for the phone receiver
                        } else {
                            96.toByte()
                        }
                        headerBb.position(0)
                        headerBb.put(0x80.toByte()) // RTP v2
                        headerBb.put(ptByte)
                        headerBb.putShort((seq++ and 0xFFFF).toShort())
                        headerBb.putInt(ts)
                        headerBb.putInt(ssrc)
                        ts += samplesPerPacket

                        // 3. Apply gate + soft-knee limiter -> stereo S16BE.
                        var j = 12
                        for (s in 0 until samplesPerPacket) {
                            val gated = monoSamples[s] * gateGain
                            val norm = gated / 22000.0
                            val limited = if (abs(norm) > 0.7) {
                                (tanh(norm) * 22000.0).toInt()
                            } else {
                                gated.toInt()
                            }.coerceIn(-30000, 30000)
                            val msb = ((limited ushr 8) and 0xFF).toByte()
                            val lsb = (limited and 0xFF).toByte()
                            rtpBuf[j++] = msb
                            rtpBuf[j++] = lsb
                            rtpBuf[j++] = msb
                            rtpBuf[j++] = lsb
                        }
                        waitForPacket()
                        if (!active.get()) break
                        var sent = 0
                        for (pkt in targetPackets) {
                            if (runCatching { udp.send(pkt) }.isSuccess) sent++
                        }
                        check(sent > 0) { "Could not send to any selected speaker" }
                        val count = _packetsSent.value + 1L
                        _packetsSent.value = count
                        if (count % 20L == 0L) {
                            _status.value = "Sending to $sent of ${targets.size} speaker(s)"
                        }
                    }
                }
            } catch (exc: Exception) {
                if (active.get()) {
                    finalStatus = "Push-to-Talk error: ${exc.message ?: exc.javaClass.simpleName}"
                }
            } finally {
                runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
                runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
                runCatching { aec?.release() }
                runCatching { ns?.release() }
                runCatching { agc?.release() }
                runCatching { record.stop() }
                runCatching { record.release() }
                runCatching { udp?.close() }
                active.set(false)
                _status.value = finalStatus
            }
        }, "Aes67PhonePtt").apply { start() }

        return true
    }

    @Synchronized
    fun stop() {
        if (active.getAndSet(false)) {
            _status.value = "Microphone is stopping..."
        }
    }
}
