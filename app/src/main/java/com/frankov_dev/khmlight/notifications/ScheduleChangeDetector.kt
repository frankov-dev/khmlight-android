package com.frankov_dev.khmlight.notifications

import com.frankov_dev.khmlight.data.OutageInterval
import com.frankov_dev.khmlight.data.OutagesFeed
import com.frankov_dev.khmlight.data.SavedLocation
import com.frankov_dev.khmlight.util.TimeUtils
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

data class ScheduledEvent(
    val triggerEpochMs: Long,
    val eventTimeLabel: String,
    val intervalEndLabel: String,
    val leadMinutes: Int,
    val queueId: String = "",
    val eventEpochMs: Long = triggerEpochMs + leadMinutes * 60_000L
)

data class UpcomingAlarms(
    val nextOutageWarning: ScheduledEvent?,
    val nextPowerOnWarning: ScheduledEvent?,
    val nextWidgetTransitionEpochMs: Long?
)

data class MultiUpcomingAlarms(
    val nextOutageTriggerMs: Long?,
    val nextOutageEvents: List<ScheduledEvent>,
    val nextPowerOnTriggerMs: Long?,
    val nextPowerOnEvents: List<ScheduledEvent>,
    val nextWidgetTransitionEpochMs: Long?
)

sealed class ScheduleChangeEvent {
    data class TodayChanged(
        val date: String,
        val queueId: String,
        val intervals: List<OutageInterval>,
        val totalHoursOff: Double,
        val isFirstPublication: Boolean = false
    ) : ScheduleChangeEvent()

    data class TomorrowPublished(
        val date: String,
        val queueId: String,
        val intervals: List<OutageInterval>,
        val totalHoursOff: Double
    ) : ScheduleChangeEvent()
}

object ScheduleChangeDetector {

    fun buildSignature(date: String, queueId: String, intervals: List<OutageInterval>): String {
        val normalized = intervals
            .sortedBy { it.startMinutes }
            .joinToString(",") { "${it.start}-${it.end}" }
        return "$date|$queueId|$normalized"
    }

    /**
     * Resolves actual remaining minutes until [eventEpochMs] when an alarm fires (accounting for
     * Doze/idle delays). Returns null if the event is imminent (< 30s) or already passed.
     */
    fun computeEffectiveLeadMinutes(
        eventEpochMs: Long,
        nowEpochMs: Long,
        fallbackLeadMinutes: Int
    ): Int? {
        if (eventEpochMs <= 0L) return fallbackLeadMinutes.coerceAtLeast(1)
        val remainingMs = eventEpochMs - nowEpochMs
        if (remainingMs <= 30_000L) return null
        return ((remainingMs + 30_000L) / 60_000L).toInt().coerceAtLeast(1)
    }

    /**
     * Quiet hours: 23:00 .. 06:59 (local Kyiv hour).
     */
    fun isInQuietHours(hourOfDay: Int): Boolean = hourOfDay >= 23 || hourOfDay < 7

