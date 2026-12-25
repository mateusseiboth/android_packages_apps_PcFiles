package org.lineageos.pcfiles.shares

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.lineageos.pcfiles.MainActivity
import org.lineageos.pcfiles.R
import org.lineageos.pcfiles.services

/** Keeps the process alive while it serves shares to the kernel (SFTP, FTP, WebDAV): without it a mount would go dead. */
class ShareService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var isWatching = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createChannel()
        try {
            startForeground(NOTIFICATION_ID, build(services.shares.served.value), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } catch (error: ForegroundServiceStartNotAllowedException) {
            Log.w(TAG, "Cannot keep the shares connected in the background", error)
            stopSelf()
            return START_NOT_STICKY
        }
        if (!isWatching) watch()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun watch() {
        isWatching = true
        scope.launch {
            services.shares.served.collect { count ->
                if (count == 0) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return@collect
                }
                getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, build(count))
            }
        }
    }

    private fun build(count: Int): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(resources.getQuantityString(R.plurals.shares_connected, count, count))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .build()
    }

    private fun createChannel() {
        val channel = NotificationChannel(CHANNEL, getString(R.string.notification_channel_shares), NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    companion object {
        private const val CHANNEL = "shares"
        private const val NOTIFICATION_ID = 2
        private const val TAG = "PcFiles"

        fun start(context: Context) {
            try {
                context.startForegroundService(Intent(context, ShareService::class.java))
            } catch (error: IllegalStateException) {
                Log.w(TAG, "Cannot keep the shares connected in the background", error)
            }
        }
    }
}
