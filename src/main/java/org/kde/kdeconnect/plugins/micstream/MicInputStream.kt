/*
 * SPDX-FileCopyrightText: 2026 Saimum
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */
package org.kde.kdeconnect.plugins.micstream

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.core.content.getSystemService
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random
import org.kde.kdeconnect.plugins.audiostream.Opus
import org.kde.kdeconnect.plugins.audiostream.OpusEncoder
import org.kde.kdeconnect.plugins.audiostream.StreamCodec

/**
 * An endless [InputStream] of audio recorded from the microphone: raw PCM (signed 16 bit little
 * endian), or Opus when the codec setting says so and the device can encode it (Android 10+).
 * [encoding] tells which one it is. Opus is sent as length prefixed RTP packets, see [Opus].
 *
 * The microphone is recorded on a thread of its own and the audio waits in a short queue, so
 * recording goes on while the network is slow and the link is held up writing to the computer.
 * The queue holds at most [MAX_BACKLOG_MS]: when the network is slower for longer, the oldest
 * audio is dropped. The computer cannot catch up on delay, so old audio would only make the
 * microphone lag from then on.
 *
 * It is used as the payload of a network packet: the link reads from it for as long as the
 * computer keeps the payload connection open. Closing it (which the link does when the connection
 * ends or fails) stops and releases the microphone.
 *
 * While a phone call rings or is active, or Android silences this app's recording (it does that
 * during calls), the stream is "paused": it stays open but only zeros are sent, so nothing of the
 * call can leak to the computer and the stream continues by itself when the call is over.
 * The computer is not told, it just hears silence meanwhile.
 *
 * The recording uses the voice communication source and the platform's acoustic echo canceler,
 * so audio played on this device's speaker (the computer's audio) is removed from the microphone
 * signal. If the device has no echo canceler, the microphone is sent unchanged.
 */
