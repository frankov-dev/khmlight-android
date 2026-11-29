package com.frankov_dev.khmlight.data

import org.json.JSONArray
import org.json.JSONObject

data class ParsedCurrentPayload(
    val source: String,
    val stateHash: String?,
    val dataHash: String?,
    val updatedAt: String,
    val todayDate: String?,
    val todayStatus: String,
    val todayDay: DaySchedule?,
    val tomorrowDate: String?,
    val tomorrowStatus: String,
    val tomorrowDay: DaySchedule?,
    val availableDates: List<String>
)

object OutageJsonParser {

    const val STATUS_UNAVAILABLE = "UNAVAILABLE"
    const val STATUS_ACTIVE = "ACTIVE"
    const val STATUS_NO_OUTAGES = "NO_OUTAGES"

    /**
     * Parses `GET /health` to extract the live Cron check timestamp (`lastCheckedAt`, fallback `lastSuccessAt`).
     */
    fun parseHealthLastChecked(rawJson: String): String? {
        val root = JSONObject(rawJson)
        return optNullableString(root, "lastCheckedAt")
            ?: optNullableString(root, "lastSuccessAt")
    }

    /**
     * Parses `GET /api/current` (today + tomorrow + availableDates).
     */
    fun parseCurrentResponse(rawJson: String): ParsedCurrentPayload {
        val root = JSONObject(rawJson)
        val todayObj = root.optJSONObject("today")
        val tomorrowObj = root.optJSONObject("tomorrow")

        val todayDate = todayObj?.let { optNullableString(it, "date") }
        val todayStatus = todayObj?.optString("status", STATUS_UNAVAILABLE) ?: STATUS_UNAVAILABLE
        val todayDay = todayObj?.let { parseApiDayView(it) }

        val tomorrowDate = tomorrowObj?.let { optNullableString(it, "date") }
        val tomorrowStatus = tomorrowObj?.optString("status", STATUS_UNAVAILABLE) ?: STATUS_UNAVAILABLE
        val tomorrowDay = tomorrowObj?.let { parseApiDayView(it) }

        return ParsedCurrentPayload(
            source = root.optString("source", ""),
            stateHash = optNullableString(root, "stateHash"),
            dataHash = optNullableString(root, "dataHash"),
            updatedAt = root.optString("updatedAt", ""),
            todayDate = todayDate,
            todayStatus = todayStatus,
            todayDay = todayDay,
            tomorrowDate = tomorrowDate,
            tomorrowStatus = tomorrowStatus,
            tomorrowDay = tomorrowDay,
            availableDates = parseStringList(root.optJSONArray("availableDates"))
        )
    }

    /**
     * Parses `GET /api/schedules` (up to 14 active days without full revision arrays).
     */
    fun parseSchedulesListResponse(rawJson: String): OutagesFeed {
        val root = JSONObject(rawJson)
        val source = root.optString("source", "")
        val stateHash = optNullableString(root, "stateHash")
        val dataHash = optNullableString(root, "dataHash")
        val updatedAt = root.optString("updatedAt", "")
        val parsedDates = parseStringList(root.optJSONArray("availableDates"))

        val schedulesMap = linkedMapOf<String, DaySchedule>()
        val schedulesArr = root.optJSONArray("schedules") ?: JSONArray()
        for (i in 0 until schedulesArr.length()) {
            val dayObj = schedulesArr.optJSONObject(i) ?: continue
            val day = parseApiDayView(dayObj) ?: continue
            schedulesMap[day.date] = day
        }

        val availableDates = if (parsedDates.isNotEmpty()) {
            val valid = parsedDates.filter { schedulesMap.containsKey(it) }
            if (valid.isNotEmpty()) valid else schedulesMap.keys.sortedDescending()
        } else {
            schedulesMap.keys.sortedDescending()
        }

        return OutagesFeed(
            source = source,
            lastUpdated = updatedAt,
            availableDates = availableDates,
            schedules = schedulesMap,
            scheduleHash = stateHash,
            dataHash = dataHash
        )
    }

