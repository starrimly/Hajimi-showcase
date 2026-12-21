package com.starrim.andriodhajimi

import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import androidx.glance.appwidget.updateAll
import com.starrim.andriodhajimi.core.state.AlertSeverity
import com.starrim.andriodhajimi.core.state.AlertSource
import com.starrim.andriodhajimi.core.state.ConnectionPhase
import com.starrim.andriodhajimi.core.state.HajimiAlertStore
import com.starrim.andriodhajimi.core.state.HajimiStateOwner
import com.starrim.andriodhajimi.core.state.HajimiStateRepository
import com.starrim.andriodhajimi.core.state.HookEventState
import com.starrim.andriodhajimi.feature.pclink.DeviceNodesManager
import com.starrim.andriodhajimi.feature.pclink.PcLinkManager
import com.starrim.andriodhajimi.feature.quota.QuotaFormatting
import com.starrim.andriodhajimi.feature.quota.QuotaManager
import com.starrim.andriodhajimi.feature.quota.QuotaRepository
import com.starrim.andriodhajimi.feature.rumi.RumiOwner
import com.starrim.andriodhajimi.feature.rumi.RumiRepository
import com.starrim.andriodhajimi.feature.rumi.RumiSyncScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

class HajimiApplication : Application(), HajimiStateOwner, RumiOwner {

    internal val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    internal val wristSync = com.starrim.andriodhajimi.wrist.WristSync(this)

    override lateinit var stateRepository: HajimiStateRepository
        private set

    lateinit var pcLinkManager: PcLinkManager
        private set

    lateinit var deviceNodesManager: DeviceNodesManager
        private set

    lateinit var clipboardBridge: com.starrim.andriodhajimi.feature.pclink.ClipboardBridge
        private set

    lateinit var alertStore: HajimiAlertStore
        private set

    internal lateinit var profiles: ProfileSync
    lateinit var relay: EventRelay
        private set

    lateinit var alertNotifications: AlertNotificationController
        private set

    lateinit var quotaRepository: QuotaRepository
        private set

    lateinit var quotaManager: QuotaManager
        private set

