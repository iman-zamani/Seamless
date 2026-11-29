package com.example.seamless

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Foreground service that only runs while a send is in progress or receive mode is on.
 * It keeps the CPU and Wi-Fi awake (Wi-Fi power-save badly throttles transfers),
 * shows a notification that matches what is happening, and stops itself — removing the
 * notification — as soon as [TransferManager.serviceNeeded] turns false.
 */
class TransferService : Service() {

    companion object {
        private const val CHANNEL_ACTIVE = "seamless_active"
        private const val CHANNEL_DONE = "seamless_done"
        private const val ONGOING_ID = 1
        private const val SEND_DONE_ID = 2
        private const val RECEIVE_DONE_ID = 3
        private const val ACTION_STOP = "com.example.seamless.action.STOP"

        fun start(context: Context) {
            try {
                ContextCompat.startForegroundService(context, Intent(context, TransferService::class.java))
            } catch (e: Exception) {
                // Android 12+ refuses to start foreground services from the background.
                // Transfers still run while the app is open; we just lose the keep-alive.
                e.printStackTrace()
            }
        }

        fun ensureChannels(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ACTIVE, "Active transfers", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Progress of files being sent or received"
                    setShowBadge(false)
                }
            )
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_DONE, "Finished transfers", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = "Shown when a transfer finishes while the app is in the background"
                }
            )
            // Remove the old single channel from previous versions.
            nm.deleteNotificationChannel("seamless_channel")
        }

        /** A dismissible "done" notification — only when the user isn't looking at the app. */
        fun postCompleted(context: Context, sending: Boolean, title: String, text: String) {
            if (TransferManager.appInForeground) return
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) return
            ensureChannels(context)
            val n = NotificationCompat.Builder(context, CHANNEL_DONE)
                .setSmallIcon(if (sending) android.R.drawable.stat_sys_upload_done else android.R.drawable.stat_sys_download_done)
                .setContentTitle(title)
                .setContentText(text)
                .setAutoCancel(true)
                .setOnlyAlertOnce(true) // many files in a row: alert once, then just update
                .setContentIntent(openAppIntent(context))
                .build()
            try {
                NotificationManagerCompat.from(context).notify(if (sending) SEND_DONE_ID else RECEIVE_DONE_ID, n)
            } catch (_: SecurityException) { }
        }

        private fun immutableFlag() =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0

        private fun openAppIntent(context: Context): PendingIntent {
            val intent = Intent(context, MainActivity::class.java).apply {
                action = Intent.ACTION_MAIN
                addCategory(Intent.CATEGORY_LAUNCHER)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
            }
            return PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or immutableFlag())
        }
    }

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var lowLatencyLock: WifiManager.WifiLock? = null

    override fun onCreate() {
        super.onCreate()
        TransferManager.init(this)
        ensureChannels(this)

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Seamless::Transfer").apply {
            setReferenceCounted(false)
            acquire(6 * 60 * 60 * 1000L) // released in onDestroy; timeout is only a safety net
        }
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        @Suppress("DEPRECATION")
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "Seamless::Wifi").apply {
            setReferenceCounted(false)
            acquire()
        }
        // Android 10+: low-latency mode turns Wi-Fi power-save off while the app is on
        // screen (the high-perf lock above covers the screen-off case).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            lowLatencyLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "Seamless::WifiLowLatency").apply {
                setReferenceCounted(false)
                acquire()
            }
        }

        // Keep the notification in sync (Android drops updates sent faster than ~5/s).
        scope.launch {
            TransferManager.notice.collect { n ->
                // serviceNeeded check: never re-post the ongoing notification after we stopped
                if (n != null && TransferManager.serviceNeeded.value) {
                    try {
                        NotificationManagerCompat.from(this@TransferService).notify(ONGOING_ID, buildOngoing(n))
                    } catch (_: SecurityException) { }
                }
                delay(400)
            }
        }
        // Stop as soon as nothing needs us.
        scope.launch {
            TransferManager.serviceNeeded.collect { needed ->
                if (!needed) {
                    ServiceCompat.stopForeground(this@TransferService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Always enter the foreground first, so startForegroundService() is satisfied
        // even if we are about to stop again.
        val n = TransferManager.notice.value ?: Notice(false, "Seamless", "Preparing…", -1)
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
        try {
            ServiceCompat.startForeground(this, ONGOING_ID, buildOngoing(n), type)
        } catch (e: Exception) {
            e.printStackTrace()
            stopSelf()
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_STOP) TransferManager.stopAll()
        // serviceNeeded collector stops us when there is nothing left to do.
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        TransferManager.onTaskRemoved()
    }

    override fun onDestroy() {
        scope.cancel()
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) { }
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (_: Exception) { }
        try { if (lowLatencyLock?.isHeld == true) lowLatencyLock?.release() } catch (_: Exception) { }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun buildOngoing(n: Notice): Notification {
        val icon = when {
            n.sending -> android.R.drawable.stat_sys_upload
            n.progress >= 0 -> android.R.drawable.stat_sys_download
            else -> android.R.drawable.stat_notify_sync_noanim
        }
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, TransferService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or immutableFlag(),
        )
        val b = NotificationCompat.Builder(this, CHANNEL_ACTIVE)
            .setSmallIcon(icon)
            .setContentTitle(n.title)
            .setContentText(n.text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setContentIntent(openAppIntent(this))
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, if (n.sending) "Cancel" else "Stop receiving", stopIntent)
        if (n.progress >= 0) b.setProgress(100, n.progress.coerceIn(0, 100), false)
        return b.build()
    }
}
