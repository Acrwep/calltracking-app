package com.example.calltracker.repository

import android.content.Context
import com.example.calltracker.data.local.AppDatabase
import com.example.calltracker.data.local.entity.RecordingEntity
import com.example.calltracker.data.local.entity.SmsEntity
import com.example.calltracker.data.local.entity.AppUsageEntity
import com.example.calltracker.data.local.entity.NotificationEntity
import com.example.calltracker.data.remote.RetrofitClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import okhttp3.MediaType
import okhttp3.MultipartBody
import okhttp3.RequestBody
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class TrackerRepository(private val context: Context) {

    companion object {
        // Process-wide mutexes shared across TrackerService, ViewModel, Receivers, and OfflineSyncWorker
        // to prevent duplicate local inserts and concurrent duplicate API uploads.
        private val chatMutex = Mutex()
        private val whatsAppCallInsertMutex = Mutex()
        private val callLogLocalMutex = Mutex()
        private val smsLocalMutex = Mutex()
        private val callSyncMutex = Mutex()
        private val smsSyncMutex = Mutex()
        private val whatsAppChatSyncMutex = Mutex()
        private val whatsAppCallSyncMutex = Mutex()
        private val appUsageSyncMutex = Mutex()
    }

    private val syncCoordinator = OfflineSyncCoordinator()

    private val dao = AppDatabase.getDatabase(context).trackerDao()
    private val api = RetrofitClient.apiService

    private val callLogTracker = CallLogTracker(context)
    private val smsTracker = SmsTracker(context)
    private val usageTracker = AppUsageTracker(context)

    private var lastOpenedPackage: String? = null
    private var lastOpenedAppName: String? = null
    private var lastOpenedTime: Long = 0

    // Flow exposes for UI
    val allCallLogs = dao.getAllCallLogs()
    val allSmsLogs = dao.getAllSmsLogs()
    val allAppUsage = dao.getAllAppUsage()
    val allRecordings = dao.getAllRecordings()
    val allInstalledApps = dao.getAllInstalledApps()
    val allNotifications = dao.getAllNotifications()
    val allWhatsAppChats = dao.getAllWhatsAppChats()
    val allWhatsAppCalls = dao.getAllWhatsAppCalls()

    suspend fun hasPendingUnsyncedData(): Boolean = withContext(Dispatchers.IO) {
        dao.countPendingUnsyncedRecords() > 0
    }

    suspend fun syncCallLogsToLocal(): Int = withContext(Dispatchers.IO) {
        callLogLocalMutex.withLock {
            val logs = callLogTracker.getRecentCallLogs()
            var insertedCount = 0
            logs.forEach {
                if (dao.checkCallLogExists(it.timestamp, it.phoneNumber) == 0) {
                    dao.insertCallLog(it.copy(isSynced = false))
                    insertedCount++
                }
            }
            insertedCount
        }
    }

    suspend fun syncSmsLogsToLocal(): Int = withContext(Dispatchers.IO) {
        smsLocalMutex.withLock {
            val logs = smsTracker.getRecentSms()
            var insertedCount = 0
            logs.forEach {
                if (dao.checkSmsExists(it.timestamp, it.senderNumber) == 0) {
                    dao.insertSmsLog(it.copy(isSynced = false))
                    insertedCount++
                }
            }
            insertedCount
        }
    }
    
    suspend fun insertSmsDirectly(sms: SmsEntity) = withContext(Dispatchers.IO) {
        smsLocalMutex.withLock {
            if (dao.checkSmsExists(sms.timestamp, sms.senderNumber) == 0) {
                dao.insertSmsLog(sms.copy(isSynced = false))
            }
        }
    }

    suspend fun insertSmsFromNotification(sender: String, body: String, timestamp: Long) = withContext(Dispatchers.IO) {
        // Use a loose check to avoid duplicating standard SMS that Google Messages also posts notifications for
        if (dao.checkSmsExistsLoose(timestamp, sender, body) == 0) {
            val entity = SmsEntity(
                senderNumber = sender,
                contactName = sender,
                messageBody = body,
                timestamp = timestamp,
                type = "Inbox",
                isSynced = false
            )
            dao.insertSmsLog(entity)
            // Force a sync to push this newly injected RCS message to the API
            syncLatestSmsToApi()
        }
    }

    suspend fun syncInstalledAppsToLocal() = withContext(Dispatchers.IO) {
        val apps = usageTracker.getInstalledApps()
        apps.forEach { dao.insertInstalledApp(it) }
    }

    suspend fun saveCurrentlyOpenedApp() = withContext(Dispatchers.IO) {
        val app = usageTracker.getCurrentlyOpenedApp()
        if (app != null && app.packageName != lastOpenedPackage) {
            val currentTime = app.timestamp
            
            // If we have a previous app recorded, calculate its duration and save it
            if (lastOpenedPackage != null && lastOpenedAppName != null && lastOpenedTime > 0) {
                val durationMillis = currentTime - lastOpenedTime
                if (durationMillis > 0) {
                    val previousAppUsage = AppUsageEntity(
                        packageName = lastOpenedPackage!!,
                        appName = lastOpenedAppName!!,
                        usageDurationMillis = durationMillis,
                        timestamp = lastOpenedTime
                    )
                    
                    val generatedId = dao.insertAppUsageAndGetId(previousAppUsage)
                    val insertedUsage = previousAppUsage.copy(id = generatedId)
                    
                    // Immediately send the previous app usage session to the API
                    syncSingleAppUsageToApi(insertedUsage)
                }
            }
            
            // Update state to the newly opened app
            lastOpenedPackage = app.packageName
            lastOpenedAppName = app.appName
            lastOpenedTime = currentTime
        }
    }
    
    private suspend fun syncSingleAppUsageToApi(usage: AppUsageEntity) = withContext(Dispatchers.IO) {
        appUsageSyncMutex.withLock {
            val userId = com.example.calltracker.data.remote.AuthTokenHolder.userId
            if (userId == null) {
                com.example.calltracker.service.OfflineSyncWorker.enqueueSync(context)
                return@withContext
            }
            val result = syncCoordinator.syncPendingAppUsage(
                userId = userId,
                fetchUnsynced = { listOf(usage) },
                upload = { request -> api.addAppUsage(request) },
                markSynced = { syncedUsage -> dao.updateAppUsage(listOf(syncedUsage)) }
            )
            if (result.hasFailures) {
                com.example.calltracker.service.OfflineSyncWorker.enqueueSync(context)
            }
        }
    }

    suspend fun insertNotification(notification: NotificationEntity): Boolean = withContext(Dispatchers.IO) {
        if (dao.checkNotificationExists(notification.notificationKey, notification.timestamp) > 0) {
            return@withContext false
        }
        dao.insertNotification(notification)
        return@withContext true
    }

    suspend fun markNotificationAsRemoved(key: String) = withContext(Dispatchers.IO) {
        dao.markNotificationAsRemoved(key)
    }

    suspend fun insertWhatsAppChat(contactName: String, messageText: String, timestamp: Long, direction: String) = withContext(Dispatchers.IO) {
        android.util.Log.d("POCO_DEBUG_DB", "Acquiring Mutex for: Name='$contactName', Text='${messageText.take(15)}...', Dir=$direction, Time=$timestamp")
        chatMutex.withLock {
            val existsCount = dao.checkWhatsAppChatExistsLoose(timestamp, contactName, messageText, direction)
            android.util.Log.d("POCO_DEBUG_DB", "Dedupe check returned $existsCount for: Name='$contactName', Text='${messageText.take(15)}...'")
            if (existsCount == 0) {
                val entity = com.example.calltracker.data.local.entity.WhatsAppChatEntity(
                    packageName = "com.whatsapp",
                    contactName = contactName,
                    messageText = messageText,
                    timestamp = timestamp,
                    direction = direction,
                    status = "Active",
                    isSynced = false
                )
                dao.insertWhatsAppChat(entity)
                android.util.Log.d("POCO_DEBUG_DB", "SUCCESS: Inserted into DB -> Name='$contactName', Text='${messageText.take(15)}...', Dir=$direction")
                syncWhatsAppChatsToApi()
            } else {
                android.util.Log.d("POCO_DEBUG_DB", "REJECTED: Duplicate message blocked -> Name='$contactName', Text='${messageText.take(15)}...'")
            }
        }
    }

    suspend fun insertWhatsAppCall(
        contactName: String,
        number: String,
        direction: String,
        sessionType: String,
        duration: String,
        timestamp: Long,
        source: WhatsAppCallSource = WhatsAppCallSource.LIVE_SCREEN
    ) = withContext(Dispatchers.IO) {
        whatsAppCallInsertMutex.withLock {
            val recentCalls = dao.getRecentWhatsAppCallsForContact(contactName)
            val isDuplicate = WhatsAppCallDeduplicator.isDuplicate(
                candidateContact = contactName,
                candidateDirection = direction,
                candidateSessionType = sessionType,
                candidateDuration = duration,
                candidateTimestamp = timestamp,
                source = source,
                recentExistingCalls = recentCalls
            )
            if (!isDuplicate) {
                val entity = com.example.calltracker.data.local.entity.WhatsAppCallEntity(
                    contactName = contactName,
                    number = number,
                    direction = direction,
                    sessionType = sessionType,
                    duration = duration,
                    timestamp = timestamp,
                    isSynced = false
                )
                dao.insertWhatsAppCall(entity)
                android.util.Log.d(
                    "TrackerRepository",
                    "Inserted WhatsApp call [$source]: $contactName | $direction | $sessionType | $duration"
                )
                syncWhatsAppCallsToApi()
            } else {
                android.util.Log.d(
                    "TrackerRepository",
                    "Blocked duplicate WhatsApp call [$source]: $contactName | $direction | $sessionType | $duration"
                )
            }
        }
    }

    // Audio Recording
    fun startRecording(prefix: String) = AudioRecorderManager.startRecording(context, prefix)
    
    suspend fun stopAndSaveRecording(filePath: String?, phoneNumber: String?) = withContext(Dispatchers.IO) {
        val duration = AudioRecorderManager.stopRecording()
        if (filePath != null) {
            dao.insertRecording(
                RecordingEntity(
                    filePath = filePath,
                    durationSeconds = duration,
                    timestamp = System.currentTimeMillis(),
                    relatedPhoneNumber = phoneNumber ?: "Unknown"
                )
            )
        }
    }

    // Remote Sync (Offline-First)

    /**
     * Persists any new SIM call logs into Room immediately (works offline),
     * then attempts to upload all unsynced call logs to `api/add-logs`.
     * If offline or any upload fails, schedules [com.example.calltracker.service.OfflineSyncWorker].
     */
    suspend fun syncLatestCallLogToApi(): SyncBatchResult = withContext(Dispatchers.IO) {
        // 1. Always save locally first so calls are never lost and appear in UI immediately
        syncCallLogsToLocal()

        // 2. Attempt remote sync of all pending call logs
        val result = syncUnsyncedCallLogsToApi()
        if (result.hasFailures) {
            com.example.calltracker.service.OfflineSyncWorker.enqueueSync(context)
        }
        result
    }

    suspend fun syncUnsyncedCallLogsToApi(): SyncBatchResult = withContext(Dispatchers.IO) {
        callSyncMutex.withLock {
            val userId = com.example.calltracker.data.remote.AuthTokenHolder.userId
                ?: return@withLock SyncBatchResult()

            val result = syncCoordinator.syncPendingCallLogs(
                userId = userId,
                fetchUnsynced = { dao.getUnsyncedCallLogs() },
                upload = { request -> api.addCallLog(request) },
                markSynced = { syncedLog -> dao.updateCallLogs(listOf(syncedLog)) }
            )
            android.util.Log.d(
                "TrackerRepository",
                "Call logs sync complete: synced=${result.syncedCount}, failed=${result.failedCount}"
            )
            result
        }
    }

    suspend fun syncLatestSmsToApi(): SyncBatchResult = withContext(Dispatchers.IO) {
        val result = syncUnsyncedSmsToApi()
        if (result.hasFailures) {
            com.example.calltracker.service.OfflineSyncWorker.enqueueSync(context)
        }
        result
    }

    suspend fun syncUnsyncedSmsToApi(): SyncBatchResult = withContext(Dispatchers.IO) {
        smsSyncMutex.withLock {
            val userId = com.example.calltracker.data.remote.AuthTokenHolder.userId
                ?: return@withLock SyncBatchResult()

            val result = syncCoordinator.syncPendingSmsLogs(
                userId = userId,
                fetchUnsynced = { dao.getUnsyncedSmsLogs() },
                upload = { request -> api.addMessage(request) },
                markSynced = { syncedSms -> dao.updateSmsLogs(listOf(syncedSms)) }
            )
            android.util.Log.d(
                "TrackerRepository",
                "SMS sync complete: synced=${result.syncedCount}, failed=${result.failedCount}"
            )
            result
        }
    }

    suspend fun syncLocalDataToRemote(): SyncBatchResult = withContext(Dispatchers.IO) {
        var total = SyncBatchResult()

        total += syncUnsyncedCallLogsToApi()
        total += syncUnsyncedSmsToApi()
        total += syncWhatsAppChatsToApi()
        total += syncWhatsAppCallsToApi()

        total += appUsageSyncMutex.withLock {
            val userId = com.example.calltracker.data.remote.AuthTokenHolder.userId
            if (userId != null) {
                syncCoordinator.syncPendingAppUsage(
                    userId = userId,
                    fetchUnsynced = { dao.getUnsyncedAppUsage().take(50) },
                    upload = { request -> api.addAppUsage(request) },
                    markSynced = { syncedUsage -> dao.updateAppUsage(listOf(syncedUsage)) }
                )
            } else {
                SyncBatchResult()
            }
        }

        try {
            val unsyncedInstalledApps = dao.getUnsyncedInstalledApps()
            if (unsyncedInstalledApps.isNotEmpty()) {
                val response = api.syncInstalledApps(unsyncedInstalledApps)
                if (response.isSuccessful) {
                    dao.updateInstalledApps(unsyncedInstalledApps.map { it.copy(isSynced = true) })
                }
            }
        } catch (e: Exception) {
            android.util.Log.e("TrackerRepository", "Error syncing installed apps: ${e.message}")
        }

        if (total.hasFailures) {
            com.example.calltracker.service.OfflineSyncWorker.enqueueSync(context)
        }
        total
    }

    suspend fun uploadScreenshot(file: File, timestamp: Long) = withContext(Dispatchers.IO) {
        try {
            val userId = com.example.calltracker.data.remote.AuthTokenHolder.userId ?: return@withContext
            val sdf = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault())
            val timeStr = sdf.format(java.util.Date(timestamp))

            val requestFile = RequestBody.create(MediaType.parse("image/jpeg"), file)
            val filePart = MultipartBody.Part.createFormData("screenshot_file", file.name, requestFile)
            val userIdPart = RequestBody.create(MediaType.parse("text/plain"), userId.toString())
            val timePart = RequestBody.create(MediaType.parse("text/plain"), timeStr)

            val response = api.uploadScreenshot(filePart, userIdPart, timePart)
            if (response.isSuccessful) {
                android.util.Log.d("TrackerRepository", "Successfully uploaded screenshot")
            } else {
                android.util.Log.e("TrackerRepository", "Failed to upload screenshot: ${response.code()}")
            }
        } catch (e: Exception) {
            e.printStackTrace()
            android.util.Log.e("TrackerRepository", "Error uploading screenshot: ${e.message}")
        }
    }

    suspend fun syncNotificationToApi(entity: NotificationEntity) = withContext(Dispatchers.IO) {
        try {
            val userId = com.example.calltracker.data.remote.AuthTokenHolder.userId ?: return@withContext
            val sdf = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault())
            val timeStr = sdf.format(java.util.Date(entity.timestamp))

            val request = com.example.calltracker.data.remote.NotificationRequest(
                userId = userId,
                packageName = entity.packageName,
                appName = entity.appName,
                title = entity.title,
                textContent = entity.text ?: entity.bigText,
                postTime = timeStr
            )

            val response = api.addNotification(request)
            if (response.isSuccessful) {
                android.util.Log.d("TrackerRepository", "Successfully added notification to API")
            } else {
                android.util.Log.e("TrackerRepository", "Failed to add notification to API: ${response.code()}")
            }
        } catch (e: Exception) {
            e.printStackTrace()
            android.util.Log.e("TrackerRepository", "Error adding notification: ${e.message}")
        }
    }

    suspend fun syncWhatsAppChatsToApi(): SyncBatchResult = withContext(Dispatchers.IO) {
        whatsAppChatSyncMutex.withLock {
            val userId = com.example.calltracker.data.remote.AuthTokenHolder.userId
                ?: return@withLock SyncBatchResult()

            val result = syncCoordinator.syncPendingWhatsAppChats(
                userId = userId,
                fetchUnsynced = { dao.getUnsyncedWhatsAppChats() },
                upload = { request -> api.addWhatsappChatLog(request) },
                markSynced = { syncedChat -> dao.updateWhatsAppChats(listOf(syncedChat)) }
            )
            if (result.hasFailures) {
                com.example.calltracker.service.OfflineSyncWorker.enqueueSync(context)
            }
            android.util.Log.d(
                "TrackerRepository",
                "WhatsApp chats sync complete: synced=${result.syncedCount}, failed=${result.failedCount}"
            )
            result
        }
    }

    suspend fun syncWhatsAppCallsToApi(): SyncBatchResult = withContext(Dispatchers.IO) {
        whatsAppCallSyncMutex.withLock {
            val userId = com.example.calltracker.data.remote.AuthTokenHolder.userId
                ?: return@withLock SyncBatchResult()

            val result = syncCoordinator.syncPendingWhatsAppCalls(
                userId = userId,
                fetchUnsynced = { dao.getUnsyncedWhatsAppCalls() },
                upload = { request -> api.addWhatsappCallLog(request) },
                markSynced = { syncedCall -> dao.updateWhatsAppCalls(listOf(syncedCall)) }
            )
            if (result.hasFailures) {
                com.example.calltracker.service.OfflineSyncWorker.enqueueSync(context)
            }
            android.util.Log.d(
                "TrackerRepository",
                "WhatsApp calls sync complete: synced=${result.syncedCount}, failed=${result.failedCount}"
            )
            result
        }
    }
}
