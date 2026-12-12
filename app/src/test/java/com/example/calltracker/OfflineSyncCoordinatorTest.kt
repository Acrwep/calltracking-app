package com.example.calltracker

import com.example.calltracker.data.local.entity.CallLogEntity
import com.example.calltracker.data.local.entity.SmsEntity
import com.example.calltracker.data.local.entity.WhatsAppCallEntity
import com.example.calltracker.data.local.entity.WhatsAppChatEntity
import com.example.calltracker.repository.OfflineSyncCoordinator
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType
import okhttp3.ResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Response
import java.io.IOException

class OfflineSyncCoordinatorTest {

    private val coordinator = OfflineSyncCoordinator(
        formatTimestamp = { ts -> "2026-12-12 10:00:$ts" }
    )

    @Test
    fun internetOn_callLogSyncedAndMarkedTrue() = runBlocking {
        val db = mutableListOf(
            CallLogEntity(
                id = 1,
                phoneNumber = "+919876543210",
                contactName = "Alice",
                callType = "Incoming",
                durationSeconds = 45,
                timestamp = 10L,
                isSynced = false
            )
        )
        val uploadedNumbers = mutableListOf<String>()

        val result = coordinator.syncPendingCallLogs(
            userId = 42,
            fetchUnsynced = { db.filter { !it.isSynced } },
            upload = { req ->
                uploadedNumbers.add(req.phoneNumber)
                assertEquals("INCOMING", req.callType)
                assertEquals(42, req.userId)
                Response.success(null)
            },
            markSynced = { synced ->
                val idx = db.indexOfFirst { it.id == synced.id }
                if (idx != -1) db[idx] = synced
            }
        )

        assertEquals(1, result.syncedCount)
        assertEquals(0, result.failedCount)
        assertFalse(result.hasFailures)
        assertTrue(db[0].isSynced)
        assertEquals(listOf("+919876543210"), uploadedNumbers)
    }

    @Test
    fun internetOff_networkExceptionRetainsPendingRecordAndRetriesWhenRestored() = runBlocking {
        val db = mutableListOf(
            CallLogEntity(
                id = 1,
                phoneNumber = "+911111111111",
                contactName = "Offline Caller",
                callType = "Missed",
                durationSeconds = 0,
                timestamp = 20L,
                isSynced = false
            )
        )
        var networkAvailable = false

        // 1. Offline attempt fails with IOException
        val offlineResult = coordinator.syncPendingCallLogs(
            userId = 7,
            fetchUnsynced = { db.filter { !it.isSynced } },
            upload = {
                if (!networkAvailable) throw IOException("No internet connection")
                Response.success(null)
            },
            markSynced = { synced ->
                val idx = db.indexOfFirst { it.id == synced.id }
                if (idx != -1) db[idx] = synced
            }
        )

        assertEquals(0, offlineResult.syncedCount)
        assertEquals(1, offlineResult.failedCount)
        assertTrue(offlineResult.hasFailures)
        assertFalse("Record must remain unsynced while offline", db[0].isSynced)

        // 2. Network restored -> automatic retry succeeds
        networkAvailable = true
        val onlineResult = coordinator.syncPendingCallLogs(
            userId = 7,
            fetchUnsynced = { db.filter { !it.isSynced } },
            upload = { Response.success(null) },
            markSynced = { synced ->
                val idx = db.indexOfFirst { it.id == synced.id }
                if (idx != -1) db[idx] = synced
            }
        )

        assertEquals(1, onlineResult.syncedCount)
        assertEquals(0, onlineResult.failedCount)
        assertTrue("Record must be marked synced after server 200 OK", db[0].isSynced)
    }

    @Test
    fun serverReturnsHttp500_recordRemainsPending() = runBlocking {
        val db = mutableListOf(
            CallLogEntity(
                id = 1,
                phoneNumber = "+912222222222",
                contactName = "Server Error Test",
                callType = "Outgoing",
                durationSeconds = 120,
                timestamp = 30L,
                isSynced = false
            )
        )

        val result = coordinator.syncPendingCallLogs(
            userId = 9,
            fetchUnsynced = { db.filter { !it.isSynced } },
            upload = {
                Response.error(
                    500,
                    ResponseBody.create(MediaType.parse("application/json"), """{"error":"server"}""")
                )
            },
            markSynced = { synced ->
                val idx = db.indexOfFirst { it.id == synced.id }
                if (idx != -1) db[idx] = synced
            }
        )

        assertEquals(0, result.syncedCount)
        assertEquals(1, result.failedCount)
        assertTrue(result.hasFailures)
        assertFalse(db[0].isSynced)
    }