    /**
     * Detect real changes ONLY for the given queue on today (including first publication if absent
     * from previous cache, or deferred quiet-hours notification), or appearance/update of tomorrow's schedule.
     */
    fun detectChanges(
        oldFeed: OutagesFeed?,
        newFeed: OutagesFeed,
        queueId: String,
        lastNotifiedTodaySig: String?,
        lastNotifiedTomorrowSig: String?,
        today: LocalDate = TimeUtils.nowKyiv().toLocalDate(),
        pendingTodaySig: String? = null,
        pendingTomorrowSig: String? = null
    ): List<ScheduleChangeEvent> {
        val events = mutableListOf<ScheduleChangeEvent>()
        val todayStr = today.toString()
        val tomorrowStr = today.plusDays(1).toString()
        val todayPrefix = "$todayStr|$queueId|"
        val tomorrowPrefix = "$tomorrowStr|$queueId|"

        // 1. Check today's intervals (change, first morning publication, or deferred overnight notification)
        val newTodayQ = newFeed.schedules[todayStr]?.queues?.get(queueId)
        val oldTodayQ = oldFeed?.schedules?.get(todayStr)?.queues?.get(queueId)
        if (newTodayQ != null) {
            val newSig = buildSignature(todayStr, queueId, newTodayQ.intervals)
            val alreadyNotifiedToday = newSig == lastNotifiedTodaySig
            val alreadyNotifiedAsTomorrow = newSig == lastNotifiedTomorrowSig
            val hasDeferredToday = pendingTodaySig?.startsWith(todayPrefix) == true && !alreadyNotifiedAsTomorrow
            val hasDeferredRolledOverTomorrow =
                pendingTomorrowSig?.startsWith(todayPrefix) == true && !alreadyNotifiedAsTomorrow

            val changedFromOld = oldTodayQ != null &&
                newSig != buildSignature(todayStr, queueId, oldTodayQ.intervals)
            val firstMorningPublication = oldFeed != null && oldTodayQ == null && !alreadyNotifiedAsTomorrow

            if (!alreadyNotifiedToday && (changedFromOld || firstMorningPublication || hasDeferredToday || hasDeferredRolledOverTomorrow)) {
                events.add(
                    ScheduleChangeEvent.TodayChanged(
                        date = todayStr,
                        queueId = queueId,
                        intervals = newTodayQ.intervals,
                        totalHoursOff = newTodayQ.totalHoursOff,
                        isFirstPublication = firstMorningPublication || (hasDeferredRolledOverTomorrow && !changedFromOld && !hasDeferredToday)
                    )
                )
            }
        }

        // 2. Check tomorrow's schedule first appearance (or update after appearing, or deferred quiet-hours)
        val newTomorrowQ = newFeed.schedules[tomorrowStr]?.queues?.get(queueId)
        if (newTomorrowQ != null) {
            val newSig = buildSignature(tomorrowStr, queueId, newTomorrowQ.intervals)
            val oldTomorrowQ = oldFeed?.schedules?.get(tomorrowStr)?.queues?.get(queueId)
            val oldSig = oldTomorrowQ?.let { buildSignature(tomorrowStr, queueId, it.intervals) }
            val hasDeferredTomorrow = pendingTomorrowSig?.startsWith(tomorrowPrefix) == true
            if (newSig != lastNotifiedTomorrowSig && (newSig != oldSig || hasDeferredTomorrow)) {
                events.add(
                    ScheduleChangeEvent.TomorrowPublished(
                        date = tomorrowStr,
                        queueId = queueId,
                        intervals = newTomorrowQ.intervals,
                        totalHoursOff = newTomorrowQ.totalHoursOff
                    )
                )
            }
        }

        return events
    }

    /**
     * Compute the next upcoming outage warning, power-on warning, and exact widget transition
     * across today and tomorrow for a single queue.
     */
    fun computeNextAlarms(
        feed: OutagesFeed?,
        queueId: String?,
        leadMinutes: Int,
        now: ZonedDateTime = TimeUtils.nowKyiv()
    ): UpcomingAlarms {
        if (feed == null || queueId.isNullOrBlank()) {
            return UpcomingAlarms(null, null, null)
        }
        val singleLoc = listOf(SavedLocation(id = "single", name = queueId, queueId = queueId, notifyEnabled = true))
        val multi = computeNextAlarmsForLocations(feed, singleLoc, leadMinutes, now)
        return UpcomingAlarms(
            nextOutageWarning = multi.nextOutageEvents.firstOrNull(),
            nextPowerOnWarning = multi.nextPowerOnEvents.firstOrNull(),
            nextWidgetTransitionEpochMs = multi.nextWidgetTransitionEpochMs
        )
    }

