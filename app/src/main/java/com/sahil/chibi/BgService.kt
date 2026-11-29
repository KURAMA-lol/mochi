package com.sahil.chibi

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

/**
 * Keeps Nana's background work (Telegram auto-reply, scheduled tasks) alive without the companion overlay.
 * Starts at boot and whenever one of those is switched on. It stops itself when nothing needs it.
 */
class BgService : Service() {
    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, flags: Int, startId: Int): Int {
        val ctx = applicationContext
        try {
            val nm = getSystemService(NotificationManager::class.java)
            if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(NotificationChannel(CH, "Nana background", NotificationManager.IMPORTANCE_MIN))
            val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
            val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CH) else Notification.Builder(this)
            b.setSmallIcon(android.R.drawable.ic_popup_sync).setContentTitle("Nana is on in the background")
                .setContentText("Telegram and tasks").setContentIntent(open).setOngoing(true)
            if (Build.VERSION.SDK_INT >= 34) startForeground(NID, b.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE) else startForeground(NID, b.build())
        } catch (e: Exception) { stopSelf(); return START_NOT_STICKY }
        if (!Bg.wanted(ctx)) { stopSelf(); return START_NOT_STICKY }
        Bg.start(ctx)
        return START_STICKY
    }

    companion object {
        private const val CH = "nana_bg_service"
        private const val NID = 4711

        /** Starts the service if something needs it. Safe to call from anywhere. */
        fun ensure(c: Context) {
            try {
                if (!Bg.wanted(c)) return
                val i = Intent(c.applicationContext, BgService::class.java)
                if (Build.VERSION.SDK_INT >= 26) c.applicationContext.startForegroundService(i) else c.applicationContext.startService(i)
            } catch (e: Exception) {}
        }
    }
}
