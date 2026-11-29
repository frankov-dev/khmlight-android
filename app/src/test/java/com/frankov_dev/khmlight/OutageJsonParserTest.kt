package com.frankov_dev.khmlight

import com.frankov_dev.khmlight.data.OutageJsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OutageJsonParserTest {

    @Test
    fun parsesCurrentResponseWithMinuteTuplesAndUnavailableTomorrow() {
        val raw = """
            {
              "source": "https://hoe.com.ua/page/pogodinni-vidkljuchennja",
              "stateHash": "8b0386cfd202a479",
              "dataHash": "1ab406ac5bb3c011",
              "updatedAt": "2026-11-28T00:07:43+02:00",
              "today": {
                "date": "2026-11-28",
                "status": "ACTIVE",
                "message": "Оновлено графік на 28 листопада.",
                "revisionCount": 2,
                "changedQueues": ["1.1"],
                "queues": {
                  "1.1": { "intervals": [[0, 60], [720, 960], [1320, 1440]], "offMinutes": 420 },
                  "1.2": { "intervals": [], "offMinutes": 0 }
                }
              },
              "tomorrow": {
                "date": "2026-11-29",
                "status": "UNAVAILABLE",
                "message": null,
                "revisionCount": 0,
                "changedQueues": [],
                "queues": null
              },
              "availableDates": ["2026-11-28", "2026-11-27"]
            }
        """.trimIndent()

        val parsed = OutageJsonParser.parseCurrentResponse(raw)
        assertEquals("8b0386cfd202a479", parsed.stateHash)
        assertEquals("1ab406ac5bb3c011", parsed.dataHash)
        assertNotNull(parsed.todayDay)
        assertNull(parsed.tomorrowDay)
        assertEquals("UNAVAILABLE", parsed.tomorrowStatus)

        val today = parsed.todayDay!!
        assertEquals("2026-11-28", today.date)
        assertEquals(2, today.revisionCount)
        assertTrue(today.changedQueues.contains("1.1"))

        val q11 = today.queues["1.1"]!!
        assertEquals(7.0, q11.totalHoursOff, 0.001)
        assertEquals(420, q11.offMinutes)
        assertEquals(3, q11.intervals.size)
        assertEquals("00:00", q11.intervals[0].start)
        assertEquals("01:00", q11.intervals[0].end)
        assertEquals("12:00", q11.intervals[1].start)
        assertEquals("16:00", q11.intervals[1].end)
        assertEquals("22:00", q11.intervals[2].start)
        assertEquals("24:00", q11.intervals[2].end)

        val q12 = today.queues["1.2"]!!
        assertTrue(q12.intervals.isEmpty())
        assertEquals(0.0, q12.totalHoursOff, 0.001)
    }

    @Test
    fun reconstructsSparseRevisionsAcrossThreeUpdatesCorrectly() {
        val raw = """
            {
              "source": "https://hoe.com.ua/page/pogodinni-vidkljuchennja",
              "stateHash": "hash_v3",
              "date": "2026-11-28",
              "status": "ACTIVE",
              "message": "Оновлення №3",
              "revisionCount": 3,
              "queues": {
                "1.1": { "intervals": [[0, 60], [720, 960]], "offMinutes": 300 },
                "2.1": { "intervals": [[360, 480]], "offMinutes": 120 },
                "5.1": { "intervals": [[600, 720]], "offMinutes": 120 }
              },
              "revisions": [
                {
                  "revNo": 1,
                  "recordedAt": "2026-11-27T20:07:00+02:00",
                  "message": "Початковий графік",
                  "changedQueues": {
                    "1.1": { "intervals": [[720, 960]], "offMinutes": 240 },
                    "2.1": { "intervals": [[360, 480]], "offMinutes": 120 },
                    "5.1": { "intervals": [[600, 840]], "offMinutes": 240 }
                  }
                },
                {
                  "revNo": 2,
                  "recordedAt": "2026-11-28T08:22:00+02:00",
                  "message": "Оновлення №2 (додано нічну годину для 1.1)",
                  "changedQueues": {
                    "1.1": { "intervals": [[0, 60], [720, 960]], "offMinutes": 300 }
                  }
                },
                {
                  "revNo": 3,
                  "recordedAt": "2026-11-28T13:07:00+02:00",
                  "message": "Оновлення №3 (скорочено 5.1)",
                  "changedQueues": {
                    "5.1": { "intervals": [[600, 720]], "offMinutes": 120 }
                  }
                }
              ],
              "updatedAt": "2026-11-28T13:07:00+02:00"
            }
        """.trimIndent()

        val day = OutageJsonParser.parseDayDetailResponse(raw)
        assertNotNull(day)
        assertEquals(3, day!!.revisionCount)
        assertEquals(2, day.previousSchedules.size)
        // Newest previous revision first (revNo 2, then revNo 1)
        assertEquals(2, day.previousSchedules[0].revNo)
        assertEquals(1, day.previousSchedules[1].revNo)

        // Queue 1.1 changed in rev 2 (+1h vs rev 1) and stayed unchanged in rev 3:
        // computeQueueDiff must still report +1h against its distinct rev 1 state!
        val diff11 = day.computeQueueDiff("1.1")
        assertNotNull(diff11)
        assertEquals(1.0, diff11!!.deltaHours, 0.01)
        assertEquals("+1 год", diff11.formatDeltaShort())
        assertEquals(1, diff11.previousVersions.size)
        assertEquals("Початковий графік", diff11.previousVersions[0].operationalMessage)

        // Queue 5.1 changed in rev 3 (-2h vs rev 2/rev 1)
        val diff51 = day.computeQueueDiff("5.1")
        assertNotNull(diff51)
        assertEquals(-2.0, diff51!!.deltaHours, 0.01)
        assertEquals("−2 год", diff51.formatDeltaShort())

        // Queue 2.1 never changed across all 3 revisions
        assertNull(day.computeQueueDiff("2.1"))
    }

    @Test
    fun encodesAndParsesV2CacheRoundTripPreservingRevisions() {
        val schedulesRaw = """
            {
              "source": "https://hoe.com.ua/page/pogodinni-vidkljuchennja",
              "stateHash": "s_hash",
              "dataHash": "d_hash",
              "updatedAt": "2026-11-28T14:07:00+02:00",
              "availableDates": ["2026-11-28"],
              "schedules": [
                {
                  "date": "2026-11-28",
                  "status": "NO_OUTAGES",
                  "message": "День без відключень",
                  "revisionCount": 1,
                  "changedQueues": [],
                  "queues": {
                    "1.1": { "intervals": [], "offMinutes": 0 }
                  },
                  "updatedAt": "2026-11-28T14:07:00+02:00"
                }
              ]
            }
        """.trimIndent()

        val feed = OutageJsonParser.parseSchedulesListResponse(schedulesRaw)
        val encoded = OutageJsonParser.encodeCacheJson(feed)
        val restored = OutageJsonParser.parseCacheJson(encoded)

        assertEquals("s_hash", restored.scheduleHash)
        assertEquals("d_hash", restored.dataHash)
        assertEquals(listOf("2026-11-28"), restored.availableDates)
        val day = restored.schedules["2026-11-28"]!!
        assertEquals("NO_OUTAGES", day.status)
        assertEquals("День без відключень", day.operationalMessage)
        assertTrue(day.queues["1.1"]!!.intervals.isEmpty())
    }

    @Test
    fun parsesHealthLastCheckedWithFallbackToLastSuccess() {
        val health = """
            {
              "status": "ok",
              "dbReady": true,
              "lastOutcome": "SCHEDULE_UNCHANGED",
              "lastSuccessAt": "2026-11-29T00:07:44+02:00",
              "lastCheckedAt": "2026-11-29T02:22:42+02:00",
              "consecutiveFailures": 0
            }
        """.trimIndent()
        assertEquals("2026-11-29T02:22:42+02:00", OutageJsonParser.parseHealthLastChecked(health))

        val fallback = """{"status":"ok","lastSuccessAt":"2026-11-29T00:07:44+02:00","lastCheckedAt":null}"""
        assertEquals("2026-11-29T00:07:44+02:00", OutageJsonParser.parseHealthLastChecked(fallback))
    }
}
