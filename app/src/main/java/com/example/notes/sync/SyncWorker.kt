package com.example.notes.sync

import android.content.Context
import androidx.work.*
import java.util.concurrent.TimeUnit

class SyncWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result = when (SyncEngine.run(applicationContext)) {
        SyncResult.IO_ERROR -> Result.retry()
        else -> Result.success() // 401 / unconfigured: retrying cannot help; status line shows why.
    }

    companion object {
        private const val HOURLY = "cloud-sync-hourly"
        private const val NOW = "cloud-sync-now"
        private val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        /** Hourly job on/off per the saved switch. */
        fun ensureHourly(context: Context) {
            val wm = WorkManager.getInstance(context)
            if (SyncPrefs(context).hourly)
                wm.enqueueUniquePeriodicWork(HOURLY, ExistingPeriodicWorkPolicy.UPDATE,
                    PeriodicWorkRequestBuilder<SyncWorker>(1, TimeUnit.HOURS).setConstraints(online).build())
            else wm.cancelUniqueWork(HOURLY)
        }

        /** One immediate sync; no-op when not configured. KEEP coalesces bursts (foreground + editor close). */
        fun syncNow(context: Context) {
            if (!SyncPrefs(context).configured) return
            WorkManager.getInstance(context).enqueueUniqueWork(NOW, ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<SyncWorker>().setConstraints(online).build())
        }
    }
}