    /**
     * Parses `GET /api/schedules/:date` and reconstructs full snapshots from sparse `revisions`.
     * `revNo: 1` contains all 12 initial subqueues; `revNo: 2+` contain only changed subqueues.
     */
    fun parseDayDetailResponse(rawJson: String): DaySchedule? {
        val root = JSONObject(rawJson)
        val date = optNullableString(root, "date") ?: return null
        val status = root.optString("status", STATUS_ACTIVE)
        if (status == STATUS_UNAVAILABLE || root.isNull("queues")) return null

        val queuesObj = root.optJSONObject("queues") ?: return null
        val activeQueues = parseQueuesObject(queuesObj)
        if (activeQueues.isEmpty()) return null

        val message = optNullableString(root, "message")
        val revisionCount = root.optInt("revisionCount", 1).coerceAtLeast(1)

        val revisionsArr = root.optJSONArray("revisions")
        val rawRevisions = mutableListOf<RawSparseRevision>()
        if (revisionsArr != null) {
            for (i in 0 until revisionsArr.length()) {
                val revObj = revisionsArr.optJSONObject(i) ?: continue
                val revNo = revObj.optInt("revNo", i + 1)
                val recordedAt = optNullableString(revObj, "recordedAt")
                val revMsg = optNullableString(revObj, "message")
                val changedQueues = parseQueuesObject(revObj.optJSONObject("changedQueues"))
                if (changedQueues.isNotEmpty()) {
                    rawRevisions.add(
                        RawSparseRevision(
                            revNo = revNo,
                            recordedAt = recordedAt,
                            message = revMsg,
                            changedQueues = changedQueues
                        )
                    )
                }
            }
        }

        rawRevisions.sortBy { it.revNo }

        val runningState = linkedMapOf<String, QueueSchedule>()
        val fullSnapshots = mutableListOf<ScheduleRevision>()
        for (rev in rawRevisions) {
            runningState.putAll(rev.changedQueues)
            if (runningState.isNotEmpty()) {
                fullSnapshots.add(
                    ScheduleRevision(
                        operationalMessage = rev.message,
                        queues = LinkedHashMap(runningState),
                        revNo = rev.revNo,
                        recordedAt = rev.recordedAt
                    )
                )
            }
        }

        // Latest snapshot corresponds to activeQueues; earlier ones (newest-first) are previousSchedules
        val previousSchedules = if (fullSnapshots.size > 1) {
            fullSnapshots.dropLast(1).asReversed()
        } else {
            emptyList()
        }

        val allChangedQueues = linkedSetOf<String>()
        for ((qId, currentQ) in activeQueues) {
            val currentSig = currentQ.intervalsSignature()
            if (previousSchedules.any { rev -> rev.queues[qId]?.intervalsSignature() != null && rev.queues[qId]?.intervalsSignature() != currentSig }) {
                allChangedQueues.add(qId)
            }
        }

        return DaySchedule(
            date = date,
            operationalMessage = message,
            queues = activeQueues,
            previousSchedules = previousSchedules,
            revisionCount = maxOf(revisionCount, fullSnapshots.size),
            changedQueues = allChangedQueues,
            status = status,
            revisionsLoaded = true
        )
    }

