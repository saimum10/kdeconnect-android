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
import android.os.SystemClock
import android.util.Log
import androidx.core.content.getSystemService
import java.io.IOException
import java.io.InputStream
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

    // Only touched by the thread that reads
    private var paused = false
    private var lastCheck = 0L

    // 20 ms of audio. read() never returns more than this so audio reaches the network quickly
    // instead of waiting for the link's large buffer to fill up.
    private val maxChunk = channels * BYTES_PER_SAMPLE * (sampleRate / 50)

    override fun read(): Int = throw IOException("Single byte reads are not supported")

    // Opus only (reading thread): the frame being sent, and encoded packets that are ready
    private var frame = ByteArray(0)
    private var framePos = 0
    private val ready = ArrayDeque<ByteArray>()
    private val frameSource = ByteArray(maxChunk)
    private var sequence = 0
    private var timestamp = 0
    private val ssrc = Random.nextInt()

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (closed.get()) return -1
        return if (encoder != null) readOpus(encoder, b, off, len) else readPcm(b, off, len)
    }

    private fun readPcm(b: ByteArray, off: Int, len: Int): Int {
        val n = record.read(b, off, minOf(len, maxChunk), AudioRecord.READ_BLOCKING)
        if (n > 0) {
            updatePaused()
            if (paused) java.util.Arrays.fill(b, off, off + n, 0.toByte())
        }
        return when {
            closed.get() -> -1
            n >= 0 -> n
            else -> throw IOException("AudioRecord read failed: $n")
        }
    }

    /** Hands out the next frame of Opus packets, in as many reads as the caller needs. */
    private fun readOpus(encoder: OpusEncoder, b: ByteArray, off: Int, len: Int): Int {
        try {
            while (framePos >= frame.size) {
                if (closed.get()) return -1
                val packet = ready.removeFirstOrNull() ?: encodeNext(encoder) ?: continue
                frame = Opus.buildFrame(packet, sequence, timestamp, ssrc)
                framePos = 0
                sequence = (sequence + 1) and 0xFFFF
                timestamp += Opus.FRAME_SAMPLES
            }
            val n = minOf(len, frame.size - framePos)
            System.arraycopy(frame, framePos, b, off, n)
            framePos += n
            return n
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            // The encoder is released by close(), possibly while this thread is using it
            if (closed.get()) return -1
            throw IOException("Opus encoding failed", e)
        }
    }

    /** Records 20 ms, encodes it and returns the first packet that is ready (maybe none yet). */
    private fun encodeNext(encoder: OpusEncoder): ByteArray? {
        var filled = 0
        while (filled < maxChunk) {
            val n = record.read(frameSource, filled, maxChunk - filled, AudioRecord.READ_BLOCKING)
            if (closed.get()) return null
            if (n < 0) throw IOException("AudioRecord read failed: $n")
            filled += n
        }
        updatePaused()
        if (paused) java.util.Arrays.fill(frameSource, 0, maxChunk, 0.toByte())

        encoder.feed(frameSource, maxChunk)
        val first = encoder.poll(POLL_WAIT_US) ?: return null
        while (true) ready.addLast(encoder.poll(0) ?: break)
        return first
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
        runCatching { record.stop() }
        runCatching { echoCanceler?.release() }
        runCatching { encoder?.release() }
        runCatching { record.release() }
        onClosed(this)
    }

    companion object {
        private const val TAG = "MicInputStream"
        private const val BYTES_PER_SAMPLE = 2
        private const val CHECK_INTERVAL_MS = 250L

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
                // ~100 ms, or the platform minimum if that is larger
                val bufferSize = maxOf(minBuffer, channels * BYTES_PER_SAMPLE * (rate / 10))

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
                    )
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
