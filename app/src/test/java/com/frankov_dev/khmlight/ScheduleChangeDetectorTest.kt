package com.frankov_dev.khmlight

import com.frankov_dev.khmlight.data.DaySchedule
import com.frankov_dev.khmlight.data.LocationIcon
import com.frankov_dev.khmlight.data.OutageInterval
import com.frankov_dev.khmlight.data.OutagesFeed
import com.frankov_dev.khmlight.data.QueueSchedule
import com.frankov_dev.khmlight.data.SavedLocation
import com.frankov_dev.khmlight.data.SavedLocationCodec
import com.frankov_dev.khmlight.notifications.ScheduleChangeDetector
import com.frankov_dev.khmlight.notifications.ScheduleChangeEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

class ScheduleChangeDetectorTest {

    private val kyiv = ZoneId.of("Europe/Kyiv")
    private val today = LocalDate.of(2026, 11, 22)

    private fun feedOf(vararg days: Pair<String, Map<String, List<OutageInterval>>>): OutagesFeed {
        val map = days.associate { (date, queues) ->
            date to DaySchedule(
                date = date,
                operationalMessage = null,
                queues = queues.mapValues { (qId, ints) ->
                    QueueSchedule(qId, ints, ints.sumOf { it.durationMinutes } / 60.0)
                }
            )
        }
        return OutagesFeed(
            source = "test",
            lastUpdated = "2026-11-22T12:00:00+02:00",
            availableDates = days.map { it.first },
            schedules = map
        )
    }

    @Test
    fun ignoresChangesToOtherQueuesOnly() {
        val oldFeed = feedOf(
            "2026-11-22" to mapOf(
                "1.1" to listOf(OutageInterval("06:00", "10:00")),
                "2.1" to listOf(OutageInterval("10:00", "14:00"))
            )
        )
        val newFeed = feedOf(
            "2026-11-22" to mapOf(
                "1.1" to listOf(OutageInterval("06:00", "10:00")),
                "2.1" to listOf(OutageInterval("11:00", "15:00"))
            )
        )
        val changes = ScheduleChangeDetector.detectChanges(
            oldFeed = oldFeed,
            newFeed = newFeed,
            queueId = "1.1",
            lastNotifiedTodaySig = null,
            lastNotifiedTomorrowSig = null,
            today = today
        )
        assertTrue(changes.isEmpty())
    }

    @Test
    fun detectsTodayIntervalChangeForMyQueue() {
        val oldFeed = feedOf(
            "2026-11-22" to mapOf("1.1" to listOf(OutageInterval("06:00", "10:00")))
        )
        val newFeed = feedOf(
            "2026-11-22" to mapOf(
                "1.1" to listOf(
                    OutageInterval("06:00", "10:00"),
                    OutageInterval("16:00", "20:00")
                )
            )
        )
        val changes = ScheduleChangeDetector.detectChanges(
            oldFeed = oldFeed,
            newFeed = newFeed,
            queueId = "1.1",
            lastNotifiedTodaySig = null,
            lastNotifiedTomorrowSig = null,
            today = today
        )
        assertEquals(1, changes.size)
        assertTrue(changes[0] is ScheduleChangeEvent.TodayChanged)
    }

    @Test
    fun detectsTomorrowFirstPublicationAndAvoidsDuplicateNotification() {
        val oldFeed = feedOf(
            "2026-11-22" to mapOf("1.1" to listOf(OutageInterval("06:00", "10:00")))
        )
        val tomorrowIntervals = listOf(OutageInterval("08:00", "12:00"))
        val newFeed = feedOf(
            "2026-11-22" to mapOf("1.1" to listOf(OutageInterval("06:00", "10:00"))),
            "2026-11-23" to mapOf("1.1" to tomorrowIntervals)
        )

        val firstRun = ScheduleChangeDetector.detectChanges(
            oldFeed = oldFeed,
            newFeed = newFeed,
            queueId = "1.1",
            lastNotifiedTodaySig = null,
            lastNotifiedTomorrowSig = null,
            today = today
        )
        assertEquals(1, firstRun.size)
        assertTrue(firstRun[0] is ScheduleChangeEvent.TomorrowPublished)

        val sig = ScheduleChangeDetector.buildSignature("2026-11-23", "1.1", tomorrowIntervals)
        val secondRun = ScheduleChangeDetector.detectChanges(
            oldFeed = oldFeed,
            newFeed = newFeed,
            queueId = "1.1",
            lastNotifiedTodaySig = null,
            lastNotifiedTomorrowSig = sig,
            today = today
        )
        assertTrue(secondRun.isEmpty())
    }

