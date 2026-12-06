package com.homeinfra.airplay2caster.audio

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Process
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean

class PlaybackCaptureSource(
    private val projection: MediaProjection,
    private val ringBuffer: SharedAudioRingBuffer,
    private val onCaptureError: ((Throwable) -> Unit)? = null
) {
    private val running = AtomicBoolean(false)
    private var captureThread: Thread? = null

    @SuppressLint("MissingPermission")
    fun start() {
        if (!running.compareAndSet(false, true)) return
        val config = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(44100)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()

        val minBuf = AudioRecord.getMinBufferSize(
            44100,
            AudioFormat.CHANNEL_IN_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            running.set(false)
            throw IllegalStateException("Audio playback capture buffer unsupported ($minBuf)")
        }
        val record = AudioRecord.Builder()
            .setAudioFormat(format)
            .setBufferSizeInBytes(maxOf(minBuf, SharedAudioRingBuffer.BYTES_PER_FRAME * 8))
            .setAudioPlaybackCaptureConfig(config)
            .build()

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { record.release() }
            running.set(false)
            throw IllegalStateException("AudioRecord failed to initialize for playback capture")
        }

        captureThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val chunk = ByteArray(SharedAudioRingBuffer.BYTES_PER_FRAME)
            var hasCapturedSignal = false
            try {
                record.startRecording()
                Log.i("PlaybackCapture", "Phone audio capture started")
                while (running.get()) {
                    var read = 0
                    while (read < chunk.size && running.get()) {
                        val n = record.read(chunk, read, chunk.size - read)
                        if (n < 0) {
                            Log.w("PlaybackCapture", "AudioRecord stopped with error $n")
                            if (running.getAndSet(false)) {
                                onCaptureError?.invoke(IllegalStateException("AudioRecord capture stopped (error $n)"))
                            }
                            return@Thread
                        }
                        if (n == 0) {
                            Thread.sleep(5)
                            break
                        }
                        read += n
                    }
                    if (read == chunk.size) {
                        ringBuffer.writeFrame(chunk)
                        if (!hasCapturedSignal && chunk.any { it != 0.toByte() }) {
                            hasCapturedSignal = true
                            Log.i("PlaybackCapture", "Received non-silent PCM")
                        }
                    }
                }
            } catch (exc: Exception) {
                if (running.getAndSet(false)) {
                    Log.e("PlaybackCapture", "Audio capture crashed", exc)
                    onCaptureError?.invoke(exc)
                }
            } finally {
                runCatching { record.stop() }
                runCatching { record.release() }
            }
        }, "AirPlay2Capture").apply { start() }
    }

    fun stop() {
        running.set(false)
        captureThread?.join(500)
        captureThread = null
    }
}
