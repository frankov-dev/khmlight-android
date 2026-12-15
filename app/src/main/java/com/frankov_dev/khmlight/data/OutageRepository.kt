package com.frankov_dev.khmlight.data

import android.content.Context
import com.frankov_dev.khmlight.util.TimeUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.time.OffsetDateTime

data class FetchResult(
    val feed: OutagesFeed?,
    val isFromCache: Boolean,
    val syncedAtMs: Long? = null,
    val error: String? = null
)

class OutageRepository(context: Context) {

    private val appContext = context.applicationContext
    private val cacheFile = File(appContext.filesDir, "outages_cache_v2.json")
    private val tempCacheFile = File(appContext.filesDir, "outages_cache_v2.json.tmp")
    private val legacyCacheFile = File(appContext.filesDir, "outages_cache.json")
    private val prefs = PrefsManager(appContext)
    private val userAgent: String by lazy {
        val ver = runCatching {
            appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName
        }.getOrNull() ?: "2.1.1"
        "KHMlight-Android/$ver"
    }

    companion object {
        const val BASE_API_URL = "https://khmlight-outage-parser.dmytro-frankov.workers.dev"
        const val CURRENT_URL = "$BASE_API_URL/api/current"
        const val SCHEDULES_URL = "$BASE_API_URL/api/schedules"
        const val HEALTH_URL = "$BASE_API_URL/health"
        private const val MAX_HISTORY_DAYS = 14
        private const val TIMEOUT_MS = 10_000
        private const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024
        private const val MIN_AUTO_SYNC_INTERVAL_MS = 60_000L
        private val ISO_DATE_REGEX = Regex("""^\d{4}-\d{2}-\d{2}$""")
        private val cacheLock = Any()
        private val syncMutex = Mutex()

        fun dayDetailUrl(date: String): String = "$BASE_API_URL/api/schedules/$date"
    }

    suspend fun loadCachedFeed(): Pair<OutagesFeed?, Long?> = withContext(Dispatchers.IO) {
        val feed = readCache()
        if (feed != null && feed.lastUpdated.isNotBlank() && prefs.getLastServerUpdatedIso().isNullOrBlank()) {
            prefs.setLastServerUpdatedIso(feed.lastUpdated)
        }
        feed to prefs.getLastAppSyncMs()
    }

