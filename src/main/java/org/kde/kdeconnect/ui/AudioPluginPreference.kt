/*
 * SPDX-FileCopyrightText: 2026 Saimum
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */
package org.kde.kdeconnect.ui

import android.content.Context
import android.util.TypedValue
import android.view.View
import androidx.annotation.StringRes
import androidx.preference.PreferenceViewHolder
import androidx.preference.SwitchPreference
import org.kde.kdeconnect_tp.R

/**
 * A row like those in the plugin list of a device (see [PluginPreference]), for a plugin that is
 * switched on and off for all devices in the advanced audio settings: name and description, a
 * switch on the right and, while the switch is on, a divider. Tapping the switch toggles it,
 * tapping the text calls [onOpenDetails] (the settings of the plugin).
 */
class AudioPluginPreference(
    context: Context,
    prefKey: String,
    @StringRes titleRes: Int,
    @StringRes summaryRes: Int,
    private val onOpenDetails: () -> Unit,
) : SwitchPreference(context) {

    init {
        layoutResource = R.layout.preference_with_button
        key = prefKey
        setDefaultValue(true)
        setTitle(titleRes)
        setSummary(summaryRes)
    }

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)

        val toggleListener = View.OnClickListener {
            val newState = !isChecked
            isChecked = newState // Saves it, which the advanced audio settings page acts on
            onStateChanged(holder, newState)
        }

        val content = holder.findViewById(R.id.content)
        val widget = holder.findViewById(android.R.id.widget_frame)
        val parent = holder.itemView
        content.setOnClickListener { onOpenDetails() }
        widget.setOnClickListener(toggleListener)
        parent.setOnClickListener(toggleListener)

        val value = TypedValue()
        context.theme.resolveAttribute(android.R.attr.selectableItemBackground, value, true)
        content.setBackgroundResource(value.resourceId)
        widget.setBackgroundResource(value.resourceId)

        onStateChanged(holder, isChecked)
    }

    private fun onStateChanged(holder: PreferenceViewHolder, checked: Boolean) {
        val content = holder.findViewById(R.id.content)
        val divider = holder.findViewById(R.id.divider)
        val widget = holder.findViewById(android.R.id.widget_frame)
        val parent = holder.itemView

        // The settings can only be opened while the plugin is on
        divider.visibility = if (checked) View.VISIBLE else View.GONE
        content.isClickable = checked
        widget.isClickable = checked
        parent.isClickable = !checked

        if (checked) {
            // Cancel duplicate ripple caused by pressed state of parent propagating down
            content.isPressed = false
            content.background.jumpToCurrentState()
            widget.isPressed = false
            widget.background.jumpToCurrentState()
        }
    }
}
