package com.homeinfra.airplay2caster.engine

import android.os.Process
import com.homeinfra.airplay2caster.audio.AlacEncoder
import com.homeinfra.airplay2caster.audio.SharedAudioRingBuffer
import com.homeinfra.airplay2caster.discovery.ConnectionState
import com.homeinfra.airplay2caster.discovery.ProtocolRoute
import com.homeinfra.airplay2caster.discovery.SpeakerDevice
import com.homeinfra.airplay2caster.protocol.ChaCha20Poly1305Encryptor
import com.homeinfra.airplay2caster.protocol.RaopSession
import com.homeinfra.airplay2caster.protocol.RtspClient
import com.homeinfra.airplay2caster.sync.MasterClock
import com.homeinfra.airplay2caster.sync.RtpSyncBroadcaster
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLongArray
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

/**
 * Independent worker owning one speaker's RTSP control channel, NTP/RTP sync beacons,
 * PT=85 retransmit responses, and real-time elevated-priority UDP audio packet transmission.
 */
class SpeakerWorker(
    private var device: SpeakerDevice,
    private val ringBuffer: SharedAudioRingBuffer,
    private val masterClock: MasterClock,
    private val localTimingPort: Int,
    private val onStateChange: (String, ConnectionState, String) -> Unit
) {
    private var job: Job? = null
    private var rtspClient: RtspClient? = null
    private var raopSession: RaopSession? = null
    private var udpSocket: DatagramSocket? = null
    private val syncBroadcaster = RtpSyncBroadcaster(masterClock)

    @Volatile
    private var currentVolume: Float = device.volume

    @Volatile
    private var currentTrimMs: Int = device.syncTrimMs

    fun start(scope: CoroutineScope, pin: String = "3939") {
        if (job?.isActive == true) return
        job = scope.launch(Dispatchers.IO) {
            var hasPlayed = false
            var retryMs = 500L
            onStateChange(device.id, ConnectionState.CONNECTING, "Handshaking...")
            while (isActive) {
                var reconnect = false
                try {
                    val sock = DatagramSocket().apply {
                        runCatching { sendBufferSize = 256 * 1024 }
                        runCatching { receiveBufferSize = 64 * 1024 }
                        runCatching { trafficClass = 0xB8 } // Expedited Forwarding / WMM Voice
                    }
                    udpSocket = sock
                    val targetAddr = InetAddress.getByName(device.host)
                    val initialVolume = currentVolume
                    val session = establishSession(sock.localPort, pin, initialVolume)
                    hasPlayed = true
                    retryMs = 500L

                    runActiveSession(sock, targetAddr, session, initialVolume)
                } catch (ce: CancellationException) {
                    if (!isActive) throw ce
                    // Wait for outer loop cancellation check; control failure propagates below.
                } catch (exc: Exception) {
                    if (!isActive) return@launch
                    if (!hasPlayed) {
                        onStateChange(device.id, ConnectionState.ERROR, exc.message ?: "Connection failed")
                        CastOrchestrator.removeFailedWorker(device.id)
                        return@launch
                    }
                    // PTT deliberately withdraws the AirPlay receiver. Start a new
                    // RTSP session when it comes back, without stopping phone capture.
                    val detail = exc.message?.takeIf { it.isNotBlank() } ?: exc.javaClass.simpleName
                    onStateChange(device.id, ConnectionState.RECONNECTING, "Reconnecting: $detail")
                    rtspClient?.close()
                    reconnect = true
                } finally {
                    cleanup()
                }
                if (!reconnect) break
                delay(retryMs)
                retryMs = (retryMs * 2).coerceAtMost(5_000L)
            }
        }
    }

    private suspend fun runActiveSession(
        sock: DatagramSocket,
        targetAddr: InetAddress,
        session: SessionPorts,
        initialVolume: Float
    ) {
        val parentCtx = currentCoroutineContext()
        val sessionJob = Job(parentCtx[Job])
        val sessionScope = CoroutineScope(parentCtx + sessionJob)
        val udpSendLock = Any()

        // 64-slot lock-free-friendly sent-packet history (~512ms) for PT=85 retransmit requests.
        val txHistSeq = AtomicLongArray(RETRANSMIT_HISTORY_SLOTS).apply {
            for (i in 0 until RETRANSMIT_HISTORY_SLOTS) set(i, -1L)
        }
        val txHistBuf = Array(RETRANSMIT_HISTORY_SLOTS) { ByteArray(MAX_RTP_PACKET_SIZE) }
        val txHistLen = IntArray(RETRANSMIT_HISTORY_SLOTS)

        val fatalControlError = AtomicReference<Throwable?>(null)

        // Decouple RTSP TCP control (/feedback & SET_PARAMETER volume) from the real-time TX loop.
        sessionScope.launch(Dispatchers.IO) {
            var appliedVolume = initialVolume
            var lastVolumeUpdateMs = System.currentTimeMillis()
            var lastFeedbackMs = lastVolumeUpdateMs
            var ctrlFailStreak = 0
            while (isActive && sessionJob.isActive) {
                val nowMs = System.currentTimeMillis()
                val targetVolume = currentVolume
                if (targetVolume != appliedVolume && nowMs - lastVolumeUpdateMs >= 80L) {
                    val db = volumeToDb(targetVolume)
                    try {
                        rtspClient?.setVolumeDb(db)
                        raopSession?.setVolumeDb(db)
                        appliedVolume = targetVolume
                        lastVolumeUpdateMs = nowMs
                        ctrlFailStreak = 0
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: Exception) {
                        if (++ctrlFailStreak >= 5) {
                            fatalControlError.compareAndSet(null, e)
                            sessionJob.cancel()
                            return@launch
                        }
                    }
                }
                if (nowMs - lastFeedbackMs >= 2000L) {
                    try {
                        rtspClient?.sendFeedback()
                        ctrlFailStreak = 0
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: Exception) {
                        if (++ctrlFailStreak >= 5) {
                            fatalControlError.compareAndSet(null, e)
                            sessionJob.cancel()
                            return@launch
                        }
                    }
                    lastFeedbackMs = System.currentTimeMillis()
                }
                delay(80)
            }
        }

        // Keep RTSP reverse event socket drained so TCP receive buffers never stall.
        sessionScope.launch(Dispatchers.IO) {
            rtspClient?.drainEventChannel()
        }

        // Service incoming PT=85 RTP retransmit requests on controlPort without blocking TX.
        sessionScope.launch(Dispatchers.IO) {
            val rxBuf = ByteArray(128)
            val rxPkt = DatagramPacket(rxBuf, rxBuf.size)
            val resendBuf = ByteArray(4 + MAX_RTP_PACKET_SIZE)
            val resendPkt = DatagramPacket(resendBuf, 0, targetAddr, session.controlPort.coerceAtLeast(1))
            while (isActive && sessionJob.isActive && !sock.isClosed) {
                try {
                    rxPkt.length = rxBuf.size
                    sock.receive(rxPkt)
                    if (rxPkt.length >= 8 && session.controlPort > 0 && (rxBuf[1].toInt() and 0x7F) == 85) {
                        val startSeq = ((rxBuf[4].toInt() and 0xFF) shl 8) or (rxBuf[5].toInt() and 0xFF)
                        val count = (((rxBuf[6].toInt() and 0xFF) shl 8) or (rxBuf[7].toInt() and 0xFF)).coerceIn(1, 16)
                        for (i in 0 until count) {
                            val reqSeq = (startSeq + i) and 0xFFFF
                            val slot = reqSeq and (RETRANSMIT_HISTORY_SLOTS - 1)
                            val s1 = txHistSeq.get(slot)
                            if (s1 == reqSeq.toLong()) {
                                val origLen = txHistLen[slot]
                                if (origLen in 12..MAX_RTP_PACKET_SIZE) {
                                    resendBuf[0] = 0x80.toByte()
                                    resendBuf[1] = 0xD6.toByte() // PT=86 RTP retransmit
                                    resendBuf[2] = (reqSeq ushr 8).toByte()
                                    resendBuf[3] = (reqSeq and 0xFF).toByte()
                                    System.arraycopy(txHistBuf[slot], 0, resendBuf, 4, origLen)
                                    val s2 = txHistSeq.get(slot)
                                    if (s1 == s2) {
                                        synchronized(udpSendLock) {
                                            resendPkt.setData(resendBuf, 0, 4 + origLen)
                                            sock.send(resendPkt)
                                        }
                                    }
                                }
                            }
                        }
                    }
                } catch (_: Exception) {
                    if (!isActive || !sessionJob.isActive || sock.isClosed) break
                }
            }
        }

        val txExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "AirPlay2Tx-${device.id}").apply {
                isDaemon = true
                priority = Thread.MAX_PRIORITY
            }
        }
        val txDispatcher = txExecutor.asCoroutineDispatcher()
        try {
            withContext(txDispatcher) {
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }

                val pcmScratch = ByteArray(SharedAudioRingBuffer.BYTES_PER_FRAME)
                val alacScratch = ByteArray(AlacEncoder.VERBATIM_ALAC_SIZE)
                val captureNanoOut = LongArray(1)
                val rtpPacketBuf = ByteArray(MAX_RTP_PACKET_SIZE)
                val rtpHeaderBb = ByteBuffer.wrap(rtpPacketBuf, 0, 12).order(ByteOrder.BIG_ENDIAN)
                val encryptor = session.sharedAudioKey?.let { ChaCha20Poly1305Encryptor(it) }
                val needPcm = encryptor != null && session.codecType == 1
                val txUdpPkt = DatagramPacket(rtpPacketBuf, 0, targetAddr, session.audioPort.coerceAtLeast(1))

                var nextFrame = maxOf(0L, ringBuffer.latestFrameIndex())
                var lastSentFrame = nextFrame
                var lastCaptureNano = System.nanoTime()
                var hasSentFrame = false
                var seq = 1
                var audioNonceCounter = 0L
                var lastSyncNs: Long? = null
                var lastTrimMs = currentTrimMs
                var udpFailStreak = 0
                val maxLagFrames = minOf(24, ringBuffer.capacityFrames - 4)

                while (isActive && sessionJob.isActive) {
                    fatalControlError.get()?.let { throw it }
                    val latestFrame = ringBuffer.latestFrameIndex()
                    if (latestFrame - nextFrame > maxLagFrames) {
                        nextFrame = (latestFrame - 2L).coerceAtLeast(0L)
                        lastSyncNs = null
                    }

                    var sentInTick = 0
                    while (sentInTick < MAX_BURST_FRAMES && isActive && sessionJob.isActive) {
                        val got = ringBuffer.readPrepackedFrame(
                            frameIndex = nextFrame,
                            outPcm = if (needPcm) pcmScratch else null,
                            outAlac = if (!needPcm) alacScratch else null,
                            outCaptureNano = captureNanoOut
                        )
                        if (!got) break

                        val currentIdx = nextFrame++
                        val pktSeq = seq++ and 0xFFFF
                        val rtpTs = masterClock.rtpTimestampForFrame(currentIdx).toInt()
                        rtpHeaderBb.position(0)
                        rtpHeaderBb.put(0x80.toByte())
                        rtpHeaderBb.put(0x60.toByte()) // PT=96 dynamic
                        rtpHeaderBb.putShort(pktSeq.toShort())
                        rtpHeaderBb.putInt(rtpTs)
                        rtpHeaderBb.putInt(0x1337BEEF)

                        val packetLen = if (encryptor != null) {
                            val plainAudio = if (session.codecType == 2) alacScratch else pcmScratch
                            val plainLen = if (session.codecType == 2) {
                                AlacEncoder.VERBATIM_ALAC_SIZE
                            } else {
                                SharedAudioRingBuffer.BYTES_PER_FRAME
                            }
                            12 + encryptor.encryptRtpAudio(
                                counter = audioNonceCounter++,
                                rtpHeaderAadBuf = rtpPacketBuf,
                                aadOffset = 4,
                                aadLen = 8,
                                plainAudio = plainAudio,
                                plainLen = plainLen,
                                outBuf = rtpPacketBuf,
                                outOffset = 12
                            )
                        } else {
                            System.arraycopy(alacScratch, 0, rtpPacketBuf, 12, AlacEncoder.VERBATIM_ALAC_SIZE)
                            12 + AlacEncoder.VERBATIM_ALAC_SIZE
                        }

                        val histSlot = pktSeq and (RETRANSMIT_HISTORY_SLOTS - 1)
                        txHistSeq.set(histSlot, -1L)
                        System.arraycopy(rtpPacketBuf, 0, txHistBuf[histSlot], 0, packetLen)
                        txHistLen[histSlot] = packetLen
                        txHistSeq.set(histSlot, pktSeq.toLong())

                        if (session.audioPort > 0) {
                            try {
                                synchronized(udpSendLock) {
                                    txUdpPkt.setData(rtpPacketBuf, 0, packetLen)
                                    sock.send(txUdpPkt)
                                }
                                udpFailStreak = 0
                            } catch (e: Exception) {
                                if (++udpFailStreak >= 125) throw e
                            }
                        }
                        lastSentFrame = currentIdx
                        lastCaptureNano = captureNanoOut[0]
                        if (!hasSentFrame && udpFailStreak == 0) {
                            onStateChange(device.id, ConnectionState.PLAYING, "Streaming")
                            hasSentFrame = true
                        }
                        sentInTick++
                    }

                    val nowNs = System.nanoTime()
                    val trimMs = currentTrimMs
                    val previousSync = lastSyncNs
                    if (hasSentFrame && session.controlPort > 0 &&
                        (previousSync == null || trimMs != lastTrimMs || nowNs - previousSync >= 500_000_000L)) {
                        synchronized(udpSendLock) {
                            runCatching {
                                syncBroadcaster.sendSyncPacket(
                                    socket = sock,
                                    targetAddr = targetAddr,
                                    controlPort = session.controlPort,
                                    currentFrame = lastSentFrame,
                                    baseDelayMs = 350,
                                    speakerTrimMs = trimMs,
                                    frameCaptureNano = lastCaptureNano,
                                    first = lastSyncNs == null
                                )
                                lastSyncNs = nowNs
                                lastTrimMs = trimMs
                            }
                        }
                    }

                    fatalControlError.get()?.let { throw it }
                    if (sentInTick == 0) {
                        delay(2)
                    } else if (ringBuffer.latestFrameIndex() > nextFrame) {
                        delay(1)
                    }
                }
            }
        } finally {
            sessionJob.cancel()
            runCatching { txDispatcher.close() }
        }
        fatalControlError.get()?.let { err ->
            if (err is Exception) throw err else throw IllegalStateException(err)
        }
    }

    private data class SessionPorts(
        val audioPort: Int,
        val controlPort: Int,
        val sharedAudioKey: ByteArray? = null,
        val codecType: Int = 1
    )

    private suspend fun establishSession(localControlPort: Int, pin: String, initialVolume: Float): SessionPorts {
        val routes = device.preferredRoutes()
        val ap2Attempts = routes.filter { it.route == ProtocolRoute.AIRPLAY2 }
        var ap2Error: String? = null
        for (ap2Target in ap2Attempts) {
            val ap2Port = ap2Target.port
            for (attempt in 1..3) {
                if (job?.isActive == false) {
                    throw kotlinx.coroutines.CancellationException("SpeakerWorker stopped")
                }
                val client = RtspClient(device.host, ap2Port).also { rtspClient = it }
                try {
                    client.connect(timeoutMs = 4000, readTimeoutMs = 10000)
                    client.getInfo()
                    client.pairAndUpgradeControlChannel(pin = pin, transient = pin == "3939")
                    val setup = client.setupNtpAndRealtimeAudio(localTimingPort, localControlPort)
                    if (device.speakerdPort == null) {
                        client.setVolumeDb(volumeToDb(initialVolume))
                    }
                    client.record()
                    return SessionPorts(
                        audioPort = setup.serverAudioDataPort,
                        controlPort = setup.serverControlPort,
                        sharedAudioKey = setup.sharedAudioKey,
                        codecType = setup.codecType
                    )
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (exc: Exception) {
                    if (job?.isActive == false) {
                        throw kotlinx.coroutines.CancellationException("SpeakerWorker stopped")
                    }
                    val errText = exc.message?.takeIf { it.isNotBlank() } ?: exc.javaClass.simpleName
                    val stepError = ":$ap2Port/${client.lastStep}: $errText"
                    if (ap2Error == null || !errText.contains("M2 error: 3")) {
                        ap2Error = stepError
                    }
                    rtspClient?.close()
                    rtspClient = null
                    if (attempt < 3 && !errText.contains("M2 error: 3")) {
                        delay(1000L * attempt)
                    } else {
                        break
                    }
                }
            }
        }
        val skipRaopFallback = device.capabilities.isLitheSpeaker ||
            device.isShairportSync ||
            device.capabilities.isShairportSync ||
            device.capabilities.isAirPlay2Capable ||
            ap2Attempts.any { it.port == 7000 }
        if (skipRaopFallback && ap2Error != null) {
            throw IllegalStateException("AP2@[$ap2Error]")
        }
        onStateChange(device.id, ConnectionState.CONNECTING, "Trying RAOP fallback...")
        val raopCandidates = routes.filter { it.route == ProtocolRoute.RAOP }
            .map { it.port }
            .ifEmpty { listOfNotNull(device.raopPort?.takeIf { it > 0 }, 5000).distinct() }
        val raopErrors = mutableListOf<String>()
        for (raopPort in raopCandidates) {
            try {
                val raop = RaopSession(device.host, raopPort).also { raopSession = it }
                val ports = raop.start(localControlPort, localTimingPort, pairPin = pin)
                if (device.speakerdPort == null) {
                    raop.setVolumeDb(volumeToDb(initialVolume))
                }
                return SessionPorts(ports.audioPort, ports.controlPort, null, codecType = 2)
            } catch (exc: Exception) {
                val errText = exc.message?.takeIf { it.isNotBlank() } ?: exc.javaClass.simpleName
                raopErrors += "RAOP(:$raopPort)=$errText"
                runCatching { raopSession?.stop() }
                raopSession = null
            }
        }
        val msg = buildString {
            if (ap2Error != null) append("AP2@[$ap2Error] | ")
            append(raopErrors.joinToString(" | "))
        }
        throw IllegalStateException(msg)
    }

    fun updateVolume(volume: Float) {
        currentVolume = volume.coerceIn(0f, 1f)
    }

    fun updateSyncTrim(trimMs: Int) {
        currentTrimMs = trimMs.coerceIn(-100, 200)
    }

    fun stop() {
        job?.cancel()
        runCatching { rtspClient?.close() }
        runCatching { raopSession?.close() }
        runCatching { udpSocket?.close() }
    }

    private fun cleanup() {
        runCatching { rtspClient?.teardown() }
        runCatching { raopSession?.stop() }
        runCatching { udpSocket?.close() }
        rtspClient = null
        raopSession = null
        udpSocket = null
    }

    companion object {
        private const val MAX_RTP_PACKET_SIZE = 12 + AlacEncoder.VERBATIM_ALAC_SIZE + 16 + 8
        private const val RETRANSMIT_HISTORY_SLOTS = 64
        private const val MAX_BURST_FRAMES = 3

        fun volumeToDb(linear: Float): Float =
            if (linear <= 0.01f) -144.0f else (-30.0f * (1.0f - linear)).roundToInt().toFloat()
    }
}