    /**
     * Compute the earliest upcoming outage warning(s), power-on warning(s), and exact widget transition
     * across all saved locations. Warnings are filtered to locations with `notifyEnabled == true`;
     * simultaneous events for different queues are grouped together so none are skipped.
     */
    fun computeNextAlarmsForLocations(
        feed: OutagesFeed?,
        locations: List<SavedLocation>,
        leadMinutes: Int,
        now: ZonedDateTime = TimeUtils.nowKyiv(),
        extraWidgetQueues: Set<String> = emptySet()
    ): MultiUpcomingAlarms {
        if (feed == null || (locations.isEmpty() && extraWidgetQueues.isEmpty())) {
            return MultiUpcomingAlarms(null, emptyList(), null, emptyList(), null)
        }

        val zone = now.zone
        val nowMs = now.toInstant().toEpochMilli()
        val today = now.toLocalDate()
        val candidateDates = listOf(today, today.plusDays(1))

        val notifyQueueIds = locations.filter { it.notifyEnabled }.map { it.queueId }.distinct()
        val allQueueIds = (locations.map { it.queueId } + extraWidgetQueues).distinct()

        var bestOutageMs: Long? = null
        val bestOutageEvents = mutableListOf<ScheduledEvent>()

        var bestPowerOnMs: Long? = null
        val bestPowerOnEvents = mutableListOf<ScheduledEvent>()

        var bestTransitionMs: Long? = null

        data class EpochSegment(
            val startMs: Long,
            val endMs: Long,
            val startLabel: String,
            val endLabel: String
        )

        for (queueId in allQueueIds) {
            val shouldNotify = queueId in notifyQueueIds
            val rawSegments = mutableListOf<EpochSegment>()

            for (date in candidateDates) {
                val daySchedule = feed.schedules[date.toString()] ?: continue
                val mergedDayIntervals = TimeUtils.mergeContiguousIntervals(
                    daySchedule.queues[queueId]?.intervals.orEmpty()
                )
                for (interval in mergedDayIntervals) {
                    val startMs = minuteToEpochMs(date, interval.startMinutes, zone)
                    val endMs = minuteToEpochMs(date, interval.endMinutes, zone)
                    if (endMs > startMs) {
                        rawSegments.add(
                            EpochSegment(
                                startMs = startMs,
                                endMs = endMs,
                                startLabel = interval.start,
                                endLabel = interval.end
                            )
                        )
                    }
                }
            }

            // Stitch contiguous segments across midnight (24:00 today -> 00:00 tomorrow)
            val stitchedSegments = mutableListOf<EpochSegment>()
            for (seg in rawSegments) {
                val prev = stitchedSegments.lastOrNull()
                if (prev != null && seg.startMs <= prev.endMs) {
                    if (seg.endMs > prev.endMs) {
                        stitchedSegments[stitchedSegments.lastIndex] = prev.copy(
                            endMs = seg.endMs,
                            endLabel = seg.endLabel
                        )
                    }
                } else {
                    stitchedSegments.add(seg)
                }
            }

            for (seg in stitchedSegments) {
                if (seg.startMs > nowMs) {
                    val t = seg.startMs + 5_000L
                    if (bestTransitionMs == null || t < bestTransitionMs) bestTransitionMs = t
                }
                if (seg.endMs > nowMs) {
                    val t = seg.endMs + 5_000L
                    if (bestTransitionMs == null || t < bestTransitionMs) bestTransitionMs = t
                }

                if (!shouldNotify) continue

                val outageTriggerMs = seg.startMs - leadMinutes * 60_000L
                if (outageTriggerMs > nowMs) {
                    val ev = ScheduledEvent(
                        triggerEpochMs = outageTriggerMs,
                        eventTimeLabel = seg.startLabel,
                        intervalEndLabel = seg.endLabel,
                        leadMinutes = leadMinutes,
                        queueId = queueId,
                        eventEpochMs = seg.startMs
                    )
                    if (bestOutageMs == null || outageTriggerMs < bestOutageMs) {
                        bestOutageMs = outageTriggerMs
                        bestOutageEvents.clear()
                        bestOutageEvents.add(ev)
                    } else if (outageTriggerMs == bestOutageMs && bestOutageEvents.none { it.queueId == queueId }) {
                        bestOutageEvents.add(ev)
                    }
                }

                val powerOnTriggerMs = seg.endMs - leadMinutes * 60_000L
                if (powerOnTriggerMs > nowMs) {
                    val ev = ScheduledEvent(
                        triggerEpochMs = powerOnTriggerMs,
                        eventTimeLabel = seg.endLabel,
                        intervalEndLabel = seg.endLabel,
                        leadMinutes = leadMinutes,
                        queueId = queueId,
                        eventEpochMs = seg.endMs
                    )
                    if (bestPowerOnMs == null || powerOnTriggerMs < bestPowerOnMs) {
                        bestPowerOnMs = powerOnTriggerMs
                        bestPowerOnEvents.clear()
                        bestPowerOnEvents.add(ev)
                    } else if (powerOnTriggerMs == bestPowerOnMs && bestPowerOnEvents.none { it.queueId == queueId }) {
                        bestPowerOnEvents.add(ev)
                    }
                }
            }
        }

        return MultiUpcomingAlarms(
            nextOutageTriggerMs = bestOutageMs,
            nextOutageEvents = bestOutageEvents,
            nextPowerOnTriggerMs = bestPowerOnMs,
            nextPowerOnEvents = bestPowerOnEvents,
            nextWidgetTransitionEpochMs = bestTransitionMs
        )
    }

    private fun minuteToEpochMs(date: LocalDate, minuteOfDay: Int, zone: ZoneId): Long {
        val zdt = if (minuteOfDay >= 1440) {
            date.plusDays(1).atStartOfDay(zone)
        } else {
            val time = LocalTime.of(minuteOfDay / 60, minuteOfDay % 60)
            ZonedDateTime.of(date, time, zone)
        }
        return zdt.toInstant().toEpochMilli()
    }
}
