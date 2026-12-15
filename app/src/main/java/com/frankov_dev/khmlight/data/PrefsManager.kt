package com.frankov_dev.khmlight.data

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate
import com.frankov_dev.khmlight.notifications.ScheduleChangeDetector
import com.frankov_dev.khmlight.util.TimeUtils
import org.json.JSONObject
import java.io.File

class PrefsManager(context: Context) {

    private val appContext = context.applicationContext
    // Backed up in Google Cloud Backup (user preferences only: locations, theme, notification toggles)
    private val prefs = appContext.getSharedPreferences("khmlight_prefs", Context.MODE_PRIVATE)
    // Excluded from backup: device-local sync ETags, timestamps, permission flags, notification signatures
    private val devicePrefs = appContext.getSharedPreferences("khmlight_device_state", Context.MODE_PRIVATE)

    init {
        migrateDeviceStateIfNeeded()
    }

    private fun migrateDeviceStateIfNeeded() {
        if (deviceStateMigrated) return
        synchronized(migrationLock) {
            if (deviceStateMigrated) return
            if (!devicePrefs.getBoolean(KEY_DEVICE_STATE_MIGRATED, false)) {
                val isInPlaceUpgrade = File(appContext.filesDir, "outages_cache_v2.json").exists()
                val devEdit = devicePrefs.edit()
                val userEdit = prefs.edit()

                val longKeys = listOf(KEY_LAST_APP_SYNC_MS, KEY_LAST_UPDATE_CHECK_MS)
                for (k in longKeys) {
                    if (prefs.contains(k)) {
                        if (isInPlaceUpgrade) devEdit.putLong(k, prefs.getLong(k, -1L))
                        userEdit.remove(k)
                    }
                }

                val boolKeys = listOf(KEY_NOTIF_PERM_REQUESTED)
                for (k in boolKeys) {
                    if (prefs.contains(k)) {
                        if (isInPlaceUpgrade) devEdit.putBoolean(k, prefs.getBoolean(k, false))
                        userEdit.remove(k)
                    }
                }

                val stringKeys = listOf(
                    KEY_API_SCHEDULES_ETAG,
                    KEY_API_CURRENT_ETAG,
                    KEY_LAST_SCHEDULE_HASH,
                    KEY_LAST_DATA_HASH,
                    KEY_LAST_SERVER_UPDATED,
                    KEY_LAST_NOTIFIED_TODAY_SIG,
                    KEY_LAST_NOTIFIED_TOMORROW_SIG,
                    KEY_LAST_NOTIFIED_TODAY_MAP,
                    KEY_LAST_NOTIFIED_TOMORROW_MAP,
                    KEY_PENDING_TODAY_MAP,
                    KEY_PENDING_TOMORROW_MAP
                )
                for (k in stringKeys) {
                    if (prefs.contains(k)) {
                        if (isInPlaceUpgrade) {
                            prefs.getString(k, null)?.let { devEdit.putString(k, it) }
                        }
                        userEdit.remove(k)
                    }
                }

                devEdit.putBoolean(KEY_DEVICE_STATE_MIGRATED, true).apply()
                userEdit.apply()
            }
            deviceStateMigrated = true
        }
    }

    /**
     * Returns all user saved locations in display order.
     * Automatically migrates legacy single `selected_queue` on first read.
     */
    fun getSavedLocations(): List<SavedLocation> {
        val raw = prefs.getString(KEY_SAVED_LOCATIONS, null)
        if (raw != null) {
            return SavedLocationCodec.decode(raw)
        }

        // One-time seamless migration from v1.0 single queue
        val legacyQueue = prefs.getString(KEY_SELECTED_QUEUE, null)?.trim()
        if (!legacyQueue.isNullOrEmpty()) {
            val migrated = listOf(
                SavedLocation(
                    id = "loc_migrated",
                    name = LocationIcon.HOME.titleUk,
                    queueId = legacyQueue,
                    icon = LocationIcon.HOME,
                    notifyEnabled = true
                )
            )
            saveLocations(migrated)
            return migrated
        }
        return emptyList()
    }

