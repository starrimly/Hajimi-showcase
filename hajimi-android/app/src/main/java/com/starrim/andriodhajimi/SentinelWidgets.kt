package com.starrim.andriodhajimi

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.RemoteViews
import androidx.work.*
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.map
import com.starrim.andriodhajimi.core.state.HookEventState
import com.starrim.andriodhajimi.feature.pclink.refreshWidgetCounts
import com.starrim.andriodhajimi.core.state.ConnectionPhase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/** Desktop views only receive summary counts and connection state. */
object SentinelWidgets {

    private const val COUNTS_PREFS = "service_counts"
    private const val COUNTS_ONLINE = "online"
    private const val COUNTS_TOTAL = "total"
    private const val COUNTS_UPDATED_AT = "updatedAt"

    private const val STALE_WINDOW_MS = 30 * 60 * 1000L

    /** 最近一次组件推送时间（内存态，仅用于自检 / 防抖观测，不持久化）。 */
    @Volatile
    var lastPushAtMillis: Long = 0L
        private set

    private val started = AtomicBoolean(false)
    private val pushScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)


    private var countsChanged: android.content.SharedPreferences.OnSharedPreferenceChangeListener? = null

    fun start(app: HajimiApplication) {
        if (!started.compareAndSet(false, true)) return
        countsChanged = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == COUNTS_UPDATED_AT || key == null) pushNow(app)
        }
        app.getSharedPreferences(COUNTS_PREFS, Context.MODE_PRIVATE)
            .registerOnSharedPreferenceChangeListener(countsChanged)
        pushScope.launch {
            combine(
                app.stateRepository.pcLiveState,
                app.alertStore.unreadCount,
                app.stateRepository.hookEvents.map { rows -> rows.any { it.state == HookEventState.RUNNING } },
            ) { live, unread, busy ->
                // 只保留会影响组件展示的语义字段，心跳里的 CPU / 内存等抖动全部被吸收。
                Triple(live.phase, live.allHealthy, unread to busy)
            }
                .distinctUntilChanged()
                .collect { pushNow(app) }
        }
    }

    /** 立即读取当前快照并刷新全部组件实例；无实例时直接返回。 */
    fun pushNow(context: Context) {
        val manager = AppWidgetManager.getInstance(context) ?: return
        val ids = manager.getAppWidgetIds(ComponentName(context, SentinelWidgetReceiver::class.java))
        if (ids.isEmpty()) return
        val views = buildViews(context)
        manager.updateAppWidget(ids, views)
        lastPushAtMillis = System.currentTimeMillis()
    }

    private fun buildViews(context: Context): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_sentinel)
        val app = context.applicationContext as? HajimiApplication

        // —— PC 连接语义（不含主机名 / 地址 / 凭据）——
        val phase = app?.stateRepository?.pcLiveState?.value?.phase ?: ConnectionPhase.IDLE
        val allHealthy = app?.stateRepository?.pcLiveState?.value?.allHealthy ?: true
        val busy = app?.stateRepository?.hookEvents?.value.orEmpty().any { it.state == HookEventState.RUNNING }
        val cat = when {
            phase == ConnectionPhase.AUTH_ERROR || (phase == ConnectionPhase.CONNECTED && !allHealthy) ->
                R.drawable.widget_cat_alert
            phase == ConnectionPhase.CONNECTING || (phase == ConnectionPhase.CONNECTED && busy) ->
                R.drawable.widget_cat_busy
            phase == ConnectionPhase.CONNECTED -> R.drawable.widget_cat
            else -> R.drawable.widget_cat_sleep
        }
        views.setImageViewResource(R.id.widget_sentinel_cat, cat)
        views.setTextViewText(
            R.id.widget_sentinel_pc_status,
            when (phase) {
                ConnectionPhase.CONNECTED ->
                    when {
                        !allHealthy -> "电脑已连接 · 进程异常"
                        busy -> "电脑已连接 · 任务进行中"
                        else -> "电脑已连接 · 进程正常"
                    }
                ConnectionPhase.CONNECTING -> "正在连接电脑…"
                ConnectionPhase.DISCONNECTED -> "与电脑的连接已断开"
                ConnectionPhase.AUTH_ERROR -> "电脑配对已失效"
                ConnectionPhase.IDLE -> "未配对电脑"
            },
        )

        // —— 未读告警 ——
        val unread = app?.alertStore?.unreadCount?.value ?: 0
        views.setTextViewText(
            R.id.widget_sentinel_alerts,
            if (unread > 0) "未读告警 ${if (unread > 99) "99+" else unread}" else "暂无未读告警",
        )


        val prefs = context.getSharedPreferences(COUNTS_PREFS, Context.MODE_PRIVATE)
        val updatedAt = prefs.getLong(COUNTS_UPDATED_AT, 0L)
        val countsText: String
        val updatedText: String
        if (updatedAt <= 0L) {
            countsText = "服务器尚未更新"
            updatedText = "--:--"
        } else {
            val stale = System.currentTimeMillis() - updatedAt !in 0L..STALE_WINDOW_MS
            countsText = if (stale) {
                "服务器数据已过期"
            } else {
                "上次在线 ${prefs.getInt(COUNTS_ONLINE, 0)}/${prefs.getInt(COUNTS_TOTAL, 0)}"
            }
            updatedText = if (stale) "待更新" else formatTime(updatedAt)
        }
        views.setTextViewText(R.id.widget_sentinel_counts, countsText)
        views.setTextViewText(R.id.widget_sentinel_updated, updatedText)

        // —— 点击：打开哨塔页 / 告警页 ——
        views.setOnClickPendingIntent(
            R.id.widget_sentinel_root,
            contentIntent(context, openAlerts = false),
        )
        views.setOnClickPendingIntent(
            R.id.widget_sentinel_alerts,
            contentIntent(context, openAlerts = true),
        )
        return views
    }

    private fun contentIntent(context: Context, openAlerts: Boolean): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
            if (openAlerts) {
                putExtra(MainActivity.EXTRA_OPEN_ALERTS, true)
            } else {
                putExtra(MainActivity.EXTRA_INITIAL_TAB, 0)
            }
        }
        return PendingIntent.getActivity(
            context,
            if (openAlerts) 1202 else 1201,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun formatTime(millis: Long): String =
        SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(millis))
}

