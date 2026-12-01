package ru.caldavtask.notifications

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import ru.caldavtask.R
import ru.caldavtask.data.LocalStore
import ru.caldavtask.data.SyncWorker
import ru.caldavtask.protocol.ICalendarWriter
import ru.caldavtask.protocol.ReminderParser
import ru.caldavtask.protocol.VTodoReader
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import kotlin.concurrent.thread

object ReminderScheduler {
    private const val CHANNEL = "calendar_reminders"
    private val lock = Any()
    private fun pending(context: Context, id: String, title: String = "", account: String = "", href: String = "", taskAction: Boolean = false): PendingIntent {
        val intent = Intent(context, ReminderReceiver::class.java).setData(Uri.parse("caldavtask://reminder/$id"))
            .putExtra("title", title).putExtra("account", account).putExtra("href", href).putExtra("task_action", taskAction)
        return PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }
    fun reconcile(context: Context) = synchronized(lock) {
        val manager = context.getSystemService(AlarmManager::class.java)
        val preferences = context.getSharedPreferences("scheduled_reminders", Context.MODE_PRIVATE)
        val previous = preferences.getStringSet("ids", emptySet())?.toSet() ?: emptySet()
        val current = mutableSetOf<String>()
        val store = LocalStore(context.applicationContext)
        try {
            val now = Instant.now()
            for (resource in store.reminderResources()) {
                val zone = ZoneId.systemDefault()
                val reminders = runCatching { ReminderParser.parse(resource.body, zone) }.getOrDefault(emptyList()) +
                    listOfNotNull(resource.localMinutes?.let { ReminderParser.localTaskReminder(resource.body, it, zone) })
                for (reminder in reminders) {
                    if (!reminder.at.isAfter(now)) continue
                    val key = "${resource.account}\u0000${resource.href}\u0000${reminder.alarmIndex}\u0000${reminder.occurrence}"
                    val id = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
                    current.add(id)
                    val task = runCatching { VTodoReader.read(resource.body).singleOrNull() }.getOrNull()
                    val taskAction = task != null && (task.due == null || (task.due.length == 8 && task.dueParameters?.contains("VALUE=DATE", true) == true)) &&
                        runCatching { ICalendarWriter.updateTask(resource.body, task.summary.orEmpty(), task.due.orEmpty(), true) }.isSuccess
                    val action = pending(context, id, reminder.title, resource.account, resource.href, taskAction)
                    if (Build.VERSION.SDK_INT < 31 || manager.canScheduleExactAlarms()) manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, reminder.at.toEpochMilli(), action)
                    else manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, reminder.at.toEpochMilli(), action)
                }
            }
            for (id in previous - current) { val alarm = pending(context, id); manager.cancel(alarm); alarm.cancel() }
            check(preferences.edit().putStringSet("ids", current).commit())
        } finally { store.close() }
    }
    fun channel(context: Context) {
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, context.getString(R.string.reminder_channel), NotificationManager.IMPORTANCE_DEFAULT))
    }
    fun channelId() = CHANNEL
}

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) return
        ReminderScheduler.channel(context)
        val notificationBuilder = android.app.Notification.Builder(context, ReminderScheduler.channelId())
            .setSmallIcon(android.R.drawable.ic_popup_reminder)
            .setContentTitle(context.getString(R.string.reminder_title))
            .setContentText(intent.getStringExtra("title").orEmpty())
            .setAutoCancel(true)
        if (intent.getBooleanExtra("task_action", false) && intent.data != null) {
            val actionIntent = Intent(context, CompleteTaskReceiver::class.java).setData(intent.data)
                .putExtra("account", intent.getStringExtra("account")).putExtra("href", intent.getStringExtra("href"))
            val action = PendingIntent.getBroadcast(context, 0, actionIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            notificationBuilder.addAction(android.app.Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(context, android.R.drawable.checkbox_on_background), context.getString(R.string.complete), action).build())
        }
        context.getSystemService(NotificationManager::class.java).notify(intent.dataString.hashCode(), notificationBuilder.build())
    }
}

class CompleteTaskReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pendingResult = goAsync()
        thread {
            val app = context.applicationContext
            try {
                val account = requireNotNull(intent.getStringExtra("account"))
                val href = requireNotNull(intent.getStringExtra("href"))
                val store = LocalStore(app)
                try {
                    val (collection, resource) = requireNotNull(store.resource(account, href))
                    val task = VTodoReader.read(resource.body).single()
                    require(task.due == null || (task.due.length == 8 && task.dueParameters?.contains("VALUE=DATE", true) == true))
                    if (!task.status.equals("COMPLETED", true)) {
                        val updated = ICalendarWriter.updateTask(resource.body, task.summary.orEmpty(), task.due.orEmpty(), true)
                        store.enqueue(account, collection, resource.copy(body = updated), "UPDATE")
                    }
                } finally { store.close() }
                runCatching { ReminderScheduler.reconcile(app) }
                runCatching { SyncWorker.requestNow(app) }
                app.getSystemService(NotificationManager::class.java).cancel(intent.dataString.hashCode())
            } catch (_: Exception) {
                android.os.Handler(android.os.Looper.getMainLooper()).post { android.widget.Toast.makeText(app, R.string.complete_failed, android.widget.Toast.LENGTH_LONG).show() }
            } finally { pendingResult.finish() }
        }
    }
}

class ReminderRescheduleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pendingResult = goAsync()
        thread {
            try { ReminderScheduler.reconcile(context.applicationContext) }
            finally { pendingResult.finish() }
        }
    }
}
