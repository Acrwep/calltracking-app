package com.example.calltracker

import com.example.calltracker.utils.ServiceHealthMonitor
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ServiceHealthMonitorTest {

    private val pkg = "com.example.calltracker"
    private val serviceClass = "com.example.calltracker.service.WhatsAppAccessibilityService"

    @Test
    fun detectsFullComponentFormat() {
        val setting = "com.other.app/com.other.app.Svc:$pkg/$serviceClass"
        assertTrue(ServiceHealthMonitor.isServiceEnabledInSettingString(setting, pkg, serviceClass))
    }

    @Test
    fun detectsShorthandComponentFormat() {
        val setting = "$pkg/.service.WhatsAppAccessibilityService"
        assertTrue(ServiceHealthMonitor.isServiceEnabledInSettingString(setting, pkg, serviceClass))
    }

    @Test
    fun returnsFalseWhenDisabledOrEmpty() {
        assertFalse(ServiceHealthMonitor.isServiceEnabledInSettingString(null, pkg, serviceClass))
        assertFalse(ServiceHealthMonitor.isServiceEnabledInSettingString("", pkg, serviceClass))
        assertFalse(
            ServiceHealthMonitor.isServiceEnabledInSettingString(
                "com.other.app/.OtherAccessibilityService",
                pkg,
                serviceClass
            )
        )
    }
}
