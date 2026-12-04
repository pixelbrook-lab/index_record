package com.melonhu.indexrecord.search

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.melonhu.indexrecord.R

/**
 * Short-lived silent foreground service that keeps indexing alive while the screen is off
 * and stops immediately when the screen turns back on or the pending queue drains.
 */
internal class ScreenOffIndexingService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        ensureNotificationChannel()
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(getString(R.string.search_screen_off_service_title))
            .setContentText(getString(R.string.search_screen_off_service_desc))
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            acquireWakeLock()
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to enter foreground for screen-off indexing", t)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        releaseWakeLock()
        super.onDestroy()
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.search_screen_off_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
        }
        nm.createNotificationChannel(channel)
    }

    private fun acquireWakeLock() {
        val current = wakeLock
        if (current != null && current.isHeld) return
        val pm = getSystemService(PowerManager::class.java) ?: return
        val lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
            setReferenceCounted(false)
            acquire(MAX_WAKELOCK_MS)
        }
        wakeLock = lock
    }

    private fun releaseWakeLock() {
        runCatching {
            val lock = wakeLock
            if (lock != null && lock.isHeld) {
                lock.release()
            }
        }
        wakeLock = null
    }

    companion object {
        private const val TAG = "ScreenOffIndexingSvc"
        private const val CHANNEL_ID = "screen_off_indexing"
        private const val NOTIFICATION_ID = 4102
        private const val ACTION_START = "com.melonhu.indexrecord.action.START_SCREEN_OFF_INDEXING"
        private const val ACTION_STOP = "com.melonhu.indexrecord.action.STOP_SCREEN_OFF_INDEXING"
        private const val WAKE_LOCK_TAG = "indexrecord:screen_off_indexing"
        private const val MAX_WAKELOCK_MS = 45L * 60L * 1000L

        fun sync(context: Context, active: Boolean) {
            val appCtx = context.applicationContext
            if (active) {
                runCatching {
                    val intent = Intent(appCtx, ScreenOffIndexingService::class.java).setAction(ACTION_START)
                    ContextCompat.startForegroundService(appCtx, intent)
                }.onFailure { t ->
                    Log.w(TAG, "Failed to start screen-off indexing service", t)
                }
            } else {
                runCatching {
                    appCtx.stopService(Intent(appCtx, ScreenOffIndexingService::class.java))
                }
            }
        }
    }
}