    override lateinit var rumiRepository: RumiRepository
        private set

    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_ON -> {
                    ScreenOffProbeReceiver.cancel(this@HajimiApplication)
                    pcLinkManager.onScreenStateChanged(screenOn = true)
                }
                Intent.ACTION_SCREEN_OFF -> {
                    pcLinkManager.onScreenStateChanged(screenOn = false)
                    scheduleScreenOffProbeIfNeeded()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        stateRepository = HajimiStateRepository(this, appScope)
        clipboardBridge = com.starrim.andriodhajimi.feature.pclink.ClipboardBridge(this)
        pcLinkManager = PcLinkManager(stateRepository, appScope, clipboardBridge)
        deviceNodesManager = DeviceNodesManager(this)
        alertStore = HajimiAlertStore.create(this, appScope)
        alertNotifications = AlertNotificationController(this, alertStore)
        quotaRepository = QuotaRepository(this, appScope)
        quotaManager = QuotaManager(quotaRepository)
        rumiRepository = RumiRepository(this, appScope)
        appScope.launch { wristSync.run() }

        // PC 端 Majula 增量广播：自动拉取并双向合并到本地加密库。
        pcLinkManager.onMajulaSyncUpdated = {
            appScope.launch {
                runCatching {
                    rumiRepository.syncMajulaWithPc { sinceMs, entriesJson ->
                        pcLinkManager.syncMajulaEntries(sinceMs, entriesJson)
                    }
                }
            }
        }

        // Hook 事件告警：失败升级为错误，完成/等待输入提醒为警告；确认后自动复位。
        pcLinkManager.onLowBattery = { percent ->
            alertStore.postAlert(AlertSeverity.WARN, AlertSource.PC, "电脑电量低", "剩余 $percent%，请接通电源。", "power:pc")
        }
        appScope.launch {
            kotlinx.coroutines.flow.combine(pcLinkManager.desktopBattery, pcLinkManager.desktopCharging,
                pcLinkManager.batteryThreshold) { level, charging, threshold ->
                threshold == 0 || charging == true || (level != null && level >= threshold + 5)
            }.collect { recovered ->
                if (recovered) alertStore.resolveWhere { it.dedupKey == "power:pc" }
            }
        }
        pcLinkManager.onHookAck = { id ->
            alertStore.resolveWhere { it.dedupKey.startsWith("hook:") && (id == null || it.dedupKey.startsWith("hook:$id:")) }
        }
        pcLinkManager.onPeerAlertAck = { key, ts -> alertStore.acknowledgeRemote(key, ts) }
        alertStore.onLocalRead = { key ->
            if (key.startsWith("hook:")) {
                stateRepository.acknowledgeHookEvent(key.removePrefix("hook:").substringBeforeLast(':'))
            }
            pcLinkManager.sendAlertAck(key)
        }
        pcLinkManager.onHookEvent = { record ->
            val statusKey = when (record.state) {
                HookEventState.COMPLETED -> "done"
                HookEventState.WAITING_INPUT -> "waiting"
                HookEventState.FAILED -> "failed"
                HookEventState.RUNNING -> null
            }
            val prefix = "hook:${record.eventId}:"
            val same = alertStore.alerts.value.firstOrNull { it.dedupKey == prefix + statusKey }
            if (!record.acknowledged && (same == null || same.timestampMillis < record.tsMillis)) {
                alertStore.resolveWhere { it.dedupKey.startsWith(prefix) && it.dedupKey != prefix + statusKey &&
                    it.timestampMillis <= record.tsMillis }
                val duration = record.durationSec?.takeIf { it > 0 }?.let { " · ${it / 60}分${it % 60}秒" }.orEmpty()
                when (record.state) {
                    HookEventState.FAILED -> alertStore.postAlert(
                        severity = AlertSeverity.ERROR,
                        source = AlertSource.PC,
                        title = "任务失败 · ${record.title}",
                        message = record.displaySummary.ifBlank { "电脑端 Hook 任务执行失败，请查看事件日志尾部" },
                        dedupKey = "hook:${record.eventId}:failed",
                        timestampMillis = record.tsMillis,
                    )
                    HookEventState.WAITING_INPUT -> alertStore.postAlert(
                        severity = AlertSeverity.WARN,
                        source = AlertSource.PC,
                        title = "等待输入 · ${record.title}",
                        message = record.displaySummary.ifBlank { "电脑端 Hook 任务正在等待你的确认或输入" },
                        dedupKey = "hook:${record.eventId}:waiting",
                        timestampMillis = record.tsMillis,
                    )
                    HookEventState.COMPLETED -> alertStore.postAlert(
                        severity = AlertSeverity.WARN,
                        source = AlertSource.PC,
                        title = "已完成 · ${record.title}$duration",
                        message = record.displaySummary.ifBlank { "电脑端 Hook 任务已完成，可在哨塔卡片确认已读" },
                        dedupKey = "hook:${record.eventId}:done",
                        timestampMillis = record.tsMillis,
                    )
                    HookEventState.RUNNING -> Unit
                }
            }
        }

        // 额度烧钱熔断：写入告警中枢，并以 WARNING / CRITICAL 回灌红心脉搏。
        quotaManager.onBurnAlerts = { alerts ->
            alerts.forEach { alert ->
                alertStore.postAlert(
                    severity = alert.severity,
                    source = AlertSource.QUOTA,
                    title = alert.title,
                    message = alert.detail,
                    dedupKey = "quota:burn:${alert.title}",
                )
            }
            stateRepository.updateQuotaBurnPulse(
                hasWarning = alerts.any { it.severity == AlertSeverity.WARN },
                hasCritical = alerts.any { it.severity == AlertSeverity.ERROR },
            )
        }

        quotaRepository.onSummaryChanged = {
            runCatching { QuotaGlanceWidget().updateAll(this@HajimiApplication) }
        }
        quotaManager.onScheduleBackgroundChanged = { enabled, hours ->
            QuotaRefreshScheduler.sync(this@HajimiApplication, enabled, hours)
        }
        appScope.launch {
            quotaRepository.ensureLoaded()
            val cfg = quotaRepository.settings.value
            QuotaRefreshScheduler.sync(
                this@HajimiApplication,
                cfg.backgroundRefreshEnabled,
                cfg.backgroundRefreshIntervalHours,
            )
        }
        appScope.launch {
            rumiRepository.ensureLoaded()
        }

        // WSS 保活与前后台探测初始化。
        val pm = getSystemService(PowerManager::class.java)
        val initialInteractive = pm?.isInteractive ?: true

        alertNotifications.start()

        // VPS 低耗自适应自动轮询：前台 20s / 后台亮屏 30s / 息屏 180s / 异常指数退避。
        deviceNodesManager.appForegroundProvider = { processForeground }
        deviceNodesManager.startAutoRefresh(appScope, stateRepository)

        pcLinkManager.start(initialScreenOn = initialInteractive)
        registerScreenStateReceiver()
        registerNetworkRecoveryCallback()
        observeForegroundMonitorLifecycle()
        observeVpsGuardSources()
        observeProcessLifecycle()
        observeRealAlerts()
        SentinelWidgets.start(this)
        profiles = ProfileSync(this).also { it.start() }
        relay = EventRelay(this).also { it.start() }

        if (!initialInteractive) {
            scheduleScreenOffProbeIfNeeded()
        }
    }