    /**
     * Full UI sync:
     * - Skips network when [force] is false and a successful sync occurred within the last 60s
     *   (matching Cloudflare Worker `Cache-Control: max-age=60`).
     * - Polls `GET /api/schedules` (14-day active schedules, ETag = `dataHash`), cross-seeding
     *   `apiCurrentEtag` (`stateHash`) so the next background worker poll gets `304 Not Modified`.
     * - Automatically fetches `GET /api/schedules/:date` ONLY for active days when `revisionCount > 1`
     *   and revisions for that `revisionCount` have not been loaded yet.
     * - Falls back to `GET /api/current` merged with local cache, then to offline cache.
     */
    suspend fun fetchFeed(force: Boolean = true): FetchResult = withContext(Dispatchers.IO) {
        syncMutex.withLock {
            var lastError: String? = null
            val cached = readCache()

            if (!force && cached != null && !prefs.getApiSchedulesEtag().isNullOrBlank()) {
                val lastSyncMs = prefs.getLastAppSyncMs()
                val nowMs = System.currentTimeMillis()
                if (lastSyncMs != null && nowMs - lastSyncMs in 0 until MIN_AUTO_SYNC_INTERVAL_MS) {
                    val enriched = enrichActiveDayRevisions(cached, persistIfChanged = true)
                    return@withLock FetchResult(
                        feed = enriched,
                        isFromCache = false,
                        syncedAtMs = lastSyncMs
                    )
                }
            }

            val savedSchedulesEtag = if (cached != null) prefs.getApiSchedulesEtag() else null

            // Step 1: Primary 14-day schedule list (/api/schedules)
            try {
                when (val response = downloadWithEtag(SCHEDULES_URL, savedSchedulesEtag)) {
                    is HttpResult.NotModified -> {
                        if (cached != null) {
                            val nowMs = System.currentTimeMillis()
                            val enriched = enrichActiveDayRevisions(cached, persistIfChanged = true)
                            prefs.setLastAppSyncMs(nowMs)
                            return@withLock FetchResult(
                                feed = enriched,
                                isFromCache = false,
                                syncedAtMs = nowMs
                            )
                        }
                    }
                    is HttpResult.Body -> {
                        val parsed = OutageJsonParser.parseSchedulesListResponse(response.text)
                        if (parsed.availableDates.isNotEmpty() || parsed.schedules.isNotEmpty()) {
                            val merged = mergePreservingCachedRevisions(parsed, cached)
                            val enriched = enrichActiveDayRevisions(merged, persistIfChanged = false)
                            val nowMs = System.currentTimeMillis()
                            writeCache(OutageJsonParser.encodeCacheJson(enriched))
                            prefs.setApiSchedulesEtag(
                                response.etag ?: enriched.dataHash?.let { "\"$it\"" }
                            )
                            val dataChanged = !enriched.dataHash.isNullOrBlank() &&
                                enriched.dataHash != cached?.dataHash
                            if (!enriched.scheduleHash.isNullOrBlank() &&
                                (prefs.getApiCurrentEtag().isNullOrBlank() || dataChanged)
                            ) {
                                prefs.setApiCurrentEtag("\"${enriched.scheduleHash}\"")
                            }
                            prefs.setLastScheduleHash(enriched.scheduleHash)
                            prefs.setLastDataHash(enriched.dataHash)
                            saveNewerServerTimestamp(enriched.lastUpdated)
                            prefs.setLastAppSyncMs(nowMs)
                            return@withLock FetchResult(
                                feed = enriched,
                                isFromCache = false,
                                syncedAtMs = nowMs
                            )
                        }
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                lastError = e.localizedMessage ?: e.javaClass.simpleName
            }

            // Step 2: Lightweight fallback to /api/current merged with cached history
            try {
                val currentRes = downloadWithEtag(CURRENT_URL, etag = null)
                if (currentRes is HttpResult.Body) {
                    val current = OutageJsonParser.parseCurrentResponse(currentRes.text)
                    val merged = mergeCurrentIntoCache(current, cached)
                    if (merged.schedules.isNotEmpty()) {
                        val enriched = enrichActiveDayRevisions(merged, persistIfChanged = false)
                        val nowMs = System.currentTimeMillis()
                        writeCache(OutageJsonParser.encodeCacheJson(enriched))
                        prefs.setApiSchedulesEtag(null)
                        prefs.setApiCurrentEtag(
                            currentRes.etag ?: current.stateHash?.let { "\"$it\"" }
                        )
                        prefs.setLastScheduleHash(enriched.scheduleHash)
                        prefs.setLastDataHash(enriched.dataHash)
                        saveNewerServerTimestamp(enriched.lastUpdated)
                        prefs.setLastAppSyncMs(nowMs)
                        return@withLock FetchResult(
                            feed = enriched,
                            isFromCache = false,
                            syncedAtMs = nowMs
                        )
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                lastError = e.localizedMessage ?: e.javaClass.simpleName
            }

            return@withLock offlineFallback(cached, lastError)
        }
    }

    /**
     * Lightweight background sync for `SyncScheduleWorker` (~1.5–2 KB or 0 B on 304):
     * Polls `GET /api/current` with `ETag` (`stateHash`), merges into local cache,
     * and fetches `GET /api/schedules/:date` ONLY if today/tomorrow has an unloaded `revisionCount > 1`.
     */
    suspend fun fetchCurrentFeed(): FetchResult = withContext(Dispatchers.IO) {
        val initialCached = readCache()
        if (initialCached == null) {
            return@withContext fetchFeed(force = true)
        }

        syncMutex.withLock {
            val cached = readCache() ?: return@withLock offlineFallback(null, null)
            var lastError: String? = null

            try {
                when (val res = downloadWithEtag(CURRENT_URL, prefs.getApiCurrentEtag())) {
                    is HttpResult.NotModified -> {
                        val nowMs = System.currentTimeMillis()
                        val enriched = enrichActiveDayRevisions(cached, persistIfChanged = true)
                        prefs.setLastAppSyncMs(nowMs)
                        return@withLock FetchResult(
                            feed = enriched,
                            isFromCache = false,
                            syncedAtMs = nowMs
                        )
                    }
                    is HttpResult.Body -> {
                        val current = OutageJsonParser.parseCurrentResponse(res.text)
                        val merged = mergeCurrentIntoCache(current, cached)
                        if (merged.schedules.isNotEmpty()) {
                            val enriched = enrichActiveDayRevisions(merged, persistIfChanged = false)
                            val nowMs = System.currentTimeMillis()
                            val hasFullHistory = !prefs.getApiSchedulesEtag().isNullOrBlank() &&
                                current.availableDates.isNotEmpty() &&
                                current.availableDates.all { enriched.schedules.containsKey(it) }
                            if (hasFullHistory && !current.dataHash.isNullOrBlank()) {
                                prefs.setApiSchedulesEtag("\"${current.dataHash}\"")
                            } else if (!current.dataHash.isNullOrBlank() && current.dataHash != cached.dataHash) {
                                prefs.setApiSchedulesEtag(null)
                            }
                            writeCache(OutageJsonParser.encodeCacheJson(enriched))
                            prefs.setApiCurrentEtag(
                                res.etag ?: current.stateHash?.let { "\"$it\"" }
                            )
                            prefs.setLastScheduleHash(enriched.scheduleHash)
                            prefs.setLastDataHash(enriched.dataHash)
                            saveNewerServerTimestamp(enriched.lastUpdated)
                            prefs.setLastAppSyncMs(nowMs)
                            return@withLock FetchResult(
                                feed = enriched,
                                isFromCache = false,
                                syncedAtMs = nowMs
                            )
                        }
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                lastError = e.localizedMessage ?: e.javaClass.simpleName
            }

            return@withLock offlineFallback(cached, lastError)
        }
    }

    /**
     * Lazy-loads full revision history (`GET /api/schedules/:date`) for a specific date
     * (e.g. a past day in History), persists it into the local cache, and returns the updated feed.
     */
    suspend fun fetchDayWithRevisions(date: String): OutagesFeed? = withContext(Dispatchers.IO) {
        syncMutex.withLock {
            val cached = readCache()
            val existingDay = cached?.schedules?.get(date)
            if (existingDay != null && (existingDay.revisionsLoaded || existingDay.previousSchedules.isNotEmpty())) {
                return@withLock cached
            }

            val detailedDay = fetchDayDetailInternal(date) ?: return@withLock null
            val currentCached = readCache() ?: OutagesFeed(
                source = "",
                lastUpdated = "",
                availableDates = listOf(detailedDay.date),
                schedules = mapOf(detailedDay.date to detailedDay)
            )

            val updatedSchedules = LinkedHashMap(currentCached.schedules)
            updatedSchedules[detailedDay.date] = detailedDay
            val updatedDates = if (currentCached.availableDates.contains(detailedDay.date)) {
                currentCached.availableDates
            } else {
                (currentCached.availableDates + detailedDay.date).sortedDescending()
            }

            val updatedFeed = currentCached.copy(
                availableDates = updatedDates,
                schedules = updatedSchedules
            )
            writeCache(OutageJsonParser.encodeCacheJson(updatedFeed))
            updatedFeed
        }
    }

    /**
     * Fetches the live Cron check timestamp (`lastCheckedAt`) from `GET /health` (~177 B).
     * Called on-demand only when the user opens Settings so background polling stays minimal.
     */
    suspend fun fetchServerLastCheckedIso(): String? = withContext(Dispatchers.IO) {
        try {
            val res = downloadWithEtag(HEALTH_URL, etag = null)
            if (res is HttpResult.Body) {
                val iso = OutageJsonParser.parseHealthLastChecked(res.text)
                if (!iso.isNullOrBlank()) {
                    saveNewerServerTimestamp(iso)
                    return@withContext iso
                }
            }
            null
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            null
        }
    }

    private fun saveNewerServerTimestamp(candidateIso: String?) {
        if (candidateIso.isNullOrBlank()) return
        val existing = prefs.getLastServerUpdatedIso()
        if (existing.isNullOrBlank()) {
            prefs.setLastServerUpdatedIso(candidateIso)
            return
        }
        val candidateInstant = runCatching { OffsetDateTime.parse(candidateIso).toInstant() }.getOrNull()
        val existingInstant = runCatching { OffsetDateTime.parse(existing).toInstant() }.getOrNull()
        if (candidateInstant == null || existingInstant == null || !candidateInstant.isBefore(existingInstant)) {
            prefs.setLastServerUpdatedIso(candidateIso)
        }
    }

    private fun mergePreservingCachedRevisions(
        fresh: OutagesFeed,
        cached: OutagesFeed?
    ): OutagesFeed {
        if (cached == null) return fresh
        val mergedSchedules = linkedMapOf<String, DaySchedule>()
        for ((date, newDay) in fresh.schedules) {
            val oldDay = cached.schedules[date]
            mergedSchedules[date] = mergeDayPreservingRevisions(newDay, oldDay)
        }
        return fresh.copy(schedules = mergedSchedules)
    }

    private fun mergeCurrentIntoCache(
        current: ParsedCurrentPayload,
        cached: OutagesFeed?
    ): OutagesFeed {
        val merged = linkedMapOf<String, DaySchedule>()
        cached?.schedules?.forEach { (k, v) -> merged[k] = v }

        if (current.todayDay != null) {
            val date = current.todayDay.date
            merged[date] = mergeDayPreservingRevisions(current.todayDay, cached?.schedules?.get(date))
        } else if (current.todayStatus == OutageJsonParser.STATUS_UNAVAILABLE && current.todayDate != null) {
            merged.remove(current.todayDate)
        }

        if (current.tomorrowDay != null) {
            val date = current.tomorrowDay.date
            merged[date] = mergeDayPreservingRevisions(current.tomorrowDay, cached?.schedules?.get(date))
        } else if (current.tomorrowStatus == OutageJsonParser.STATUS_UNAVAILABLE && current.tomorrowDate != null) {
            merged.remove(current.tomorrowDate)
        }

        val sortedDates = if (current.availableDates.isNotEmpty()) {
            (current.availableDates + merged.keys).distinct()
                .filter { merged.containsKey(it) }
                .sortedDescending()
                .take(MAX_HISTORY_DAYS)
        } else {
            merged.keys.sortedDescending().take(MAX_HISTORY_DAYS)
        }

        val trimmedSchedules = linkedMapOf<String, DaySchedule>()
        for (d in sortedDates) {
            merged[d]?.let { trimmedSchedules[d] = it }
        }

        return OutagesFeed(
            source = current.source.ifBlank { cached?.source.orEmpty() },
            lastUpdated = current.updatedAt.ifBlank { cached?.lastUpdated.orEmpty() },
            availableDates = sortedDates,
            schedules = trimmedSchedules,
            scheduleHash = current.stateHash ?: cached?.scheduleHash,
            dataHash = current.dataHash ?: cached?.dataHash
        )
    }

    private fun mergeDayPreservingRevisions(
        newDay: DaySchedule,
        oldDay: DaySchedule?
    ): DaySchedule {
        if (oldDay == null || (!oldDay.revisionsLoaded && oldDay.previousSchedules.isEmpty())) {
            return newDay
        }
        if (oldDay.revisionCount == newDay.revisionCount && oldDay.queues == newDay.queues) {
            return newDay.copy(
                previousSchedules = oldDay.previousSchedules,
                changedQueues = oldDay.changedQueues.ifEmpty { newDay.changedQueues },
                revisionsLoaded = true
            )
        }
        return newDay
    }

    /**
     * Automatically loads `GET /api/schedules/:date` for active days (today, tomorrow, latestDate)
     * ONLY when `revisionCount > 1` and revisions for that day have not been loaded yet.
     */
    private fun enrichActiveDayRevisions(
        feed: OutagesFeed,
        persistIfChanged: Boolean
    ): OutagesFeed {
        val activeDates = listOfNotNull(
            TimeUtils.todayDateString(),
            TimeUtils.tomorrowDateString(),
            feed.latestDate
        ).distinct()

        var updatedMap: LinkedHashMap<String, DaySchedule>? = null
        for (date in activeDates) {
            val day = feed.schedules[date] ?: continue
            if (day.revisionCount > 1 && !day.revisionsLoaded && day.previousSchedules.isEmpty()) {
                val detailed = fetchDayDetailInternal(date) ?: continue
                if (updatedMap == null) {
                    updatedMap = LinkedHashMap(feed.schedules)
                }
                updatedMap[date] = detailed
            }
        }

        if (updatedMap == null) return feed
        val enriched = feed.copy(schedules = updatedMap)
        if (persistIfChanged) {
            writeCache(OutageJsonParser.encodeCacheJson(enriched))
        }
        return enriched
    }

    private fun fetchDayDetailInternal(date: String): DaySchedule? {
        if (!ISO_DATE_REGEX.matches(date)) return null
        return try {
            val res = downloadWithEtag(dayDetailUrl(date), etag = null)
            if (res is HttpResult.Body) {
                OutageJsonParser.parseDayDetailResponse(res.text)
            } else {
                null
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            null
        }
    }

    private fun offlineFallback(cached: OutagesFeed?, lastError: String?): FetchResult {
        return if (cached != null) {
            FetchResult(
                feed = cached,
                isFromCache = true,
                syncedAtMs = prefs.getLastAppSyncMs(),
                error = lastError
            )
        } else {
            FetchResult(
                feed = null,
                isFromCache = false,
                syncedAtMs = prefs.getLastAppSyncMs(),
                error = lastError ?: "Помилка мережі"
            )
        }
    }

    private sealed class HttpResult {
        data object NotModified : HttpResult()
        data class Body(val text: String, val etag: String?) : HttpResult()
    }

    private fun downloadWithEtag(urlString: String, etag: String?): HttpResult {
        val url = URL(urlString)
        val connection = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            useCaches = false
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", userAgent)
            if (!etag.isNullOrBlank()) {
                setRequestProperty("If-None-Match", etag)
            }
        }
        try {
            val code = connection.responseCode
            if (code == HttpURLConnection.HTTP_NOT_MODIFIED) {
                return HttpResult.NotModified
            }
            if (code !in 200..299) {
                runCatching { connection.errorStream?.close() }
                throw IOException("HTTP $code")
            }
            val newEtag = connection.getHeaderField("ETag")
            val body = readTextLimited(connection.inputStream, MAX_RESPONSE_BYTES)
            return HttpResult.Body(text = body, etag = newEtag)
        } finally {
            connection.disconnect()
        }
    }

    private fun readTextLimited(stream: InputStream, maxBytes: Int): String {
        stream.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8 * 1024)
            var total = 0
            while (true) {
                val read = input.read(buf)
                if (read == -1) break
                total += read
                if (total > maxBytes) {
                    throw IOException("Response exceeds $maxBytes bytes")
                }
                out.write(buf, 0, read)
            }
            return out.toString(Charsets.UTF_8.name())
        }
    }

    private fun readCache(): OutagesFeed? = synchronized(cacheLock) {
        if (legacyCacheFile.exists()) {
            runCatching { legacyCacheFile.delete() }
            prefs.cleanupLegacySyncPrefs()
        }
        if (!cacheFile.exists()) return null
        return try {
            val raw = cacheFile.readText(Charsets.UTF_8)
            OutageJsonParser.parseCacheJson(raw)
        } catch (_: Exception) {
            null
        }
    }

    private fun writeCache(rawJson: String) = synchronized(cacheLock) {
        try {
            tempCacheFile.writeText(rawJson, Charsets.UTF_8)
            if (!tempCacheFile.renameTo(cacheFile)) {
                tempCacheFile.copyTo(cacheFile, overwrite = true)
                tempCacheFile.delete()
            }
        } catch (_: Exception) {
            // Ignore cache write errors
        }
    }
}
