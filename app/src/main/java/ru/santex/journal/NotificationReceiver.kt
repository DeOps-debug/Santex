package ru.santex.journal

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import java.util.Calendar

class NotificationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == Intent.ACTION_BOOT_COMPLETED) {
            val prefs = context.getSharedPreferences("santex_notifications", Context.MODE_PRIVATE)
            schedule(context, prefs.getInt("hour", 9), prefs.getInt("minute", 0))
            return
        }
        val prefs = context.getSharedPreferences("santex_notifications", Context.MODE_PRIVATE)
        val count = prefs.getInt("open_count", 0)
        if (prefs.getBoolean("enabled", true) && count > 0) {
            show(context, "Напоминание сантехнику", "Осталось незакрытых заявок: $count")
        }
    }

    companion object {
        const val CHANNEL_ID = "santex_work_reminders"
        private const val REQUEST_ID = 7812

        fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val manager = context.getSystemService(NotificationManager::class.java)
                val channel = NotificationChannel(CHANNEL_ID, "Рабочие напоминания", NotificationManager.IMPORTANCE_DEFAULT)
                channel.description = "Новые заявки и напоминания о незакрытых работах"
                manager.createNotificationChannel(channel)
            }
        }

        fun show(context: Context, title: String, message: String) {
            ensureChannel(context)
            val open = PendingIntent.getActivity(
                context, 7813,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notification = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(context, CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_notification)
                    .setContentTitle(title)
                    .setContentText(message)
                    .setStyle(Notification.BigTextStyle().bigText(message))
                    .setContentIntent(open)
                    .setAutoCancel(true)
                    .build()
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(context)
                    .setSmallIcon(R.drawable.ic_notification)
                    .setContentTitle(title)
                    .setContentText(message)
                    .setContentIntent(open)
                    .setAutoCancel(true)
                    .build()
            }
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.notify((System.currentTimeMillis() % Int.MAX_VALUE).toInt(), notification)
        }

        fun schedule(context: Context, hour: Int = 9, minute: Int = 0) {
            val prefs = context.getSharedPreferences("santex_notifications", Context.MODE_PRIVATE)
            if (!prefs.getBoolean("enabled", true)) return
            val now = Calendar.getInstance()
            val next = Calendar.getInstance().apply {
                set(Calendar.HOUR_OF_DAY, hour.coerceIn(0, 23))
                set(Calendar.MINUTE, minute.coerceIn(0, 59))
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
                if (timeInMillis <= now.timeInMillis) add(Calendar.DAY_OF_YEAR, 1)
            }
            val alarm = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val pending = reminderPendingIntent(context)
            alarm.cancel(pending)
            alarm.setInexactRepeating(AlarmManager.RTC_WAKEUP, next.timeInMillis, AlarmManager.INTERVAL_DAY, pending)
        }

        fun cancel(context: Context) {
            val alarm = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            alarm.cancel(reminderPendingIntent(context))
        }

        private fun reminderPendingIntent(context: Context): PendingIntent {
            val intent = Intent(context, NotificationReceiver::class.java).setAction("ru.santex.journal.DAILY_REMINDER")
            return PendingIntent.getBroadcast(
                context, REQUEST_ID, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
    }
}