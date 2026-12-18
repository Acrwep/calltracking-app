package com.example.calltracker.service

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.example.calltracker.data.remote.AuthTokenHolder
import com.example.calltracker.data.remote.DeviceHealthHeartbeatRequest
import com.example.calltracker.data.remote.RetrofitClient
import com.example.calltracker.repository.SessionManager
import com.example.calltracker.utils.DeviceIdentityProvider
import com.example.calltracker.utils.ServiceHealthMonitor
import kotlinx.coroutines.flow.firstOrNull
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

enum class HeartbeatOutcome {
    SUCCESS,
    RETRY,
    DROP
}

/**
 * Periodic (15 min) and on-demand WorkManager worker that reports Android Accessibility
 * enabled/connected status to POST /api/device-health/heartbeat using the authenticated JWT.
 *
 * Designed to be completely isolated from call/SMS/WhatsApp tracking and sync pipelines.
 */
class DeviceHealthWorker(
    private val context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        // Hydrate JWT token if process was woken up in the background
        if (AuthTokenHolder.token.isNullOrBlank()) {
            try {
                SessionManager(context.applicationContext).userSession.firstOrNull()
            } catch (e: Exception) {
                Log.w(TAG, "Unable to hydrate session for heartbeat", e)
            }
        }

        if (AuthTokenHolder.token.isNullOrBlank()) {
            Log.d(TAG, "Skipping device health heartbeat: no active authenticated session")
            return Result.success()
        }

        val snapshot = ServiceHealthMonitor.getHealthSnapshot(context)
        val trigger = inputData.getString(KEY_TRIGGER) ?: "periodic"
        val deviceId = DeviceIdentityProvider.getOrCreateDeviceId(context)

        val request = DeviceHealthHeartbeatRequest(
            deviceId = deviceId,
            accessibilityEnabled = snapshot.isAccessibilityEnabledInSettings,
            accessibilityServiceRunning = snapshot.isAccessibilityServiceConnected,
            batteryOptimizationIgnored = isBatteryOptimizationIgnored(context),
            batteryLevel = getBatteryLevel(context),
            networkType = getNetworkType(context),
            deviceModel = Build.MODEL,
            manufacturer = Build.MANUFACTURER,
            androidVersion = Build.VERSION.RELEASE,
            appVersion = getAppVersion(context),
            eventTrigger = trigger,
            clientReportedAt = formatClientTimestamp(System.currentTimeMillis())
        )

        return try {
            var response = RetrofitClient.apiService.sendDeviceHealthHeartbeat(request)

            // If the 24h login JWT expired, refresh once using the verified signature and retry
            if (response.code() == 401) {
                Log.w(TAG, "Heartbeat received HTTP 401; attempting automatic token refresh")
                val refreshResp = RetrofitClient.apiService.refreshDeviceHealthToken()
                val newToken = refreshResp.body()?.token
                if (refreshResp.isSuccessful && !newToken.isNullOrBlank()) {
                    SessionManager(context.applicationContext).updateToken(newToken)
                    Log.d(TAG, "Token refreshed successfully; retrying heartbeat")
                    response = RetrofitClient.apiService.sendDeviceHealthHeartbeat(request)
                } else {
                    Log.w(TAG, "Token refresh failed with HTTP ${refreshResp.code()}")
                }
            }

            when (classifyHeartbeatResponse(response.code(), isNetworkError = false, runAttemptCount = runAttemptCount)) {
                HeartbeatOutcome.SUCCESS -> {
                    saveLastReportedState(
                        context = context,
                        accessibilityEnabled = snapshot.isAccessibilityEnabledInSettings,
                        accessibilityConnected = snapshot.isAccessibilityServiceConnected
                    )
                    Log.d(
                        TAG,
                        "Heartbeat sent ($trigger): enabled=${snapshot.isAccessibilityEnabledInSettings}, connected=${snapshot.isAccessibilityServiceConnected}"
                    )
                    Result.success()
                }
                HeartbeatOutcome.RETRY -> {
                    Log.w(TAG, "Heartbeat transient HTTP ${response.code()}, scheduling retry")
                    Result.retry()
                }
                HeartbeatOutcome.DROP -> {
                    Log.w(TAG, "Heartbeat non-retryable HTTP ${response.code()}, skipping retry")
                    Result.success()
                }
            }
        } catch (e: IOException) {
            when (classifyHeartbeatResponse(httpCode = null, isNetworkError = true, runAttemptCount = runAttemptCount)) {
                HeartbeatOutcome.RETRY -> {
                    Log.w(TAG, "Heartbeat network error, scheduling retry: ${e.message}")
                    Result.retry()
                }
                else -> {
                    Log.w(TAG, "Heartbeat retry limit reached on network error: ${e.message}")
                    Result.success()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Unexpected error sending device health heartbeat", e)
            Result.success()
        }
    }

    private fun isBatteryOptimizationIgnored(ctx: Context): Boolean? {
        return try {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
            pm.isIgnoringBatteryOptimizations(ctx.packageName)
        } catch (_: Exception) {
            null
        }
    }

    private fun getBatteryLevel(ctx: Context): Int? {
        return try {
            val intent = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            if (level >= 0 && scale > 0) ((level * 100) / scale).coerceIn(0, 100) else null
        } catch (_: Exception) {
            null
        }
    }

    private fun getNetworkType(ctx: Context): String {
        return try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val network = cm.activeNetwork ?: return "none"
            val caps = cm.getNetworkCapabilities(network) ?: return "none"
            when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                else -> "unknown"
            }
        } catch (_: Exception) {
            "unknown"
        }
    }

    private fun getAppVersion(ctx: Context): String? {
        return try {
            val pkgInfo = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            pkgInfo.versionName
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private const val TAG = "DeviceHealthWorker"
        private const val PERIODIC_WORK_NAME = "CallTrackerDeviceHealthPeriodic"
        private const val IMMEDIATE_WORK_NAME = "CallTrackerDeviceHealthImmediate"
        private const val KEY_TRIGGER = "trigger"
        private const val PREFS_NAME = "device_health_worker_prefs"
        private const val KEY_LAST_ENABLED = "last_reported_enabled"
        private const val KEY_LAST_CONNECTED = "last_reported_connected"
        private const val MAX_RETRY_ATTEMPTS = 3

        private val networkConstraints: Constraints
            get() = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

        internal fun formatClientTimestamp(timestampMs: Long): String {
            val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
            return sdf.format(Date(timestampMs))
        }

        internal fun classifyHeartbeatResponse(
            httpCode: Int?,
            isNetworkError: Boolean,
            runAttemptCount: Int
        ): HeartbeatOutcome {
            if (isNetworkError) {
                return if (runAttemptCount < MAX_RETRY_ATTEMPTS) HeartbeatOutcome.RETRY else HeartbeatOutcome.DROP
            }
            val code = httpCode ?: return HeartbeatOutcome.DROP
            return when {
                code in 200..299 -> HeartbeatOutcome.SUCCESS
                code == 429 || code >= 500 -> {
                    if (runAttemptCount < MAX_RETRY_ATTEMPTS) HeartbeatOutcome.RETRY else HeartbeatOutcome.DROP
                }
                else -> HeartbeatOutcome.DROP
            }
        }

        internal fun hasAccessibilityStateChanged(
            lastEnabled: Boolean?,
            lastConnected: Boolean?,
            currentEnabled: Boolean,
            currentConnected: Boolean
        ): Boolean {
            if (lastEnabled == null || lastConnected == null) return true
            return lastEnabled != currentEnabled || lastConnected != currentConnected
        }

        private fun saveLastReportedState(
            context: Context,
            accessibilityEnabled: Boolean,
            accessibilityConnected: Boolean
        ) {
            try {
                context.applicationContext
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(KEY_LAST_ENABLED, accessibilityEnabled)
                    .putBoolean(KEY_LAST_CONNECTED, accessibilityConnected)
                    .apply()
            } catch (_: Exception) {
                // Ignore local cache write failures
            }
        }

        fun enqueuePeriodicWork(context: Context) {
            try {
                val request = PeriodicWorkRequestBuilder<DeviceHealthWorker>(
                    15, TimeUnit.MINUTES
                )
                    .setConstraints(networkConstraints)
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                    .setInputData(workDataOf(KEY_TRIGGER to "periodic"))
                    .build()

                WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                    PERIODIC_WORK_NAME,
                    ExistingPeriodicWorkPolicy.KEEP,
                    request
                )
                Log.d(TAG, "Enqueued periodic device health heartbeat (15m)")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to enqueue periodic device health heartbeat", e)
            }
        }

        fun enqueueImmediate(context: Context, trigger: String = "state_change") {
            try {
                val request = OneTimeWorkRequestBuilder<DeviceHealthWorker>()
                    .setConstraints(networkConstraints)
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                    .setInputData(workDataOf(KEY_TRIGGER to trigger))
                    .build()

                WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                    IMMEDIATE_WORK_NAME,
                    ExistingWorkPolicy.REPLACE,
                    request
                )
                Log.d(TAG, "Enqueued immediate device health heartbeat (trigger=$trigger)")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to enqueue immediate device health heartbeat", e)
            }
        }

        fun reportIfStateChanged(context: Context, trigger: String = "state_change") {
            try {
                val appCtx = context.applicationContext
                val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val lastEnabled = if (prefs.contains(KEY_LAST_ENABLED)) prefs.getBoolean(KEY_LAST_ENABLED, false) else null
                val lastConnected = if (prefs.contains(KEY_LAST_CONNECTED)) prefs.getBoolean(KEY_LAST_CONNECTED, false) else null

                val snapshot = ServiceHealthMonitor.getHealthSnapshot(appCtx)
                if (hasAccessibilityStateChanged(
                        lastEnabled = lastEnabled,
                        lastConnected = lastConnected,
                        currentEnabled = snapshot.isAccessibilityEnabledInSettings,
                        currentConnected = snapshot.isAccessibilityServiceConnected
                    )
                ) {
                    enqueueImmediate(appCtx, trigger)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to check/report accessibility state change", e)
            }
        }
    }
}
