/*
 * SPDX-FileCopyrightText: 2026 Saimum
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */
package org.kde.kdeconnect.plugins.micstream

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.getSystemService
import org.kde.kdeconnect.NetworkPacket
import org.kde.kdeconnect.helpers.LifecycleHelper
import org.kde.kdeconnect.helpers.NotificationHelper
import org.kde.kdeconnect.plugins.Plugin
import org.kde.kdeconnect.plugins.PluginFactory.LoadablePlugin
import org.kde.kdeconnect.plugins.audiostream.CodecSync
import org.kde.kdeconnect.ui.PluginSettingsFragment
import org.kde.kdeconnect_tp.R

/**
 * Sends the microphone of this device to the computer, which exposes it as a regular microphone.
 *
 * Sends a `kdeconnect.micstream` packet whose payload is an endless stream, either raw PCM
 * (signed 16 bit little endian) or Opus (Android 10+). Fields in the body: `sampleRate`,
 * `channels`, `encoding` ("pcm_s16le" or "opus"). Which one is sent is the codec setting of this
 * plugin, which [CodecSync] keeps equal to the computer's codec setting
 * (`kdeconnect.micstream.codec`). Opus is always 48000 Hz and sent as length prefixed RTP packets.
 *
 * The computer can ask for it with `kdeconnect.micstream.request`: `start = true` (optional
 * `sampleRate`, `channels`) or `stop = true`.
 *
 * Android only lets an app start recording when it is visible or the user just interacted with
 * one of its notifications, so a request that arrives while the app is in the background is
 * answered with a notification the user has to tap. The recording itself runs in
 * [MicStreamService], a foreground service of type "microphone".
 *
 * The microphone is never used by default. The device page has an on/off switch that shows whether
 * it is being shared right now; it turns off again when the stream ends or the device disconnects.
 */
@LoadablePlugin
class MicStreamPlugin : Plugin() {

    private val lock = Any()
    private var input: MicInputStream? = null

    private val codecSync = CodecSync(this, PACKET_TYPE_MICSTREAM_CODEC)

    val isStreaming: Boolean
        get() = synchronized(lock) { input != null }

    override val displayName: String
        get() = context.resources.getString(R.string.pref_plugin_micstream)

    override val description: String
        get() = context.resources.getString(R.string.pref_plugin_micstream_desc)

    override val supportedPacketTypes: Array<String> =
        arrayOf(PACKET_TYPE_MICSTREAM_REQUEST, PACKET_TYPE_MICSTREAM_CODEC)
    override val outgoingPacketTypes: Array<String> =
        arrayOf(PACKET_TYPE_MICSTREAM, PACKET_TYPE_MICSTREAM_CODEC)

    override val hasSettings: Boolean = true

    override fun getSettingsFragment(activity: Activity): PluginSettingsFragment {
        return PluginSettingsFragment.newInstance(pluginKey, device.deviceId, R.xml.micstreamplugin_preferences)
    }

    override fun onCreate() {
        codecSync.start()
    }

    override val requiredPermissions: Array<String> = arrayOf(Manifest.permission.RECORD_AUDIO)
    override val permissionExplanation: Int = R.string.micstream_permission_explanation

    override fun getUiButtons(): List<PluginUiButton> = listOf(
        PluginUiButton(
            context.getString(R.string.micstream_button),
            R.drawable.ic_mic_black,
            checked = isStreaming
        ) { parentActivity ->
            // The app is visible here, which is what lets Android start the microphone
            if (isStreaming) {
                MicStreamService.stop(parentActivity)
            } else {
                MicStreamService.start(parentActivity, device.deviceId, DEFAULT_SAMPLE_RATE, DEFAULT_CHANNELS)
            }
        }
    )

