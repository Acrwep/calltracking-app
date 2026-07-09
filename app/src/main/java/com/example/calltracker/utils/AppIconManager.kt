package com.example.calltracker.utils

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager

object AppIconManager {

    /**
     * Hides the app icon from the launcher by disabling the LauncherAlias component.
     * The app and background services will continue to run normally.
     */
    fun hideAppIcon(context: Context) {
        val componentName = ComponentName(context, "com.example.calltracker.AppLauncherAlias")
        context.packageManager.setComponentEnabledSetting(
            componentName,
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            PackageManager.DONT_KILL_APP
        )
    }

    /**
     * Shows the app icon in the launcher by enabling the LauncherAlias component.
     */
    fun showAppIcon(context: Context) {
        val componentName = ComponentName(context, "com.example.calltracker.AppLauncherAlias")
        context.packageManager.setComponentEnabledSetting(
            componentName,
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
            PackageManager.DONT_KILL_APP
        )
    }
}
