package com.example.calltracker.service

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.example.calltracker.repository.TrackerRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class WhatsAppAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var isConnected: Boolean = false
    }

    private val serviceJob = Job()
    private val exceptionHandler = kotlinx.coroutines.CoroutineExceptionHandler { _, throwable ->
        android.util.Log.e("WhatsAppAccessibility", "Coroutine exception", throwable)
    }
    private val serviceScope = CoroutineScope(Dispatchers.IO + serviceJob + exceptionHandler)
    private lateinit var repository: TrackerRepository

    private var currentChatName: String = "Unknown"

    // WhatsApp Call Tracking State
    private var isCallActive = false
    private var callContactName = "Unknown"
    private var callNumber = "+91 00000 00000" // Hard to get real number from UI, fallback to generic
    private var callDirection = "Unknown"
    private var callSessionType = "Unknown"
    private var callDuration = "00:00"
    private var callStartTime = 0L
    private var sawCallProgress = false
    private var callEndFinalizeJob: Job? = null

    // State to avoid inserting old messages/calls already on screen
    private val processedMessages = mutableSetOf<Int>()
    private val initializedChats = mutableSetOf<String>()
    private val initializedCallChats = mutableSetOf<String>()
    private val processedCalls = mutableSetOf<Int>()
    private var lastInputText: String? = null
    private var pendingSentText: String? = null
    private var pendingSentTextTime: Long = 0
    private var serviceCreateTime: Long = 0

    private fun saveLastChatName(name: String) {
        if (name == "Unknown") return
        val prefs = applicationContext.getSharedPreferences("whatsapp_prefs", android.content.Context.MODE_PRIVATE)
        prefs.edit().putString("last_chat_name", name).apply()
    }

    private fun getLastChatName(): String {
        val prefs = applicationContext.getSharedPreferences("whatsapp_prefs", android.content.Context.MODE_PRIVATE)
        return prefs.getString("last_chat_name", "Unknown") ?: "Unknown"
    }

    override fun onCreate() {
        super.onCreate()
        serviceCreateTime = System.currentTimeMillis()
        android.util.Log.d("POCO_DEBUG", "1. Service onCreate called. State reset. Time: $serviceCreateTime")
        android.util.Log.d("WhatsAppAccessibility", "onCreate called")
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        isConnected = true
        com.example.calltracker.utils.ServiceHealthMonitor.recordTrackingEvent(applicationContext)
        DeviceHealthWorker.enqueueImmediate(applicationContext, "state_change")
        android.util.Log.d("POCO_DEBUG_LIFECYCLE", "Service connected at ${System.currentTimeMillis()}")
        android.util.Log.d("WhatsAppAccessibility", "onServiceConnected called")
        repository = TrackerRepository(applicationContext)
        
        try {
            if (!TrackerService.isRunning) {
                android.util.Log.d("WhatsAppAccessibility", "Recovering TrackerService from onServiceConnected")
                val serviceIntent = android.content.Intent(applicationContext, TrackerService::class.java)
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                    applicationContext.startForegroundService(serviceIntent)
                } else {
                    applicationContext.startService(serviceIntent)
                }
                WatchdogWorker.enqueuePeriodicWork(applicationContext)
            }
        } catch (e: Exception) {
            android.util.Log.e("WhatsAppAccessibility", "Failed to recover TrackerService", e)
        }
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        isConnected = false
        DeviceHealthWorker.enqueueImmediate(applicationContext, "state_change")
        android.util.Log.d("POCO_DEBUG_LIFECYCLE", "Service unbound. Intent: $intent")
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        try {
            if (event == null) return
            val packageName = event.packageName?.toString() ?: return
            
            if (packageName != "com.whatsapp" && packageName != "com.whatsapp.w4b") {
                return
            }

            // 1. Log event arrival
            val eventTypeStr = AccessibilityEvent.eventTypeToString(event.eventType)
            val className = event.className?.toString() ?: "null"
            val eventText = event.text.joinToString(", ")
            val isWhatsAppChat = className.contains("Conversation") || className.contains("Message")
            
            android.util.Log.d("POCO_DEBUG_EVENT", "Event: type=$eventTypeStr, package=$packageName, class=$className, text=[$eventText], inChatScreen=$isWhatsAppChat")

            // On HyperOS, rootInActiveWindow can be null when the keyboard shifts the layout.
            // We intercept the send button click FIRST, before doing any rootNode checks.
            if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) {
                val source = event.source
                if (source != null && (source.viewIdResourceName == "$packageName:id/send" || source.contentDescription?.toString()?.equals("Send", ignoreCase = true) == true)) {
                    android.util.Log.d("POCO_DEBUG_INPUT", "Send button CLICKED!")
                    if (!lastInputText.isNullOrBlank()) {
                        pendingSentText = lastInputText
                        pendingSentTextTime = System.currentTimeMillis()
                        
                        val fallbackChatName = if (currentChatName == "Unknown") getLastChatName() else currentChatName
                        if (fallbackChatName != "Unknown") {
                            val textToSave = lastInputText!!
                            android.util.Log.d("POCO_DEBUG_SAVE", "DIRECT INSERT (From Click): Name='$fallbackChatName', Text='$textToSave', Dir=Outgoing")
                            serviceScope.launch {
                                repository.insertWhatsAppChat(
                                    contactName = fallbackChatName,
                                    messageText = textToSave,
                                    timestamp = System.currentTimeMillis(),
                                    direction = "Outgoing"
                                )
                            }
                            // Clear lastInputText so the text-clear transition doesn't insert it again,
                            // although TrackerRepository's Mutex deduplication would catch it anyway.
                            lastInputText = null 
                        } else {
                            android.util.Log.d("POCO_DEBUG_SKIP", "Skipped direct click insert: fallbackChatName is Unknown")
                        }
                    }
                }
            }

            var rootNode = rootInActiveWindow
            if (rootNode == null) {
                // Try to reconstruct the root node from the event source to bypass HyperOS null bug
                var current = event.source
                while (current?.parent != null) {
                    current = current.parent
                }
                if (current != null) {
                    rootNode = current
                    android.util.Log.d("POCO_DEBUG_EVENT", "Recovered root node from event.source parent chain!")
                } else {
                    android.util.Log.d("POCO_DEBUG_SKIP", "Skipped: rootInActiveWindow AND event.source are null. Cannot traverse.")
                    return
                }
            }

            // Track input text continuously to capture sent messages reliably on POCO/HyperOS
            // This detects when text transitions from something to empty/placeholder, indicating it was sent.
            val inputNodes = rootNode.findAccessibilityNodeInfosByViewId("$packageName:id/entry")
            if (!inputNodes.isNullOrEmpty()) {
                val text = inputNodes[0].text?.toString()
                val isPlaceholder = text.isNullOrBlank() || text == "Message" || text.equals("Type a message", ignoreCase = true)
                
                if (text != lastInputText) {
                    android.util.Log.d("POCO_DEBUG_INPUT", "Input changed. Text: '$text', isPlaceholder: $isPlaceholder, was: '$lastInputText'")
                }
                
                if (!lastInputText.isNullOrBlank() && isPlaceholder) {
                    pendingSentText = lastInputText
                    pendingSentTextTime = System.currentTimeMillis()
                    android.util.Log.d("POCO_DEBUG_INPUT", "Input box CLEARED! Likely sent. PendingSentText set to: '$pendingSentText'")
                    
                    val fallbackChatName = if (currentChatName == "Unknown") getLastChatName() else currentChatName
                    
                    // We DO NOT directly insert here anymore. 
                    // Draft text changes / box clearing should only act as a helper signal 
                    // for the screen extraction sweep, to avoid saving partial drafts.
                    
                    serviceScope.launch {
                        kotlinx.coroutines.delay(1000)
                        val delayedRoot = rootInActiveWindow
                        if (delayedRoot != null && fallbackChatName != "Unknown") {
                            android.util.Log.d("POCO_DEBUG_EVENT", "Executing forced manual extraction 1s after text clear...")
                            extractMessagesFromScreen(delayedRoot, packageName)
                        } else {
                            android.util.Log.d("POCO_DEBUG_SKIP", "Skipped delayed sweep: root is null or chat name is Unknown")
                        }
                    }
                }
                
                if (!isPlaceholder) {
                    lastInputText = text
                } else {
                    lastInputText = null
                }
            }

            trackWhatsAppCall(rootNode)

            // Extract the contact/group name from the toolbar
            var contactNameNode = findNodeById(rootNode, "$packageName:id/conversation_contact_name")
            var nameSource = "PrimaryNode"
            if (contactNameNode == null) {
                contactNameNode = findNodeById(rootNode, "$packageName:id/title")
                nameSource = "FallbackNode"
            }
            if (contactNameNode != null && contactNameNode.text != null) {
                currentChatName = contactNameNode.text.toString()
                saveLastChatName(currentChatName)
                android.util.Log.d("POCO_DEBUG_CONTEXT", "Contact name found: '$currentChatName'. Source: $nameSource")
            } else {
                val persistedName = getLastChatName()
                if (persistedName != "Unknown") {
                    currentChatName = persistedName
                    android.util.Log.d("POCO_DEBUG_CONTEXT", "Contact node missing (keyboard open?). Using persisted memory: '$currentChatName'")
                } else {
                    android.util.Log.d("POCO_DEBUG_CONTEXT", "Contact node missing AND no persisted memory. currentChatName is Unknown.")
                }
            }

            if (currentChatName != "Unknown") {
                extractMessagesFromScreen(rootNode, packageName)
                extractCallsFromChatScreen(rootNode)
            } else {
                android.util.Log.d("POCO_DEBUG_SKIP", "Skipped extraction: currentChatName is Unknown")
            }
        } catch (e: Exception) {
            android.util.Log.e("WhatsAppAccessibility", "Error in onAccessibilityEvent", e)
        }
    }

    private fun trackWhatsAppCall(rootNode: AccessibilityNodeInfo) {
        try {
            // Log all visible texts for debugging
            val visibleTexts = mutableListOf<String>()
            val viewIds = mutableListOf<String>()
            extractAllTextsAndIds(rootNode, visibleTexts, viewIds)
            
            val joinedTexts = visibleTexts.joinToString(" | ")
            val hasGenericVoiceCallText = visibleTexts.any { it.equals("Voice call", ignoreCase = true) }
            val hasGenericVideoCallText = visibleTexts.any { it.equals("Video call", ignoreCase = true) }
            
            val isVoiceCall = visibleTexts.any { it.equals("WhatsApp Voice Call", ignoreCase = true) } || hasGenericVoiceCallText
            val isVideoCall = visibleTexts.any { it.equals("WhatsApp Video Call", ignoreCase = true) } || hasGenericVideoCallText
            
            val isRinging = visibleTexts.any { it.contains("Ringing", ignoreCase = true) }
            val isCalling = visibleTexts.any { it.contains("Calling", ignoreCase = true) }
            
            val hasEndCallBtnId = viewIds.any { it.contains("end_call_btn") || it.contains("reject_btn") }
            val hasAnswerBtnId = viewIds.any { it.contains("answer_btn") || it.contains("accept_btn") }
            val hasEndCallText = visibleTexts.any { it.equals("End call", ignoreCase = true) }
            val hasEndCallBtn = hasEndCallBtnId || hasEndCallText
            
            // Heuristic to detect if we are in a chat screen vs a real call screen.
            // Chat screens have "Message" / "Type a message" entry box or conversation toolbar.
            val isChatScreen = visibleTexts.any { it.equals("Message", ignoreCase = true) } || 
                               viewIds.any { it.contains("entry") || it.contains("conversation_contact_name") }

            // Strictly never treat a chat screen as a live call screen (prevents scraping link preview
            // titles like "careerfast.in" from chat messages as call contacts).
            if (isChatScreen) {
                if (isCallActive && callEndFinalizeJob?.isActive != true) {
                    callEndFinalizeJob = serviceScope.launch {
                        kotlinx.coroutines.delay(2500L)
                        finalizeActiveWhatsAppCall()
                    }
                }
                return
            }
                               
            var currentDuration = ""
            var currentContact = "Unknown"
            var currentNumber = "Unknown"

            findCallDetailsRecursively(rootNode) { duration, contact, number ->
                if (duration != null) currentDuration = duration
                if (contact != null) currentContact = contact
                if (number != null) currentNumber = number
            }
            
            // We are on a call screen ONLY when NOT on a chat screen and strong call UI indicators exist.
            val onCallScreen = isVoiceCall || isVideoCall || currentDuration.isNotEmpty() ||
                               isRinging || isCalling || hasEndCallBtn
                               
            if (isVoiceCall || isVideoCall || isRinging || isCalling || hasEndCallBtn || currentDuration.isNotEmpty()) {
                android.util.Log.d("WhatsAppAccessibility", "--- CALL DETECTED CHECK ---")
                android.util.Log.d("WhatsAppAccessibility", "Visible Texts: $joinedTexts")
                android.util.Log.d("WhatsAppAccessibility", "Visible View IDs: ${viewIds.joinToString(", ")}")
                android.util.Log.d("WhatsAppAccessibility", "Flags -> isVoiceCall:$isVoiceCall, isVideoCall:$isVideoCall, isRinging:$isRinging, isCalling:$isCalling, hasEndCallBtn:$hasEndCallBtn, isChatScreen:$isChatScreen")
                android.util.Log.d("WhatsAppAccessibility", "Details -> Duration:$currentDuration, Contact:$currentContact")
                android.util.Log.d("WhatsAppAccessibility", "Result -> onCallScreen: $onCallScreen")
            }

            if (onCallScreen) {
                // Cancel any pending debounced call-end finalization because we are still on the call screen
                callEndFinalizeJob?.cancel()
                callEndFinalizeJob = null

                if (isCalling || isRinging || currentDuration.isNotEmpty()) {
                    sawCallProgress = true
                }

                if (!isCallActive) {
                    android.util.Log.d("WhatsAppAccessibility", "STATE TRANSITION: CALL STARTED")
                    isCallActive = true
                    callStartTime = System.currentTimeMillis()
                    callContactName = currentContact
                    callNumber = if (currentNumber != "Unknown") currentNumber else "+91 Unknown"
                    
                    if (isVoiceCall) callSessionType = "Voice Call"
                    if (isVideoCall) callSessionType = "Video Call"
                    
                    if (isCalling) callDirection = "Outgoing"
                    else if (hasAnswerBtnId) callDirection = "Incoming"
                    else if (isRinging) callDirection = "Outgoing" // WhatsApp shows "Ringing" on outgoing calls once callee rings
                    else callDirection = "Unknown"
                } else {
                    if (currentContact != "Unknown" && callContactName == "Unknown") callContactName = currentContact
                    if (currentNumber != "Unknown" && callNumber.contains("Unknown")) callNumber = currentNumber
                    if (isVoiceCall) callSessionType = "Voice Call"
                    if (isVideoCall) callSessionType = "Video Call"
                    
                    if (isCalling) {
                        callDirection = "Outgoing"
                    } else if (hasAnswerBtnId && callDirection != "Outgoing") {
                        callDirection = "Incoming"
                    }
                    
                    if (currentDuration.isNotEmpty()) callDuration = currentDuration
                }
            } else {
                if (isCallActive && callEndFinalizeJob?.isActive != true) {
                    // Debounce call-end by 2.5s so momentary overlays/layout flickers mid-call
                    // do not split one call into multiple partial-duration records (e.g. 9s, 11s, 12s).
                    callEndFinalizeJob = serviceScope.launch {
                        kotlinx.coroutines.delay(2500L)
                        finalizeActiveWhatsAppCall()
                    }
                }
            }
        } catch (e: Exception) {
            android.util.Log.e("WhatsAppAccessibility", "Error tracking call", e)
        }
    }

    private suspend fun finalizeActiveWhatsAppCall() {
        if (!isCallActive) return
        android.util.Log.d("WhatsAppAccessibility", "STATE TRANSITION: CALL ENDED (debounced)")
        val finalDuration = callDuration
        val finalDirection = if (callDirection == "Unknown") "Incoming" else callDirection

        val finalContact = if (callContactName == "Unknown" || callContactName == "Me") {
            if (currentChatName != "Unknown") currentChatName else "WhatsApp Caller"
        } else {
            callContactName
        }

        val finalSessionType = if (callSessionType == "Unknown") "Voice Call" else callSessionType
        val finalTimestamp = callStartTime
        val finalNumber = callNumber
        val hasConnectedDuration = finalDuration.isNotEmpty() && finalDuration != "00:00" && finalDuration != "0:00"

        isCallActive = false
        callContactName = "Unknown"
        callNumber = "Unknown"
        callDirection = "Unknown"
        callSessionType = "Unknown"
        callDuration = "00:00"
        callStartTime = 0L
        sawCallProgress = false
        callEndFinalizeJob = null

        // Only save connected/answered calls (duration > 0); do not log ringing-only 00:00 states
        if (hasConnectedDuration && !looksLikeUrlOrDomain(finalContact)) {
            android.util.Log.d("WhatsAppAccessibility", "Saving Live Call: $finalContact | $finalDirection | $finalSessionType | $finalDuration")
            repository.insertWhatsAppCall(
                contactName = finalContact,
                number = finalNumber,
                direction = finalDirection,
                sessionType = finalSessionType,
                duration = finalDuration,
                timestamp = finalTimestamp,
                source = com.example.calltracker.repository.WhatsAppCallSource.LIVE_SCREEN
            )
        } else {
            android.util.Log.d("WhatsAppAccessibility", "Skipped non-connected/invalid live call: contact='$finalContact', duration='$finalDuration'")
        }
    }
    
    private fun extractAllTextsAndIds(node: AccessibilityNodeInfo, texts: MutableList<String>, ids: MutableList<String>) {
        if (node.text != null && node.text.toString().isNotBlank()) {
            texts.add(node.text.toString())
        }
        if (node.viewIdResourceName != null) {
            ids.add(node.viewIdResourceName)
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i)
            if (child != null) {
                extractAllTextsAndIds(child, texts, ids)
            }
        }
    }

    private fun findCallDetailsRecursively(node: AccessibilityNodeInfo, callback: (String?, String?, String?) -> Unit) {
        val text = node.text?.toString() ?: ""
        
        // Match MM:SS or HH:MM:SS
        if (text.matches(Regex("^\\d{1,2}:\\d{2}(:\\d{2})?\$"))) {
            callback(text, null, null)
        }
        
        // Try to identify phone numbers vs contact names on the call screen only.
        // Explicitly ignore URLs/domains (e.g. "careerfast.in") so link previews are never captured as caller names.
        val resId = node.viewIdResourceName ?: ""
        if (resId.endsWith("id/name") || resId.endsWith("id/contact_name") || resId.endsWith("id/caller_name")) {
            if (text.isNotEmpty() && !looksLikeUrlOrDomain(text)) {
                if (!text.matches(Regex(".*\\d{5}.*"))) {
                    callback(null, text, null)
                } else {
                    callback(null, null, text)
                }
            }
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i)
            if (child != null) {
                findCallDetailsRecursively(child, callback)
            }
        }
    }

    private fun extractMessagesFromScreen(rootNode: AccessibilityNodeInfo, packageName: String) {
        try {
            val messageNodes = rootNode.findAccessibilityNodeInfosByViewId("$packageName:id/message_text")
            if (messageNodes.isNullOrEmpty()) {
                android.util.Log.d("POCO_DEBUG_EXTRACT", "No message_text nodes found on screen.")
                return
            }
            android.util.Log.d("POCO_DEBUG_EXTRACT", "Found ${messageNodes.size} candidate message bubbles on screen.")

            val isNewChat = !initializedChats.contains(currentChatName)
            android.util.Log.d("POCO_DEBUG_EXTRACT", "isNewChat flag for $currentChatName = $isNewChat")

            var baseTimestamp = System.currentTimeMillis()
            val occurrences = mutableMapOf<String, Int>()

            for ((index, node) in messageNodes.withIndex()) {
                val text = node.text?.toString()
                if (text.isNullOrBlank()) {
                    android.util.Log.d("POCO_DEBUG_SKIP", "Skipped bubble $index: text is empty/null")
                    continue
                }
                
                val msgTimestamp = baseTimestamp++
                
                var isOutgoing = false
                val rect = android.graphics.Rect()
                node.getBoundsInScreen(rect)
                val rootRect = android.graphics.Rect()
                rootNode.getBoundsInScreen(rootRect)
                
                val screenCenter = rootRect.width() / 2
                val bubbleCenter = rect.centerX()
                
                // WhatsApp chats always show user (outgoing) messages on the right, and friend (incoming) on the left
                if (rootRect.width() > 0 && bubbleCenter > screenCenter) {
                    isOutgoing = true
                }
                
                val boundsInfo = "L:${rect.left}, R:${rect.right}, C:${bubbleCenter}, W:${rootRect.width()}"
                
                val direction = if (isOutgoing) "Outgoing" else "Incoming"
                android.util.Log.d("POCO_DEBUG_EXTRACT", "Bubble $index => text: '${text.take(15)}...', dir: $direction, bounds: $boundsInfo")
                
                val baseHash = "$currentChatName|$text|$direction"
                val count = occurrences.getOrDefault(baseHash, 0) + 1
                occurrences[baseHash] = count
                
                val hash = "$baseHash|$count".hashCode()
                if (processedMessages.contains(hash)) {
                    android.util.Log.d("POCO_DEBUG_SKIP", "Skipped bubble $index: duplicate hash in processedMessages")
                    continue
                }
                
                var isPendingMatch = false
                if (isOutgoing && pendingSentText != null && text == pendingSentText) {
                    isPendingMatch = true
                    android.util.Log.d("POCO_DEBUG_EXTRACT", "Bubble $index matched pendingSentText!")
                }
                
                processedMessages.add(hash)
                val isLastNode = (index == messageNodes.size - 1)
                
                if (isNewChat && !isPendingMatch) {
                    if (isOutgoing && isLastNode) {
                        android.util.Log.d("POCO_DEBUG_EXTRACT", "Bypassing isNewChat skip for last outgoing message $index")
                    } else {
                        android.util.Log.d("POCO_DEBUG_SKIP", "Skipped bubble $index: isNewChat=true (old message)")
                        continue 
                    }
                }
                
                if (isPendingMatch) {
                    pendingSentText = null
                }
                
                android.util.Log.d("POCO_DEBUG_SAVE", "ACCESSIBILITY INSERT => Name: '$currentChatName', Text: '${text.take(15)}...', Dir: $direction")
                serviceScope.launch {
                    repository.insertWhatsAppChat(
                        contactName = currentChatName,
                        messageText = text,
                        timestamp = msgTimestamp,
                        direction = direction
                    )
                }
            }
            
            if (isNewChat) {
                initializedChats.add(currentChatName)
                android.util.Log.d("POCO_DEBUG_EXTRACT", "Added $currentChatName to initializedChats.")
            }
        } catch (e: Exception) {
            android.util.Log.e("POCO_DEBUG_EXTRACT", "Exception in extractMessagesFromScreen", e)
        }
    }

    private fun findNodeById(root: AccessibilityNodeInfo, id: String): AccessibilityNodeInfo? {
        try {
            val list = root.findAccessibilityNodeInfosByViewId(id)
            if (!list.isNullOrEmpty()) {
                return list[0]
            }
        } catch (e: Exception) {
            android.util.Log.e("WhatsAppAccessibility", "Error in findNodeById", e)
        }
        return null
    }
    private fun extractCallsFromChatScreen(rootNode: AccessibilityNodeInfo) {
        try {
            val voiceNodes = rootNode.findAccessibilityNodeInfosByText("Voice call") ?: emptyList()
            val videoNodes = rootNode.findAccessibilityNodeInfosByText("Video call") ?: emptyList()
            
            val allCallNodes = voiceNodes + videoNodes
            if (allCallNodes.isEmpty()) return

            val rootRect = android.graphics.Rect()
            rootNode.getBoundsInScreen(rootRect)
            val screenCenter = rootRect.width() / 2

            val isNewChat = !initializedCallChats.contains(currentChatName)

            var baseTimestamp = System.currentTimeMillis()
            val bubbleOccurrences = mutableMapOf<String, Int>()

            for (node in allCallNodes) {
                val text = node.text?.toString() ?: continue
                
                // We only want exact matches to avoid partial text overlap
                if (text != "Voice call" && text != "Video call") continue
                
                val sessionType = if (text == "Voice call") "Voice Call" else "Video Call"
                
                // Use bubble center positioning (matching chat message extraction) for accurate Incoming vs Outgoing
                val rect = android.graphics.Rect()
                node.getBoundsInScreen(rect)
                val isOutgoing = rootRect.width() > 0 && rect.centerX() > screenCenter
                val direction = if (isOutgoing) "Outgoing" else "Incoming"
                val contactName = currentChatName
                
                var durationStr: String? = null
                var bubbleTimeStr = ""
                var bubbleParent = node.parent
                // Go up a few levels to capture the sibling text nodes within the same chat bubble
                for (i in 0..3) {
                    if (bubbleParent == null) break
                    if (durationStr == null) {
                        val extracted = findDurationInBubble(bubbleParent)
                        if (extracted != null) {
                            durationStr = extracted
                        }
                    }
                    if (bubbleTimeStr.isEmpty()) {
                        bubbleTimeStr = findTimeInBubble(bubbleParent) ?: ""
                    }
                    if (durationStr != null && bubbleTimeStr.isNotEmpty()) break
                    bubbleParent = bubbleParent.parent
                }
                
                // Only record actual connected calls (duration > 0); skip ringing/no-answer/missed 00:00 bubbles
                val finalDuration = parseDuration(durationStr ?: "00:00")
                if (finalDuration == "00:00") continue

                // Skip old historical call bubbles when scrolling chat history (only accept bubbles from the last 2 minutes)
                if (bubbleTimeStr.isNotEmpty() && !isBubbleTimeRecent(bubbleTimeStr)) {
                    continue
                }
                
                val baseKey = "$contactName|$direction|$sessionType|$finalDuration|$bubbleTimeStr"
                val occ = bubbleOccurrences.getOrDefault(baseKey, 0) + 1
                bubbleOccurrences[baseKey] = occ
                val hash = "$baseKey|$occ".hashCode()
                if (processedCalls.contains(hash)) {
                    continue
                }
                processedCalls.add(hash)

                if (isNewChat) {
                    continue // Skip saving old call bubbles already in chat history on first open
                }

                val msgTimestamp = baseTimestamp++
                
                android.util.Log.d("WhatsAppAccessibility", "Chat Bubble Call Detected: $direction | $sessionType | $finalDuration | time=$bubbleTimeStr | Outgoing=$isOutgoing")
                
                serviceScope.launch {
                    android.util.Log.d("WhatsAppAccessibility", "Saving Call from Bubble: $contactName | $direction | $sessionType | $finalDuration")
                    repository.insertWhatsAppCall(
                        contactName = contactName,
                        number = "+91 Unknown",
                        direction = direction,
                        sessionType = sessionType,
                        duration = finalDuration,
                        timestamp = msgTimestamp,
                        source = com.example.calltracker.repository.WhatsAppCallSource.CHAT_BUBBLE
                    )
                }
            }

            if (isNewChat) {
                initializedCallChats.add(currentChatName)
            }
        } catch (e: Exception) {
            android.util.Log.e("WhatsAppAccessibility", "Error extracting calls from bubbles", e)
        }
    }

    private fun findDurationInBubble(node: AccessibilityNodeInfo): String? {
        val text = node.text?.toString() ?: ""
        if (text.contains("sec", ignoreCase = true) || text.contains("min", ignoreCase = true)) {
            return text
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i)
            if (child != null) {
                val res = findDurationInBubble(child)
                if (res != null) return res
            }
        }
        return null
    }

    private fun looksLikeUrlOrDomain(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true) ||
            trimmed.startsWith("www.", ignoreCase = true)
        ) {
            return true
        }
        // Single-token domain names like "careerfast.in", "threads.com", "x.com"
        return !trimmed.contains(" ") && trimmed.matches(Regex("^[A-Za-z0-9-]+\\.[A-Za-z]{2,}(/.*)?$"))
    }

    private fun isBubbleTimeRecent(bubbleTimeStr: String, maxAgeMinutes: Int = 2): Boolean {
        return try {
            val normalized = bubbleTimeStr.trim().uppercase(java.util.Locale.US)
            val pattern = if (normalized.contains("AM") || normalized.contains("PM")) "h:mm a" else "H:mm"
            val sdf = java.text.SimpleDateFormat(pattern, java.util.Locale.US)
            val parsedDate = sdf.parse(normalized) ?: return true

            val parsedCal = java.util.Calendar.getInstance().apply { time = parsedDate }
            val nowCal = java.util.Calendar.getInstance()
            val nowMinutes = nowCal.get(java.util.Calendar.HOUR_OF_DAY) * 60 + nowCal.get(java.util.Calendar.MINUTE)
            val bubbleMinutes = parsedCal.get(java.util.Calendar.HOUR_OF_DAY) * 60 + parsedCal.get(java.util.Calendar.MINUTE)

            var diff = kotlin.math.abs(nowMinutes - bubbleMinutes)
            if (diff > 12 * 60) diff = 24 * 60 - diff // handle midnight wrap
            diff <= maxAgeMinutes
        } catch (_: Exception) {
            true
        }
    }

    private fun findTimeInBubble(node: AccessibilityNodeInfo): String? {
        val text = node.text?.toString()?.trim() ?: ""
        if (text.matches(Regex("^\\d{1,2}:\\d{2}(\\s*[AaPp][Mm])?$"))) {
            return text
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i)
            if (child != null) {
                val res = findTimeInBubble(child)
                if (res != null) return res
            }
        }
        return null
    }

    private fun parseDuration(raw: String): String {
        try {
            var totalSeconds = 0
            val minMatch = Regex("(\\d+)\\s*min").find(raw)
            if (minMatch != null) totalSeconds += minMatch.groupValues[1].toInt() * 60
            
            val secMatch = Regex("(\\d+)\\s*sec").find(raw)
            if (secMatch != null) totalSeconds += secMatch.groupValues[1].toInt()
            
            val mins = totalSeconds / 60
            val secs = totalSeconds % 60
            return String.format("%02d:%02d", mins, secs)
        } catch (e: Exception) {
            return "00:00"
        }
    }

    override fun onInterrupt() {
        android.util.Log.d("POCO_DEBUG_LIFECYCLE", "Service interrupted!")
    }
    
    override fun onDestroy() {
        super.onDestroy()
        isConnected = false
        android.util.Log.d("WhatsAppAccessibility", "onDestroy called")
        serviceJob.cancel()
    }
}
