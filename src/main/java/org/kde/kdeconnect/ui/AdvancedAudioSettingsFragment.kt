/*
 * SPDX-FileCopyrightText: 2026 Saimum
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */
package org.kde.kdeconnect.ui

import android.os.Bundle
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.SwitchPreference
import org.kde.kdeconnect.plugins.audiostream.AudioSettings
import org.kde.kdeconnect_tp.R

/**
 * Buffer size, adaptive buffer and reduce delay of the speaker stream. They are stored in the
 * app's default SharedPreferences and used by [org.kde.kdeconnect.plugins.audiostream.AudioStreamPlugin],
 * also while audio is playing.
 */
class AdvancedAudioSettingsFragment : PreferenceFragmentCompat() {

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        setPreferencesFromResource(R.xml.advanced_audio_preferences, rootKey)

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
