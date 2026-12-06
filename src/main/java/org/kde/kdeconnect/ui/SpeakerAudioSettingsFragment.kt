/*
 * SPDX-FileCopyrightText: 2026 Saimum
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */
package org.kde.kdeconnect.ui

import android.os.Bundle
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.SwitchPreference
import org.kde.kdeconnect.plugins.audiostream.AudioSettings
import org.kde.kdeconnect_tp.R

/**
 * Settings of the Audio stream plugin: the codec, buffer size, adaptive buffer and reduce delay.
 * The buffer settings are used by [org.kde.kdeconnect.plugins.audiostream.AudioStreamPlugin] also
 * while audio is playing.
 */
class SpeakerAudioSettingsFragment : AudioSettingsPageFragment() {

    override val titleRes: Int = R.string.pref_plugin_audiostream

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        setPreferencesFromResource(R.xml.audio_speaker_preferences, rootKey)

        val buffer = findPreference<ListPreference>(AudioSettings.KEY_BUFFER_MS)
        val adaptive = findPreference<SwitchPreference>(AudioSettings.KEY_ADAPTIVE)

        // With the adaptive buffer on, the size is only the limit it can grow to
        fun showAsLimit(limit: Boolean) {
            val title = if (limit) R.string.audio_buffer_max_title else R.string.audio_buffer_title
            buffer?.setTitle(title)
            buffer?.setDialogTitle(title)
        }
        showAsLimit(adaptive?.isChecked == true)
        adaptive?.onPreferenceChangeListener = Preference.OnPreferenceChangeListener { _, new ->
            showAsLimit(new as Boolean)
            true
        }
    }
}