    @Test
    fun computeNextAlarmsFindsOutagePowerOnAndMidnightEnd() {
        val feed = feedOf(
            "2026-11-22" to mapOf(
                "1.1" to listOf(
                    OutageInterval("13:00", "16:00"),
                    OutageInterval("20:00", "24:00")
                )
            )
        )
        val now = ZonedDateTime.of(today, LocalTime.of(12, 0), kyiv)
        val alarms = ScheduleChangeDetector.computeNextAlarms(
            feed = feed,
            queueId = "1.1",
            leadMinutes = 15,
            now = now
        )
        assertNotNull(alarms.nextOutageWarning)
        assertEquals("13:00", alarms.nextOutageWarning?.eventTimeLabel)
        assertEquals(
            ZonedDateTime.of(today, LocalTime.of(12, 45), kyiv).toInstant().toEpochMilli(),
            alarms.nextOutageWarning?.triggerEpochMs
        )

        assertNotNull(alarms.nextPowerOnWarning)
        assertEquals("16:00", alarms.nextPowerOnWarning?.eventTimeLabel)
        assertEquals(
            ZonedDateTime.of(today, LocalTime.of(15, 45), kyiv).toInstant().toEpochMilli(),
            alarms.nextPowerOnWarning?.triggerEpochMs
        )

        assertNotNull(alarms.nextWidgetTransitionEpochMs)
        assertEquals(
            ZonedDateTime.of(today, LocalTime.of(13, 0), kyiv).toInstant().toEpochMilli() + 5_000L,
            alarms.nextWidgetTransitionEpochMs
        )
    }

    @Test
    fun quietHoursCovers23To07() {
        assertTrue(ScheduleChangeDetector.isInQuietHours(23))
        assertTrue(ScheduleChangeDetector.isInQuietHours(0))
        assertTrue(ScheduleChangeDetector.isInQuietHours(6))
        assertFalse(ScheduleChangeDetector.isInQuietHours(7))
        assertFalse(ScheduleChangeDetector.isInQuietHours(15))
        assertFalse(ScheduleChangeDetector.isInQuietHours(22))
    }

    @Test
    fun multiLocationAlarmsRespectNotifyFlagAndGroupSimultaneousQueues() {
        val feed = feedOf(
            "2026-11-22" to mapOf(
                "1.1" to listOf(OutageInterval("13:00", "16:00")),
                "2.1" to listOf(OutageInterval("14:00", "17:00")),
                "4.2" to listOf(OutageInterval("14:00", "18:00"))
            )
        )
        val locations = listOf(
            SavedLocation(id = "1", name = "Дача", queueId = "1.1", icon = LocationIcon.COTTAGE, notifyEnabled = false),
            SavedLocation(id = "2", name = "Дім", queueId = "2.1", icon = LocationIcon.HOME, notifyEnabled = true),
            SavedLocation(id = "3", name = "Робота", queueId = "4.2", icon = LocationIcon.WORK, notifyEnabled = true)
        )
        val now = ZonedDateTime.of(today, LocalTime.of(12, 0), kyiv)
        val multi = ScheduleChangeDetector.computeNextAlarmsForLocations(
            feed = feed,
            locations = locations,
            leadMinutes = 15,
            now = now
        )

        // 1.1 has notifyEnabled = false, so earliest outage warnings are 2.1 and 4.2 at 13:45
        assertEquals(2, multi.nextOutageEvents.size)
        assertEquals(setOf("2.1", "4.2"), multi.nextOutageEvents.map { it.queueId }.toSet())
        assertEquals(
            ZonedDateTime.of(today, LocalTime.of(13, 45), kyiv).toInstant().toEpochMilli(),
            multi.nextOutageTriggerMs
        )

        // Widget transition still tracks all saved locations including 1.1 at 13:00
        assertEquals(
            ZonedDateTime.of(today, LocalTime.of(13, 0), kyiv).toInstant().toEpochMilli() + 5_000L,
            multi.nextWidgetTransitionEpochMs
        )
    }

