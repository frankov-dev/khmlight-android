package com.frankov_dev.khmlight.data

import java.util.Locale
import kotlin.math.abs
import kotlin.math.round

data class OutageInterval(
    val start: String,
    val end: String,
    val type: String = "base"
) {
    val startMinutes: Int get() = toMinutes(start)
    val endMinutes: Int get() = toMinutes(end)
    val durationMinutes: Int get() = (endMinutes - startMinutes).coerceAtLeast(0)

    fun containsMinute(minuteOfDay: Int): Boolean {
        return minuteOfDay in startMinutes until endMinutes
    }

    companion object {
        fun toMinutes(time: String): Int {
            val parts = time.trim().split(":")
            if (parts.size != 2) return 0
            val h = parts[0].toIntOrNull() ?: return 0
            val m = parts[1].toIntOrNull() ?: return 0
            return (h * 60 + m).coerceIn(0, 1440)
        }

        fun formatMinutes(totalMinutes: Int): String {
            val clamped = totalMinutes.coerceIn(0, 1440)
            return String.format(Locale.US, "%02d:%02d", clamped / 60, clamped % 60)
        }

        fun fromMinutes(startMin: Int, endMin: Int): OutageInterval {
            val s = startMin.coerceIn(0, 1440)
            val e = endMin.coerceIn(s, 1440)
            return OutageInterval(
                start = formatMinutes(s),
                end = formatMinutes(e)
            )
        }
    }
}

data class QueueSchedule(
    val queueId: String,
    val intervals: List<OutageInterval>,
    val totalHoursOff: Double
) {
    val offMinutes: Int get() = round(totalHoursOff * 60.0).toInt().coerceIn(0, 1440)

    fun intervalsSignature(): String = intervals
        .sortedBy { it.startMinutes }
        .joinToString(",") { "${it.start}-${it.end}" }
}

data class ScheduleRevision(
    val operationalMessage: String?,
    val queues: Map<String, QueueSchedule>,
    val revNo: Int = 0,
    val recordedAt: String? = null
)

data class QueueRevisionEntry(
    val operationalMessage: String?,
    val schedule: QueueSchedule,
    val recordedAt: String? = null
)

data class QueueRevisionDiff(
    val queueId: String,
    val currentMessage: String?,
    val current: QueueSchedule,
    val previousVersions: List<QueueRevisionEntry>,
    val deltaHours: Double
) {
    fun formatDeltaShort(): String {
        val rounded = round(abs(deltaHours) * 10.0) / 10.0
        if (rounded < 0.05) return ""
        val sign = if (deltaHours > 0) "+" else "−"
        val formatted = if (rounded % 1.0 == 0.0) {
            "${rounded.toLong()} год"
        } else {
            "$rounded год"
        }
        return "$sign$formatted"
    }

    fun formatBadgeText(): String {
        val delta = formatDeltaShort()
        return if (delta.isNotEmpty()) "Оновлено · $delta" else "Оновлено"
    }
}

data class DaySchedule(
    val date: String,
    val operationalMessage: String?,
    val queues: Map<String, QueueSchedule>,
    val previousSchedules: List<ScheduleRevision> = emptyList(),
    val revisionCount: Int = 0,
    val changedQueues: Set<String> = emptySet(),
    val status: String = "ACTIVE",
    val revisionsLoaded: Boolean = false
) {
    /**
     * Computes a revision diff for [queueId] when previous revisions had different intervals
     * for this queue, or returns a lightweight placeholder diff when [revisionCount] > 1 and
     * [changedQueues] marks [queueId] before full day revisions are lazy-loaded.
     */
    fun computeQueueDiff(queueId: String): QueueRevisionDiff? {
        val current = queues[queueId] ?: return null
        if (previousSchedules.isEmpty()) {
            if (revisionCount > 1 && changedQueues.contains(queueId)) {
                return QueueRevisionDiff(
                    queueId = queueId,
                    currentMessage = operationalMessage,
                    current = current,
                    previousVersions = emptyList(),
                    deltaHours = 0.0
                )
            }
            return null
        }

        val currentSig = current.intervalsSignature()
        val seenSigs = mutableSetOf(currentSig)
        val distinctPrev = mutableListOf<QueueRevisionEntry>()

        for (rev in previousSchedules) {
            val prevQ = rev.queues[queueId] ?: continue
            val sig = prevQ.intervalsSignature()
            if (seenSigs.add(sig)) {
                distinctPrev.add(
                    QueueRevisionEntry(
                        operationalMessage = rev.operationalMessage,
                        schedule = prevQ,
                        recordedAt = rev.recordedAt
                    )
                )
            }
        }
        if (distinctPrev.isEmpty()) return null

        val delta = round((current.totalHoursOff - distinctPrev.first().schedule.totalHoursOff) * 100.0) / 100.0
        return QueueRevisionDiff(
            queueId = queueId,
            currentMessage = operationalMessage,
            current = current,
            previousVersions = distinctPrev,
            deltaHours = delta
        )
    }
}

data class OutagesFeed(
    val source: String,
    val lastUpdated: String,
    val availableDates: List<String>,
    val schedules: Map<String, DaySchedule>,
    val scheduleHash: String? = null,
    val dataHash: String? = null
) {
    val latestDate: String? get() = availableDates.firstOrNull()
}

data class LivePowerStatus(
    val isPowerOff: Boolean,
    val currentInterval: OutageInterval?,
    val nextChangeTime: String?,
    val minutesUntilChange: Int?
)

object QueueConstants {
    val ALL_QUEUES = listOf(
        "1.1", "1.2",
        "2.1", "2.2",
        "3.1", "3.2",
        "4.1", "4.2",
        "5.1", "5.2",
        "6.1", "6.2"
    )
}