    fun saveLocations(locations: List<SavedLocation>) {
        val trimmed = locations.take(SavedLocationCodec.MAX_LOCATIONS)
        val primaryQueue = trimmed.firstOrNull()?.queueId
        prefs.edit().apply {
            putString(KEY_SAVED_LOCATIONS, SavedLocationCodec.encode(trimmed))
            if (primaryQueue != null) {
                putString(KEY_SELECTED_QUEUE, primaryQueue)
            } else {
                remove(KEY_SELECTED_QUEUE)
            }
        }.apply()
    }

    fun upsertLocation(location: SavedLocation): List<SavedLocation> {
        val current = getSavedLocations().toMutableList()
        val idx = current.indexOfFirst { it.id == location.id }
        if (idx >= 0) {
            val prevQueue = current[idx].queueId
            current[idx] = location
            if (prevQueue != location.queueId) {
                clearSignaturesForQueue(location.queueId)
            }
        } else if (current.size < SavedLocationCodec.MAX_LOCATIONS) {
            current.add(location)
        }
        saveLocations(current)
        return current
    }

    fun deleteLocation(locationId: String): List<SavedLocation> {
        val updated = getSavedLocations().filterNot { it.id == locationId }
        saveLocations(updated)
        return updated
    }

    fun setLocationNotifyEnabled(locationId: String, enabled: Boolean): List<SavedLocation> {
        val updated = getSavedLocations().map { loc ->
            if (loc.id == locationId) loc.copy(notifyEnabled = enabled) else loc
        }
        saveLocations(updated)
        return updated
    }

    /**
     * Backward-compatible accessor: returns primary (first) saved location's queueId.
     */
    fun getSelectedQueue(): String? = getSavedLocations().firstOrNull()?.queueId

    /**
     * Backward-compatible setter: updates primary location or creates one if empty.
     */
    fun setSelectedQueue(queueId: String) {
        val current = getSavedLocations().toMutableList()
        if (current.isEmpty()) {
            current.add(
                SavedLocation(
                    name = LocationIcon.HOME.titleUk,
                    queueId = queueId,
                    icon = LocationIcon.HOME,
                    notifyEnabled = true
                )
            )
        } else {
            val first = current[0]
            if (first.queueId != queueId) {
                current[0] = first.copy(queueId = queueId)
                clearSignaturesForQueue(queueId)
            }
        }
        saveLocations(current)
    }

    fun getThemeMode(): Int =
        prefs.getInt(KEY_THEME_MODE, AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)

    fun setThemeMode(mode: Int) {
        prefs.edit().putInt(KEY_THEME_MODE, mode).apply()
    }

    fun isDynamicColorsEnabled(): Boolean = prefs.getBoolean(KEY_DYNAMIC_COLORS, true)

