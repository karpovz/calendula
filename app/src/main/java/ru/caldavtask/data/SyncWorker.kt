package ru.caldavtask.data

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import androidx.work.WorkManager
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.ExistingWorkPolicy
import androidx.work.Constraints
import androidx.work.NetworkType
import androidx.work.workDataOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ru.caldavtask.protocol.CalDavClient
import ru.caldavtask.protocol.DavException
import ru.caldavtask.notifications.ReminderScheduler
import java.util.concurrent.TimeUnit

class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val store = LocalStore(applicationContext)
        var retry = false
        try {
            for (saved in AccountVault(applicationContext).load()) {
                val account = saved.server.trimEnd('/') + "|" + saved.login
                try {
                    val client = CalDavClient(saved.server, saved.login, saved.password)
                    val engine = SyncEngine(store, client, account)
                    engine.flush()
                    if (!inputData.getBoolean("flush_only", false)) {
                        for (collection in store.collections(account)) engine.refresh(collection.href)
                    }
                } catch (e: DavException) {
                    // Authentication and conflicts need user action, not an endless retry.
                    if (e.code == 429 || e.code >= 500) retry = true
                } catch (_: java.io.IOException) { retry = true }
            }
        } finally { store.close(); runCatching { ReminderScheduler.reconcile(applicationContext) } }
        if (retry) Result.retry() else Result.success()
    }
    companion object {
        fun requestNow(context: Context) {
            val request = OneTimeWorkRequestBuilder<SyncWorker>()
                .setInputData(workDataOf("flush_only" to true))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build()
            WorkManager.getInstance(context).enqueueUniqueWork("caldav-sync-now", ExistingWorkPolicy.KEEP, request)
        }
        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork("caldav-sync", ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }
}
