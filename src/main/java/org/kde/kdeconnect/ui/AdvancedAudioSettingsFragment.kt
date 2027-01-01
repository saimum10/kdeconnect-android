/*
 * SPDX-FileCopyrightText: 2026 Saimum
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */
package org.kde.kdeconnect.ui

import android.content.SharedPreferences
import android.os.Bundle
import androidx.fragment.app.Fragment
import org.kde.kdeconnect.KdeConnect
import org.kde.kdeconnect.plugins.audiostream.AudioSettings
import org.kde.kdeconnect_tp.R

/**
 * The first page of the advanced audio settings: the Audio stream and Phone microphone plugins,
 * each with a switch (on for all devices at once) and, while it is on, its own page of settings
 * ([SpeakerAudioSettingsFragment], [MicAudioSettingsFragment]). They are stored in the app's
 * default SharedPreferences, so they are the same for all devices.
 */
class AdvancedAudioSettingsFragment : AudioSettingsPageFragment() {

    override val titleRes: Int = R.string.advanced_audio_settings

    // A plugin switch was changed: load or unload the plugin on all devices. Held here because
    // SharedPreferences only keeps its listeners weakly
    private val pluginSwitchListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == AudioSettings.KEY_SPEAKER_ENABLED || key == AudioSettings.KEY_MIC_ENABLED) {
            KdeConnect.getInstance().reloadAllDevicePlugins()
        }
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        val context = preferenceManager.context
        val screen = preferenceManager.createPreferenceScreen(context)
        preferenceScreen = screen

        screen.addPreference(
            AudioPluginPreference(
                context,
                AudioSettings.KEY_SPEAKER_ENABLED,
                R.string.pref_plugin_audiostream,
                R.string.pref_plugin_audiostream_desc,
            ) { openPage(SpeakerAudioSettingsFragment()) }
        )
        screen.addPreference(
            AudioPluginPreference(
                context,
                AudioSettings.KEY_MIC_ENABLED,
                R.string.pref_plugin_micstream,
                R.string.pref_plugin_micstream_desc,
            ) { openPage(MicAudioSettingsFragment()) }
        )
    }

    private fun openPage(page: Fragment) {
        parentFragmentManager
            .beginTransaction()
            .replace(R.id.fragmentPlaceHolder, page)
            .addToBackStack(null)
            .commit()
    }

    override fun onStart() {
        super.onStart()
        preferenceManager.sharedPreferences?.registerOnSharedPreferenceChangeListener(pluginSwitchListener)
    }

    override fun onStop() {
        preferenceManager.sharedPreferences?.unregisterOnSharedPreferenceChangeListener(pluginSwitchListener)
        super.onStop()
    }
}