    @Test
    fun partialBatchFailure_successfulRecordsMarkedSyncedAndFailedRemainPending() = runBlocking {
        val db = mutableListOf(
            CallLogEntity(id = 1, phoneNumber = "1001", contactName = "A", callType = "Incoming", durationSeconds = 10, timestamp = 1L, isSynced = false),
            CallLogEntity(id = 2, phoneNumber = "1002", contactName = "B", callType = "Outgoing", durationSeconds = 20, timestamp = 2L, isSynced = false),
            CallLogEntity(id = 3, phoneNumber = "1003", contactName = "C", callType = "Missed", durationSeconds = 0, timestamp = 3L, isSynced = false)
        )

        val firstRun = coordinator.syncPendingCallLogs(
            userId = 1,
            fetchUnsynced = { db.filter { !it.isSynced } },
            upload = { req ->
                if (req.phoneNumber == "1002") {
                    throw IOException("Timeout on second call")
                }
                Response.success(null)
            },
            markSynced = { synced ->
                val idx = db.indexOfFirst { it.id == synced.id }
                if (idx != -1) db[idx] = synced
            }
        )

        assertEquals(2, firstRun.syncedCount)
        assertEquals(1, firstRun.failedCount)
        assertTrue(firstRun.hasFailures)
        assertTrue(db[0].isSynced)
        assertFalse(db[1].isSynced)
        assertTrue(db[2].isSynced)

        // Second run only uploads the single remaining failed record (no duplicates!)
        val secondRunUploaded = mutableListOf<String>()
        val secondRun = coordinator.syncPendingCallLogs(
            userId = 1,
            fetchUnsynced = { db.filter { !it.isSynced } },
            upload = { req ->
                secondRunUploaded.add(req.phoneNumber)
                Response.success(null)
            },
            markSynced = { synced ->
                val idx = db.indexOfFirst { it.id == synced.id }
                if (idx != -1) db[idx] = synced
            }
        )

        assertEquals(listOf("1002"), secondRunUploaded)
        assertEquals(1, secondRun.syncedCount)
        assertEquals(0, secondRun.failedCount)
        assertTrue(db.all { it.isSynced })
    }

    @Test
    fun offlineSmsAndWhatsAppLogs_syncCleanlyAndParseDuration() = runBlocking {
        val smsDb = mutableListOf(
            SmsEntity(id = 1, senderNumber = "+91999", messageBody = "Offline SMS", timestamp = 5L, type = "Inbox", isSynced = false)
        )
        val waCallsDb = mutableListOf(
            WhatsAppCallEntity(id = 1, contactName = "Bob", number = "+91888", direction = "Incoming", sessionType = "Voice Call", duration = "02:35", timestamp = 6L, isSynced = false)
        )
        val waChatsDb = mutableListOf(
            WhatsAppChatEntity(id = 1, packageName = "com.whatsapp", contactName = "Bob", messageText = "Hi offline", timestamp = 7L, direction = "Outgoing", isSynced = false)
        )

        val smsRes = coordinator.syncPendingSmsLogs(
            userId = 3,
            fetchUnsynced = { smsDb.filter { !it.isSynced } },
            upload = { Response.success(null) },
            markSynced = { s -> smsDb[0] = s }
        )
        var capturedDuration = -1
        val waCallRes = coordinator.syncPendingWhatsAppCalls(
            userId = 3,
            fetchUnsynced = { waCallsDb.filter { !it.isSynced } },
            upload = { req ->
                capturedDuration = req.duration ?: -1
                Response.success(null)
            },
            markSynced = { c -> waCallsDb[0] = c }
        )
        val waChatRes = coordinator.syncPendingWhatsAppChats(
            userId = 3,
            fetchUnsynced = { waChatsDb.filter { !it.isSynced } },
            upload = { Response.success(null) },
            markSynced = { m -> waChatsDb[0] = m }
        )

        assertEquals(1, smsRes.syncedCount)
        assertEquals(1, waCallRes.syncedCount)
        assertEquals(155, capturedDuration)
        assertEquals(1, waChatRes.syncedCount)
        assertTrue(smsDb[0].isSynced && waCallsDb[0].isSynced && waChatsDb[0].isSynced)
    }
}
