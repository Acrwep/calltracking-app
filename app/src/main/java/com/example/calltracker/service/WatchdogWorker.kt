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
        Log.d("WatchdogWorker", "Checking if TrackerService is running...")
        
        if (!TrackerService.isRunning) {
            Log.w("WatchdogWorker", "TrackerService is NOT running! Attempting to restart...")
            try {
                val serviceIntent = Intent(context, TrackerService::class.java)
                ContextCompat.startForegroundService(context, serviceIntent)
            } catch (e: Exception) {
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