    @Test
    fun formatQuotedLabelCombinesMultipleLocationsOnSameQueue() {
        val locations = listOf(
            SavedLocation(id = "1", name = "Дім", queueId = "2.1", icon = LocationIcon.HOME),
            SavedLocation(id = "2", name = "Гараж", queueId = "2.1", icon = LocationIcon.GARAGE),
            SavedLocation(id = "3", name = "Робота", queueId = "4.2", icon = LocationIcon.WORK)
        )
        assertEquals("«Дім», «Гараж» (черга 2.1)", SavedLocationCodec.formatQuotedLabel(locations, "2.1"))
        assertEquals("«Робота» (черга 4.2)", SavedLocationCodec.formatQuotedLabel(locations, "4.2"))
        assertEquals("Черга 5.1", SavedLocationCodec.formatQuotedLabel(locations, "5.1"))
    }

    @Test
    fun extraWidgetQueuesReceiveTransitionAlarmsEvenWithEmptySavedLocations() {
        val feed = feedOf(
            "2026-11-22" to mapOf(
                "5.1" to listOf(OutageInterval("15:00", "18:00"))
            )
        )
        val now = ZonedDateTime.of(today, LocalTime.of(12, 0), kyiv)
        val multi = ScheduleChangeDetector.computeNextAlarmsForLocations(
            feed = feed,
            locations = emptyList(),
            leadMinutes = 15,
            now = now,
            extraWidgetQueues = setOf("5.1")
        )
        assertTrue(multi.nextOutageEvents.isEmpty())
        assertEquals(
            ZonedDateTime.of(today, LocalTime.of(15, 0), kyiv).toInstant().toEpochMilli() + 5_000L,
            multi.nextWidgetTransitionEpochMs
        )
    }

    @Test
    fun midnightContinuationDoesNotScheduleFalse2400PowerOnOr0000Outage() {
        val tomorrow = today.plusDays(1)
        val feed = feedOf(
            "2026-11-22" to mapOf("2.2" to listOf(OutageInterval("22:00", "24:00"))),
            "2026-11-23" to mapOf("2.2" to listOf(OutageInterval("00:00", "02:00")))
        )

        // At 21:00: outage starts at 22:00 (and ends at 02:00 tomorrow), power-on is at 02:00 tomorrow (alarm at 01:45)
        val at2100 = ScheduleChangeDetector.computeNextAlarms(
            feed = feed,
            queueId = "2.2",
            leadMinutes = 15,
            now = ZonedDateTime.of(today, LocalTime.of(21, 0), kyiv)
        )
        assertEquals("22:00", at2100.nextOutageWarning?.eventTimeLabel)
        assertEquals("02:00", at2100.nextOutageWarning?.intervalEndLabel)
        assertEquals("02:00", at2100.nextPowerOnWarning?.eventTimeLabel)
        assertEquals(
            ZonedDateTime.of(tomorrow, LocalTime.of(1, 45), kyiv).toInstant().toEpochMilli(),
            at2100.nextPowerOnWarning?.triggerEpochMs
        )

        // At 23:00 (already in blackout): NO false 00:00 outage warning, power-on warning is 01:45 tomorrow
        val at2300 = ScheduleChangeDetector.computeNextAlarms(
            feed = feed,
            queueId = "2.2",
            leadMinutes = 15,
            now = ZonedDateTime.of(today, LocalTime.of(23, 0), kyiv)
        )
        assertEquals(null, at2300.nextOutageWarning)
        assertEquals("02:00", at2300.nextPowerOnWarning?.eventTimeLabel)
        assertEquals(
            ZonedDateTime.of(tomorrow, LocalTime.of(1, 45), kyiv).toInstant().toEpochMilli(),
            at2300.nextPowerOnWarning?.triggerEpochMs
        )
    }

    @Test
    fun detectsFirstMorningTodayPublicationWhenAbsentFromOldFeed() {
        val yesterdayOnly = feedOf(
            "2026-11-21" to mapOf("1.1" to listOf(OutageInterval("06:00", "10:00")))
        )
        val newTodayIntervals = listOf(OutageInterval("08:00", "12:00"))
        val withToday = feedOf(
            "2026-11-22" to mapOf("1.1" to newTodayIntervals)
        )

        val changes = ScheduleChangeDetector.detectChanges(
            oldFeed = yesterdayOnly,
            newFeed = withToday,
            queueId = "1.1",
            lastNotifiedTodaySig = null,
            lastNotifiedTomorrowSig = null,
            today = today
        )
        assertEquals(1, changes.size)
        val ev = changes[0] as ScheduleChangeEvent.TodayChanged
        assertTrue(ev.isFirstPublication)

        // Fresh install (oldFeed == null) should not spam today notification
        val freshInstall = ScheduleChangeDetector.detectChanges(
            oldFeed = null,
            newFeed = withToday,
            queueId = "1.1",
            lastNotifiedTodaySig = null,
            lastNotifiedTomorrowSig = null,
            today = today
        )
        assertTrue(freshInstall.isEmpty())

        // Already notified yesterday when it was tomorrow -> no duplicate
        val alreadyNotifiedAsTomorrow = ScheduleChangeDetector.detectChanges(
            oldFeed = yesterdayOnly,
            newFeed = withToday,
            queueId = "1.1",
            lastNotifiedTodaySig = null,
            lastNotifiedTomorrowSig = ScheduleChangeDetector.buildSignature("2026-11-22", "1.1", newTodayIntervals),
            today = today
        )
        assertTrue(alreadyNotifiedAsTomorrow.isEmpty())
    }

