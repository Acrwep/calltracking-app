package com.example.calltracker

import com.example.calltracker.data.local.entity.WhatsAppCallEntity
import com.example.calltracker.repository.WhatsAppCallDeduplicator
import com.example.calltracker.repository.WhatsAppCallSource
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WhatsAppCallDeduplicatorTest {

    @Test
    fun liveCallThenChatBubbleWith1SecRoundingDiff_isDeduplicated() {
        val callStart = 1_700_000_000_000L
        val existingLive = listOf(
            WhatsAppCallEntity(
                id = 1,
                contactName = "Deepa smo",
                number = "+91 Unknown",
                direction = "Outgoing",
                sessionType = "Voice Call",
                duration = "00:11",
                timestamp = callStart,
                isSynced = false
            )
        )

        val isDup = WhatsAppCallDeduplicator.isDuplicate(
            candidateContact = "Deepa smo",
            candidateDirection = "Outgoing",
            candidateSessionType = "Voice Call",
            candidateDuration = "00:12",
            candidateTimestamp = callStart + 13_000L, // 2s after 11s call ended
            source = WhatsAppCallSource.CHAT_BUBBLE,
            recentExistingCalls = existingLive
        )

        assertTrue("Chat bubble echoing the just-ended live call must be blocked as duplicate", isDup)
    }

    @Test
    fun chatBubbleFirstThenDebouncedLiveCall_isDeduplicated() {
        // Real runtime order with 2.5s call-end debounce:
        // 20s call starts at t=0s, ends at t=20s -> chat bubble inserts at t=20.2s (duration 00:20),
        // then debounced LIVE_SCREEN finalizes at t=22.5s (timestamp=0s, duration 00:19).
        val callStart = 1_700_000_000_000L
        val existingBubble = listOf(
            WhatsAppCallEntity(
                id = 10,
                contactName = "Deepa smo",
                number = "+91 Unknown",
                direction = "Outgoing",
                sessionType = "Voice Call",
                duration = "00:20",
                timestamp = callStart + 20_200L,
                isSynced = false
            )
        )

        val isDup = WhatsAppCallDeduplicator.isDuplicate(
            candidateContact = "Deepa smo",
            candidateDirection = "Outgoing",
            candidateSessionType = "Voice Call",
            candidateDuration = "00:19",
            candidateTimestamp = callStart,
            source = WhatsAppCallSource.LIVE_SCREEN,
            recentExistingCalls = existingBubble
        )

        assertTrue("Debounced LIVE_SCREEN arriving after CHAT_BUBBLE must be deduplicated", isDup)
    }

    @Test
    fun repeatedFlickeringLiveEventsForSingleCall_areDeduplicated() {
        // Simulates repeated live events (9s, 10s, 11s, 12s) overlapping the same physical call
        val callStart = 1_700_000_000_000L
        val existing = listOf(
            WhatsAppCallEntity(
                id = 1,
                contactName = "Deepa smo",
                number = "+91 Unknown",
                direction = "Incoming",
                sessionType = "Voice Call",
                duration = "00:10",
                timestamp = callStart,
                isSynced = false
            )
        )

        val dupAt9s = WhatsAppCallDeduplicator.isDuplicate(
            candidateContact = "Deepa smo",
            candidateDirection = "Incoming",
            candidateSessionType = "Voice Call",
            candidateDuration = "00:09",
            candidateTimestamp = callStart + 1_000L,
            source = WhatsAppCallSource.LIVE_SCREEN,
            recentExistingCalls = existing
        )
        val dupAt12s = WhatsAppCallDeduplicator.isDuplicate(
            candidateContact = "Deepa smo",
            candidateDirection = "Incoming",
            candidateSessionType = "Voice Call",
            candidateDuration = "00:12",
            candidateTimestamp = callStart + 2_000L,
            source = WhatsAppCallSource.LIVE_SCREEN,
            recentExistingCalls = existing
        )

        assertTrue(dupAt9s)
        assertTrue(dupAt12s)
    }

    @Test
    fun twoGenuineCallsToSameContactWithinSameMinute_bothArePreserved() {
        // Genuine Call 1: 10:21:05 -> 10:21:15 (10s)
        // Genuine Call 2: 10:21:25 -> 10:21:35 (10s) — same contact, same minute, same duration!
        val call1Start = 1_700_000_005_000L
        val call2Start = 1_700_000_025_000L

        val existing = listOf(
            WhatsAppCallEntity(
                id = 1,
                contactName = "Deepa smo",
                number = "+91 Unknown",
                direction = "Outgoing",
                sessionType = "Voice Call",
                duration = "00:10",
                timestamp = call1Start,
                isSynced = true
            )
        )

        val isDup = WhatsAppCallDeduplicator.isDuplicate(
            candidateContact = "Deepa smo",
            candidateDirection = "Outgoing",
            candidateSessionType = "Voice Call",
            candidateDuration = "00:10",
            candidateTimestamp = call2Start,
            source = WhatsAppCallSource.LIVE_SCREEN,
            recentExistingCalls = existing
        )

        assertFalse("Second genuine call in the same minute must NOT be merged", isDup)
    }

    @Test
    fun missedOrNoAnswerCall_preservedAndBubbleEchoDeduplicated() {
        val callStart = 1_700_000_100_000L

        // First unanswered call -> allowed
        assertFalse(
            WhatsAppCallDeduplicator.isDuplicate(
                candidateContact = "Deepa smo",
                candidateDirection = "Outgoing",
                candidateSessionType = "Voice Call",
                candidateDuration = "00:00",
                candidateTimestamp = callStart,
                source = WhatsAppCallSource.LIVE_SCREEN,
                recentExistingCalls = emptyList()
            )
        )

        // Chat bubble "No answer" 3s later -> deduplicated
        val existing = listOf(
            WhatsAppCallEntity(
                id = 2,
                contactName = "Deepa smo",
                number = "+91 Unknown",
                direction = "Outgoing",
                sessionType = "Voice Call",
                duration = "00:00",
                timestamp = callStart,
                isSynced = false
            )
        )
        assertTrue(
            WhatsAppCallDeduplicator.isDuplicate(
                candidateContact = "Deepa smo",
                candidateDirection = "Outgoing",
                candidateSessionType = "Voice Call",
                candidateDuration = "00:00",
                candidateTimestamp = callStart + 3_000L,
                source = WhatsAppCallSource.CHAT_BUBBLE,
                recentExistingCalls = existing
            )
        )
    }

    @Test
    fun longFiveMinuteCallFollowedByChatBubble_isDeduplicated() {
        val callStart = 1_700_000_000_000L
        val existing = listOf(
            WhatsAppCallEntity(
                id = 3,
                contactName = "Deepa smo",
                number = "+91 Unknown",
                direction = "Incoming",
                sessionType = "Voice Call",
                duration = "05:00",
                timestamp = callStart,
                isSynced = true
            )
        )

        // Chat bubble appears at 10:05:03 (3 seconds after the 5-minute call ended)
        assertTrue(
            WhatsAppCallDeduplicator.isDuplicate(
                candidateContact = "Deepa smo",
                candidateDirection = "Incoming",
                candidateSessionType = "Voice Call",
                candidateDuration = "05:01",
                candidateTimestamp = callStart + 303_000L,
                source = WhatsAppCallSource.CHAT_BUBBLE,
                recentExistingCalls = existing
            )
        )
    }

    @Test
    fun twoGenuineCallsWithin25Seconds_bothPreserved() {
        // Call 1: t=0..2s (2s Outgoing), Call 2: t=8..10s (2s Outgoing) -> only 8s apart (< 25s)
        val call1Start = 1_700_000_000_000L
        val call2Start = call1Start + 8_000L
        val existing = listOf(
            WhatsAppCallEntity(
                id = 4,
                contactName = "Deepa smo",
                number = "+91 Unknown",
                direction = "Outgoing",
                sessionType = "Voice Call",
                duration = "00:02",
                timestamp = call1Start,
                isSynced = true
            )
        )

        assertFalse(
            "Two genuine short calls 8s apart must both be preserved",
            WhatsAppCallDeduplicator.isDuplicate(
                candidateContact = "Deepa smo",
                candidateDirection = "Outgoing",
                candidateSessionType = "Voice Call",
                candidateDuration = "00:02",
                candidateTimestamp = call2Start,
                source = WhatsAppCallSource.LIVE_SCREEN,
                recentExistingCalls = existing
            )
        )
    }

    @Test
    fun incomingAndOutgoingCallsCloseTogether_neverMerged() {
        val call1Start = 1_700_000_000_000L
        val existing = listOf(
            WhatsAppCallEntity(
                id = 5,
                contactName = "Deepa smo",
                number = "+91 Unknown",
                direction = "Outgoing",
                sessionType = "Voice Call",
                duration = "00:00",
                timestamp = call1Start,
                isSynced = false
            )
        )

        // Contact immediately calls back (Incoming) 4s later
        assertFalse(
            "Incoming callback must never be merged with Outgoing call",
            WhatsAppCallDeduplicator.isDuplicate(
                candidateContact = "Deepa smo",
                candidateDirection = "Incoming",
                candidateSessionType = "Voice Call",
                candidateDuration = "00:00",
                candidateTimestamp = call1Start + 4_000L,
                source = WhatsAppCallSource.LIVE_SCREEN,
                recentExistingCalls = existing
            )
        )
        assertFalse(
            "Incoming chat bubble must never be merged with Outgoing call",
            WhatsAppCallDeduplicator.isDuplicate(
                candidateContact = "Deepa smo",
                candidateDirection = "Incoming",
                candidateSessionType = "Voice Call",
                candidateDuration = "00:00",
                candidateTimestamp = call1Start + 4_000L,
                source = WhatsAppCallSource.CHAT_BUBBLE,
                recentExistingCalls = existing
            )
        )
    }

    @Test
    fun differentContactsWithinSameTimeWindow_remainSeparate() {
        val callStart = 1_700_000_000_000L
        val existing = listOf(
            WhatsAppCallEntity(
                id = 6,
                contactName = "Deepa smo",
                number = "+91 Unknown",
                direction = "Incoming",
                sessionType = "Voice Call",
                duration = "00:10",
                timestamp = callStart,
                isSynced = false
            )
        )

        assertFalse(
            "Different contact calling in the same window must never be merged",
            WhatsAppCallDeduplicator.isDuplicate(
                candidateContact = "Ravi Kumar",
                candidateDirection = "Incoming",
                candidateSessionType = "Voice Call",
                candidateDuration = "00:10",
                candidateTimestamp = callStart + 2_000L,
                source = WhatsAppCallSource.LIVE_SCREEN,
                recentExistingCalls = existing
            )
        )
    }

    @Test
    fun connectedLiveCallWithWrongDirectionAndChatBubbleEcho_areDeduplicated() {
        // Reproduces 10:48 am screenshot: LIVE_SCREEN saved Incoming 00:15, CHAT_BUBBLE saw Outgoing 00:16 1s later
        val callStart = 1_700_000_000_000L
        val existingLive = listOf(
            WhatsAppCallEntity(
                id = 7,
                contactName = "Deepa smo",
                number = "+91 Unknown",
                direction = "Incoming",
                sessionType = "Voice Call",
                duration = "00:15",
                timestamp = callStart,
                isSynced = false
            )
        )

        assertTrue(
            "Connected call bubble echoing just-ended live call must be deduplicated even if live direction differed",
            WhatsAppCallDeduplicator.isDuplicate(
                candidateContact = "Deepa smo",
                candidateDirection = "Outgoing",
                candidateSessionType = "Voice Call",
                candidateDuration = "00:16",
                candidateTimestamp = callStart + 16_000L,
                source = WhatsAppCallSource.CHAT_BUBBLE,
                recentExistingCalls = existingLive
            )
        )
    }
}
