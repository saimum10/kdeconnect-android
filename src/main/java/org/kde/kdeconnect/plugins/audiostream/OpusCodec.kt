/*
 * SPDX-FileCopyrightText: 2026 Saimum
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */
package org.kde.kdeconnect.plugins.audiostream

import android.content.Context
import android.content.SharedPreferences
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import androidx.preference.PreferenceManager
import java.io.DataInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.kde.kdeconnect.NetworkPacket
import org.kde.kdeconnect.plugins.Plugin

/**
 * The codec of an audio stream. Every stream (computer speaker, phone microphone) has its own
 * setting, kept in sync with the computer by [CodecSync].
 */
internal object StreamCodec {
    const val PCM = "pcm"
    const val OPUS = "opus"

    /** Key of the setting when it was still a plugin setting of each device (taken over once). */
    const val LEGACY_PREF_KEY = "codec"

    /** Values of the `encoding` field of a stream packet. */
    const val ENCODING_PCM_S16LE = "pcm_s16le"
    const val ENCODING_OPUS = "opus"

    fun normalize(value: String?): String = if (value == OPUS) OPUS else PCM
}

/**
 * Opus streams use no container, only the framing of RFC 4571: every 20 ms Opus packet is sent
 * as an RTP packet (payload type 96, 48000 Hz clock) preceded by its length as a 16 bit big
 * endian number. Opus always runs at 48000 Hz here.
 */
internal object Opus {
    const val SAMPLE_RATE = 48000
    const val FRAME_MS = 20

    /** Samples per channel in one [FRAME_MS] frame. */
    const val FRAME_SAMPLES = SAMPLE_RATE / 1000 * FRAME_MS

    private const val TAG = "Opus"
    private const val RTP_HEADER_SIZE = 12
    private const val RTP_PAYLOAD_TYPE = 96

    /** Whether this device can encode Opus. MediaCodec has an Opus encoder since Android 10. */
    fun canEncode(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        return runCatching {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
                info.isEncoder && info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_AUDIO_OPUS, true) }
            }
        }.getOrDefault(false)
    }

    /**
     * Reads one frame and returns the Opus packet inside it. An empty array means a frame
     * without audio, which is skipped.
     */
    fun readPacket(input: DataInputStream): ByteArray {
        val length = input.readUnsignedShort()
        if (length < RTP_HEADER_SIZE) throw IOException("Bad Opus frame length $length")
        val frame = ByteArray(length)
        input.readFully(frame)

        val first = frame[0].toInt()
        if ((first and 0xC0) != 0x80) throw IOException("Not an RTP packet")

        // Skip the CSRC list and a header extension, if there are any
        var start = RTP_HEADER_SIZE + (first and 0x0F) * 4
        if ((first and 0x10) != 0) {
            if (start + 4 > length) throw IOException("Bad RTP header")
            val words = ((frame[start + 2].toInt() and 0xFF) shl 8) or (frame[start + 3].toInt() and 0xFF)
            start += 4 + words * 4
        }
        var end = length
        if ((first and 0x20) != 0) end -= frame[length - 1].toInt() and 0xFF // padding
        if (start >= end) return ByteArray(0)
        return frame.copyOfRange(start, end)
    }

    /** Builds the frame for one Opus packet, see [readPacket]. */
    fun buildFrame(packet: ByteArray, sequence: Int, timestamp: Int, ssrc: Int): ByteArray {
        val rtpSize = RTP_HEADER_SIZE + packet.size
        val frame = ByteArray(2 + rtpSize)
        frame[0] = (rtpSize ushr 8).toByte()
        frame[1] = rtpSize.toByte()
        frame[2] = 0x80.toByte() // version 2, no padding, no extension, no CSRC
        frame[3] = RTP_PAYLOAD_TYPE.toByte()
        frame[4] = (sequence ushr 8).toByte()
        frame[5] = sequence.toByte()
        for (i in 0 until 4) {
            frame[6 + i] = (timestamp ushr (24 - 8 * i)).toByte()
            frame[10 + i] = (ssrc ushr (24 - 8 * i)).toByte()
        }
        System.arraycopy(packet, 0, frame, 2 + RTP_HEADER_SIZE, packet.size)
        return frame
    }

    internal fun logWarn(message: String) = Log.w(TAG, message)
}