    /** 前后台状态（影响自动轮询节奏，不涉及任何权限）。 */
    @Volatile
    private var processForeground: Boolean = false
    private var startedActivityCount: Int = 0

    /**
     * 前后台感知：不依赖 lifecycle-process（ProcessLifecycleOwner），
     * 用标准 [Application.ActivityLifecycleCallbacks] 统计 Started 状态的 Activity 数，
     * > 0 即前台，语义与 ProcessLifecycleOwner 的 onStart/onStop 完全一致。
     */
    private fun observeProcessLifecycle() {
        registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                startedActivityCount++
                processForeground = startedActivityCount > 0
            }

            override fun onActivityStopped(activity: Activity) {
                startedActivityCount = (startedActivityCount - 1).coerceAtLeast(0)
                processForeground = startedActivityCount > 0
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }

    /**
     * 真实异常 -> 本地告警记录 + 系统通知。
     *
     * 覆盖：
     * - PC 已配对启用后掉线（超过防抖窗口）或受监控 PC 进程退出；
     * - VPS 节点失联、HTTP 401/403 鉴权失败、核心服务离线、custom_cards 出现 error / warn；
     * - AI 额度触发预警或认证失败。
     */
    private fun observeRealAlerts() {
        // PC 掉线 / 进程退出：按用户设置延迟，重连即取消，避免探测抖动刷屏。
        appScope.launch {
            val rules = NotificationPreferences(this@HajimiApplication)
            combine(
                stateRepository.pcConnectionConfig,
                stateRepository.pcLiveState,
            ) { cfg, live -> cfg to live }
                // Retrying the same outage must not produce another alert.
                .filter { (cfg, live) -> !cfg.enabled || live.phase != ConnectionPhase.CONNECTING }
                .distinctUntilChanged { old, new ->
                    old.first.enabled == new.first.enabled &&
                        old.first.host == new.first.host &&
                        old.second.phase == new.second.phase &&
                        old.second.allHealthy == new.second.allHealthy
                }
                .collectLatest { (cfg, live) ->
                    if ((!cfg.enabled && cfg.host.isNotBlank()) || live.phase == ConnectionPhase.CONNECTED) {
                        alertStore.resolvePcConnectionAlerts()
                    }
                    if (!cfg.enabled || cfg.host.isBlank()) return@collectLatest
                    if (live.phase == ConnectionPhase.DISCONNECTED || live.phase == ConnectionPhase.AUTH_ERROR) {
                        val authFailed = live.phase == ConnectionPhase.AUTH_ERROR
                        if (!authFailed) {
                            delay(rules.delaySeconds * 1000L)
                            if (pcLinkManager.plannedOffline.value != null) {
                                alertStore.resolvePcConnectionAlerts()
                                return@collectLatest
                            }
                        }
                        alertStore.postAlert(
                            severity = AlertSeverity.ERROR,
                            source = AlertSource.PC,
                            title = if (authFailed) "电脑配对已失效" else "与电脑的连接已断开",
                            message = if (authFailed) "打开电脑上的 Hajimi，重新扫码配对。"
                                else "正在自动重连，请确认电脑上的 Hajimi 已打开。",
                            dedupKey = if (authFailed) "pc:auth" else "pc:offline",
                        )
                    }
                    if (live.phase == ConnectionPhase.CONNECTED && live.allHealthy) {
                        alertStore.resolveWhere { it.dedupKey.startsWith("pc:process:") }
                    }
                    if (live.phase == ConnectionPhase.CONNECTED && !live.allHealthy) {
                        val exited = live.watchedProcesses.filter { !it.alive }.joinToString("、") { it.name }
                        alertStore.postAlert(
                            severity = AlertSeverity.WARN,
                            source = AlertSource.PC,
                            title = "受监控进程已退出",
                            message = if (exited.isBlank()) latestReason(live.allHealthy, live.lastHealthyReason) else "电脑端进程已退出：$exited",
                            dedupKey = "pc:process:$exited",
                        )
                    }
                }
        }

        // VPS：失联、鉴权失败、核心服务离线、自定义卡片 error / warn。
        appScope.launch {
            deviceNodesManager.vpsLiveById.collect { liveById ->
                val configured = deviceNodesManager.vpsNodes.value.filter { it.isConfigured }
                alertStore.resolveWhere { row -> row.dedupKey.startsWith("vps:") &&
                    configured.none { row.dedupKey.startsWith("vps:${it.id}:") } }
                if (configured.isEmpty()) return@collect
                configured.forEach { node ->
                    val snap = liveById[node.id] ?: return@forEach
                    val prefix = "vps:${node.id}:"
                    val auth = snap.statusMessage.contains("鉴权失败")
                    alertStore.resolveWhere { row ->
                        row.dedupKey.startsWith(prefix) && when (row.dedupKey.removePrefix(prefix)) {
                            "offline" -> snap.reachable || auth
                            "auth" -> snap.reachable || !auth
                            "services" -> snap.reachable && snap.services.all { it.alive }
                            "cards" -> snap.reachable && snap.customCards.none { it.normalizedStatus in setOf("error","warn") }
                            else -> false
                        }
                    }
                    when {
                        !snap.reachable && snap.statusMessage.contains("鉴权失败") ->
                            alertStore.postAlert(
                                severity = AlertSeverity.ERROR,
                                source = AlertSource.VPS,
                                title = "${node.displayName} 鉴权失败",
                                message = "只读探针返回 HTTP 401/403，请核对 Bearer Token 或 HMAC 密钥",
                                dedupKey = "vps:${node.id}:auth",
                            )
                        !snap.reachable ->
                            alertStore.postAlert(
                                severity = AlertSeverity.ERROR,
                                source = AlertSource.VPS,
                                title = "${node.displayName} 失联",
                                message = snap.statusMessage.ifBlank { "只读探针不可达" },
                                dedupKey = "vps:${node.id}:offline",
                            )
                        else -> {
                            val deadServices = snap.services.filterNot { it.alive }
                            if (deadServices.isNotEmpty()) {
                                alertStore.postAlert(
                                    severity = AlertSeverity.ERROR,
                                    source = AlertSource.VPS,
                                    title = "${node.displayName} 核心服务离线",
                                    message = "已退出：" + deadServices.joinToString("、") { it.displayLabel },
                                    dedupKey = "vps:${node.id}:services",
                                )
                            }
                            val badCards = snap.customCards.filter {
                                it.normalizedStatus == "error" || it.normalizedStatus == "warn"
                            }
                            if (badCards.isNotEmpty()) {
                                alertStore.postAlert(
                                    severity = if (badCards.any { it.normalizedStatus == "error" }) {
                                        AlertSeverity.ERROR
                                    } else {
                                        AlertSeverity.WARN
                                    },
                                    source = AlertSource.VPS,
                                    title = "${node.displayName} 自定义指标异常",
                                    message = badCards.joinToString("；") { "${it.title}：${it.value}" },
                                    dedupKey = "vps:${node.id}:cards",
                                )
                            }
                        }
                    }
                }
            }
        }

        // AI 额度：预警或认证失败。
        appScope.launch {
            quotaRepository.accounts.collect { accounts ->
                accounts.forEach { account ->
                    val snap = account.snapshot
                    val alerting = QuotaFormatting.isAlertTriggered(account)
                    if (!alerting) {
                        alertStore.resolveWhere { it.dedupKey == "quota:${account.id}" }
                        return@forEach
                    }
                    val authFailed = snap.fetchStatus == com.starrim.andriodhajimi.feature.quota.QuotaFetchStatus.AUTH_ERROR
                    alertStore.postAlert(
                        severity = AlertSeverity.ERROR,
                        source = AlertSource.QUOTA,
                        title = if (authFailed) "${account.displayName} 认证失败" else "${account.displayName} 额度预警",
                        message = snap.statusMessage.ifBlank {
                            if (authFailed) "API Key 校验未通过，请重新配置" else "额度或用量已触发预警阈值"
                        },
                        dedupKey = "quota:${account.id}",
                    )
                }
            }
        }

        // 存储变化 -> 系统通知同步刷新。
        appScope.launch {
            alertStore.activeAlerts.collect { alertNotifications.refresh() }
        }
    }

