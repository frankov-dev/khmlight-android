package com.frankov_dev.khmlight.notifications

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.frankov_dev.khmlight.data.OutageRepository
import com.frankov_dev.khmlight.widget.WidgetUpdater
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED ||
            action == Intent.ACTION_TIME_CHANGED ||
            action == Intent.ACTION_TIMEZONE_CHANGED
        ) {
            val pending = goAsync()
            val appCtx = context.applicationContext
            if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
                BackgroundWorkScheduler.ensureScheduled(appCtx)
            }
            receiverScope.launch {
                try {
                    val feed = OutageRepository(appCtx).loadCachedFeed().first
                    OutageAlarmScheduler.schedule(appCtx, feed)
                    WidgetUpdater.updateAllWidgetsSuspend(appCtx, feed)
                } finally {
                    pending.finish()
                }
            }
        }
    }

    companion object {
        private val receiverScope = CoroutineScope(
            SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, _ -> }
        )
    }
}
