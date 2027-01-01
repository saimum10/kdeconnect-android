/*
 * SPDX-FileCopyrightText: 2026 Saimum
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */
package org.kde.kdeconnect.ui

import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.preference.PreferenceFragmentCompat

/** A page of the advanced audio settings: sets the title of the screen it is shown in. */
abstract class AudioSettingsPageFragment : PreferenceFragmentCompat() {

    @get:StringRes
    protected abstract val titleRes: Int

    override fun onResume() {
        super.onResume()
        (activity as? AppCompatActivity)?.supportActionBar?.setTitle(titleRes)
    }
}
