/*
 * SPDX-FileCopyrightText: 2026 Saimum
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */
package org.kde.kdeconnect.plugins.micstream

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import org.kde.kdeconnect.KdeConnect
import org.kde.kdeconnect.helpers.NotificationHelper
import org.kde.kdeconnect_tp.R

/**
 * Foreground service of type "microphone". Android silences background apps that record without
 * one, so [MicStreamPlugin] only records while this service is running.
 */
class MicStreamService : Service() {

    private var deviceId: String? = null

    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> start(intent)
            else -> {
                // ACTION_STOP, or the system restarting us without an intent
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun start(intent: Intent) {
        val id = intent.getStringExtra(EXTRA_DEVICE_ID)
        val sampleRate = intent.getIntExtra(EXTRA_SAMPLE_RATE, MicStreamPlugin.DEFAULT_SAMPLE_RATE)
        val channels = intent.getIntExtra(EXTRA_CHANNELS, MicStreamPlugin.DEFAULT_CHANNELS)
        val device = KdeConnect.getInstance().getDevice(id)
        val plugin = device?.getPlugin(MicStreamPlugin::class.java)

        // startForeground() has to be called promptly, even when we then give up
        try {
            val notification = buildNotification(device?.name ?: "")
            // The "microphone" foreground service type only exists since Android 11
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            // eg. ForegroundServiceStartNotAllowedException or a missing permission
            Log.w(TAG, "Couldn't start the microphone foreground service", e)
            stopSelf()
            return
        }

        deviceId = id

        if (plugin == null || !plugin.beginStreaming(sampleRate, channels, onEnded = { stopSelf() })) {
            stopSelf()
        } else {
            acquireLocks()
        }
    }

    /** Keeps Wi-Fi and the CPU awake while the microphone is sent, also with the screen off. */
    private fun acquireLocks() {
        if (wifiLock != null || wakeLock != null) return

        runCatching {
            val wifi = applicationContext.getSystemService<WifiManager>()
            if (wifi != null) {
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wifi.createWifiLock(mode, "KDEConnect:MicStream").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        }.onFailure { Log.w(TAG, "Could not acquire Wi-Fi lock", it) }

        runCatching {
            val power = applicationContext.getSystemService<PowerManager>()
            wakeLock = power?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "KDEConnect:MicStream")?.apply {
                setReferenceCounted(false)
                acquire(MAX_WAKE_LOCK_MS)
            }
        }.onFailure { Log.w(TAG, "Could not acquire wake lock", it) }
    }

    private fun releaseLocks() {
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wifiLock = null
        wakeLock = null
    }

    private fun buildNotification(deviceName: String): Notification {
        val stopIntent = PendingIntent.getService(
            this,
            0,
            Intent(this, MicStreamService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, NotificationHelper.Channels.MEDIA_CONTROL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.micstream_notification_title))
            .setContentText(getString(R.string.micstream_notification_text, deviceName))
            .setOngoing(true)
            .setShowWhen(false)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, getString(R.string.micstream_notification_stop), stopIntent)
            .build()
    }

    override fun onDestroy() {
        KdeConnect.getInstance().getDevice(deviceId)
            ?.getPlugin(MicStreamPlugin::class.java)
            ?.endStreaming()
        releaseLocks()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "MicStreamService"
        private const val NOTIFICATION_ID = 0x4d1c // Arbitrary, must differ from the other notifications

        // The wake lock is let go after this long, whatever happens
        private const val MAX_WAKE_LOCK_MS = 6L * 60 * 60 * 1000

        private const val ACTION_START = "org.kde.kdeconnect.plugins.micstream.START"
        private const val ACTION_STOP = "org.kde.kdeconnect.plugins.micstream.STOP"
        private const val EXTRA_DEVICE_ID = "deviceId"
        private const val EXTRA_SAMPLE_RATE = "sampleRate"
        private const val EXTRA_CHANNELS = "channels"

        private fun startIntent(context: Context, deviceId: String, sampleRate: Int, channels: Int): Intent =
            Intent(context, MicStreamService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_DEVICE_ID, deviceId)
                .putExtra(EXTRA_SAMPLE_RATE, sampleRate)
                .putExtra(EXTRA_CHANNELS, channels)

        /** Only call this while the app is visible, or from a notification the user tapped. */
        fun start(context: Context, deviceId: String, sampleRate: Int, channels: Int) {
            ContextCompat.startForegroundService(context, startIntent(context, deviceId, sampleRate, channels))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, MicStreamService::class.java))
        }

        /** For a notification: tapping it counts as user interaction, which allows recording to start. */
        fun startPendingIntent(context: Context, deviceId: String, sampleRate: Int, channels: Int): PendingIntent {
            val intent = startIntent(context, deviceId, sampleRate, channels)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                PendingIntent.getForegroundService(context, 0, intent, flags)
            } else {
                PendingIntent.getService(context, 0, intent, flags)
            }
        }
    }
}
