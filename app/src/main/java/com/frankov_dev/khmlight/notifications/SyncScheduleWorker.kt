package com.frankov_dev.khmlight.notifications

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.frankov_dev.khmlight.data.OutageRepository
import com.frankov_dev.khmlight.data.PrefsManager
import com.frankov_dev.khmlight.data.SavedLocationCodec
import com.frankov_dev.khmlight.widget.WidgetUpdater

class SyncScheduleWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        val repo = OutageRepository(applicationContext)
        val prefs = PrefsManager(applicationContext)

        val oldFeed = repo.loadCachedFeed().first
        val fetchResult = repo.fetchCurrentFeed()
        val newFeed = fetchResult.feed ?: return Result.retry()

        val enabledLocations = prefs.getSavedLocations().filter { it.notifyEnabled }
        if (enabledLocations.isNotEmpty() && prefs.isNotifyScheduleChangeEnabled()) {
            val notifyQueues = enabledLocations.map { it.queueId }.distinct()
            val hasPermission = NotificationHelper.hasNotificationPermission(applicationContext)
            val quietHoursNow = NotificationHelper.isQuietHoursActiveNow(applicationContext)
            for (queueId in notifyQueues) {
                val label = SavedLocationCodec.formatQuotedLabel(enabledLocations, queueId)
                val changes = ScheduleChangeDetector.detectChanges(
                    oldFeed = oldFeed,
                    newFeed = newFeed,
                    queueId = queueId,
                    lastNotifiedTodaySig = prefs.getLastNotifiedTodaySignature(queueId),
                    lastNotifiedTomorrowSig = prefs.getLastNotifiedTomorrowSignature(queueId),
                    pendingTodaySig = prefs.getPendingTodaySignature(queueId),
                    pendingTomorrowSig = prefs.getPendingTomorrowSignature(queueId)
                )
                for (change in changes) {
                    when (change) {
                        is ScheduleChangeEvent.TodayChanged -> {
                            val sig = ScheduleChangeDetector.buildSignature(
                                change.date,
                                change.queueId,
                                change.intervals
                            )
                            val deltaLabel = if (!change.isFirstPublication) {
                                newFeed.schedules[change.date]
                                    ?.computeQueueDiff(change.queueId)
                                    ?.formatDeltaShort()
                                    ?.takeIf { it.isNotBlank() }
                            } else {
                                null
                            }
                            val posted = NotificationHelper.showTodayScheduleChanged(
                                context = applicationContext,
                                queueId = change.queueId,
                                locationLabel = label,
                                intervals = change.intervals,
                                totalHoursOff = change.totalHoursOff,
                                deltaLabel = deltaLabel,
                                isFirstPublication = change.isFirstPublication
                            )
                            if (posted) {
                                prefs.setLastNotifiedTodaySignature(queueId, sig)
                            } else if (hasPermission && quietHoursNow) {
                                prefs.setPendingTodaySignature(queueId, sig)
                            }
                        }
                        is ScheduleChangeEvent.TomorrowPublished -> {
                            val sig = ScheduleChangeDetector.buildSignature(
                                change.date,
                                change.queueId,
                                change.intervals
                            )
                            val posted = NotificationHelper.showTomorrowSchedulePublished(
                                context = applicationContext,
                                queueId = change.queueId,
                                locationLabel = label,
                                intervals = change.intervals,
                                totalHoursOff = change.totalHoursOff
                            )
                            if (posted) {
                                prefs.setLastNotifiedTomorrowSignature(queueId, sig)
                            } else if (hasPermission && quietHoursNow) {
                                prefs.setPendingTomorrowSignature(queueId, sig)
                            }
                        }
                    }
                }
            }
        }

        WidgetUpdater.updateAllWidgetsSuspend(applicationContext, newFeed)
        OutageAlarmScheduler.schedule(applicationContext, newFeed)

        return Result.success()
    }
}
