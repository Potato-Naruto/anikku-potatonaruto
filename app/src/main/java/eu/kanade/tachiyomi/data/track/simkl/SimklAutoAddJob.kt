package eu.kanade.tachiyomi.data.track.simkl

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkerParameters
import eu.kanade.tachiyomi.util.system.workManager
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.concurrent.TimeUnit

/**
 * ANK: periodically adds anime recently watched on Simkl to the library.
 */
class SimklAutoAddJob(private val context: Context, workerParams: WorkerParameters) :
    CoroutineWorker(context, workerParams) {

    override suspend fun doWork(): Result {
        return try {
            Injekt.get<SimklAutoAddInteractor>().await()
            Result.success()
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Simkl auto-add job failed" }
            Result.retry()
        }
    }

    companion object {
        private const val TAG = "SimklAutoAddJob"

        fun setupTask(context: Context) {
            val request = PeriodicWorkRequestBuilder<SimklAutoAddJob>(6, TimeUnit.HOURS)
                .addTag(TAG)
                .build()
            context.workManager.enqueueUniquePeriodicWork(TAG, ExistingPeriodicWorkPolicy.UPDATE, request)
        }

        fun startNow(context: Context) {
            val request = OneTimeWorkRequestBuilder<SimklAutoAddJob>()
                .addTag(TAG)
                .build()
            context.workManager.enqueueUniqueWork("$TAG:now", ExistingWorkPolicy.KEEP, request)
        }
    }
}
