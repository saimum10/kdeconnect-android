/*
 * SPDX-FileCopyrightText: 2026 Saimum
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */
package org.kde.kdeconnect.plugins.audiostream

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.PlaybackParams
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.core.content.getSystemService
import androidx.preference.PreferenceManager
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import org.kde.kdeconnect.NetworkPacket
import org.kde.kdeconnect.plugins.Plugin
import org.kde.kdeconnect.plugins.PluginFactory.LoadablePlugin
import org.kde.kdeconnect_tp.R

/**
 * Plays audio streamed from the computer on this device's speaker.
 *
 * The computer sends a `kdeconnect.audiostream` packet whose payload is an endless
 * stream, either raw PCM (signed 16 bit little endian) or Opus. Fields in the body:
 *  - `sampleRate` (Int, default 48000, always 48000 for Opus)
 *  - `channels`   (Int, 1 or 2, default 2)
 *  - `encoding`   (String, "pcm_s16le" or "opus")
 *
 * Opus is sent as RTP packets with a 16 bit length in front of each (RFC 4571), see [Opus]. It
 * is decoded with the platform's MediaCodec. Which one the computer sends is its codec setting,
 * which is kept equal to this device's speaker codec setting (advanced audio settings) by [CodecSync]
 * (`kdeconnect.audiostream.codec`).
 *
 * A packet with `stop = true` and no payload stops playback. If the device needs to stop
 * the stream (e.g. audio focus was taken by a phone call) it sends
 * `kdeconnect.audiostream.request` with `stop = true` to the computer.
 *
 * Nothing plays by default. The device page has an on/off switch: turning it on sends
 * `kdeconnect.audiostream.request` with `start = true`, which makes the computer start streaming;
 * turning it off stops playback and asks the computer to stop. The switch always shows the real
 * state, so it also turns on when the computer starts a stream by itself. It is off again whenever
 * the stream ends or the device disconnects.
 *
 * To keep the delay low the payload socket is read on its own thread. The audio waiting to be
 * played is the buffer, whose size, adaptive growth and catch-up speed come from the advanced audio
 * settings, see [AudioSettings].
 */
@LoadablePlugin
class AudioStreamPlugin : Plugin() {

    private val sessionLock = Any()
    private var session: PlaybackSession? = null

    private val codecSync = CodecSync(this, PACKET_TYPE_AUDIOSTREAM_CODEC, AudioSettings.KEY_SPEAKER_CODEC)

    // Between turning the switch on and the computer's stream arriving
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile
    private var startRequested = false
    private val startTimeout = Runnable {
        if (startRequested) {
            Log.i(TAG, "The computer did not start streaming")
            startRequested = false
            notifyUiChanged()
        }
    }

    /** True while playing, or while waiting for the computer to start streaming. */
    val isOn: Boolean
        get() = startRequested || synchronized(sessionLock) { session != null }

    override val displayName: String
        get() = context.resources.getString(R.string.pref_plugin_audiostream)

    override val description: String
        get() = context.resources.getString(R.string.pref_plugin_audiostream_desc)

    override val supportedPacketTypes: Array<String> =
        arrayOf(PACKET_TYPE_AUDIOSTREAM, PACKET_TYPE_AUDIOSTREAM_CODEC)
    override val outgoingPacketTypes: Array<String> =
        arrayOf(PACKET_TYPE_AUDIOSTREAM_REQUEST, PACKET_TYPE_AUDIOSTREAM_CODEC)

    override fun onCreate() {
        codecSync.start(context)
    }

    override fun getUiButtons(): List<PluginUiButton> = listOf(
        PluginUiButton(
            context.getString(R.string.audiostream_button),
            R.drawable.ic_volume,
            checked = isOn
        ) { _ ->
            setOn(!isOn)
        }
    )

    /**
     * The on/off switch. On asks the computer to start streaming, off stops playback and tells
     * the computer to stop. Can be called from any thread.
     */
    fun setOn(on: Boolean) {
        if (on) {
            if (isOn) return
            startRequested = true
            mainHandler.removeCallbacks(startTimeout)
            mainHandler.postDelayed(startTimeout, START_TIMEOUT_MS)
            sendRequest { np -> np["start"] = true }
        } else {
            startRequested = false
            mainHandler.removeCallbacks(startTimeout)
            stopPlayback()
            // Also covers a start request the computer hasn't answered yet
            sendRequest { np -> np["stop"] = true }
        }
        notifyUiChanged()
    }

