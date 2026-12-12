package com.example.calltracker.repository

import com.example.calltracker.data.local.entity.AppUsageEntity
import com.example.calltracker.data.local.entity.CallLogEntity
import com.example.calltracker.data.local.entity.SmsEntity
import com.example.calltracker.data.local.entity.WhatsAppCallEntity
import com.example.calltracker.data.local.entity.WhatsAppChatEntity
import com.example.calltracker.data.remote.AddAppUsageRequest
import com.example.calltracker.data.remote.AddCallLogRequest
import com.example.calltracker.data.remote.AddMessageRequest
import com.example.calltracker.data.remote.AddWhatsappCallLogRequest
import com.example.calltracker.data.remote.AddWhatsappChatLogRequest
import retrofit2.Response
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class SyncBatchResult(
    val syncedCount: Int = 0,
    val failedCount: Int = 0
) {
    val hasFailures: Boolean get() = failedCount > 0

    operator fun plus(other: SyncBatchResult): SyncBatchResult = SyncBatchResult(
        syncedCount = syncedCount + other.syncedCount,
        failedCount = failedCount + other.failedCount
    )
}

/**
 * Pure, unit-testable coordinator for offline-first per-record synchronization.
 *
 * Guarantees:
 * - Every record is marked synced ONLY after a confirmed successful HTTP response.
 * - Partial batch failures are isolated per record: successful records are marked synced
 *   while failed records remain unsynced for automatic retry.
 * - Never deletes local records.
 */
class OfflineSyncCoordinator(
    private val formatTimestamp: (Long) -> String = { ts ->
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(ts))
    }
) {

    suspend fun syncPendingCallLogs(
        userId: Int,
        fetchUnsynced: suspend () -> List<CallLogEntity>,
        upload: suspend (AddCallLogRequest) -> Response<Void>,
        markSynced: suspend (CallLogEntity) -> Unit
    ): SyncBatchResult {
        val pending = fetchUnsynced()
        var synced = 0
        var failed = 0

        for (log in pending) {
            if (log.isSynced) continue
            try {
                val request = AddCallLogRequest(
                    userId = userId,
                    contactName = log.contactName ?: "",
                    phoneNumber = log.phoneNumber,
                    callType = log.callType.uppercase(Locale.getDefault()),
                    callTime = formatTimestamp(log.timestamp),
                    duration = log.durationSeconds,
                    sourceApp = null
                )
                val response = upload(request)
                if (response.isSuccessful) {
                    markSynced(log.copy(isSynced = true))
                    synced++
                } else {
                    failed++
                }
            } catch (_: Exception) {
                failed++
            }
        }
        return SyncBatchResult(syncedCount = synced, failedCount = failed)
    }

    suspend fun syncPendingSmsLogs(
        userId: Int,
        fetchUnsynced: suspend () -> List<SmsEntity>,
        upload: suspend (AddMessageRequest) -> Response<Void>,
        markSynced: suspend (SmsEntity) -> Unit
    ): SyncBatchResult {
        val pending = fetchUnsynced()
        var synced = 0
        var failed = 0

        for (sms in pending) {
            if (sms.isSynced) continue
            try {
                val request = AddMessageRequest(
                    userId = userId,
                    senderId = sms.senderNumber,
                    messageBody = sms.messageBody,
                    timePeriod = formatTimestamp(sms.timestamp),
                    isRead = false,
                    attachmentUrl = null
                )
                val response = upload(request)
                if (response.isSuccessful) {
                    markSynced(sms.copy(isSynced = true))
                    synced++
                } else {
                    failed++
                }
            } catch (_: Exception) {
                failed++
            }
        }
        return SyncBatchResult(syncedCount = synced, failedCount = failed)
    }

    suspend fun syncPendingWhatsAppChats(
        userId: Int,
        fetchUnsynced: suspend () -> List<WhatsAppChatEntity>,
        upload: suspend (AddWhatsappChatLogRequest) -> Response<Void>,
        markSynced: suspend (WhatsAppChatEntity) -> Unit
    ): SyncBatchResult {
        val pending = fetchUnsynced()
        var synced = 0
        var failed = 0

        for (chat in pending) {
            if (chat.isSynced) continue
            try {
                val request = AddWhatsappChatLogRequest(
                    userId = userId,
                    diraction = chat.direction,
                    contactName = chat.contactName,
                    message = chat.messageText,
                    createdAt = formatTimestamp(chat.timestamp)
                )
                val response = upload(request)
                if (response.isSuccessful) {
                    markSynced(chat.copy(isSynced = true))
                    synced++
                } else {
                    failed++
                }
            } catch (_: Exception) {
                failed++
            }
        }
        return SyncBatchResult(syncedCount = synced, failedCount = failed)
    }

    suspend fun syncPendingWhatsAppCalls(
        userId: Int,
        fetchUnsynced: suspend () -> List<WhatsAppCallEntity>,
        upload: suspend (AddWhatsappCallLogRequest) -> Response<Void>,
        markSynced: suspend (WhatsAppCallEntity) -> Unit
    ): SyncBatchResult {
        val pending = fetchUnsynced()
        var synced = 0
        var failed = 0

        for (call in pending) {
            if (call.isSynced) continue
            try {
                val durationInSeconds = parseDurationToSeconds(call.duration)
                val finalContactName = if (call.contactName.isBlank()) "Unknown" else call.contactName

                val request = AddWhatsappCallLogRequest(
                    userId = userId,
                    diraction = call.direction,
                    contactName = finalContactName,
                    callType = call.sessionType,
                    duration = durationInSeconds,
                    createdAt = formatTimestamp(call.timestamp)
                )
                val response = upload(request)
                if (response.isSuccessful) {
                    markSynced(call.copy(isSynced = true))
                    synced++
                } else {
                    failed++
                }
            } catch (_: Exception) {
                failed++
            }
        }
        return SyncBatchResult(syncedCount = synced, failedCount = failed)
    }

    suspend fun syncPendingAppUsage(
        userId: Int,
        fetchUnsynced: suspend () -> List<AppUsageEntity>,
        upload: suspend (AddAppUsageRequest) -> Response<Void>,
        markSynced: suspend (AppUsageEntity) -> Unit
    ): SyncBatchResult {
        val pending = fetchUnsynced()
        var synced = 0
        var failed = 0

        for (usage in pending) {
            if (usage.isSynced) continue
            try {
                val request = AddAppUsageRequest(
                    userId = userId,
                    packageName = usage.packageName,
                    appName = usage.appName,
                    usageDuration = usage.usageDurationMillis / 1000,
                    datePeriode = formatTimestamp(usage.timestamp)
                )
                val response = upload(request)
                if (response.isSuccessful) {
                    markSynced(usage.copy(isSynced = true))
                    synced++
                } else {
                    failed++
                }
            } catch (_: Exception) {
                failed++
            }
        }
        return SyncBatchResult(syncedCount = synced, failedCount = failed)
    }

    companion object {
        fun parseDurationToSeconds(rawDuration: String): Int {
            return try {
                val cleanDuration = rawDuration.replace(Regex("[^0-9:]"), "").trim()
                val parts = cleanDuration.split(":")
                when {
                    parts.size == 2 -> parts[0].toInt() * 60 + parts[1].toInt()
                    parts.size == 3 -> parts[0].toInt() * 3600 + parts[1].toInt() * 60 + parts[2].toInt()
                    parts.size == 1 && parts[0].isNotEmpty() -> parts[0].toInt()
                    else -> 0
                }
            } catch (_: Exception) {
                0
            }
        }
    }
}
