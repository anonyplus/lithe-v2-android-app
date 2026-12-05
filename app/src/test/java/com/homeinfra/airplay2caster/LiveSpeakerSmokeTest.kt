package com.homeinfra.airplay2caster

import com.homeinfra.airplay2caster.audio.SharedAudioRingBuffer
import com.homeinfra.airplay2caster.discovery.ConnectionState
import com.homeinfra.airplay2caster.discovery.EndpointDeduplicator
import com.homeinfra.airplay2caster.discovery.RawMdnsEndpoint
import com.homeinfra.airplay2caster.engine.SpeakerWorker
import com.homeinfra.airplay2caster.sync.MasterClock
import com.homeinfra.airplay2caster.sync.NtpTimingServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference


/**
 * End-to-end live-LAN smoke test exercising the full APK pipeline:
 * EndpointDeduplicator (_raop._tcp. only) -> SpeakerDevice -> NtpTimingServer -> SpeakerWorker -> RtspClient -> RTP audio.
 * Skipped during normal unit test runs unless LIVE_SPEAKER_IP is set (supports comma-separated IPs).
 */
class LiveSpeakerSmokeTest {

    @Test
    fun streamToLiveSpeaker() {
        val rawIps = (System.getProperty("liveSpeakerIp") ?: System.getenv("LIVE_SPEAKER_IP"))
            ?.takeIf { it.isNotBlank() }
        assumeTrue("Set LIVE_SPEAKER_IP=<ip1,ip2,...> to run live speaker test", rawIps != null)
        val ips = rawIps!!.split(",").map { it.trim() }.filter { it.isNotBlank() }

        val failures = mutableListOf<String>()
        for (host in ips) {
            println("====================================================")
            println("[LIVE-E2E] Testing full SpeakerWorker pipeline -> $host:7000")
            val clock = MasterClock()
            val timingServer = NtpTimingServer(clock).apply { start() }
            val ringBuffer = SharedAudioRingBuffer()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

            val pcm = ByteArray(SharedAudioRingBuffer.BYTES_PER_FRAME)
            val dedup = EndpointDeduplicator()
            val device = dedup.upsert(
                RawMdnsEndpoint(
                    serviceType = "_raop._tcp.",
                    serviceName = "CC90932C691C@LitheTestSpeaker",
                    host = host,
                    port = 7000,
                    txt = mapOf(
                        "cn" to "0,1",
                        "et" to "0,4",
                        "ft" to "0x445F8A00,0x1C340",
                        "am" to "WiFiCeilingSpeakerV2",
                        "sf" to "0x4",
                        "vs" to "366.0"
                    )
                )
            )
            println("[LIVE-E2E] Deduplicated device: airplayPort=${device.airplayPort}, raopPort=${device.raopPort}, preferredRoute=${device.preferredRoute}, isAp2Capable=${device.capabilities.isAirPlay2Capable}")

            val latestState = AtomicReference(ConnectionState.DISCONNECTED)
            val latestDetail = AtomicReference("")
            val worker = SpeakerWorker(device, ringBuffer, clock, timingServer.localPort) { _, st, detail ->
                println("[LIVE-E2E] [$host] State -> $st ($detail)")
                latestState.set(st)
                latestDetail.set(detail)
            }

            val exercisePtt = System.getenv("LIVE_SPEAKER_PTT") == "1"
            var resumed = false
            val t0 = System.currentTimeMillis()
            try {
                worker.updateVolume(0.35f)
                worker.start(scope, pin = "3939")
                val deadline = System.currentTimeMillis() + 20_000L
                while (System.currentTimeMillis() < deadline) {
                    ringBuffer.writeFrame(pcm)
                    if (latestState.get() == ConnectionState.PLAYING) {
                        if (exercisePtt) {
                            val addr = InetAddress.getByName(host)
                            DatagramSocket().use { udp ->
                                repeat(400) { index ->
                                    val packet = ByteBuffer.allocate(12 + 441 * 4)
                                        .put(0x80.toByte()).put(96.toByte()).putShort(index.toShort())
                                        .putInt(index * 441).putInt(0x41503250).array()
                                    udp.send(DatagramPacket(packet, packet.size, addr, 5004))
                                    ringBuffer.writeFrame(pcm)
                                    Thread.sleep(10)
                                }
                            }
                            val resumeDeadline = System.currentTimeMillis() + 24_000
                            var interrupted = latestState.get() == ConnectionState.RECONNECTING
                            while (System.currentTimeMillis() < resumeDeadline) {
                                val state = latestState.get()
                                if (state == ConnectionState.RECONNECTING) interrupted = true
                                if (interrupted && state == ConnectionState.PLAYING) {
                                    resumed = true
                                    break
                                }
                                ringBuffer.writeFrame(pcm)
                                Thread.sleep(8)
                            }
                        } else {
                            repeat(500) { index ->
                                if (index == 250) worker.updateVolume(0.25f)
                                ringBuffer.writeFrame(pcm)
                                Thread.sleep(8)
                            }
                        }
                        break
                    }
                    if (latestState.get() == ConnectionState.ERROR) {
                        break
                    }
                    Thread.sleep(20)
                }
                val elapsed = System.currentTimeMillis() - t0
                val finalState = latestState.get()
                val finalDetail = latestDetail.get()
                println("[LIVE-E2E] [$host] Final state=$finalState detail='$finalDetail' (${elapsed}ms)")
                if (finalState != ConnectionState.PLAYING || (exercisePtt && !resumed)) {
                    failures += "$host -> $finalState ($finalDetail) after ${elapsed}ms"
                }
            } finally {
                runCatching { worker.stop() }
                runCatching { timingServer.stop() }
                runCatching { scope.cancel() }
            }
        }
        if (failures.isNotEmpty()) {
            throw AssertionError("Live speaker failures:\n" + failures.joinToString("\n"))
        }
    }
    @Test
    fun streamToLiveGroup() {
        val hosts = System.getenv("LIVE_SPEAKER_GROUP").orEmpty()
            .split(',').map(String::trim).filter(String::isNotEmpty).distinct()
        assumeTrue("Set LIVE_SPEAKER_GROUP to at least two speaker IPv4 addresses", hosts.size >= 2)
        val clock = MasterClock()
        val timing = NtpTimingServer(clock).apply { start() }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val frames = SharedAudioRingBuffer()
        val silence = ByteArray(SharedAudioRingBuffer.BYTES_PER_FRAME)
        val states = ConcurrentHashMap<String, Pair<ConnectionState, String>>()
        val workers = hosts.mapIndexed { index, host ->
            val device = EndpointDeduplicator().upsert(
                RawMdnsEndpoint("_raop._tcp.", "${(0x020000000000L + index).toString(16)}@Group test",
                    host, 7000, mapOf("cn" to "0,1", "et" to "0,4", "ft" to "0x445F8A00,0x1C340",
                        "am" to "WiFiCeilingSpeakerV2", "sf" to "0x4", "vs" to "366.0"))
            )
            SpeakerWorker(device, frames, clock, timing.localPort) { _, state, detail ->
                states[host] = state to detail
                println("Group $host $state $detail")
            }
        }
        try {
            workers.forEach { it.updateVolume(0f); it.start(scope, pin = "3939") }
            val deadline = System.nanoTime() + 25_000_000_000L
            var simultaneousSince = 0L
            var simultaneous = false
            while (System.nanoTime() < deadline) {
                frames.writeFrame(silence)
                if (hosts.all { states[it]?.first == ConnectionState.PLAYING }) {
                    if (simultaneousSince == 0L) simultaneousSince = System.nanoTime()
                    if (System.nanoTime() - simultaneousSince >= 5_000_000_000L) {
                        simultaneous = true
                        break
                    }
                } else {
                    simultaneousSince = 0
                }
                Thread.sleep(8)
            }
            assertTrue("Group did not stay playing simultaneously for 5 seconds: $states", simultaneous)
        } finally {
            workers.forEach { runCatching { it.stop() } }
            scope.cancel()
            timing.stop()
        }
    }

}