    fun setDynamicColorsEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_DYNAMIC_COLORS, enabled).apply()
    }

    fun isHistoryOnlyMyQueue(): Boolean = prefs.getBoolean(KEY_HISTORY_ONLY_MY, true)

    fun setHistoryOnlyMyQueue(onlyMy: Boolean) {
        prefs.edit().putBoolean(KEY_HISTORY_ONLY_MY, onlyMy).apply()
    }

    /**
     * Returns saved history filter location ID, or null if "All Queues" is selected.
     */
    fun getHistoryFilterLocationId(): String? {
        val raw = prefs.getString(KEY_HISTORY_FILTER_LOC_ID, null)
        if (raw == HISTORY_FILTER_ALL) return null
        val locations = getSavedLocations()
        if (raw != null && locations.any { it.id == raw }) return raw
        return if (isHistoryOnlyMyQueue()) locations.firstOrNull()?.id else null
    }

    fun setHistoryFilterLocationId(locationId: String?) {
        prefs.edit().apply {
            if (locationId == null) {
                putString(KEY_HISTORY_FILTER_LOC_ID, HISTORY_FILTER_ALL)
                putBoolean(KEY_HISTORY_ONLY_MY, false)
            } else {
                putString(KEY_HISTORY_FILTER_LOC_ID, locationId)
                putBoolean(KEY_HISTORY_ONLY_MY, true)
            }
        }.apply()
    }

    fun getLastAppSyncMs(): Long? {
        val v = devicePrefs.getLong(KEY_LAST_APP_SYNC_MS, -1L)
        return if (v > 0L) v else null
    }

    fun setLastAppSyncMs(epochMs: Long) {
        devicePrefs.edit().putLong(KEY_LAST_APP_SYNC_MS, epochMs).apply()
    }

    fun getApiSchedulesEtag(): String? = devicePrefs.getString(KEY_API_SCHEDULES_ETAG, null)

    fun setApiSchedulesEtag(etag: String?) {
        devicePrefs.edit().apply {
            if (etag.isNullOrBlank()) remove(KEY_API_SCHEDULES_ETAG)
            else putString(KEY_API_SCHEDULES_ETAG, etag)
        }.apply()
    }

    fun getApiCurrentEtag(): String? = devicePrefs.getString(KEY_API_CURRENT_ETAG, null)

    fun setApiCurrentEtag(etag: String?) {
        devicePrefs.edit().apply {
            if (etag.isNullOrBlank()) remove(KEY_API_CURRENT_ETAG)
            else putString(KEY_API_CURRENT_ETAG, etag)
        }.apply()
    }

    fun getLastScheduleHash(): String? = devicePrefs.getString(KEY_LAST_SCHEDULE_HASH, null)

    fun setLastScheduleHash(hash: String?) {
        devicePrefs.edit().apply {
            if (hash.isNullOrBlank()) remove(KEY_LAST_SCHEDULE_HASH) else putString(KEY_LAST_SCHEDULE_HASH, hash)
        }.apply()
    }

    fun getLastDataHash(): String? = devicePrefs.getString(KEY_LAST_DATA_HASH, null)

    fun setLastDataHash(hash: String?) {
        devicePrefs.edit().apply {
            if (hash.isNullOrBlank()) remove(KEY_LAST_DATA_HASH) else putString(KEY_LAST_DATA_HASH, hash)
        }.apply()
    }

    fun cleanupLegacySyncPrefs() {
        prefs.edit()
            .remove("last_outages_etag")
            .remove("last_status_etag")
            .remove("last_schedule_hash")
            .apply()
    }

    fun getLastServerUpdatedIso(): String? = devicePrefs.getString(KEY_LAST_SERVER_UPDATED, null)

    fun setLastServerUpdatedIso(iso: String?) {
        devicePrefs.edit().apply {
            if (iso.isNullOrBlank()) remove(KEY_LAST_SERVER_UPDATED)
            else putString(KEY_LAST_SERVER_UPDATED, iso)
        }.apply()
    }

    fun getLastUpdateCheckMs(): Long? {
        val v = devicePrefs.getLong(KEY_LAST_UPDATE_CHECK_MS, -1L)
        return if (v > 0L) v else null
    }

    fun setLastUpdateCheckMs(epochMs: Long) {
        devicePrefs.edit().putLong(KEY_LAST_UPDATE_CHECK_MS, epochMs).apply()
    }

    fun getSkippedUpdateVersion(): String? = prefs.getString(KEY_SKIPPED_UPDATE_VERSION, null)

    fun setSkippedUpdateVersion(version: String?) {
        prefs.edit().apply {
            if (version.isNullOrBlank()) remove(KEY_SKIPPED_UPDATE_VERSION)
            else putString(KEY_SKIPPED_UPDATE_VERSION, version)
        }.apply()
    }

    // Global Notification preferences
    fun isNotifyOutageEnabled(): Boolean = prefs.getBoolean(KEY_NOTIFY_OUTAGE, true)

    fun setNotifyOutageEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_NOTIFY_OUTAGE, enabled).apply()
    }

    fun isNotifyPowerOnEnabled(): Boolean = prefs.getBoolean(KEY_NOTIFY_POWER_ON, true)

    fun setNotifyPowerOnEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_NOTIFY_POWER_ON, enabled).apply()
    }

    fun isNotifyScheduleChangeEnabled(): Boolean = prefs.getBoolean(KEY_NOTIFY_SCHEDULE_CHANGE, true)

    fun setNotifyScheduleChangeEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_NOTIFY_SCHEDULE_CHANGE, enabled).apply()
    }

    fun getLeadTimeMinutes(): Int = prefs.getInt(KEY_LEAD_TIME_MINUTES, 15)

    fun setLeadTimeMinutes(minutes: Int) {
        prefs.edit().putInt(KEY_LEAD_TIME_MINUTES, minutes).apply()
    }

    fun isQuietHoursEnabled(): Boolean = prefs.getBoolean(KEY_QUIET_HOURS, false)

    fun setQuietHoursEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_QUIET_HOURS, enabled).apply()
    }

    fun hasRequestedNotificationPermission(): Boolean =
        devicePrefs.getBoolean(KEY_NOTIF_PERM_REQUESTED, false)

    fun markNotificationPermissionRequested() {
        devicePrefs.edit().putBoolean(KEY_NOTIF_PERM_REQUESTED, true).apply()
    }

    fun seedSeenSignatures(feed: OutagesFeed) {
        val notifyQueues = getSavedLocations()
            .filter { it.notifyEnabled }
            .map { it.queueId }
            .distinct()
        val today = TimeUtils.todayDateString()
        val tomorrow = TimeUtils.tomorrowDateString()
        for (queueId in notifyQueues) {
            feed.schedules[today]?.queues?.get(queueId)?.let { q ->
                setLastNotifiedTodaySignature(
                    queueId,
                    ScheduleChangeDetector.buildSignature(today, queueId, q.intervals)
                )
            }
            feed.schedules[tomorrow]?.queues?.get(queueId)?.let { q ->
                setLastNotifiedTomorrowSignature(
                    queueId,
                    ScheduleChangeDetector.buildSignature(tomorrow, queueId, q.intervals)
                )
            }
        }
    }

    // Per-queue change signatures for multi-location schedule change notifications
    fun getLastNotifiedTodaySignature(queueId: String): String? = synchronized(sigMapLock) {
        val map = readSigMap(KEY_LAST_NOTIFIED_TODAY_MAP)
        map[queueId] ?: devicePrefs.getString(KEY_LAST_NOTIFIED_TODAY_SIG, null)
            ?.takeIf { it.contains("|$queueId|") }
    }

    fun setLastNotifiedTodaySignature(queueId: String, sig: String) = synchronized(sigMapLock) {
        val map = readSigMap(KEY_LAST_NOTIFIED_TODAY_MAP)
        map[queueId] = sig
        writeSigMap(KEY_LAST_NOTIFIED_TODAY_MAP, map)
        removeFromSigMap(KEY_PENDING_TODAY_MAP, queueId)
        val pendingTomorrow = readSigMap(KEY_PENDING_TOMORROW_MAP)[queueId]
        val datePrefix = sig.substringBefore('|') + "|$queueId|"
        if (pendingTomorrow != null && pendingTomorrow.startsWith(datePrefix)) {
            removeFromSigMap(KEY_PENDING_TOMORROW_MAP, queueId)
        }
    }

    fun getLastNotifiedTomorrowSignature(queueId: String): String? = synchronized(sigMapLock) {
        val map = readSigMap(KEY_LAST_NOTIFIED_TOMORROW_MAP)
        map[queueId] ?: devicePrefs.getString(KEY_LAST_NOTIFIED_TOMORROW_SIG, null)
            ?.takeIf { it.contains("|$queueId|") }
    }

    fun setLastNotifiedTomorrowSignature(queueId: String, sig: String) = synchronized(sigMapLock) {
        val map = readSigMap(KEY_LAST_NOTIFIED_TOMORROW_MAP)
        map[queueId] = sig
        writeSigMap(KEY_LAST_NOTIFIED_TOMORROW_MAP, map)
        removeFromSigMap(KEY_PENDING_TOMORROW_MAP, queueId)
    }

    fun getPendingTodaySignature(queueId: String): String? = synchronized(sigMapLock) {
        readSigMap(KEY_PENDING_TODAY_MAP)[queueId]
    }

    fun setPendingTodaySignature(queueId: String, sig: String) = synchronized(sigMapLock) {
        val map = readSigMap(KEY_PENDING_TODAY_MAP)
        map[queueId] = sig
        writeSigMap(KEY_PENDING_TODAY_MAP, map)
    }

    fun getPendingTomorrowSignature(queueId: String): String? = synchronized(sigMapLock) {
        readSigMap(KEY_PENDING_TOMORROW_MAP)[queueId]
    }

    fun setPendingTomorrowSignature(queueId: String, sig: String) = synchronized(sigMapLock) {
        val map = readSigMap(KEY_PENDING_TOMORROW_MAP)
        map[queueId] = sig
        writeSigMap(KEY_PENDING_TOMORROW_MAP, map)
    }

    private fun clearSignaturesForQueue(queueId: String) = synchronized(sigMapLock) {
        removeFromSigMap(KEY_LAST_NOTIFIED_TODAY_MAP, queueId)
        removeFromSigMap(KEY_LAST_NOTIFIED_TOMORROW_MAP, queueId)
        removeFromSigMap(KEY_PENDING_TODAY_MAP, queueId)
        removeFromSigMap(KEY_PENDING_TOMORROW_MAP, queueId)
    }

    private fun removeFromSigMap(key: String, queueId: String) {
        val map = readSigMap(key)
        if (map.remove(queueId) != null) {
            writeSigMap(key, map)
        }
    }

    private fun readSigMap(key: String): MutableMap<String, String> {
        val raw = devicePrefs.getString(key, null) ?: return mutableMapOf()
        return try {
            val obj = JSONObject(raw)
            val result = mutableMapOf<String, String>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                result[k] = obj.optString(k, "")
            }
            result
        } catch (_: Exception) {
            mutableMapOf()
        }
    }

    private fun writeSigMap(key: String, map: Map<String, String>) {
        val obj = JSONObject()
        for ((k, v) in map) obj.put(k, v)
        devicePrefs.edit().putString(key, obj.toString()).apply()
    }

    companion object {
        private val sigMapLock = Any()
        private val migrationLock = Any()
        @Volatile
        private var deviceStateMigrated = false
        private const val KEY_DEVICE_STATE_MIGRATED = "device_state_migrated_v1"

        private const val KEY_SELECTED_QUEUE = "selected_queue"
        private const val KEY_SAVED_LOCATIONS = "saved_locations_v1"
        private const val KEY_THEME_MODE = "theme_mode"
        private const val KEY_DYNAMIC_COLORS = "dynamic_colors_enabled"
        private const val KEY_HISTORY_ONLY_MY = "history_only_my"
        private const val KEY_HISTORY_FILTER_LOC_ID = "history_filter_loc_id"
        private const val HISTORY_FILTER_ALL = "__ALL__"
        private const val KEY_LAST_APP_SYNC_MS = "last_app_sync_ms"
        private const val KEY_API_SCHEDULES_ETAG = "api_schedules_etag_v2"
        private const val KEY_API_CURRENT_ETAG = "api_current_etag_v2"
        private const val KEY_LAST_SCHEDULE_HASH = "api_state_hash_v2"
        private const val KEY_LAST_DATA_HASH = "api_data_hash_v2"
        private const val KEY_LAST_SERVER_UPDATED = "last_server_updated_iso"
        private const val KEY_LAST_UPDATE_CHECK_MS = "last_update_check_ms"
        private const val KEY_SKIPPED_UPDATE_VERSION = "skipped_update_version"

        private const val KEY_NOTIFY_OUTAGE = "notify_outage_enabled"
        private const val KEY_NOTIFY_POWER_ON = "notify_power_on_enabled"
        private const val KEY_NOTIFY_SCHEDULE_CHANGE = "notify_schedule_change_enabled"
        private const val KEY_LEAD_TIME_MINUTES = "notify_lead_time_minutes"
        private const val KEY_QUIET_HOURS = "notify_quiet_hours_enabled"
        private const val KEY_NOTIF_PERM_REQUESTED = "notif_perm_requested"
        private const val KEY_LAST_NOTIFIED_TODAY_SIG = "last_notified_today_sig"
        private const val KEY_LAST_NOTIFIED_TOMORROW_SIG = "last_notified_tomorrow_sig"
        private const val KEY_LAST_NOTIFIED_TODAY_MAP = "last_notified_today_map_v1"
        private const val KEY_LAST_NOTIFIED_TOMORROW_MAP = "last_notified_tomorrow_map_v1"
        private const val KEY_PENDING_TODAY_MAP = "pending_today_map_v1"
        private const val KEY_PENDING_TOMORROW_MAP = "pending_tomorrow_map_v1"
    }
}
