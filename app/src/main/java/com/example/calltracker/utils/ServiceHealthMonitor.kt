package com.example.calltracker.utils

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.calltracker.service.WhatsAppAccessibilityService

data class ServiceHealthSnapshot(
    val isAccessibilityEnabledInSettings: Boolean,
    val isAccessibilityServiceConnected: Boolean,
    val isNetworkOnline: Boolean,
    val lastTrackingEventTimestamp: Long
)

/**
 * Lightweight, read-only health monitor for Accessibility Service and connectivity status.
 *
 * Strictly complies with Android platform rules:
 * - Never attempts to programmatically enable Accessibility or bypass user controls.
 * - Posts a rate-limited user notification when Accessibility is disabled so the employee
 *   can re-enable it in Android Settings if needed.
 */
object ServiceHealthMonitor {

    private const val TAG = "ServiceHealthMonitor"
    private const val PREFS_NAME = "service_health_prefs"
    private const val KEY_LAST_EVENT_TS = "last_tracking_event_ts"
    private const val KEY_LAST_ALERT_TS = "last_accessibility_alert_ts"
    private const val ALERT_CHANNEL_ID = "ServiceHealthAlertChannel"
    private const val ALERT_NOTIFICATION_ID = 1002
    private const val ALERT_COOLDOWN_MS = 6 * 60 * 60 * 1000L // At most once every 6 hours

    fun isAccessibilityEnabled(context: Context): Boolean {
        return try {
            val enabledServices = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            )
            isServiceEnabledInSettingString(
                enabledServices = enabledServices,
                packageName = context.packageName,
                serviceClassName = WhatsAppAccessibilityService::class.java.name
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to query enabled accessibility services", e)
            false
        }
    }

    /**
     * Pure parser for Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES.
     * Handles both full ("pkg/pkg.Cls") and shorthand ("pkg/.Cls") component formats.
     */
    internal fun isServiceEnabledInSettingString(
        enabledServices: String?,
        packageName: String,
        serviceClassName: String
    ): Boolean {
        if (enabledServices.isNullOrBlank()) return false

        return enabledServices.split(':').any { entry ->
            val trimmed = entry.trim()
            val slashIndex = trimmed.indexOf('/')
            if (slashIndex <= 0 || slashIndex == trimmed.lastIndex) {
                false
            } else {
                val entryPkg = trimmed.substring(0, slashIndex)
                val rawCls = trimmed.substring(slashIndex + 1)
                val resolvedCls = if (rawCls.startsWith(".")) "$entryPkg$rawCls" else rawCls
                entryPkg == packageName && resolvedCls == serviceClassName
            }
        }
    }

    fun isNetworkOnline(context: Context): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val network = cm.activeNetwork ?: return false
            val capabilities = cm.getNetworkCapabilities(network) ?: return false
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to check network connectivity", e)
            false
        }
    }

    fun recordTrackingEvent(context: Context, timestamp: Long = System.currentTimeMillis()) {
        try {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putLong(KEY_LAST_EVENT_TS, timestamp)
                .apply()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to record last tracking event timestamp", e)
        }
    }

    fun getLastTrackingEventTimestamp(context: Context): Long {
        return try {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getLong(KEY_LAST_EVENT_TS, 0L)
        } catch (_: Exception) {
            0L
        }
    }

    fun getHealthSnapshot(context: Context): ServiceHealthSnapshot {
        return ServiceHealthSnapshot(
            isAccessibilityEnabledInSettings = isAccessibilityEnabled(context),
            isAccessibilityServiceConnected = WhatsAppAccessibilityService.isConnected,
            isNetworkOnline = isNetworkOnline(context),
            lastTrackingEventTimestamp = getLastTrackingEventTimestamp(context)
        )
    }

    /**
     * Checks Accessibility status and posts a rate-limited notification if disabled,
     * giving the employee a direct shortcut to Android Accessibility Settings.
     */
    fun checkAndNotifyIfAccessibilityDisabled(context: Context) {
        val snapshot = getHealthSnapshot(context)
        Log.d(
            TAG,
            "Health snapshot -> a11yEnabled=${snapshot.isAccessibilityEnabledInSettings}, " +
                "a11yConnected=${snapshot.isAccessibilityServiceConnected}, " +
                "online=${snapshot.isNetworkOnline}, lastEventTs=${snapshot.lastTrackingEventTimestamp}"
        )

        if (snapshot.isAccessibilityEnabledInSettings) {
            cancelAccessibilityAlert(context)
            return
        }

        // Respect Android 13+ POST_NOTIFICATIONS runtime permission
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val lastAlert = prefs.getLong(KEY_LAST_ALERT_TS, 0L)
        if (now - lastAlert < ALERT_COOLDOWN_MS) {
            return
        }

        try {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    ALERT_CHANNEL_ID,
                    "Service Health Alerts",
                    NotificationManager.IMPORTANCE_DEFAULT
                )
                manager.createNotificationChannel(channel)
            }

            val settingsIntent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            val pendingIntent = PendingIntent.getActivity(
                context,
                ALERT_NOTIFICATION_ID,
                settingsIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val notification = NotificationCompat.Builder(context, ALERT_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentTitle("CallTracker Accessibility Disabled")
                .setContentText("Tap to re-enable CallTracker in Accessibility Settings.")
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)
                .build()

            manager.notify(ALERT_NOTIFICATION_ID, notification)
            prefs.edit().putLong(KEY_LAST_ALERT_TS, now).apply()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to post accessibility disabled notification", e)
        }
    }

    private fun cancelAccessibilityAlert(context: Context) {
        try {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.cancel(ALERT_NOTIFICATION_ID)
        } catch (_: Exception) {
            // Ignore cleanup failure
        }
    }
}