class SentinelWidgetReceiver : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, appWidgetIds: IntArray) {
        SentinelWidgets.pushNow(context)
        val request = PeriodicWorkRequestBuilder<WidgetCountsWorker>(15, TimeUnit.MINUTES)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            "widget_service_counts", ExistingPeriodicWorkPolicy.KEEP, request)
    }

    override fun onDisabled(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork("widget_service_counts")
    }
}

class WidgetCountsWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val app = applicationContext
        val active = AppWidgetManager.getInstance(app)
            .getAppWidgetIds(ComponentName(app, SentinelWidgetReceiver::class.java))
        if (active.isNotEmpty()) {
            try { refreshWidgetCounts(app) } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) { /* Keep the previous time-stamped reading on failure. */ }
            SentinelWidgets.pushNow(app)
        }
        Result.success()
    }
}

/** 快捷磁贴：切换现有隐私护盾（FLAG_SECURE 防截屏配置）。锁屏不可关闭，锁定时先解锁。 */
class SentinelShieldTileService : TileService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var listening: Job? = null

    override fun onStartListening() {
        val app = application as? HajimiApplication ?: return
        listening?.cancel()
        listening = scope.launch {
            app.stateRepository.visualConfig.map { it.privacyScreenProtectionEnabled }
                .distinctUntilChanged().collect { refreshTile() }
        }
    }

    override fun onStopListening() { listening?.cancel() }

    override fun onClick() {
        super.onClick()
        val app = application as? HajimiApplication ?: return
        if (isLocked) {
            unlockAndRun { if (!isLocked) toggleShield(app) }
            return
        }
        toggleShield(app)
    }

    private fun toggleShield(app: HajimiApplication) {
        scope.launch {
            runCatching {
                app.stateRepository.togglePrivacyShield()
            }
            refreshTile()
        }
    }

    private fun refreshTile() {
        val app = application as? HajimiApplication ?: return
        val tile = qsTile ?: return
        val enabled = app.stateRepository.visualConfig.value.privacyScreenProtectionEnabled
        tile.state = if (enabled) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= 29) tile.subtitle = if (enabled) "护盾开启" else "护盾关闭"
        tile.updateTile()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}

/** 快捷磁贴：立即触发一次电脑重连（复用 PcLinkManager.reconnectNow，无新增网络逻辑）。 */
class SentinelReconnectTileService : TileService() {

    override fun onStartListening() {
        val app = application as? HajimiApplication ?: return
        listening?.cancel()
        listening = scope.launch {
            app.stateRepository.pcLiveState.map { it.phase }.distinctUntilChanged().collect { refreshTile(null) }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var listening: Job? = null
    override fun onStopListening() { listening?.cancel() }
    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    override fun onClick() {
        super.onClick()
        val app = application as? HajimiApplication ?: return
        val reconnect = Runnable {
            if (!isLocked) {
                val cfg = app.stateRepository.pcConnectionConfig.value
                if (cfg.host.isBlank() || cfg.token.isBlank()) refreshTile("请先配对电脑")
                else {
                    app.pcLinkManager.reconnectNow()
                    refreshTile(subtitle = "已请求重连")
                }
            }
        }
        if (isLocked) unlockAndRun(reconnect) else reconnect.run()
    }

    private fun refreshTile(subtitle: String?) {
        val app = application as? HajimiApplication ?: return
        val tile = qsTile ?: return
        val phase = app.stateRepository.pcLiveState.value.phase
        val resolved = subtitle ?: when (phase) {
            ConnectionPhase.CONNECTED -> "电脑已连接"
            ConnectionPhase.CONNECTING -> "连接中…"
            ConnectionPhase.AUTH_ERROR -> "配对失效"
            ConnectionPhase.DISCONNECTED -> "连接已断开"
            ConnectionPhase.IDLE -> "未配对"
        }
        tile.state = if (phase == ConnectionPhase.CONNECTED) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= 29) tile.subtitle = resolved
        tile.updateTile()
    }
}
