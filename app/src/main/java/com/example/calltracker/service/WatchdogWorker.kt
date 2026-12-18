package com.example.calltracker.service

import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

class WatchdogWorker(
    private val context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        Log.d("WatchdogWorker", "Checking service health and TrackerService state...")

        // Ensure pending offline records are queued for sync and check Accessibility health
        OfflineSyncWorker.enqueueIfPending(context)
        com.example.calltracker.utils.ServiceHealthMonitor.checkAndNotifyIfAccessibilityDisabled(context)
        DeviceHealthWorker.reportIfStateChanged(context, "state_change")

        if (!TrackerService.isRunning) {
            Log.w("WatchdogWorker", "TrackerService is NOT running! Attempting safe restart...")
            try {
                val serviceIntent = Intent(context, TrackerService::class.java).apply {
                    putExtra(TrackerService.EXTRA_BACKGROUND_RESTART, true)
                }
                ContextCompat.startForegroundService(context, serviceIntent)
            } catch (e: Exception) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    e is android.app.ForegroundServiceStartNotAllowedException
                ) {
                    // Android 12–16 may legally block background FGS launch; avoid retry storms.
                    Log.w("WatchdogWorker", "Background FGS start not allowed by OS; OfflineSyncWorker will continue syncing", e)
                    return Result.success()
                }
                Log.e("WatchdogWorker", "Failed to restart TrackerService", e)
                return Result.retry()
            }
        } else {
            Log.d("WatchdogWorker", "TrackerService is running properly.")
        }
        
        return Result.success()
    }

    companion object {
        private const val WORK_NAME = "CallTrackerWatchdog"

        fun enqueuePeriodicWork(context: Context) {
            val workRequest = PeriodicWorkRequestBuilder<WatchdogWorker>(
                15, TimeUnit.MINUTES // 15 minutes is the minimum periodic interval for WorkManager
            ).build()
            
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                workRequest
            )
            Log.d("WatchdogWorker", "Enqueued watchdog worker.")
        }
    }
}
