package com.frankov_dev.khmlight.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.SizeF
import android.widget.RemoteViews
import com.frankov_dev.khmlight.MainActivity
import com.frankov_dev.khmlight.R
import com.frankov_dev.khmlight.data.OutageRepository
import com.frankov_dev.khmlight.data.OutagesFeed
import com.frankov_dev.khmlight.data.PrefsManager
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

object WidgetUpdater {

    private val updaterScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, _ -> }
    )

    private val providerEntries = listOf(
        WidgetKind.W1X1 to Widget1x1Provider::class.java,
        WidgetKind.W1X4 to Widget1x4Provider::class.java,
        WidgetKind.W2X2 to Widget2x2Provider::class.java,
        WidgetKind.W4X2 to Widget4x2Provider::class.java
    )

    fun updateAllWidgets(context: Context, feedOverride: OutagesFeed? = null) {
        val appCtx = context.applicationContext
        updaterScope.launch {
            updateAllWidgetsSuspend(appCtx, feedOverride)
        }
    }

    suspend fun updateAllWidgetsSuspend(
        context: Context,
        feedOverride: OutagesFeed? = null
    ) = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        val repo = OutageRepository(appCtx)
        val (cached, syncedMs) = repo.loadCachedFeed()
        val feed = feedOverride ?: cached
        updateAllProvidersSync(appCtx, feed, syncedMs)
    }

    fun getActiveWidgetQueues(context: Context): Set<String> {
        val appCtx = context.applicationContext
        val manager = AppWidgetManager.getInstance(appCtx)
        val widgetPrefs = WidgetPrefs(appCtx)
        val appPrefs = PrefsManager(appCtx)
        val savedLocations = appPrefs.getSavedLocations()
        val dynamicAvail = WidgetPaletteResolver.isDynamicColorAvailable()
        val queues = mutableSetOf<String>()

        for ((_, cls) in providerEntries) {
            val ids = runCatching {
                manager.getAppWidgetIds(ComponentName(appCtx, cls))
            }.getOrNull() ?: continue
            for (id in ids) {
                val config = widgetPrefs.getConfig(id, dynamicAvail)
                val matchedLocation = when {
                    config.locationId != null -> savedLocations.firstOrNull { it.id == config.locationId }
                    config.queueOverride == null -> savedLocations.firstOrNull()
                    else -> null
                }
                val qId = matchedLocation?.queueId ?: config.queueOverride ?: appPrefs.getSelectedQueue()
                if (!qId.isNullOrBlank()) {
                    queues.add(qId)
                }
            }
        }
        return queues
    }

    suspend fun updateWidgetsForKind(
        context: Context,
        kind: WidgetKind,
        widgetIds: IntArray,
        fetchFreshIfNoCache: Boolean = true
    ) {
        val appCtx = context.applicationContext
        val repo = OutageRepository(appCtx)
        var (feed, syncMs) = repo.loadCachedFeed()
        if (feed == null && fetchFreshIfNoCache) {
            val res = repo.fetchFeed()
            feed = res.feed
            syncMs = res.syncedAtMs ?: syncMs
        }
        val manager = AppWidgetManager.getInstance(appCtx)
        for (id in widgetIds) {
            runCatching {
                val views = buildRemoteViews(appCtx, manager, kind, id, feed, syncMs)
                manager.updateAppWidget(id, views)
            }
        }
    }

    private fun updateAllProvidersSync(
        context: Context,
        feed: OutagesFeed?,
        lastAppSyncMs: Long?
    ) {
        val manager = AppWidgetManager.getInstance(context)
        for ((kind, cls) in providerEntries) {
            val ids = runCatching {
                manager.getAppWidgetIds(ComponentName(context, cls))
            }.getOrNull() ?: continue
            for (id in ids) {
                runCatching {
                    val views = buildRemoteViews(context, manager, kind, id, feed, lastAppSyncMs)
                    manager.updateAppWidget(id, views)
                }
            }
        }
    }

    private fun buildRemoteViews(
        context: Context,
        manager: AppWidgetManager,
        kind: WidgetKind,
        widgetId: Int,
        feed: OutagesFeed?,
        lastAppSyncMs: Long?
    ): RemoteViews {
        val config = WidgetPrefs(context).getConfig(
            widgetId = widgetId,
            isDynamicAvailable = WidgetPaletteResolver.isDynamicColorAvailable()
        )
        val appPrefs = PrefsManager(context)
        val savedLocations = appPrefs.getSavedLocations()
        val matchedLocation = when {
            config.locationId != null -> savedLocations.firstOrNull { it.id == config.locationId }
            config.queueOverride == null -> savedLocations.firstOrNull()
            else -> null
        }
        val queueId = matchedLocation?.queueId ?: config.queueOverride ?: appPrefs.getSelectedQueue()

        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            context,
            widgetId,
            openIntent,
            pendingIntentFlags()
        )

        val data = WidgetDataResolver.resolve(
            feed = feed,
            queueId = queueId,
            lastAppSyncMs = lastAppSyncMs,
            location = matchedLocation
        )
        val contentDesc =
            "${data.queueBadge} • ${data.statusTitle} • ${data.badgeTimerText} ${data.badgeSubtitle}"

        fun buildSingleSizeViews(widthDp: Int, heightDp: Int, maxDensity: Float): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_canvas_host)
            views.setOnClickPendingIntent(R.id.widgetRoot, openPending)
            val bitmap = KhmWidgetCanvasRenderer.render(
                context = context,
                kind = kind,
                data = data,
                config = config,
                widthDp = widthDp,
                heightDp = heightDp,
                maxDensity = maxDensity
            )
            views.setImageViewBitmap(R.id.ivWidgetCanvas, bitmap)
            views.setContentDescription(R.id.ivWidgetCanvas, contentDesc)
            return views
        }

        val options = manager.getAppWidgetOptions(widgetId)

        // Android 12+: Provide exact RemoteViews per reported launcher SizeF (portrait + landscape + foldable),
        // so exiting a landscape app back to portrait home screen never stretches or squishes the widget.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            @Suppress("DEPRECATION")
            val sizes = options.getParcelableArrayList<SizeF>(
                AppWidgetManager.OPTION_APPWIDGET_SIZES
            )?.filter { it.width > 0f && it.height > 0f }

            if (!sizes.isNullOrEmpty()) {
                val distinctSizes = sizes
                    .distinctBy { "${it.width.toInt()}x${it.height.toInt()}" }
                    .take(4)
                if (distinctSizes.size == 1) {
                    val s = distinctSizes.first()
                    return buildSingleSizeViews(s.width.toInt(), s.height.toInt(), maxDensity = 2.5f)
                }
                val perSizeDensity = when {
                    kind == WidgetKind.W4X2 && distinctSizes.size >= 3 -> 1.5f
                    kind == WidgetKind.W4X2 -> 1.85f
                    distinctSizes.size >= 3 -> 1.75f
                    else -> 2.0f
                }
                val sizeMap = linkedMapOf<SizeF, RemoteViews>()
                for (s in distinctSizes) {
                    sizeMap[s] = buildSingleSizeViews(
                        widthDp = s.width.toInt(),
                        heightDp = s.height.toInt(),
                        maxDensity = perSizeDensity
                    )
                }
                return RemoteViews(sizeMap)
            }
        }

        // Android 5–11 (or launchers without OPTION_APPWIDGET_SIZES):
        // Use portrait (minWidth x maxHeight) and landscape (maxWidth x minHeight) pair
        // instead of relying on the foreground app's configuration.orientation.
        val minW = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0)
        val maxH = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 0)
        val maxW = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, 0)
        val minH = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 0)

        if (minW > 0 && maxH > 0 && maxW > 0 && minH > 0 && (minW != maxW || maxH != minH)) {
            val pairDensity = if (kind == WidgetKind.W4X2) 1.85f else 2.0f
            val portraitViews = buildSingleSizeViews(minW, maxH, maxDensity = pairDensity)
            val landscapeViews = buildSingleSizeViews(maxW, minH, maxDensity = pairDensity)
            @Suppress("DEPRECATION")
            return RemoteViews(landscapeViews, portraitViews)
        }

        val (fallbackW, fallbackH) = if (minW > 0 && maxH > 0) {
            minW to maxH
        } else {
            defaultSizeDp(kind)
        }
        return buildSingleSizeViews(fallbackW, fallbackH, maxDensity = 2.5f)
    }

    private fun defaultSizeDp(kind: WidgetKind): Pair<Int, Int> {
        return when (kind) {
            WidgetKind.W1X1 -> 88 to 88
            WidgetKind.W1X4 -> 348 to 88
            WidgetKind.W2X2 -> 170 to 170
            WidgetKind.W4X2 -> 348 to 164
        }
    }

    private fun pendingIntentFlags(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
    }
}
