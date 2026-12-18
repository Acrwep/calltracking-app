package com.example.calltracker.repository

import com.example.calltracker.data.local.entity.WhatsAppCallEntity
import kotlin.math.abs

enum class WhatsAppCallSource {
    LIVE_SCREEN,
    CHAT_BUBBLE
}

/**
 * Deterministic, unit-testable deduplicator for WhatsApp call logs.
 *
 * Solves two root causes of WhatsApp call duplicates without merging genuine calls:
 * 1. Repeated/flickering Accessibility events during a single live call (e.g. 9s, 10s, 11s, 12s).
 * 2. Both live call screen tracking (`LIVE_SCREEN`) and the post-call chat bubble (`CHAT_BUBBLE`)
 *    reporting the exact same physical call with a 1–3s timer rounding difference.
 *
 * Genuine calls to the same contact within the same minute are preserved because their
 * physical call time intervals do not overlap.
 */
object WhatsAppCallDeduplicator {

    private const val LIVE_START_OVERLAP_TOLERANCE_MS = 5_000L
    private const val BUBBLE_BEFORE_LIVE_PRE_END_MS = 3_000L
    private const val BUBBLE_BEFORE_LIVE_POST_END_MS = 8_000L
    private const val BUBBLE_MATCH_END_WINDOW_MS = 15_000L
    private const val BUBBLE_REPEAT_WINDOW_MS = 10_000L
    private const val DURATION_ROUNDING_TOLERANCE_SEC = 3

    fun isDuplicate(
        candidateContact: String,
        candidateDirection: String,
        candidateSessionType: String,
        candidateDuration: String,
        candidateTimestamp: Long,
        source: WhatsAppCallSource,
        recentExistingCalls: List<WhatsAppCallEntity>
    ): Boolean {
        val normContact = candidateContact.trim().lowercase()
        val normSession = candidateSessionType.trim().lowercase()
        val normDirection = candidateDirection.trim().lowercase()
        val candDurationSec = OfflineSyncCoordinator.parseDurationToSeconds(candidateDuration)
        val candEndMs = candidateTimestamp + candDurationSec * 1000L

        for (existing in recentExistingCalls) {
            if (existing.contactName.trim().lowercase() != normContact) continue
            if (existing.sessionType.trim().lowercase() != normSession) continue

            val existDurationSec = OfflineSyncCoordinator.parseDurationToSeconds(existing.duration)
            val existStartMs = existing.timestamp
            val existEndMs = existStartMs + existDurationSec * 1000L
            val existDirection = existing.direction.trim().lowercase()
            val directionsCompatible = normDirection == existDirection ||
                normDirection == "unknown" ||
                existDirection == "unknown"
            val durationClose = abs(candDurationSec - existDurationSec) <= DURATION_ROUNDING_TOLERANCE_SEC
            val bothConnected = candDurationSec > 0 && existDurationSec > 0

            when (source) {
                WhatsAppCallSource.LIVE_SCREEN -> {
                    // 1. Same call start within 5s AND similar duration AND compatible direction
                    val sameStartWindow = abs(candidateTimestamp - existStartMs) <= LIVE_START_OVERLAP_TOLERANCE_MS
                    if (directionsCompatible && sameStartWindow && durationClose) {
                        return true
                    }

                    // 2. Overlapping physical call intervals (only possible for the same ongoing call)
                    if (bothConnected && directionsCompatible) {
                        val intervalsOverlap = candidateTimestamp < existEndMs && existStartMs < candEndMs
                        if (intervalsOverlap) {
                            return true
                        }
                    }

                    // 3. Chat bubble was saved at call-end just before debounced LIVE_SCREEN finalized:
                    //    the bubble's timestamp (existStartMs) sits right around this live call's end time.
                    //    For connected calls (>0s), two different calls of the same duration cannot end at
                    //    the same instant even if LIVE_SCREEN mis-guessed direction.
                    if (durationClose &&
                        (bothConnected || directionsCompatible) &&
                        existStartMs >= (candEndMs - BUBBLE_BEFORE_LIVE_PRE_END_MS) &&
                        existStartMs <= (candEndMs + BUBBLE_BEFORE_LIVE_POST_END_MS)
                    ) {
                        return true
                    }
                }

                WhatsAppCallSource.CHAT_BUBBLE -> {
                    // A chat bubble appears right after a live call ends (candidateTimestamp ≈ existEndMs),
                    // or on repeated screen sweeps right after insertion (candidateTimestamp ≈ existStartMs).
                    val matchesRecentCallEnd = abs(candidateTimestamp - existEndMs) <= BUBBLE_MATCH_END_WINDOW_MS
                    val matchesRecentBubble = abs(candidateTimestamp - existStartMs) <= BUBBLE_REPEAT_WINDOW_MS

                    if (durationClose &&
                        ((matchesRecentCallEnd && (bothConnected || directionsCompatible)) ||
                            (matchesRecentBubble && directionsCompatible))
                    ) {
                        return true
                    }
                }
            }
        }
        return false
    }
}
