package pl.iris.app

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat
import pl.iris.core.Reminder
import pl.iris.core.ReminderScheduler

/**
 * Alarmy przypomnień (docs/spec.md, sekcja 14): `AlarmManager` budzi aplikację w chwili `due_at`, a [ReminderReceiver]
 * dostarcza przypomnienie. Alarm niesie tylko numer przypomnienia; tekst jest w bazie (nie w intencji ani w logach).
 */
class ReminderAlarms(context: Context) : ReminderScheduler {
    private val context = context.applicationContext
    private val alarms = this.context.getSystemService(AlarmManager::class.java)

    init {
        this.context.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Przypomnienia", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Przypomnienia ustawione w rozmowie z IRIS"
            },
        )
    }

    /** Czy system pozwala na dokładne alarmy (od Androida 14 trzeba je włączyć w ustawieniach systemu). */
    val exact: Boolean get() = Build.VERSION.SDK_INT < 31 || alarms.canScheduleExactAlarms()

    /** Czy aplikacja może pokazywać powiadomienia (Android 13+ pyta o zgodę). */
    val notificationsAllowed: Boolean
        get() = (Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) &&
            context.getSystemService(NotificationManager::class.java).areNotificationsEnabled()

    /** Wywoływane po ustawieniu przypomnienia bez zgody na powiadomienia (ekran prosi o nią przy następnej okazji). */
    var onNeedsNotifications: (() -> Unit)? = null

    override fun schedule(reminder: Reminder) {
        val at = reminder.dueAt.toEpochMilli()
        val intent = pending(reminder.id)
        try {
            if (exact) {
                alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, intent)
            } else {
                alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, intent) // w uśpieniu może się spóźnić
            }
        } catch (_: SecurityException) {
            alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, intent) // zgodę na dokładne alarmy cofnięto
        }
        if (!notificationsAllowed) onNeedsNotifications?.invoke()
    }

    override fun cancel(id: Long) {
        alarms.cancel(pending(id))
    }

    /** Alarmy znikają po restarcie telefonu: ustawia je od nowa z bazy. */
    fun rescheduleAll(reminders: List<Reminder>) = reminders.forEach(::schedule)

    /** Powiadomienie z treścią przypomnienia; dotknięcie otwiera aplikację. */
    fun notify(id: Long, text: String) {
        val open = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = Notification.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_popup_reminder)
            .setContentTitle("IRIS")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setCategory(Notification.CATEGORY_REMINDER)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        context.getSystemService(NotificationManager::class.java).notify(NOTIFICATION_BASE + (id % 100_000).toInt(), notification)
    }

    /** Ustawienie systemu "Alarmy i przypomnienia" dla IRIS (Android 12+). */
    fun exactAlarmSettings(): Intent? = if (Build.VERSION.SDK_INT >= 31) {
        Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, android.net.Uri.parse("package:${context.packageName}"))
    } else {
        null
    }

    private fun pending(id: Long): PendingIntent = PendingIntent.getBroadcast(
        context,
        (id % Int.MAX_VALUE).toInt(),
        Intent(context, ReminderReceiver::class.java).setAction(ACTION_FIRE).putExtra(EXTRA_ID, id),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    companion object {
        const val ACTION_FIRE = "pl.iris.app.REMINDER"
        const val EXTRA_ID = "id"
        private const val CHANNEL = "iris_reminders"
        private const val NOTIFICATION_BASE = 1000
    }
}

/** Alarm przypomnienia, restart telefonu i aktualizacja aplikacji. */
class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val container = (context.applicationContext as IrisApplication).container
        when (intent.action) {
            ReminderAlarms.ACTION_FIRE -> container.deliverReminder(intent.getLongExtra(ReminderAlarms.EXTRA_ID, -1))
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> container.rescheduleReminders()
        }
    }
}
