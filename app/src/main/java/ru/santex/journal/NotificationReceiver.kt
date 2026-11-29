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
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar

class NotificationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action.orEmpty()
        if (action == Intent.ACTION_BOOT_COMPLETED) {
            val prefs = context.getSharedPreferences("santex_notifications", Context.MODE_PRIVATE)
            if (prefs.getBoolean("enabled", true)) schedule(context, prefs.getInt("hour", 9), prefs.getInt("minute", 0))
            rescheduleStored(context)
            return
        }
        if (action.startsWith(CUSTOM_PREFIX)) {
            val id = intent?.getStringExtra("reminder_id").orEmpty()
            val title = intent?.getStringExtra("reminder_title").orEmpty()
            val message = intent?.getStringExtra("reminder_message").orEmpty()
            if (title.isNotBlank()) show(context, title, message)
            if (id.isNotBlank()) removeStored(context, id)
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
        private const val CUSTOM_PREFIX = "ru.santex.journal.CUSTOM_REMINDER."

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

        fun scheduleOneTime(context: Context, id: String, title: String, message: String, atMillis: Long) {
            if (atMillis <= System.currentTimeMillis()) return
            val prefs = context.getSharedPreferences("santex_notifications", Context.MODE_PRIVATE)
            val list = readStored(context)
            for (i in list.length() - 1 downTo 0) {
                if (list.optJSONObject(i)?.optString("id") == id) list.remove(i)
            }
            list.put(JSONObject().put("id", id).put("title", title).put("message", message).put("at", atMillis))
            prefs.edit().putString("one_time_reminders", list.toString()).apply()
            setOneTimeAlarm(context, id, title, message, atMillis)
        }

        fun cancelOneTime(context: Context, id: String) {
            val alarm = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            alarm.cancel(customPendingIntent(context, id, "", ""))
            removeStored(context, id)
        }

        private fun setOneTimeAlarm(context: Context, id: String, title: String, message: String, atMillis: Long) {
            val alarm = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val pending = customPendingIntent(context, id, title, message)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !alarm.canScheduleExactAlarms()) {
                    alarm.setWindow(AlarmManager.RTC_WAKEUP, atMillis, 10 * 60 * 1000L, pending)
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    alarm.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMillis, pending)
                } else {
                    alarm.setExact(AlarmManager.RTC_WAKEUP, atMillis, pending)
                }
            } catch (_: SecurityException) {
                alarm.setWindow(AlarmManager.RTC_WAKEUP, atMillis, 10 * 60 * 1000L, pending)
            }
        }

        private fun customPendingIntent(context: Context, id: String, title: String, message: String): PendingIntent {
            val intent = Intent(context, NotificationReceiver::class.java)
                .setAction(CUSTOM_PREFIX + id)
                .putExtra("reminder_id", id)
                .putExtra("reminder_title", title)
                .putExtra("reminder_message", message)
            return PendingIntent.getBroadcast(
                context, id.hashCode() and 0x7fffffff, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        private fun readStored(context: Context): JSONArray {
            val raw = context.getSharedPreferences("santex_notifications", Context.MODE_PRIVATE)
                .getString("one_time_reminders", "[]")
            return try { JSONArray(raw) } catch (_: Exception) { JSONArray() }
        }

        private fun removeStored(context: Context, id: String) {
            val list = readStored(context)
            val clean = JSONArray()
            for (i in 0 until list.length()) {
                val item = list.optJSONObject(i) ?: continue
                if (item.optString("id") != id) clean.put(item)
            }
            context.getSharedPreferences("santex_notifications", Context.MODE_PRIVATE)
                .edit().putString("one_time_reminders", clean.toString()).apply()
        }

        private fun rescheduleStored(context: Context) {
            val list = readStored(context)
            val now = System.currentTimeMillis()
            for (i in 0 until list.length()) {
                val item = list.optJSONObject(i) ?: continue
                val at = item.optLong("at")
                if (at > now) {
                    setOneTimeAlarm(context, item.optString("id"), item.optString("title"), item.optString("message"), at)
                }
            }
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