    override fun onPacketReceived(np: NetworkPacket): Boolean {
        if (np.type == PACKET_TYPE_AUDIOSTREAM_CODEC) {
            codecSync.onPacket(np)
            return true
        }

        if (np.getBoolean("stop", false)) {
            np.payload?.close()
            stopPlayback()
            notifyUiChanged()
            return true
        }

        val payload = np.payload
        val inputStream = payload?.inputStream
        if (payload == null || inputStream == null) {
            Log.w(TAG, "Received an audio stream packet without a payload")
            return false
        }

        val sampleRate = np.getInt("sampleRate", DEFAULT_SAMPLE_RATE)
        val channels = np.getInt("channels", DEFAULT_CHANNELS)
        val encoding = np.getString("encoding", ENCODING_PCM_S16LE)

        val opus = encoding == StreamCodec.ENCODING_OPUS
        val encodingOk = encoding == ENCODING_PCM_S16LE || (opus && sampleRate == Opus.SAMPLE_RATE)

        if (!encodingOk ||
            sampleRate !in MIN_SAMPLE_RATE..MAX_SAMPLE_RATE ||
            channels !in 1..2
        ) {
            Log.w(TAG, "Unsupported stream: encoding=$encoding rate=$sampleRate channels=$channels")
            payload.close()
            return false
        }

        // A new stream replaces whatever was playing
        stopPlayback()
        startRequested = false
        mainHandler.removeCallbacks(startTimeout)

        val newSession = PlaybackSession(
            context.applicationContext,
            payload,
            inputStream,
            sampleRate,
            channels,
            opus,
            onFinished = ::onSessionFinished,
            onStopRequested = ::requestStopOnRemote,
        )
        synchronized(sessionLock) { session = newSession }
        newSession.start()
        notifyUiChanged()
        return true
    }

    override fun onDestroy() {
        codecSync.stop()
        startRequested = false
        mainHandler.removeCallbacks(startTimeout)
        stopPlayback()
    }

    private fun stopPlayback() {
        val old = synchronized(sessionLock) {
            val current = session
            session = null
            current
        }
        old?.stopPlayback()
    }

    private fun onSessionFinished(finished: PlaybackSession) {
        val wasCurrent = synchronized(sessionLock) {
            if (session === finished) {
                session = null
                true
            } else {
                false
            }
        }
        if (wasCurrent) notifyUiChanged()
    }

    private fun requestStopOnRemote() = sendRequest { np -> np["stop"] = true }

    private fun sendRequest(fill: (NetworkPacket) -> Unit) {
        if (!isDeviceInitialized) return
        val np = NetworkPacket(PACKET_TYPE_AUDIOSTREAM_REQUEST)
        fill(np)
        device.sendPacket(np)
    }

    /** Redraws the device page so the switch shows the current state. */
    private fun notifyUiChanged() {
        if (isDeviceInitialized) device.onPluginsChanged()
    }