/**
 * Decodes Opus packets with the platform's MediaCodec (available since Android 5). Not thread
 * safe: use it from one thread and release it there.
 */
internal class OpusDecoder(channels: Int) {
    private val codec: MediaCodec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
    private val info = MediaCodec.BufferInfo()
    private var presentationUs = 0L
    private var pcm = ByteArray(Opus.FRAME_SAMPLES * channels * 2)

    init {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, Opus.SAMPLE_RATE, channels)
        // The decoder needs the Opus identification header, the codec delay and the seek pre-roll
        val head = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN)
            .put("OpusHead".toByteArray(Charsets.US_ASCII))
            .put(1.toByte()) // version
            .put(channels.toByte())
            .putShort(PRE_SKIP_SAMPLES.toShort())
            .putInt(Opus.SAMPLE_RATE)
            .putShort(0.toShort()) // output gain
            .put(0.toByte()) // channel mapping family
        head.flip()
        format.setByteBuffer("csd-0", head)
        format.setByteBuffer("csd-1", nanos(PRE_SKIP_SAMPLES * 1_000_000_000L / Opus.SAMPLE_RATE))
        format.setByteBuffer("csd-2", nanos(SEEK_PRE_ROLL_NS))
        try {
            codec.configure(format, null, null, 0)
            codec.start()
        } catch (e: Exception) {
            codec.release()
            throw e
        }
    }

    /**
     * Decodes one Opus packet and passes the PCM (signed 16 bit little endian) that is ready to
     * [onPcm]: the array and how many bytes of it are valid. Can be called without any PCM
     * being ready yet, it then shows up with a later packet.
     */
    fun decode(packet: ByteArray, onPcm: (ByteArray, Int) -> Unit) {
        val inIndex = codec.dequeueInputBuffer(TIMEOUT_US)
        if (inIndex >= 0) {
            val input = codec.getInputBuffer(inIndex)
            if (input != null && packet.size <= input.capacity()) {
                input.clear()
                input.put(packet)
                codec.queueInputBuffer(inIndex, 0, packet.size, presentationUs, 0)
            } else {
                codec.queueInputBuffer(inIndex, 0, 0, presentationUs, 0)
                Opus.logWarn("Dropped an Opus packet of ${packet.size} bytes")
            }
            presentationUs += Opus.FRAME_MS * 1000L
        } else {
            Opus.logWarn("The Opus decoder is full, dropped a packet")
        }

        // One packet normally gives one frame of PCM right away, so wait a little for the first
        var wait = TIMEOUT_US
        while (true) {
            val outIndex = codec.dequeueOutputBuffer(info, wait)
            when {
                outIndex >= 0 -> {
                    val output = codec.getOutputBuffer(outIndex)
                    if (output != null && info.size > 0) {
                        if (pcm.size < info.size) pcm = ByteArray(info.size)
                        output.position(info.offset)
                        output.get(pcm, 0, info.size)
                        onPcm(pcm, info.size)
                    }
                    codec.releaseOutputBuffer(outIndex, false)
                    wait = 0
                }
                outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> return
                // Format or buffers changed: nothing to do, ask again
            }
        }
    }

    fun release() {
        runCatching { codec.stop() }
        runCatching { codec.release() }
    }

    private fun nanos(value: Long): ByteBuffer =
        ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(value).also { it.flip() }

    private companion object {
        const val TIMEOUT_US = 10_000L

        // What libopus (and so the computer) reports for its encoder delay
        const val PRE_SKIP_SAMPLES = 312
        const val SEEK_PRE_ROLL_NS = 80_000_000L
    }
}

/**
 * Encodes PCM into Opus packets with the platform's MediaCodec (Android 10+, see
 * [Opus.canEncode]). Not thread safe: use it from one thread and release it there.
 */
internal class OpusEncoder(private val channels: Int, bitrate: Int) {
    private val codec: MediaCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
    private val info = MediaCodec.BufferInfo()
    private var presentationUs = 0L

