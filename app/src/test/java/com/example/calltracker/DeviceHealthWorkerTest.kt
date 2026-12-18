package com.example.calltracker

import com.example.calltracker.data.remote.DeviceHealthHeartbeatRequest
import com.example.calltracker.service.DeviceHealthWorker
import com.example.calltracker.service.HeartbeatOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceHealthWorkerTest {

    @Test
    fun classifyHeartbeatResponse_handlesSuccessRetryAndDrop() {
        assertEquals(
            HeartbeatOutcome.SUCCESS,
            DeviceHealthWorker.classifyHeartbeatResponse(httpCode = 200, isNetworkError = false, runAttemptCount = 0)
        )
        assertEquals(
            HeartbeatOutcome.RETRY,
            DeviceHealthWorker.classifyHeartbeatResponse(httpCode = 503, isNetworkError = false, runAttemptCount = 1)
        )
        assertEquals(
            HeartbeatOutcome.RETRY,
            DeviceHealthWorker.classifyHeartbeatResponse(httpCode = 429, isNetworkError = false, runAttemptCount = 0)
        )
        assertEquals(
            HeartbeatOutcome.DROP,
            DeviceHealthWorker.classifyHeartbeatResponse(httpCode = 500, isNetworkError = false, runAttemptCount = 3)
        )
        assertEquals(
            HeartbeatOutcome.DROP,
            DeviceHealthWorker.classifyHeartbeatResponse(httpCode = 401, isNetworkError = false, runAttemptCount = 0)
        )
        assertEquals(
            HeartbeatOutcome.DROP,
            DeviceHealthWorker.classifyHeartbeatResponse(httpCode = 403, isNetworkError = false, runAttemptCount = 0)
        )
        assertEquals(
            HeartbeatOutcome.RETRY,
            DeviceHealthWorker.classifyHeartbeatResponse(httpCode = null, isNetworkError = true, runAttemptCount = 0)
        )
        assertEquals(
            HeartbeatOutcome.DROP,
            DeviceHealthWorker.classifyHeartbeatResponse(httpCode = null, isNetworkError = true, runAttemptCount = 3)
        )
    }

    @Test
    fun hasAccessibilityStateChanged_detectsInitialAndTransitions() {
        assertTrue(
            DeviceHealthWorker.hasAccessibilityStateChanged(
                lastEnabled = null,
                lastConnected = null,
                currentEnabled = true,
                currentConnected = true
            )
        )
        assertFalse(
            DeviceHealthWorker.hasAccessibilityStateChanged(
                lastEnabled = true,
                lastConnected = true,
                currentEnabled = true,
                currentConnected = true
            )
        )
        assertTrue(
            DeviceHealthWorker.hasAccessibilityStateChanged(
                lastEnabled = true,
                lastConnected = true,
                currentEnabled = true,
                currentConnected = false
            )
        )
        assertTrue(
            DeviceHealthWorker.hasAccessibilityStateChanged(
                lastEnabled = true,
                lastConnected = false,
                currentEnabled = false,
                currentConnected = false
            )
        )
    }

    @Test
    fun formatClientTimestamp_matchesBackendFormat() {
        val formatted = DeviceHealthWorker.formatClientTimestamp(1765867800000L)
        assertTrue(formatted.matches(Regex("^\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}$")))
    }

    @Test
    fun heartbeatRequest_preservesExpectedFields() {
        val req = DeviceHealthHeartbeatRequest(
            deviceId = "install-uuid-1234",
            accessibilityEnabled = true,
            accessibilityServiceRunning = false,
            eventTrigger = "state_change"
        )
        assertEquals("install-uuid-1234", req.deviceId)
        assertTrue(req.accessibilityEnabled)
        assertFalse(req.accessibilityServiceRunning)
        assertEquals("state_change", req.eventTrigger)
    }
}