    private fun latestReason(allHealthy: Boolean, reason: String): String =
        if (reason.isBlank()) "受监控进程状态异常" else reason

    /**
     * 把 VPS 探针快照回灌到 core-state，使联合守护的红心判定与首页明细读同一份数据。
     *
     * 周期轮询已统一交给 [DeviceNodesManager.startAutoRefresh] 的自适应低耗调度器，
     * 这里只处理「守护源 / 绑定节点发生变化」时的即时对齐，避免两套循环重复请求。
     */
    private fun observeVpsGuardSources() {
        appScope.launch {
            stateRepository.visualConfig
                .map { it.guardSourceMode to it.guardVpsNodeIds }
                .distinctUntilChanged()
                .collect { (mode, boundIds) ->
                    val needsVps = mode != com.starrim.andriodhajimi.core.state.HeartGuardSourceMode.PC_ONLY
                    if (!needsVps) {
                        stateRepository.updateVpsGuards(emptyList())
                        return@collect
                    }
                    val targets = if (boundIds.isEmpty()) null else boundIds.toSet()
                    runCatching { deviceNodesManager.refreshVpsSilently(targets) }
                    stateRepository.updateVpsGuards(deviceNodesManager.guardSnapshots())
                }
        }
    }

    private fun registerNetworkRecoveryCallback() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                pcLinkManager.onNetworkAvailable()
                appScope.launch {
                    // 网络恢复或 Wi-Fi 切换后立即补一次 VPS 探针刷新
                    val mode = stateRepository.visualConfig.value.guardSourceMode
                    if (mode != com.starrim.andriodhajimi.core.state.HeartGuardSourceMode.PC_ONLY) {
                        runCatching { deviceNodesManager.refreshVpsNow() }
                        stateRepository.updateVpsGuards(deviceNodesManager.guardSnapshots())
                    }
                }
                if (rumiRepository.settings.value.isNotionConfigured) {
                    RumiSyncScheduler.enqueueImmediate(this@HajimiApplication)
                }
            }
        }
        networkCallback = cb
        runCatching { cm.registerDefaultNetworkCallback(cb) }
    }

    private fun registerScreenStateReceiver() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(screenReceiver, filter)
        }
    }

    private fun scheduleScreenOffProbeIfNeeded() {
        val conn = stateRepository.pcConnectionConfig.value
        val visual = stateRepository.visualConfig.value
        if (conn.enabled && conn.host.isNotBlank() && visual.screenOffMonitorEnabled) {
            val intervalMs = visual.screenOffProbeIntervalSec.coerceIn(15, 120) * 1000L
            ScreenOffProbeReceiver.scheduleNext(this, intervalMs.coerceAtMost(15_000L))
        } else {
            ScreenOffProbeReceiver.cancel(this)
        }
    }

    private fun observeForegroundMonitorLifecycle() {
        appScope.launch {
            combine(
                stateRepository.pcConnectionConfig,
                stateRepository.visualConfig,
            ) { conn, visual ->
                conn.enabled && conn.host.isNotBlank() && visual.screenOffMonitorEnabled
            }
                .distinctUntilChanged()
                .collect { shouldRun ->
                    if (shouldRun) {
                        PcMonitorForegroundService.start(this@HajimiApplication)
                        val pm = getSystemService(PowerManager::class.java)
                        if (pm?.isInteractive == false) {
                            scheduleScreenOffProbeIfNeeded()
                        }
                    } else {
                        ScreenOffProbeReceiver.cancel(this@HajimiApplication)
                        PcMonitorForegroundService.stop(this@HajimiApplication)
                    }
                }
        }
    }
}