    init {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, Opus.SAMPLE_RATE, channels)
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
        } catch (e: Exception) {
            codec.release()
            throw e
        }
    }

    /** Feeds PCM (signed 16 bit little endian), best one [Opus.FRAME_MS] frame at a time. */
    fun feed(pcm: ByteArray, length: Int) {
        val index = codec.dequeueInputBuffer(TIMEOUT_US)
        if (index < 0) {
            Opus.logWarn("The Opus encoder is full, dropped audio")
            return
        }
        val input = codec.getInputBuffer(index) ?: return
        input.clear()
        val size = minOf(length, input.remaining())
        input.put(pcm, 0, size)
        codec.queueInputBuffer(index, 0, size, presentationUs, 0)
        presentationUs += size / (2 * channels) * 1_000_000L / Opus.SAMPLE_RATE
    }

    /** The next encoded packet, or null if none was ready within [waitUs] microseconds. */
    fun poll(waitUs: Long): ByteArray? {
        while (true) {
            val index = codec.dequeueOutputBuffer(info, waitUs)
            when {
                index >= 0 -> {
                    var packet: ByteArray? = null
                    // The first buffers are the codec's setup data, not audio
                    if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && info.size > 0) {
                        val output = codec.getOutputBuffer(index)
                        if (output != null) {
                            packet = ByteArray(info.size)
                            output.position(info.offset)
                            output.get(packet)
                        }
                    }
                    codec.releaseOutputBuffer(index, false)
                    if (packet != null) return packet
                }
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> return null
                // Format or buffers changed: nothing to do, ask again
            }
        }
    }

    fun release() {
        runCatching { codec.stop() }
        runCatching { codec.release() }
    }

    private companion object {
        const val TIMEOUT_US = 10_000L
    }
}

/**
 * Keeps a codec setting equal on this device and on the computer: a change made here (in the
 * advanced audio settings, [prefKey] of the app's default SharedPreferences) is sent over, a
 * change made on the computer is stored here (and shows up in the settings screen). The computer
 * asks for the current value when it connects, so the value on this device wins then. The setting
 * is the same for all devices, so a change also goes to the computers of the other devices.
 *
 * Packet body: `codec` ("pcm" or "opus") sets the value, `request = true` asks for it.
 */
internal class CodecSync(
    private val plugin: Plugin,
    private val packetType: String,
    private val prefKey: String,
) {

    /** The value the computer is known to have, so a value that came from it is not sent back. */
    @Volatile
    private var peerCodec: String? = null

    private lateinit var prefs: SharedPreferences

    // Held here because SharedPreferences only keeps its listeners weakly
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == prefKey) onChangedHere()
    }

    /** The codec to use for the stream this device sends or plays. */
    val codec: String
        get() = StreamCodec.normalize(prefs.getString(prefKey, StreamCodec.PCM))

    /** Call from the plugin's onCreate, when its context is set. */
    fun start(context: Context) {
        peerCodec = null
        prefs = PreferenceManager.getDefaultSharedPreferences(context)

        // The codec used to be a setting of each device's plugin. Take over the old value, once
        if (!prefs.contains(prefKey)) {
            plugin.preferences.getString(StreamCodec.LEGACY_PREF_KEY, null)?.let { old ->
                prefs.edit().putString(prefKey, StreamCodec.normalize(old)).apply()
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
    }

    fun stop() {
        if (::prefs.isInitialized) prefs.unregisterOnSharedPreferenceChangeListener(listener)
    }

    fun onPacket(np: NetworkPacket) {
        if (np.getBoolean("request", false)) {
            send()
            return
        }
        val remote = np.getStringOrNull("codec") ?: return
        if (remote != StreamCodec.PCM && remote != StreamCodec.OPUS) return
        peerCodec = remote
        if (remote != codec) {
            prefs.edit().putString(prefKey, remote).apply()
        }
    }

    private fun onChangedHere() {
        if (codec != peerCodec) send()
    }

    private fun send() {
        val current = codec
        peerCodec = current
        val np = NetworkPacket(packetType)
        np["codec"] = current
        plugin.device.sendPacket(np)
    }
}
