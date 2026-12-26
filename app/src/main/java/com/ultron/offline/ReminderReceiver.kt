package com.ultron.offline

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import org.json.JSONArray
import org.json.JSONException

class ReminderReceiver : BroadcastReceiver() {
    companion object {
        const val EXTRA_ID = "reminder_id"
        const val EXTRA_TEXT = "reminder_text"
        private const val CHANNEL_ID = "ultron_reminders"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getIntExtra(EXTRA_ID, -1)
        val text = intent.getStringExtra(EXTRA_TEXT)?.take(300)
        if (id < 0 || text.isNullOrBlank()) return

        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val openApp = PendingIntent.getActivity(
            context, id, Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = @Suppress("DEPRECATION")
        Notification.Builder(context).setPriority(Notification.PRIORITY_DEFAULT)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("ULTRON reminder")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(openApp)
            .build()
        try {
            manager.notify(id, notification)
        } catch (_: SecurityException) {
            return
        }
        removeReminder(context, id)
    }

    private fun removeReminder(context: Context, id: Int) {
        val prefs = context.getSharedPreferences("ultron_local", Context.MODE_PRIVATE)
        val entries = try {
            JSONArray(prefs.getString("reminders", "[]") ?: "[]")
        } catch (_: JSONException) {
            JSONArray()
        }
        val kept = JSONArray()
        for (index in 0 until entries.length()) {
            val item = entries.optJSONObject(index) ?: continue
            if (item.optInt("id") != id) kept.put(item)
        }
        prefs.edit().putString("reminders", kept.toString()).apply()
    }
}
