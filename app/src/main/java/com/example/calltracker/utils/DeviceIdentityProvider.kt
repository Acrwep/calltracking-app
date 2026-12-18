package com.example.calltracker.utils

import android.content.Context
import java.util.UUID

/**
 * Generates and persists a stable device_id per app installation.
 * Survives app restarts and re-logins without requiring privileged hardware identifiers.
 */
object DeviceIdentityProvider {

    private const val PREFS_NAME = "device_identity_prefs"
    private const val KEY_DEVICE_ID = "persistent_device_id"

    @Synchronized
    fun getOrCreateDeviceId(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val existing = prefs.getString(KEY_DEVICE_ID, null)
        if (!existing.isNullOrBlank()) {
            return existing
        }
        val generated = UUID.randomUUID().toString()
        prefs.edit().putString(KEY_DEVICE_ID, generated).apply()
        return generated
    }
}