    /**
     * One streaming session. Reads PCM from the payload socket on its own thread and writes it
     * to an AudioTrack. Everything is released when the stream ends, fails or is stopped.
     */
    private class PlaybackSession(
        private val context: Context,
        private val payload: NetworkPacket.Payload,
        private val inputStream: java.io.InputStream,
        private val sampleRate: Int,
        private val channels: Int,
        private val opus: Boolean,
        private val onFinished: (PlaybackSession) -> Unit,
        private val onStopRequested: () -> Unit,
    ) : Thread("AudioStreamPlayback") {

        @Volatile
        private var stopped = false

        // Set while a transient audio focus loss (e.g. a notification sound) is in effect.
        // Incoming audio is dropped meanwhile so playback resumes live and not delayed.
        @Volatile
        private var focusPaused = false

        // Set after a permanent focus loss. Phone apps sometimes take the focus that way for a
        // call. Playback then waits: if a call (ringing or active) shows up, it resumes by itself
        // once the call is over; if none shows up within FOCUS_LOSS_GRACE_MS it was something
        // else (eg. a music player) and the stream is stopped as before.
        @Volatile
        private var focusLost = false

        @Volatile
        private var focusLostAt = 0L

        @Volatile
        private var sawCall = false

        private var lastFocusCheck = 0L

        // Audio waiting to be played, filled by the reader thread
        private val queue = LinkedBlockingDeque<ByteArray>()

        @Volatile
        private var readerFailure: Exception? = null

        @Volatile
        private var readerDone = false

        // Only used for the log message about dropped audio (reader thread)
        private var droppedChunks = 0
        private var lastDropLog = 0L

        // The advanced audio settings, read again every SETTINGS_REFRESH_MS on the player thread
        private val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        private var settingsLoaded = false
        private var lastSettingsRead = 0L
        private var adaptive = false
        private var maxBufferMs = AudioSettings.DEFAULT_BUFFER_MS

        // The buffer: how much audio is kept queued. The adaptive buffer changes it. The reader
        // thread looks at these three as well
        @Volatile
        private var targetMs = AudioSettings.DEFAULT_BUFFER_MS

        @Volatile
        private var delayReduce = AudioSettings.DEFAULT_DELAY_REDUCE

        @Volatile
        private var speedSupported = true

        // Player thread only
        private var buffering = true // waiting for the queue to fill up
        private var bufferingSince = 0L
        private var trackStarted = false
        private var catchingUp = false
        private var trackMs = 0 // length of the AudioTrack's own buffer
        private var lastUnderruns = 0
        private var underrunGraceUntil = 0L
        private var lastBump = 0L

        // How much audio the AudioTrack holds that is not played yet: the frames given to it minus
        // the frames its playback head has passed, counted from the last resync
        private var frameBytes = 4
        private var writtenFrames = 0L
        private var writtenBase = 0L
        private var headBase = 0L

        // Set (any thread) after the AudioTrack was flushed: it is empty now
        @Volatile
        private var resyncRequested = false

        // Reduce delay: the lowest amount of audio that was ready during the current window
        private var windowStart = 0L
        private var windowMinMs = Int.MAX_VALUE

        @Volatile
        private var track: AudioTrack? = null

        // Only for Opus streams, created and released on the player thread
        private var decoder: OpusDecoder? = null

        private var audioManager: AudioManager? = null
        private var focusRequest: AudioFocusRequest? = null
        private var wifiLock: WifiManager.WifiLock? = null
        private var wakeLock: PowerManager.WakeLock? = null

        private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
            // A session that was replaced or stopped can still get a late focus loss when
            // the new session takes the focus. Ignore it, or it would stop the new stream.
            if (stopped) return@OnAudioFocusChangeListener

            when (change) {
                AudioManager.AUDIOFOCUS_LOSS -> {
                    Log.i(TAG, "Lost audio focus, waiting to see if it is a call")
                    focusLostAt = SystemClock.elapsedRealtime()
                    sawCall = false
                    focusLost = true
                    focusPaused = true
                    runCatching {
                        track?.pause()
                        track?.flush()
                    }
                    resyncRequested = true
                }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                    focusPaused = true
                    runCatching {
                        track?.pause()
                        track?.flush()
                    }
                    resyncRequested = true
                }
                AudioManager.AUDIOFOCUS_GAIN -> {
                    focusLost = false
                    focusPaused = false
                    runCatching { track?.play() }
                }
            }
        }

        /** Can be called from any thread, more than once. */
        fun stopPlayback() {
            if (stopped) return
            stopped = true
            // Closing a payload socket can block, don't do it on the caller's thread
            Thread({ payload.close() }, "AudioStreamClose").start()
        }

        override fun run() {
            // The sound must not stall because the CPU was busy (or slow, with the screen off)
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
            try {
                playLoop()
            } catch (e: IOException) {
                if (!stopped) Log.i(TAG, "Audio stream ended: ${e.message}")
            } catch (e: Exception) {
                Log.e(TAG, "Audio stream failed", e)
            } finally {
                release()
                onFinished(this)
            }
        }

        private fun playLoop() {
            val channelMask = if (channels == 1) {
                AudioFormat.CHANNEL_OUT_MONO
            } else {
                AudioFormat.CHANNEL_OUT_STEREO
            }
            val bytesPerFrame = channels * BYTES_PER_SAMPLE
            frameBytes = bytesPerFrame

            loadSettings(SystemClock.elapsedRealtime())

            // The cushion against a jittery network is the queue, so the track itself only gets a
            // small buffer: TRACK_BUFFER_MS, or the platform minimum if that is larger
            val minBuffer = AudioTrack.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
            val wanted = bytesPerFrame * (sampleRate * TRACK_BUFFER_MS / 1000)
            val bufferSize = if (minBuffer > 0) maxOf(minBuffer, wanted) else wanted
            trackMs = bufferSize / bytesPerFrame * 1000 / sampleRate

            val trackBuilder = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(channelMask)
                        .build()
                )
                .setBufferSizeInBytes(bufferSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
            // Always the low latency path. If the platform refuses a speed change on it, setCatchUp falls back to dropping
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                trackBuilder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            }
            val audioTrack = trackBuilder.build()
            track = audioTrack

            acquireLocks()
            requestAudioFocus()

            // 20 ms chunks, always whole frames
            val chunkSize = bytesPerFrame * (sampleRate / 50)

            // The socket is read on its own thread so it is always drained, even while the
            // AudioTrack write below blocks. All waiting audio is then in `queue`, which is the
            // buffer: the player starts when it holds `targetMs`, plays it down at the speed the
            // sender fills it, speeds up if too much piles up and waits for it to fill again
            // when it ran empty.
            val reader = Thread(
                {
                    runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
                    readLoop(chunkSize)
                },
                "AudioStreamRead"
            )
            reader.isDaemon = true

            val opusDecoder = if (opus) OpusDecoder(channels) else null
            decoder = opusDecoder

            Log.i(
                TAG,
                "Playing ${if (opus) "Opus" else "PCM"} stream: $sampleRate Hz, $channels ch, " +
                    "buffer $targetMs ms (adaptive $adaptive, up to $maxBufferMs ms), " +
                    "reduce delay $delayReduce, track buffer $bufferSize bytes"
            )
            reader.start()

            while (!stopped) {
                val now = SystemClock.elapsedRealtime()
                loadSettings(now)
                if (focusLost) checkPermanentFocusLoss()
                if (readerDone && queue.isEmpty()) break

                if (resyncRequested) {
                    resyncRequested = false
                    resyncTrackPosition(audioTrack)
                }

                if (focusPaused) {
                    // The reader drops all audio meanwhile. When playing resumes, fill the queue again
                    queue.poll(PLAYER_POLL_MS, TimeUnit.MILLISECONDS)
                    buffering = true
                    bufferingSince = now
                    continue
                }

                if (buffering) {
                    if (bufferingSince == 0L) bufferingSince = now
                    val ready = queue.size * CHUNK_MS >= targetMs
                    if (!ready && !readerDone && now - bufferingSince < PREBUFFER_TIMEOUT_MS) {
                        SystemClock.sleep(BUFFER_WAIT_MS)
                        continue
                    }
                    buffering = false
                    bufferingSince = 0L
                    if (!trackStarted) {
                        audioTrack.play()
                        trackStarted = true
                    }
                    // The speaker may report a short underrun while it (re)starts, not a real one
                    lastUnderruns = underrunCount(audioTrack)
                    underrunGraceUntil = now + UNDERRUN_GRACE_MS
                    resyncTrackPosition(audioTrack)
                    windowStart = now
                    windowMinMs = Int.MAX_VALUE
                }

                // Reduce delay: speed up while too much audio is waiting, normal speed again after
                controlCatchUp(audioTrack, now)

                val underruns = underrunCount(audioTrack)
                if (now < underrunGraceUntil) {
                    lastUnderruns = underruns
                } else if (underruns > lastUnderruns) {
                    onUnderrun(audioTrack, now, "the speaker ran out of audio")
                    continue
                }

                val chunk = queue.poll(PLAYER_POLL_MS, TimeUnit.MILLISECONDS)
                if (chunk == null) {
                    onUnderrun(audioTrack, now, "no audio arrived for $PLAYER_POLL_MS ms")
                    continue
                }
                if (focusPaused) continue
                if (opusDecoder != null) {
                    opusDecoder.decode(chunk) { pcm, size -> writePcm(audioTrack, pcm, size) }
                } else {
                    writePcm(audioTrack, chunk, chunk.size)
                }
            }

            if (!stopped) {
                when (val failure = readerFailure) {
                    null -> {}
                    is EOFException -> Log.i(TAG, "Audio stream closed by the sender")
                    else -> throw failure
                }
            }
        }

        /** Reads the advanced audio settings, at most every [SETTINGS_REFRESH_MS]. Player thread. */
        private fun loadSettings(now: Long) {
            if (settingsLoaded && now - lastSettingsRead < SETTINGS_REFRESH_MS) return
            lastSettingsRead = now

            val selected = AudioSettings.bufferMs(prefs)
            val adaptiveOn = AudioSettings.isAdaptive(prefs)
            delayReduce = AudioSettings.isDelayReduce(prefs)
            maxBufferMs = selected

            val previous = targetMs
            targetMs = when {
                // Just switched on: start small, the selected size is only the limit
                adaptiveOn && (!settingsLoaded || !adaptive) -> AudioSettings.adaptiveStartMs(selected)
                adaptiveOn -> minOf(targetMs, selected)
                else -> selected
            }
            adaptive = adaptiveOn

            // A bigger buffer needs the queue to fill up first
            if (settingsLoaded && targetMs > previous) {
                buffering = true
                bufferingSince = now
            }
            settingsLoaded = true
        }

        private fun underrunCount(audioTrack: AudioTrack): Int =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) audioTrack.underrunCount else 0

        /**
         * Playback ran out of audio. The adaptive buffer takes one step up (not more often than
         * every [ADAPT_COOLDOWN_MS] and never above the selected size), then the player waits for
         * the queue to fill up to the buffer again.
         */
        private fun onUnderrun(audioTrack: AudioTrack, now: Long, why: String) {
            if (catchingUp) setCatchUp(audioTrack, false)

            if (adaptive && now - lastBump >= ADAPT_COOLDOWN_MS) {
                val next = AudioSettings.nextStepMs(targetMs, maxBufferMs)
                if (next != targetMs) {
                    lastBump = now
                    targetMs = next
                }
            }
            Log.i(TAG, "Audio ran out ($why), buffer is $targetMs ms")

            buffering = true
            bufferingSince = now
        }

        private fun headFrames(audioTrack: AudioTrack): Long =
            audioTrack.playbackHeadPosition.toLong() and 0xFFFFFFFFL

        /** Treats the AudioTrack as empty from now on (it was flushed, or just started). */
        private fun resyncTrackPosition(audioTrack: AudioTrack) {
            writtenBase = writtenFrames
            headBase = headFrames(audioTrack)
        }

        /** How much audio is inside the AudioTrack and not played yet. */
        private fun trackBufferedMs(audioTrack: AudioTrack): Int {
            val frames = (writtenFrames - writtenBase) - (headFrames(audioTrack) - headBase)
            return (frames * 1000L / sampleRate).toInt().coerceIn(0, trackMs)
        }

        /** The audio that is ready to be played: waiting in the queue, and in the AudioTrack. */
        private fun readyMs(audioTrack: AudioTrack): Int = queue.size * CHUNK_MS + trackBufferedMs(audioTrack)

        /**
         * Reduce delay: when audio piled up, play it faster instead of dropping it, and go back
         * to normal speed when only the buffer is left.
         *
         * Playing starts to speed up only if even the lowest amount of audio that was ready
         * during a whole [CONTROL_WINDOW_MS] was too much, so a short burst from the network does
         * not count. Going back to normal speed is checked all the time, because at 1.5x the extra
         * is worked off quickly and must not be played down into the buffer itself.
         */
        private fun controlCatchUp(audioTrack: AudioTrack, now: Long) {
            if (!delayReduce || !speedSupported) {
                if (catchingUp) setCatchUp(audioTrack, false)
                return
            }
            val ready = readyMs(audioTrack)

            if (catchingUp) {
                if (ready - targetMs <= CATCHUP_STOP_MS) {
                    setCatchUp(audioTrack, false)
                    windowStart = now
                    windowMinMs = Int.MAX_VALUE
                }
                return
            }

            if (ready < windowMinMs) windowMinMs = ready
            if (now - windowStart >= CONTROL_WINDOW_MS) {
                val excess = windowMinMs - targetMs
                windowStart = now
                windowMinMs = Int.MAX_VALUE
                if (excess >= CATCHUP_START_MS) setCatchUp(audioTrack, true)
            }
        }

        private fun setCatchUp(audioTrack: AudioTrack, fast: Boolean) {
            try {
                val speed = if (fast) AudioSettings.CATCHUP_SPEED else 1f
                audioTrack.playbackParams = PlaybackParams().setSpeed(speed).setPitch(1f)
                catchingUp = fast
                Log.i(TAG, if (fast) "Audio piled up, playing at ${speed}x" else "Caught up, back to normal speed")
            } catch (e: Exception) {
                // Then the oldest audio is dropped when too much piles up, as without reduce delay
                Log.w(TAG, "Could not change the playback speed", e)
                speedSupported = false
                catchingUp = false
            }
        }

        private fun writePcm(audioTrack: AudioTrack, data: ByteArray, size: Int) {
            var offset = 0
            while (offset < size && !stopped) {
                val written = audioTrack.write(data, offset, size - offset, AudioTrack.WRITE_BLOCKING)
                if (written < 0) throw IOException("AudioTrack write failed: $written")
                offset += written
                writtenFrames += written / frameBytes
            }
        }

        /**
         * Runs on the reader thread: reads whole chunks from the socket into [queue]. If reduce
         * delay can't deal with it (it is off or the speed can't be changed) and too much audio is
         * waiting, the oldest is dropped down to the buffer, so the delay stays bounded. With
         * reduce delay on, that happens only after [EMERGENCY_EXTRA_MS] of extra delay.
         */
        private fun readLoop(chunkSize: Int) {
            val input = DataInputStream(inputStream)
            try {
                while (!stopped) {
                    // A chunk is 20 ms of audio: PCM, or one Opus packet
                    val chunk = if (opus) Opus.readPacket(input) else ByteArray(chunkSize).also { input.readFully(it) }
                    if (chunk.isEmpty()) continue
                    queue.addLast(chunk)

                    // While audio is paused (focus loss) the player discards everything anyway
                    if (focusPaused) {
                        queue.clear()
                        continue
                    }

                    val target = targetMs
                    val limitMs = if (delayReduce && speedSupported) {
                        target + EMERGENCY_EXTRA_MS
                    } else {
                        // Dropping to a lower mark leaves room, so a slow drift does not cause a
                        // tiny cut every few seconds
                        target + maxOf(DROP_EXTRA_MS, target)
                    }
                    if (queue.size * CHUNK_MS > limitMs) {
                        var dropped = 0
                        while (queue.size * CHUNK_MS > target && queue.pollFirst() != null) dropped++
                        if (dropped > 0) logDropped(dropped)
                    }
                }
            } catch (e: Exception) {
                readerFailure = e
            } finally {
                readerDone = true
            }
        }

        private fun logDropped(chunks: Int) {
            droppedChunks += chunks
            val now = SystemClock.elapsedRealtime()
            if (now - lastDropLog >= DROP_LOG_INTERVAL_MS) {
                Log.i(TAG, "Dropped ${droppedChunks * CHUNK_MS} ms of old audio to stay live")
                droppedChunks = 0
                lastDropLog = now
            }
        }

        private fun isCallActive(): Boolean {
            val mode = audioManager?.mode
            return mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_RINGTONE
        }

        /** Runs on the playback thread after a permanent focus loss, about 4 times a second. */
        private fun checkPermanentFocusLoss() {
            val now = SystemClock.elapsedRealtime()
            if (now - lastFocusCheck < FOCUS_CHECK_INTERVAL_MS) return
            lastFocusCheck = now

            when {
                isCallActive() -> sawCall = true
                sawCall -> {
                    Log.i(TAG, "The call is over, resuming the stream")
                    focusLost = false
                    sawCall = false
                    requestAudioFocus()
                    focusPaused = false
                    runCatching { track?.play() }
                }
                now - focusLostAt > FOCUS_LOSS_GRACE_MS -> {
                    Log.i(TAG, "Focus taken by something other than a call, stopping the stream")
                    focusLost = false
                    onStopRequested()
                    stopPlayback()
                }
            }
        }

        private fun requestAudioFocus() {
            val am = context.getSystemService<AudioManager>() ?: return
            audioManager = am
            val granted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build()
                    )
                    .setOnAudioFocusChangeListener(focusListener)
                    .build()
                focusRequest = request
                am.requestAudioFocus(request)
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
            }
            if (granted != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                // Not fatal, the stream still plays, we just can't be told about interruptions
                Log.w(TAG, "Audio focus was not granted")
            }
        }

        private fun acquireLocks() {
            // Keep Wi-Fi and the CPU awake so playback doesn't stutter with the screen off
            runCatching {
                val wifi = context.getSystemService<WifiManager>()
                if (wifi != null) {
                    val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    } else {
                        @Suppress("DEPRECATION")
                        WifiManager.WIFI_MODE_FULL_HIGH_PERF
                    }
                    wifiLock = wifi.createWifiLock(mode, "KDEConnect:AudioStream").apply {
                        setReferenceCounted(false)
                        acquire()
                    }
                }
            }.onFailure { Log.w(TAG, "Could not acquire Wi-Fi lock", it) }

            runCatching {
                val power = context.getSystemService<PowerManager>()
                wakeLock = power?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "KDEConnect:AudioStream")?.apply {
                    setReferenceCounted(false)
                    acquire(MAX_WAKE_LOCK_MS)
                }
            }.onFailure { Log.w(TAG, "Could not acquire wake lock", it) }
        }

        private fun release() {
            stopped = true
            runCatching { payload.close() }
            queue.clear()

            runCatching { decoder?.release() }
            decoder = null

            runCatching {
                track?.pause()
                track?.flush()
                track?.release()
            }
            track = null

            val am = audioManager
            if (am != null) {
                runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        focusRequest?.let { am.abandonAudioFocusRequest(it) }
                    } else {
                        @Suppress("DEPRECATION")
                        am.abandonAudioFocus(focusListener)
                    }
                }
            }

            runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
            runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
            wifiLock = null
            wakeLock = null
        }
    }

    companion object {
        private const val TAG = "AudioStreamPlugin"

        private const val PACKET_TYPE_AUDIOSTREAM = "kdeconnect.audiostream"
        private const val PACKET_TYPE_AUDIOSTREAM_REQUEST = "kdeconnect.audiostream.request"
        private const val PACKET_TYPE_AUDIOSTREAM_CODEC = "kdeconnect.audiostream.codec"

        private const val ENCODING_PCM_S16LE = "pcm_s16le"
        private const val BYTES_PER_SAMPLE = 2

        // Length of one chunk read from the socket (sampleRate / 50 frames)
        private const val CHUNK_MS = 20

        // The AudioTrack's own buffer, at least. The rest of the buffer is the queue
        private const val TRACK_BUFFER_MS = 40

        // While the queue fills up to the buffer: how often to look, and the longest to wait
        private const val BUFFER_WAIT_MS = 10L
        private const val PREBUFFER_TIMEOUT_MS = 1500L

        // Underruns reported this long after (re)starting playback are not counted
        private const val UNDERRUN_GRACE_MS = 300L

        // How often a running stream reads the advanced audio settings again
        private const val SETTINGS_REFRESH_MS = 500L

        // Reduce delay: speed up when even the lowest amount of audio ready during one window was
        // this much more than the buffer, back to normal speed when only this much more is left
        private const val CONTROL_WINDOW_MS = 300L
        private const val CATCHUP_START_MS = 60
        private const val CATCHUP_STOP_MS = 20

        // Reduce delay on, but the delay grew this far beyond the buffer anyway: drop old audio
        private const val EMERGENCY_EXTRA_MS = 1000

        // Without reduce delay: old audio is dropped when this much more than the buffer is
        // queued (or as much as the buffer, if that is more)
        private const val DROP_EXTRA_MS = 100

        // The adaptive buffer takes at most one step up per this time
        private const val ADAPT_COOLDOWN_MS = 2000L

        // How long the player waits for data before checking for stop, focus loss and so on
        private const val PLAYER_POLL_MS = 100L

        // At most one log line about dropped audio per this interval
        private const val DROP_LOG_INTERVAL_MS = 5000L

        // How long a permanent focus loss may last without a call before the stream is stopped
        private const val FOCUS_LOSS_GRACE_MS = 2000L
        private const val FOCUS_CHECK_INTERVAL_MS = 250L

        private const val DEFAULT_SAMPLE_RATE = 48000
        private const val DEFAULT_CHANNELS = 2
        private const val MIN_SAMPLE_RATE = 8000
        private const val MAX_SAMPLE_RATE = 96000

        // Safety net so a crashed session can never hold the CPU awake forever
        private const val MAX_WAKE_LOCK_MS = 6L * 60 * 60 * 1000

        // How long the switch stays on while waiting for the computer to start streaming
        private const val START_TIMEOUT_MS = 15_000L
    }
}
