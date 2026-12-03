package com.example.torrentor

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat

// Runs when the phone finishes starting. If "Start on Boot" is switched on in the
// app, it starts TorrentService so saved torrents resume without opening the app.
// Newer Android versions (15 and up) can refuse to start this kind of service from
// boot; in that case a notification is shown and a tap opens the app.
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        val prefs = context.getSharedPreferences("prefs", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("start_on_boot", false)) return

        try {
            val serviceIntent = Intent(context, TorrentService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(serviceIntent)
            } else {
                context.startService(serviceIntent)
            }
        } catch (_: Throwable) {
            try {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    nm.createNotificationChannel(
                        NotificationChannel("boot_start", "Start on Boot", NotificationManager.IMPORTANCE_DEFAULT)
                    )
                }
                val open = PendingIntent.getActivity(
                    context, 0,
                    Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                val n = NotificationCompat.Builder(context, "boot_start")
                    .setSmallIcon(R.drawable.ic_stat_torrentor)
                    .setContentTitle("TorrentOr")
                    .setContentText("Tap to open TorrentOr and resume your torrents")
                    .setContentIntent(open)
                    .setAutoCancel(true)
                    .build()
                nm.notify(4242, n)
            } catch (_: Throwable) {
            }
        }
    }
}