    override fun onPacketReceived(np: NetworkPacket): Boolean {
        if (np.type == PACKET_TYPE_MICSTREAM_CODEC) {
            codecSync.onPacket(np)
            return true
        }

        if (np.getBoolean("stop", false)) {
            hideRequestNotification()
            MicStreamService.stop(context)
            return true
        }

        if (np.getBoolean("start", false)) {
            if (isStreaming) return true
            val sampleRate = np.getInt("sampleRate", DEFAULT_SAMPLE_RATE).coerceIn(MIN_SAMPLE_RATE, MAX_SAMPLE_RATE)
            val channels = np.getInt("channels", DEFAULT_CHANNELS).coerceIn(1, 2)

            if (LifecycleHelper.isInForeground) {
                MicStreamService.start(context, device.deviceId, sampleRate, channels)
            } else {
                showRequestNotification(sampleRate, channels)
            }
        }
        return true
    }

    override fun onDestroy() {
        codecSync.stop()
        hideRequestNotification()
        endStreaming()
    }

    /**
     * Called by [MicStreamService] once it is running in the foreground.
     *
     * @param onEnded invoked when the stream ends for any reason, so the service can stop
     * @return false if recording could not be started
     */
    fun beginStreaming(sampleRate: Int, channels: Int, onEnded: () -> Unit): Boolean {
        if (!isPermissionGranted(Manifest.permission.RECORD_AUDIO)) {
            Log.w(TAG, "RECORD_AUDIO is not granted")
            return false
        }

        val stream = synchronized(lock) {
            if (input != null) return true // Already streaming

            try {
                MicInputStream.open(context.applicationContext, sampleRate, channels, codecSync.codec) { closed ->
                    synchronized(lock) { if (input === closed) input = null }
                    onEnded()
                    notifyUiChanged()
                }.also { input = it }
            } catch (e: Exception) {
                Log.e(TAG, "Could not start recording", e)
                return false
            }
        }

        hideRequestNotification()

        val np = NetworkPacket(PACKET_TYPE_MICSTREAM)
        np["sampleRate"] = stream.sampleRate
        np["channels"] = stream.channels
        np["encoding"] = stream.encoding
        // Endless stream, so the size is unknown. If the packet can't be sent or the computer never
        // connects, the link closes the payload and with it the microphone.
        np.payload = NetworkPacket.Payload(stream, -1L)
        device.sendPacket(np)
        notifyUiChanged()
        return true
    }

    /** Redraws the device page so the switch shows the current state. */
    private fun notifyUiChanged() {
        if (isDeviceInitialized) device.onPluginsChanged()
    }

    /** Stops recording and closes the connection to the computer. */
    fun endStreaming() {
        val stream = synchronized(lock) {
            val current = input
            input = null
            current
        }
        stream?.close()
    }

    private fun showRequestNotification(sampleRate: Int, channels: Int) {
        val notificationManager = context.getSystemService<NotificationManager>() ?: return
        val notification = NotificationCompat.Builder(context, NotificationHelper.Channels.HIGHPRIORITY)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.micstream_request_title))
            .setContentText(context.getString(R.string.micstream_request_text, device.name))
            .setContentIntent(MicStreamService.startPendingIntent(context, device.deviceId, sampleRate, channels))
            .setAutoCancel(true)
            .build()
        notificationManager.notify(requestNotificationId(), notification)
    }

    private fun hideRequestNotification() {
        if (!isDeviceInitialized) return
        context.getSystemService<NotificationManager>()?.cancel(requestNotificationId())
    }

    private fun requestNotificationId(): Int = "micstream:${device.deviceId}".hashCode()

    companion object {
        private const val TAG = "MicStreamPlugin"

        private const val PACKET_TYPE_MICSTREAM = "kdeconnect.micstream"
        private const val PACKET_TYPE_MICSTREAM_REQUEST = "kdeconnect.micstream.request"
        private const val PACKET_TYPE_MICSTREAM_CODEC = "kdeconnect.micstream.codec"

        internal const val DEFAULT_SAMPLE_RATE = 48000
        internal const val DEFAULT_CHANNELS = 1
        private const val MIN_SAMPLE_RATE = 8000
        private const val MAX_SAMPLE_RATE = 96000
    }
}
