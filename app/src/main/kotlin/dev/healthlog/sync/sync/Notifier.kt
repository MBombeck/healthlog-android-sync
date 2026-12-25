package dev.healthlog.sync.sync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import dev.healthlog.sync.R
import dev.healthlog.sync.ui.MainActivity
import dev.healthlog.sync.ui.errorText
import dev.healthlog.sync.ui.errorTitle

/**
 * Two channels: one for problems only the user can fix (one notification per
 * problem, see [dev.healthlog.sync.SyncError.shouldNotify]), one quiet channel
 * for the foreground notification while earlier data moves over.
 */
object Notifier {
    private const val PROBLEMS = "problems"
    private const val PROGRESS = "progress"
    private const val PROBLEM_ID = 1
    const val PROGRESS_ID = 2

    private fun manager(context: Context) = context.getSystemService(NotificationManager::class.java)

    private fun channels(context: Context) {
        manager(context).createNotificationChannels(
            listOf(
                NotificationChannel(PROBLEMS, context.getString(R.string.channel_problems), NotificationManager.IMPORTANCE_DEFAULT),
                NotificationChannel(PROGRESS, context.getString(R.string.channel_progress), NotificationManager.IMPORTANCE_LOW),
            ),
        )
    }

    private fun openApp(context: Context) = PendingIntent.getActivity(
        context, 0,
        Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        PendingIntent.FLAG_IMMUTABLE,
    )

    private fun pause(context: Context) = PendingIntent.getBroadcast(
        context, 0, Intent(context, SyncReceiver::class.java).setAction(SyncReceiver.PAUSE), PendingIntent.FLAG_IMMUTABLE,
    )

    fun problem(context: Context, code: String) {
        channels(context)
        val m = manager(context)
        if (!heard(context)) return
        val text = context.getString(errorText(code))
        m.notify(
            PROBLEM_ID,
            Notification.Builder(context, PROBLEMS)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(context.getString(errorTitle(code)))
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setContentIntent(openApp(context))
                .setAutoCancel(true)
                .build(),
        )
    }

    /** Whether [problem] shows anything: the user can switch off the app's notifications, or these alone. */
    fun heard(context: Context): Boolean {
        channels(context)
        val m = manager(context)
        return m.areNotificationsEnabled() && m.getNotificationChannel(PROBLEMS)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    fun clearProblem(context: Context) = manager(context).cancel(PROBLEM_ID)

    fun progress(context: Context): Notification {
        channels(context)
        return Notification.Builder(context, PROGRESS)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.notification_progress_title))
            .setContentIntent(openApp(context))
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null as Icon?, context.getString(R.string.import_pause), pause(context)).build())
            .build()
    }
}
