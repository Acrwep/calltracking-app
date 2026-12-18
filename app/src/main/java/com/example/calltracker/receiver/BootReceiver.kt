package com.example.calltracker.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import com.example.calltracker.service.TrackerService
import com.example.calltracker.service.WatchdogWorker

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            // Always schedule WorkManager jobs first so recovery & offline sync proceed even if
            // Android 12–16 restricts starting a foreground service directly from BOOT_COMPLETED.
            WatchdogWorker.enqueuePeriodicWork(context)
            com.example.calltracker.service.OfflineSyncWorker.enqueueIfPending(context)
            com.example.calltracker.service.DeviceHealthWorker.enqueuePeriodicWork(context)
            com.example.calltracker.service.DeviceHealthWorker.enqueueImmediate(context, "boot")

            try {
                val serviceIntent = Intent(context, TrackerService::class.java).apply {
                    putExtra(TrackerService.EXTRA_BACKGROUND_RESTART, true)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(serviceIntent)
                } else {
                    context.startService(serviceIntent)
                }
            } catch (e: Exception) {
                android.util.Log.w("BootReceiver", "Foreground service start restricted at boot; WorkManager scheduled", e)
            }
        }
    }
}
