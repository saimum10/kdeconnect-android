/*
 * SPDX-FileCopyrightText: 2026 Saimum
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */
package org.kde.kdeconnect.plugins.audiostream

import android.content.SharedPreferences
import org.kde.kdeconnect.plugins.Plugin
import org.kde.kdeconnect.plugins.micstream.MicStreamPlugin

/**
 * The "Advanced audio settings". They are app wide (the default SharedPreferences). The buffer
 * settings are read again by a running speaker stream every moment, so a change applies without
 * restarting the audio. The codecs ([KEY_SPEAKER_CODEC], [KEY_MIC_CODEC]) are used when a stream
 * starts.
 *
 *  - [KEY_BUFFER_MS]: how much audio is kept queued before playing, the cushion against a
 *    jittery network. A bigger buffer survives a worse network but adds delay.
 *  - [KEY_ADAPTIVE]: start with a small buffer ([ADAPTIVE_START_MS]) and only make it bigger, one
 *    step at a time, when playback ran out of audio. The selected buffer is then the largest it
 *    may become.
 *  - [KEY_DELAY_REDUCE]: when audio piles up, play it faster ([CATCHUP_SPEED]) until the delay is
 *    back to the buffer, instead of dropping the old audio.
 */
object AudioSettings {
    /** On/off of the Audio stream and Phone microphone plugins, the same for all devices. */
    const val KEY_SPEAKER_ENABLED = "audio_stream_enabled"
    const val KEY_MIC_ENABLED = "mic_stream_enabled"

    const val KEY_BUFFER_MS = "audio_buffer_ms"
    const val KEY_ADAPTIVE = "audio_adaptive_buffer"
    const val KEY_DELAY_REDUCE = "audio_delay_reduce"

    /** "pcm" or "opus", see [StreamCodec]. The same for all devices, kept equal on the computer by [CodecSync]. */
    const val KEY_SPEAKER_CODEC = "audio_speaker_codec"
    const val KEY_MIC_CODEC = "audio_mic_codec"

    const val DEFAULT_BUFFER_MS = 100
    const val DEFAULT_ADAPTIVE = false
    const val DEFAULT_DELAY_REDUCE = true

    /** The buffer sizes that can be chosen, also the steps the adaptive buffer goes through. */
    val BUFFER_STEPS_MS = intArrayOf(50, 100, 200, 300, 400, 500)

    /** Where the adaptive buffer starts (or the selected size, if that is smaller). */
    const val ADAPTIVE_START_MS = 100

    /** Playback speed while catching up with audio that piled up. */
    const val CATCHUP_SPEED = 1.2f

    /**
     * The key of the on/off switch of these two plugins in the advanced audio settings, null for
     * every other plugin. Their switch is not in the plugin list of each device.
     */
    fun enabledKeyOf(pluginKey: String): String? = when (pluginKey) {
        Plugin.getPluginKey(AudioStreamPlugin::class.java) -> KEY_SPEAKER_ENABLED
        Plugin.getPluginKey(MicStreamPlugin::class.java) -> KEY_MIC_ENABLED
        else -> null
    }

    fun bufferMs(prefs: SharedPreferences): Int {
        val value = prefs.getString(KEY_BUFFER_MS, null)?.toIntOrNull()
        return if (value != null && value in BUFFER_STEPS_MS) value else DEFAULT_BUFFER_MS
    }

    fun isAdaptive(prefs: SharedPreferences): Boolean = prefs.getBoolean(KEY_ADAPTIVE, DEFAULT_ADAPTIVE)

    fun isDelayReduce(prefs: SharedPreferences): Boolean = prefs.getBoolean(KEY_DELAY_REDUCE, DEFAULT_DELAY_REDUCE)

    /** The buffer an adaptive stream starts with, when [maxMs] is the selected size. */
    fun adaptiveStartMs(maxMs: Int): Int = minOf(ADAPTIVE_START_MS, maxMs)

    /** The next bigger step after [currentMs], not above [maxMs]. [currentMs] if there is none. */
    fun nextStepMs(currentMs: Int, maxMs: Int): Int =
        BUFFER_STEPS_MS.firstOrNull { it > currentMs && it <= maxMs } ?: currentMs
}