    /**
     * Parses local disk cache (`outages_cache_v2.json`).
     */
    fun parseCacheJson(rawJson: String): OutagesFeed {
        val root = JSONObject(rawJson)
        val source = root.optString("source", "")
        val updatedAt = root.optString("updatedAt", "")
        val stateHash = optNullableString(root, "stateHash")
        val dataHash = optNullableString(root, "dataHash")
        val parsedDates = parseStringList(root.optJSONArray("availableDates"))

        val schedulesMap = linkedMapOf<String, DaySchedule>()
        val schedulesArr = root.optJSONArray("schedules") ?: JSONArray()
        for (i in 0 until schedulesArr.length()) {
            val dayObj = schedulesArr.optJSONObject(i) ?: continue
            val day = parseCachedDayObject(dayObj) ?: continue
            schedulesMap[day.date] = day
        }

        val availableDates = if (parsedDates.isNotEmpty()) {
            val valid = parsedDates.filter { schedulesMap.containsKey(it) }
            if (valid.isNotEmpty()) valid else schedulesMap.keys.sortedDescending()
        } else {
            schedulesMap.keys.sortedDescending()
        }

        return OutagesFeed(
            source = source,
            lastUpdated = updatedAt,
            availableDates = availableDates,
            schedules = schedulesMap,
            scheduleHash = stateHash,
            dataHash = dataHash
        )
    }

    /**
     * Encodes [OutagesFeed] (including any reconstructed `previousSchedules`) to compact V2 JSON.
     */
    fun encodeCacheJson(feed: OutagesFeed): String {
        val root = JSONObject()
        root.put("version", 2)
        root.put("source", feed.source)
        root.put("updatedAt", feed.lastUpdated)
        root.put("stateHash", feed.scheduleHash ?: JSONObject.NULL)
        root.put("dataHash", feed.dataHash ?: JSONObject.NULL)

        val datesArr = JSONArray()
        for (d in feed.availableDates) datesArr.put(d)
        root.put("availableDates", datesArr)

        val schedulesArr = JSONArray()
        val orderedDates = if (feed.availableDates.isNotEmpty()) {
            (feed.availableDates + feed.schedules.keys).distinct()
        } else {
            feed.schedules.keys.sortedDescending()
        }

        for (dateKey in orderedDates) {
            val day = feed.schedules[dateKey] ?: continue
            val dayObj = JSONObject()
            dayObj.put("date", day.date)
            dayObj.put("status", day.status)
            dayObj.put("message", day.operationalMessage ?: JSONObject.NULL)
            dayObj.put("revisionCount", day.revisionCount)
            dayObj.put("revisionsLoaded", day.revisionsLoaded || day.previousSchedules.isNotEmpty())

            val changedArr = JSONArray()
            for (qId in day.changedQueues) changedArr.put(qId)
            dayObj.put("changedQueues", changedArr)
            dayObj.put("queues", encodeQueuesObject(day.queues))

            if (day.previousSchedules.isNotEmpty()) {
                val prevArr = JSONArray()
                for (rev in day.previousSchedules) {
                    val revObj = JSONObject()
                    revObj.put("revNo", rev.revNo)
                    revObj.put("recordedAt", rev.recordedAt ?: JSONObject.NULL)
                    revObj.put("message", rev.operationalMessage ?: JSONObject.NULL)
                    revObj.put("queues", encodeQueuesObject(rev.queues))
                    prevArr.put(revObj)
                }
                dayObj.put("previousSchedules", prevArr)
            }
            schedulesArr.put(dayObj)
        }
        root.put("schedules", schedulesArr)
        return root.toString()
    }

    private fun parseApiDayView(obj: JSONObject): DaySchedule? {
        val date = optNullableString(obj, "date") ?: return null
        val status = obj.optString("status", STATUS_ACTIVE)
        if (status == STATUS_UNAVAILABLE || obj.isNull("queues")) return null

        val queuesObj = obj.optJSONObject("queues") ?: return null
        val queues = parseQueuesObject(queuesObj)
        if (queues.isEmpty()) return null

        val message = optNullableString(obj, "message")
        val revisionCount = obj.optInt("revisionCount", 1).coerceAtLeast(0)
        val changedQueues = parseStringList(obj.optJSONArray("changedQueues")).toSet()

        return DaySchedule(
            date = date,
            operationalMessage = message,
            queues = queues,
            previousSchedules = emptyList(),
            revisionCount = revisionCount,
            changedQueues = changedQueues,
            status = status
        )
    }

