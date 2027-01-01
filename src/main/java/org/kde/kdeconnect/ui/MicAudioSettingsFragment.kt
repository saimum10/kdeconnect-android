/*
 * SPDX-FileCopyrightText: 2026 Saimum
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */
package org.kde.kdeconnect.ui

import android.os.Bundle
import org.kde.kdeconnect_tp.R

/** Settings of the Phone microphone plugin: the codec. */
class MicAudioSettingsFragment : AudioSettingsPageFragment() {

    override val titleRes: Int = R.string.pref_plugin_micstream

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        setPreferencesFromResource(R.xml.audio_mic_preferences, rootKey)
    }
}