    @Test
    fun deliversDeferredQuietHoursNotificationsAfterQuietHoursEnd() {
        val todayInts = listOf(OutageInterval("10:00", "14:00"))
        val unchangedFeed = feedOf(
            "2026-11-22" to mapOf("1.1" to todayInts)
        )
        val sig = ScheduleChangeDetector.buildSignature("2026-11-22", "1.1", todayInts)

        // Deferred today change replays even when cache already matches newFeed (304)
        val replayedToday = ScheduleChangeDetector.detectChanges(
            oldFeed = unchangedFeed,
            newFeed = unchangedFeed,
            queueId = "1.1",
            lastNotifiedTodaySig = null,
            lastNotifiedTomorrowSig = null,
            today = today,
            pendingTodaySig = sig
        )
        assertEquals(1, replayedToday.size)
        val todayEv = replayedToday[0] as ScheduleChangeEvent.TodayChanged
        assertFalse(todayEv.isFirstPublication)

        // Deferred tomorrow published at 23:10 rolls over to today at 07:05
        val rolledOver = ScheduleChangeDetector.detectChanges(
            oldFeed = unchangedFeed,
            newFeed = unchangedFeed,
            queueId = "1.1",
            lastNotifiedTodaySig = null,
            lastNotifiedTomorrowSig = null,
            today = today,
            pendingTomorrowSig = sig
        )
        assertEquals(1, rolledOver.size)
        val rolledEv = rolledOver[0] as ScheduleChangeEvent.TodayChanged
        assertTrue(rolledEv.isFirstPublication)

        // Overnight change reverted back to already-notified tomorrow schedule -> no duplicate at 07:05
        val revertedSig = ScheduleChangeDetector.buildSignature(
            "2026-11-22",
            "1.1",
            listOf(OutageInterval("08:00", "12:00"))
        )
        val revertedNoDuplicate = ScheduleChangeDetector.detectChanges(
            oldFeed = unchangedFeed,
            newFeed = unchangedFeed,
            queueId = "1.1",
            lastNotifiedTodaySig = null,
            lastNotifiedTomorrowSig = sig,
            today = today,
            pendingTodaySig = revertedSig,
            pendingTomorrowSig = revertedSig
        )
        assertTrue(revertedNoDuplicate.isEmpty())
    }

    @Test
    fun computeEffectiveLeadMinutesAdjustsForDozeDelayAndDropsExpiredEvents() {
        val eventMs = ZonedDateTime.of(today, LocalTime.of(14, 0), kyiv).toInstant().toEpochMilli()

        // Delivered on time (15 min before)
        assertEquals(
            15,
            ScheduleChangeDetector.computeEffectiveLeadMinutes(
                eventEpochMs = eventMs,
                nowEpochMs = eventMs - 15 * 60_000L,
                fallbackLeadMinutes = 15
            )
        )

        // Delayed 6 min in Doze (9 min remaining)
        assertEquals(
            9,
            ScheduleChangeDetector.computeEffectiveLeadMinutes(
                eventEpochMs = eventMs,
                nowEpochMs = eventMs - 9 * 60_000L,
                fallbackLeadMinutes = 15
            )
        )

        // Delayed past event start -> dropped (null)
        assertEquals(
            null,
            ScheduleChangeDetector.computeEffectiveLeadMinutes(
                eventEpochMs = eventMs,
                nowEpochMs = eventMs + 2 * 60_000L,
                fallbackLeadMinutes = 15
            )
        )

        // Event < 30s away -> dropped (null)
        assertEquals(
            null,
            ScheduleChangeDetector.computeEffectiveLeadMinutes(
                eventEpochMs = eventMs,
                nowEpochMs = eventMs - 20_000L,
                fallbackLeadMinutes = 15
            )
        )
    }
}