    private fun parseCachedDayObject(obj: JSONObject): DaySchedule? {
        val base = parseApiDayView(obj) ?: return null
        val revisionsLoaded = obj.optBoolean("revisionsLoaded", false)
        val prevArr = obj.optJSONArray("previousSchedules")
            ?: return base.copy(revisionsLoaded = revisionsLoaded)
        val prevList = mutableListOf<ScheduleRevision>()
        for (i in 0 until prevArr.length()) {
            val revObj = prevArr.optJSONObject(i) ?: continue
            val revQueues = parseQueuesObject(revObj.optJSONObject("queues"))
            if (revQueues.isNotEmpty()) {
                prevList.add(
                    ScheduleRevision(
                        operationalMessage = optNullableString(revObj, "message"),
                        queues = revQueues,
                        revNo = revObj.optInt("revNo", 0),
                        recordedAt = optNullableString(revObj, "recordedAt")
                    )
                )
            }
        }
        return base.copy(
            previousSchedules = prevList,
            revisionsLoaded = revisionsLoaded || prevList.isNotEmpty()
        )
    }

    private fun parseQueuesObject(queuesObj: JSONObject?): Map<String, QueueSchedule> {
        if (queuesObj == null) return emptyMap()
        val queuesMap = linkedMapOf<String, QueueSchedule>()
        val queueIds = mutableListOf<String>()
        val keys = queuesObj.keys()
        while (keys.hasNext()) {
            queueIds.add(keys.next())
        }
        queueIds.sort()

        for (queueId in queueIds) {
            val qObj = queuesObj.optJSONObject(queueId) ?: continue
            val intervalsArr = qObj.optJSONArray("intervals") ?: JSONArray()
            val intervals = mutableListOf<OutageInterval>()
            for (i in 0 until intervalsArr.length()) {
                val tuple = intervalsArr.optJSONArray(i) ?: continue
                if (tuple.length() < 2) continue
                val startMin = tuple.optInt(0, -1)
                val endMin = tuple.optInt(1, -1)
                if (startMin in 0..1439 && endMin in (startMin + 1)..1440) {
                    intervals.add(OutageInterval.fromMinutes(startMin, endMin))
                }
            }
            val sortedIntervals = intervals.sortedBy { it.startMinutes }
            val offMinutes = if (qObj.has("offMinutes") && !qObj.isNull("offMinutes")) {
                qObj.optInt("offMinutes", 0).coerceIn(0, 1440)
            } else {
                sortedIntervals.sumOf { it.durationMinutes }.coerceIn(0, 1440)
            }
            queuesMap[queueId] = QueueSchedule(
                queueId = queueId,
                intervals = sortedIntervals,
                totalHoursOff = offMinutes / 60.0
            )
        }
        return queuesMap
    }

    private fun encodeQueuesObject(queues: Map<String, QueueSchedule>): JSONObject {
        val queuesObj = JSONObject()
        for ((qId, qSchedule) in queues) {
            val qObj = JSONObject()
            val intArr = JSONArray()
            for (interval in qSchedule.intervals) {
                val tuple = JSONArray()
                tuple.put(interval.startMinutes)
                tuple.put(interval.endMinutes)
                intArr.put(tuple)
            }
            qObj.put("intervals", intArr)
            qObj.put("offMinutes", qSchedule.offMinutes)
            queuesObj.put(qId, qObj)
        }
        return queuesObj
    }

    private fun parseStringList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val result = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val s = arr.optString(i, "").trim()
            if (s.isNotEmpty()) result.add(s)
        }
        return result
    }

    private fun optNullableString(obj: JSONObject, key: String): String? {
        if (!obj.has(key) || obj.isNull(key)) return null
        return obj.optString(key, "").takeIf { it.isNotBlank() }
    }

    private data class RawSparseRevision(
        val revNo: Int,
        val recordedAt: String?,
        val message: String?,
        val changedQueues: Map<String, QueueSchedule>
    )
}
