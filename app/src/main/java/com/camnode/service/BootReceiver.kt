package com.camnode.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.camnode.ui.MainActivity
import com.example.R

/**
 * Handles BOOT_COMPLETED, LOCKED_BOOT_COMPLETED, and MY_PACKAGE_REPLACED.
 * On Android 15+ (API 35+), background BOOT_COMPLETED launches of camera/mic FGS are
 * restricted by the OS; falls back cleanly to a high-priority "Tap to Resume Stream" notification.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_LOCKED_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) return

        val cfg = StreamConfig.load(context)
        if (!cfg.autoStartOnBoot || !cfg.desiredStreaming) return

        if (Build.VERSION.SDK_INT >= 35) {
            postTapToResumeNotification(context)
            return
        }

        try {
            val svc = Intent(context, StreamForegroundService::class.java).apply {
                this.action = StreamForegroundService.ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(svc)
            } else {
                context.startService(svc)
            }
        } catch (t: Throwable) {
            Log.w("BootReceiver", "Direct FGS start blocked on boot (${t.message}); posting resume alert")
            postTapToResumeNotification(context)
        }
    }

    private fun postTapToResumeNotification(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                StreamForegroundService.CHANNEL_BOOT,
                context.getString(R.string.notif_channel_boot),
                NotificationManager.IMPORTANCE_HIGH
            )
            nm.createNotificationChannel(ch)
        }
        val launchIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(MainActivity.EXTRA_AUTO_START, true)
        }
        val pi = PendingIntent.getActivity(
            context, 99, launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, StreamForegroundService.CHANNEL_BOOT)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(context)
        }
        val notif = builder
            .setSmallIcon(R.drawable.ic_stat_camnode)
            .setContentTitle(context.getString(R.string.notif_boot_title))
            .setContentText(context.getString(R.string.notif_boot_text))
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        nm.notify(StreamForegroundService.NOTIF_BOOT_ID, notif)
    }
}