internal class MicInputStream private constructor(
    private val record: AudioRecord,
    val sampleRate: Int,
    val channels: Int,
    private val audioManager: AudioManager?,
    private val echoCanceler: AcousticEchoCanceler?,
    private val encoder: OpusEncoder?,
    private val onClosed: (MicInputStream) -> Unit,
) : InputStream() {

    private val closed = AtomicBoolean(false)

    /** The value of the `encoding` field for this stream. */
    val encoding: String
        get() = if (encoder != null) StreamCodec.ENCODING_OPUS else StreamCodec.ENCODING_PCM_S16LE

    // 20 ms of audio, the unit of everything that is recorded and queued
    private val maxChunk = channels * BYTES_PER_SAMPLE * (sampleRate / 50)

    override fun read(): Int = throw IOException("Single byte reads are not supported")

    // Recorded audio that is waiting to be sent: 20 ms of PCM, or one Opus packet
    private val queue = LinkedBlockingDeque<ByteArray>()

    @Volatile
    private var captureFailure: IOException? = null

    private val capture = Thread({ captureLoop() }, "MicCapture")

    // Capture thread only
    private var paused = false
    private var lastCheck = 0L
    private var droppedChunks = 0
    private var lastDropLog = 0L

    // Reading thread only: the frame being sent, and where the stream is in its numbering
    private var started = false
    private var frame = ByteArray(0)
    private var framePos = 0
    private var sequence = 0
    private var timestamp = 0
    private val ssrc = Random.nextInt()

    /** Starts recording into the queue. Call once, right after [open]. */
    private fun start() = capture.start()

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (!started) {
            // Audio from before the computer connected would only be extra delay
            started = true
            while (queue.size > START_KEEP_CHUNKS && queue.pollFirst() != null) { /* dropped */ }
        }
        while (framePos >= frame.size) {
            if (closed.get()) return -1
            val chunk = try {
                queue.poll(READ_POLL_MS, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException()
            }
            if (chunk == null) {
                // Nothing is waiting: has recording failed?
                captureFailure?.let { throw it }
                continue
            }
            frame = if (encoder != null) {
                Opus.buildFrame(chunk, sequence, timestamp, ssrc).also {
                    sequence = (sequence + 1) and 0xFFFF
                    timestamp += Opus.FRAME_SAMPLES
                }
            } else {
                chunk
            }
            framePos = 0
        }
        val n = minOf(len, frame.size - framePos)
        System.arraycopy(frame, framePos, b, off, n)
        framePos += n
        return n
    }

    /** The capture thread: records 20 ms at a time (encodes it) and puts it in the queue. */
    private fun captureLoop() {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
        val source = ByteArray(maxChunk)
        val enc = encoder
        try {
            while (!closed.get()) {
                var filled = 0
                while (filled < maxChunk) {
                    val n = record.read(source, filled, maxChunk - filled, AudioRecord.READ_BLOCKING)
                    if (closed.get()) return
                    if (n < 0) throw IOException("AudioRecord read failed: $n")
                    filled += n
                }
                updatePaused()
                if (paused) java.util.Arrays.fill(source, 0, maxChunk, 0.toByte())

                if (enc == null) {
                    enqueue(source.copyOf(maxChunk))
                } else {
                    enc.feed(source, maxChunk)
                    val first = enc.poll(POLL_WAIT_US) ?: continue
                    enqueue(first)
                    while (true) enqueue(enc.poll(0) ?: break)
                }
            }
        } catch (e: IOException) {
            captureFailure = e
        } catch (e: Exception) {
            // The recording and the encoder are released by close(), possibly while this thread uses them
            if (!closed.get()) captureFailure = IOException("Recording failed", e)
        }
    }

    private fun enqueue(chunk: ByteArray) {
        queue.addLast(chunk)
        var dropped = 0
        while (queue.size > MAX_BACKLOG_CHUNKS && queue.pollFirst() != null) dropped++
        if (dropped > 0) logDropped(dropped)
    }

    private fun logDropped(chunks: Int) {
        droppedChunks += chunks
        val now = SystemClock.elapsedRealtime()
        if (now - lastDropLog >= DROP_LOG_INTERVAL_MS) {
            Log.i(TAG, "The network was too slow, dropped ${droppedChunks * CHUNK_MS} ms of old microphone audio")
            droppedChunks = 0
            lastDropLog = now
        }
    }

    /** Looks at the call state, but not more often than every [CHECK_INTERVAL_MS]. */
    private fun updatePaused() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastCheck < CHECK_INTERVAL_MS) return
        lastCheck = now

        val shouldPause = isCallActive() || isSilencedBySystem()
        if (shouldPause != paused) {
            paused = shouldPause
            Log.i(TAG, if (paused) "Paused (call or silenced by the system)" else "Resumed")
        }
    }

    private fun isCallActive(): Boolean {
        val mode = audioManager?.mode
        return mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_RINGTONE
    }

    /** Android 10+ marks a recording as silenced when something with priority (a call) needs the mic. */
    private fun isSilencedBySystem(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        val configs = runCatching { audioManager?.activeRecordingConfigurations }.getOrNull() ?: return false
        val session = record.audioSessionId
        return configs.any { it.clientAudioSessionId == session && it.isClientSilenced }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { record.stop() } // wakes the capture thread, if it waits for audio
        if (capture.isAlive && Thread.currentThread() !== capture) {
            runCatching { capture.join(CAPTURE_JOIN_MS) }
        }
        runCatching { echoCanceler?.release() }
        runCatching { encoder?.release() }
        runCatching { record.release() }
        queue.clear()
        onClosed(this)
    }

    companion object {
        private const val TAG = "MicInputStream"
        private const val BYTES_PER_SAMPLE = 2
        private const val CHECK_INTERVAL_MS = 250L

        // Length of one chunk in the queue
        private const val CHUNK_MS = 20

        /**
         * The longest the queue gets. It is what the network may stall without losing audio, and
         * the most delay the microphone can get from that, as the computer cannot catch up.
         */
        private const val MAX_BACKLOG_MS = 200
        private const val MAX_BACKLOG_CHUNKS = MAX_BACKLOG_MS / CHUNK_MS

        // When the computer starts reading, only this much of what was recorded meanwhile is sent
        private const val START_KEEP_CHUNKS = 2

        // How long the reading side waits for audio before it looks at the recording again
        private const val READ_POLL_MS = 100L

        // How long close() waits for the capture thread to stop
        private const val CAPTURE_JOIN_MS = 300L

        // At most one log line about dropped audio per this interval
        private const val DROP_LOG_INTERVAL_MS = 5000L

        // How long to wait for the encoder after feeding it 20 ms (a packet is due every 20 ms)
        private const val POLL_WAIT_US = 20_000L

        // Opus bitrate per channel, plenty for speech
        private const val OPUS_BITRATE_PER_CHANNEL = 32_000

        /**
         * Starts recording. If the requested rate isn't supported it falls back to 48000 and then
         * 44100 Hz (the one rate every device has to support); read the rate that was really
         * used from [sampleRate].
         *
         * With [codec] "opus" the stream is Opus at 48000 Hz if the device can encode it, and PCM
         * otherwise: [encoding] tells what you got.
         *
         * The RECORD_AUDIO permission has to be granted by the caller.
         */
        @SuppressLint("MissingPermission")
        fun open(
            context: Context,
            requestedRate: Int,
            channels: Int,
            codec: String,
            onClosed: (MicInputStream) -> Unit,
        ): MicInputStream {
            val wantOpus = codec == StreamCodec.OPUS
            val useOpus = wantOpus && Opus.canEncode()
            if (wantOpus && !useOpus) Log.w(TAG, "This device cannot encode Opus, sending PCM")

            val audioManager = context.getSystemService<AudioManager>()
            val channelMask = if (channels == 1) AudioFormat.CHANNEL_IN_MONO else AudioFormat.CHANNEL_IN_STEREO
            var lastError: Exception? = null

            val rates = if (useOpus) {
                listOf(Opus.SAMPLE_RATE, requestedRate, 44100)
            } else {
                listOf(requestedRate, 48000, 44100)
            }

            for (rate in rates.distinct()) {
                val minBuffer = AudioRecord.getMinBufferSize(rate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
                if (minBuffer <= 0) continue
                // ~200 ms, or the platform minimum if that is larger: room for the capture thread
                // to be late now and then
                val bufferSize = maxOf(minBuffer, channels * BYTES_PER_SAMPLE * (rate / 5))

                var record: AudioRecord? = null
                try {
                    val created = AudioRecord(
                        MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                        rate,
                        channelMask,
                        AudioFormat.ENCODING_PCM_16BIT,
                        bufferSize
                    )
                    record = created
                    if (created.state != AudioRecord.STATE_INITIALIZED) {
                        created.release()
                        continue
                    }
                    created.startRecording()
                    if (created.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                        created.release()
                        continue
                    }
                    Log.i(TAG, "Recording at $rate Hz, $channels ch, buffer $bufferSize bytes")
                    val encoder = if (useOpus && rate == Opus.SAMPLE_RATE) createEncoder(channels) else null
                    return MicInputStream(
                        created, rate, channels, audioManager, attachEchoCanceler(created), encoder, onClosed
                    ).also { it.start() }
                } catch (e: Exception) {
                    Log.w(TAG, "Could not record at $rate Hz", e)
                    lastError = e
                    runCatching { record?.release() }
                }
            }
            throw IOException("Could not start the microphone", lastError)
        }

        /** An Opus encoder, or null if it cannot be started (the stream is then PCM). */
        private fun createEncoder(channels: Int): OpusEncoder? = try {
            OpusEncoder(channels, OPUS_BITRATE_PER_CHANNEL * channels).also { Log.i(TAG, "Encoding Opus") }
        } catch (e: Exception) {
            Log.w(TAG, "Could not start the Opus encoder, sending PCM", e)
            null
        }

        /** The echo canceler of this recording, or null if the device has none (or it fails). */
        private fun attachEchoCanceler(record: AudioRecord): AcousticEchoCanceler? {
            if (!AcousticEchoCanceler.isAvailable()) {
                Log.w(TAG, "No echo canceler on this device, the microphone is sent as is")
                return null
            }
            var aec: AcousticEchoCanceler? = null
            return try {
                aec = AcousticEchoCanceler.create(record.audioSessionId)
                if (aec != null && aec.setEnabled(true) == AudioEffect.SUCCESS) {
                    Log.i(TAG, "Echo cancellation is on")
                    aec
                } else {
                    Log.w(TAG, "Could not enable the echo canceler")
                    aec?.release()
                    null
                }
            } catch (e: Exception) {
                Log.w(TAG, "Could not set up the echo canceler", e)
                runCatching { aec?.release() }
                null
            }
        }
    }
}
