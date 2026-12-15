package com.frankov_dev.khmlight.notifications

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.frankov_dev.khmlight.data.OutageRepository
import com.frankov_dev.khmlight.data.PrefsManager
import com.frankov_dev.khmlight.data.SavedLocationCodec
import com.frankov_dev.khmlight.widget.WidgetUpdater
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class OutageAlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        val appCtx = context.applicationContext
        val type = intent.getStringExtra(OutageAlarmScheduler.EXTRA_ALARM_TYPE)
        val queueIds = intent.getStringArrayListExtra(OutageAlarmScheduler.EXTRA_QUEUE_IDS).orEmpty()
        val eventTimes = intent.getStringArrayListExtra(OutageAlarmScheduler.EXTRA_EVENT_TIMES).orEmpty()
        val intervalEnds = intent.getStringArrayListExtra(OutageAlarmScheduler.EXTRA_INTERVAL_ENDS).orEmpty()
        val eventEpochs = intent.getLongArrayExtra(OutageAlarmScheduler.EXTRA_EVENT_EPOCHS)
        val leadMinutes = intent.getIntExtra(OutageAlarmScheduler.EXTRA_LEAD_MINUTES, 15)
        val nowMs = System.currentTimeMillis()

        receiverScope.launch {
            try {
                val prefs = PrefsManager(appCtx)
                val enabledLocations = prefs.getSavedLocations().filter { it.notifyEnabled }
                val enabledQueues = enabledLocations.map { it.queueId }.toSet()

                for (i in queueIds.indices) {
                    val queueId = queueIds[i]
                    if (queueId !in enabledQueues) continue
                    val eventTime = eventTimes.getOrNull(i).orEmpty()
                    val intervalEnd = intervalEnds.getOrNull(i).orEmpty()
                    val eventEpochMs = eventEpochs?.getOrNull(i) ?: -1L
                    val effectiveLeadMinutes = ScheduleChangeDetector.computeEffectiveLeadMinutes(
                        eventEpochMs = eventEpochMs,
                        nowEpochMs = nowMs,
                        fallbackLeadMinutes = leadMinutes
                    ) ?: continue
                    val label = SavedLocationCodec.formatQuotedLabel(enabledLocations, queueId)

                    when (type) {
                        OutageAlarmScheduler.TYPE_OUTAGE_WARNING -> {
                            if (prefs.isNotifyOutageEnabled()) {
                                NotificationHelper.showOutageWarning(
                                    context = appCtx,
                                    queueId = queueId,
                                    locationLabel = label,
                                    leadMinutes = effectiveLeadMinutes,
                                    startTime = eventTime,
                                    endTime = intervalEnd
                                )
                            }
                        }
                        OutageAlarmScheduler.TYPE_POWER_ON_WARNING -> {
                            if (prefs.isNotifyPowerOnEnabled()) {
                                NotificationHelper.showPowerOnWarning(
                                    context = appCtx,
                                    queueId = queueId,
                                    locationLabel = label,
                                    leadMinutes = effectiveLeadMinutes,
                                    endTime = eventTime
                                )
                            }
                        }
                    }
                }

                val feed = OutageRepository(appCtx).loadCachedFeed().first
                WidgetUpdater.updateAllWidgetsSuspend(appCtx, feed)
                // Advance effective "now" by 45s so an alarm delivered slightly early cannot re-schedule itself
                OutageAlarmScheduler.schedule(appCtx, feed, nowOffsetSeconds = 45L)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private val receiverScope = CoroutineScope(
            SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, _ -> }
        )
    }
}
