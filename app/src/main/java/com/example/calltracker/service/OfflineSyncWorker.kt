package com.example.calltracker.service

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkRequest
import androidx.work.WorkerParameters
import com.example.calltracker.data.remote.AuthTokenHolder
import com.example.calltracker.repository.SessionManager
import com.example.calltracker.repository.TrackerRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

/**
 * WorkManager worker that automatically synchronizes locally queued tracking records
 * whenever internet connectivity becomes available.
 *
 * Uses [NetworkType.CONNECTED] and exponential backoff so pending records survive
 * offline periods, app restarts, and device reboots without data loss.
 */
class OfflineSyncWorker(
    private val context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        Log.d(TAG, "Starting offline sync work (attempt=${runAttemptCount + 1})")

        // Ensure auth session is hydrated even after process restart or device boot
        if (AuthTokenHolder.userId == null || AuthTokenHolder.token == null) {
            SessionManager(context.applicationContext).userSession.firstOrNull()
        }

        val userId = AuthTokenHolder.userId
        if (userId == null) {
            Log.d(TAG, "No active user session; skipping remote sync.")
            return Result.success()
        }

        val repository = TrackerRepository(context.applicationContext)

        // Capture any SIM call logs recorded while the app/service was offline or restarted
        try {
            repository.syncCallLogsToLocal()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to refresh local call logs before sync", e)
        }

        val result = repository.syncLocalDataToRemote()
        Log.d(TAG, "Sync finished: synced=${result.syncedCount}, failed=${result.failedCount}")

        return if (result.hasFailures) {
            Log.w(TAG, "Some records failed to sync (${result.failedCount}); scheduling WorkManager retry.")
            Result.retry()
        } else {
            Result.success()
        }
    }

    companion object {
        private const val TAG = "OfflineSyncWorker"
        private const val UNIQUE_WORK_NAME = "CallTrackerOfflineSync"

        /**
         * Enqueues a unique connectivity-constrained sync job.
         * Uses [ExistingWorkPolicy.KEEP] to avoid duplicating pending jobs while still
         * ensuring all unsynced Room records are processed once connectivity is restored.
         */
        fun enqueueSync(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

            val request = OneTimeWorkRequestBuilder<OfflineSyncWorker>()
                .setConstraints(constraints)
                .setBackoffCriteria(
                    BackoffPolicy.EXPONENTIAL,
                    WorkRequest.MIN_BACKOFF_MILLIS,
                    TimeUnit.MILLISECONDS
                )
                .build()

            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                UNIQUE_WORK_NAME,
                ExistingWorkPolicy.KEEP,
                request
            )
            Log.d(TAG, "Enqueued unique offline sync job ($UNIQUE_WORK_NAME).")
        }

        /**
         * Checks asynchronously if any unsynced records exist in Room and enqueues sync if needed.
         * Safe to call from Application.onCreate() and BootReceiver.onReceive().
         */
        fun enqueueIfPending(context: Context) {
            val appContext = context.applicationContext
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    val repository = TrackerRepository(appContext)
                    if (repository.hasPendingUnsyncedData()) {
                        enqueueSync(appContext)
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error checking pending unsynced data", e)
                }
            }
        }
    }
}
