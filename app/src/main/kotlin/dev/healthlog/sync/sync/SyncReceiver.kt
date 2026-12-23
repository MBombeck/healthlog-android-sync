package dev.healthlog.sync.sync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.healthlog.sync.SyncApp
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** The moment after an app update. */
class SyncReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as SyncApp
        val done: PendingResult? = goAsync()
        app.scope.launch {
            try {
                // Android keeps the hourly run through an update as the old
                // version planned it, and nobody may open the app for months.
                // Not at every start of the process: a run starts it too, and
                // planning a run anew just before it begins takes it off the list.
                if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED && app.appState.status.first().paired) {
                    SyncWorker.schedulePeriodic(app)
                }
            } finally {
                done?.finish()
            }
        }
    }
}
