/*
 * SPDX-FileCopyrightText: 2026 Saimum
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */
package org.kde.kdeconnect.ui

import android.os.Bundle
import org.kde.kdeconnect.base.BaseActivity
import org.kde.kdeconnect_tp.R
import org.kde.kdeconnect_tp.databinding.ActivityPluginSettingsBinding

/** Opened from the 3-dot menu of the main page. Holds [AdvancedAudioSettingsFragment]. */
class AdvancedAudioSettingsActivity : BaseActivity<ActivityPluginSettingsBinding>() {

    override val binding by lazy { ActivityPluginSettingsBinding.inflate(layoutInflater) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setSupportActionBar(binding.toolbarLayout.toolbar)
        supportActionBar?.apply {
            setDisplayHomeAsUpEnabled(true)
            setDisplayShowHomeEnabled(true)
            setTitle(R.string.advanced_audio_settings)
        }

        if (supportFragmentManager.findFragmentById(R.id.fragmentPlaceHolder) == null) {
            supportFragmentManager
                .beginTransaction()
                .add(R.id.fragmentPlaceHolder, AdvancedAudioSettingsFragment())
                .commit()
        }
    }

    override fun onSupportNavigateUp(): Boolean {
        onBackPressedDispatcher.onBackPressed()
        return true
    }
}
