package com.starrim.andriodhajimi.core.state

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID

private val Context.hajimiDataStore: DataStore<Preferences> by preferencesDataStore(name = "hajimi_prefs")

class HajimiStateRepository(
    context: Context,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    private val appContext = context.applicationContext
    private val dataStore = appContext.hajimiDataStore
    private val secureVault = HajimiSecureVault.getInstance(appContext)

    private object Keys {
        val VERTICAL_OFFSET = floatPreferencesKey("heart_vertical_offset")
        val HEART_SCALE = floatPreferencesKey("heart_scale")
        val BPM = intPreferencesKey("heart_bpm")
        val VIBRATE_ON_BREAK = booleanPreferencesKey("heart_vibrate_on_break")
        val STATIC_FALLBACK = booleanPreferencesKey("heart_static_fallback")
        val BG_IMAGE_PATH = stringPreferencesKey("heart_bg_image_path")
        val BG_DIM_ALPHA = floatPreferencesKey("heart_bg_dim_alpha")
        val GRACE_PERIOD_SEC = intPreferencesKey("heart_grace_period_sec")
        val MANUAL_OVERRIDE = stringPreferencesKey("heart_manual_override")
        val SCREEN_OFF_MONITOR = booleanPreferencesKey("heart_screen_off_monitor")
        val SCREEN_OFF_PROBE_SEC = intPreferencesKey("heart_screen_off_probe_sec")
        val WAKE_BRIEF_AOD = booleanPreferencesKey("heart_wake_brief_aod")
        val STATUS_BAR_HEART_MODE = stringPreferencesKey("heart_status_bar_mode")
        val STATUS_BAR_OFFSET_X_DP = intPreferencesKey("heart_status_bar_offset_x_dp")
        val STATUS_BAR_OFFSET_Y_DP = intPreferencesKey("heart_status_bar_offset_y_dp")
        val STATUS_BAR_HIDE_LANDSCAPE = booleanPreferencesKey("heart_status_bar_hide_landscape")
        val PRIVACY_SCREEN_PROTECTION = booleanPreferencesKey("privacy_screen_protection")
        val PRIVACY_SECURE_RUMI_TAB = booleanPreferencesKey("privacy_secure_rumi_tab")
        val GUARD_SOURCE_MODE = stringPreferencesKey("heart_guard_source_mode")
        val GUARD_VPS_NODE_IDS = stringPreferencesKey("heart_guard_vps_node_ids")
        val HIDE_HEART_IN_FULLSCREEN = booleanPreferencesKey("heart_hide_in_fullscreen")

        val PC_ENABLED = booleanPreferencesKey("pc_enabled")
        val PC_HOST = stringPreferencesKey("pc_host")
        val PC_PORT = intPreferencesKey("pc_port")
        // Legacy plaintext key kept ONLY to migrate and purge once into EncryptedSharedPreferences
        val LEGACY_PC_TOKEN = stringPreferencesKey("pc_token")
        val PC_TOKEN_SLOT = stringPreferencesKey("pc_token_slot")
        val PC_DEVICE_NAME = stringPreferencesKey("pc_device_name")
        val PC_USE_TLS = booleanPreferencesKey("pc_use_tls")
        val PC_CERT_FINGERPRINT = stringPreferencesKey("pc_cert_fingerprint")
    }

    private val connectionLock = Mutex()
    private val _pcConnectionConfig = MutableStateFlow(PcConnectionConfig())
    val pcConnectionConfig = _pcConnectionConfig.asStateFlow()

    val visualConfig: StateFlow<HeartVisualConfig> = dataStore.data
        .map { prefs ->
            val overrideName = prefs[Keys.MANUAL_OVERRIDE] ?: ManualOverride.NONE.name
            val override = runCatching { ManualOverride.valueOf(overrideName) }.getOrDefault(ManualOverride.NONE)
            val sbModeName = prefs[Keys.STATUS_BAR_HEART_MODE] ?: StatusBarHeartMode.FLOATING_OVERLAY.name
            val sbMode = runCatching { StatusBarHeartMode.valueOf(sbModeName) }.getOrDefault(StatusBarHeartMode.FLOATING_OVERLAY)
            HeartVisualConfig(
                verticalOffsetPercent = (prefs[Keys.VERTICAL_OFFSET] ?: 0.84f)
                    .coerceIn(HeartLayoutLimits.MIN_VERTICAL_OFFSET, HeartLayoutLimits.MAX_VERTICAL_OFFSET),
                heartScale = (prefs[Keys.HEART_SCALE] ?: 1.0f).coerceIn(0.6f, 1.6f),
                bpm = (prefs[Keys.BPM] ?: 72).coerceIn(45, 130),
                vibrateOnBreak = prefs[Keys.VIBRATE_ON_BREAK] ?: true,
                staticFallbackEnabled = prefs[Keys.STATIC_FALLBACK] ?: false,
                backgroundImagePath = prefs[Keys.BG_IMAGE_PATH]?.takeIf { it.isNotBlank() },
                backgroundDimAlpha = (prefs[Keys.BG_DIM_ALPHA] ?: 0.38f).coerceIn(0f, 0.85f),
                gracePeriodSec = (prefs[Keys.GRACE_PERIOD_SEC] ?: 15).coerceIn(3, 120),
                manualOverride = override,
                screenOffMonitorEnabled = prefs[Keys.SCREEN_OFF_MONITOR] ?: true,
                screenOffProbeIntervalSec = (prefs[Keys.SCREEN_OFF_PROBE_SEC] ?: 30).coerceIn(15, 120),
                wakeBriefOnAodChange = prefs[Keys.WAKE_BRIEF_AOD] ?: false,
                statusBarHeartMode = sbMode,
                statusBarOffsetXdp = (prefs[Keys.STATUS_BAR_OFFSET_X_DP] ?: 0).coerceIn(-40, 80),
                statusBarOffsetYdp = (prefs[Keys.STATUS_BAR_OFFSET_Y_DP] ?: 0).coerceIn(-12, 12),
                statusBarHideInLandscape = prefs[Keys.STATUS_BAR_HIDE_LANDSCAPE] ?: true,
                privacyScreenProtectionEnabled = prefs[Keys.PRIVACY_SCREEN_PROTECTION] ?: false,
                privacySecureRumiTabEnabled = prefs[Keys.PRIVACY_SECURE_RUMI_TAB] ?: false,
                guardSourceMode = HeartGuardSourceMode.fromName(prefs[Keys.GUARD_SOURCE_MODE]),
                guardVpsNodeIds = prefs[Keys.GUARD_VPS_NODE_IDS]
                    .orEmpty()
                    .split(',')
                    .map { it.trim() }
                    .filter { it.isNotBlank() }
                    .distinct(),
                hideHeartInFullscreen = prefs[Keys.HIDE_HEART_IN_FULLSCREEN] ?: true,
            )
        }
        .stateIn(scope, SharingStarted.Eagerly, HeartVisualConfig())

    private fun tokenKey(prefs: Preferences): String =
        prefs[Keys.PC_TOKEN_SLOT]?.let { "${HajimiSecureVault.KEY_PC_TOKEN}_$it" }
            ?: HajimiSecureVault.KEY_PC_TOKEN

    private fun readConnection(prefs: Preferences): PcConnectionConfig {
        val token = secureVault.getString(tokenKey(prefs)).orEmpty()
            .ifBlank { prefs[Keys.LEGACY_PC_TOKEN].orEmpty() }
        return PcConnectionConfig(
            enabled = prefs[Keys.PC_ENABLED] ?: false,
            host = prefs[Keys.PC_HOST] ?: "",
            port = (prefs[Keys.PC_PORT] ?: 8765).coerceIn(1, 65535),
            token = token,
            deviceName = prefs[Keys.PC_DEVICE_NAME] ?: "",
            useTls = prefs[Keys.PC_USE_TLS] ?: false,
            certFingerprint = prefs[Keys.PC_CERT_FINGERPRINT] ?: "",
        )
    }

    private val _pcLiveState = MutableStateFlow(PcLiveState())
    val pcLiveState: StateFlow<PcLiveState> = _pcLiveState.asStateFlow()

    private val _vpsGuards = MutableStateFlow<List<VpsGuardSnapshot>>(emptyList())

    /** VPS 守护快照，由 feature-pc-link 的探针结果回灌。 */
    val vpsGuards: StateFlow<List<VpsGuardSnapshot>> = _vpsGuards.asStateFlow()

    private val _screenMode = MutableStateFlow(ScreenMode.UNLOCKED_NORMAL)
    val screenMode: StateFlow<ScreenMode> = _screenMode.asStateFlow()

    private val displayController = HeartDisplayController(HeartTransitionTiming.HEALTH_DEBOUNCE_MS)

    private val _heartDetail = MutableStateFlow(HeartGuardDetail())

    /** 首页状态条展开用的守护明细。 */
    val heartDetail: StateFlow<HeartGuardDetail> = _heartDetail.asStateFlow()

    private val _lockOverlayConnected = MutableStateFlow(false)
    val lockOverlayConnected: StateFlow<Boolean> = _lockOverlayConnected.asStateFlow()

    private val _foregroundMonitorRunning = MutableStateFlow(false)
    val foregroundMonitorRunning: StateFlow<Boolean> = _foregroundMonitorRunning.asStateFlow()

    private val _manualEvalPulse = MutableStateFlow(System.currentTimeMillis())

    /** 告警中枢回灌的五态提示位：预警与危急分开，避免普通告警误升级整颗红心。 */
    private data class AlertPulseFlags(
        val hasWarning: Boolean = false,
        val hasCritical: Boolean = false,
    )

    private val _alertPulseFlags = MutableStateFlow(AlertPulseFlags())

    /** 额度烧钱熔断哨兵回灌的预警位，与普通告警位分开以便独立复位。 */
    private data class QuotaBurnPulseFlags(
        val hasWarning: Boolean = false,
        val hasCritical: Boolean = false,
    )

    private val _quotaBurnPulse = MutableStateFlow(QuotaBurnPulseFlags())

    private val hookEventStore = HookEventStore()

    /** 最近无人值守 Hook 任务事件，最多保留 50 条，按时间倒序。 */
    val hookEvents: StateFlow<List<HookEventRecord>> = hookEventStore.events

    // Adaptive low-power clock: 1s only while monitoring an active/transient PC connection,
    // relaxing to 8s when idle or screen-off steady state to minimize wakeups.
    private val periodicClockTicker: Flow<Long> = flow {
        while (true) {
            emit(System.currentTimeMillis())
            val conn = pcConnectionConfig.value
            val live = _pcLiveState.value
            val needsFastTick = conn.enabled && conn.host.isNotBlank() && !live.isScreenOff
            delay(if (needsFastTick) 1_000L else 8_000L)
        }
    }

    private val evaluationClock: Flow<Long> = merge(periodicClockTicker, _manualEvalPulse)

    /**
     * 红心状态唯一出口：守护源判定 -> 1800ms 防抖 -> 屏幕形态合成显示状态。
     * 锁屏浮层、状态栏悬浮红心、首页状态卡片都必须只读这一份结果。
     */
    val heartDisplay: StateFlow<HeartDisplayRender> = combine(
        combine(visualConfig, pcConnectionConfig, pcLiveState) { visual, conn, live ->
            Triple(visual, conn, live)
        },
        combine(_vpsGuards, _screenMode, evaluationClock) { guards, mode, now ->
            Triple(guards, mode, now)
        },
    ) { core, extra ->
        val (visual, conn, live) = core
        val (guards, mode, now) = extra
        val guard = HeartStateEvaluator.evaluate(visual, conn, live, guards, now)
        displayController.update(mode, guard, now)
    }.stateIn(
        scope,
        SharingStarted.Eagerly,
        HeartDisplayRender(
            display = HeartDisplayStateMachine.decide(ScreenMode.UNLOCKED_NORMAL, GuardHealth.ONLINE),
            evaluation = HeartEvaluation(HeartStatus.ALIVE, "初始化中..."),
            detail = HeartGuardDetail(),
            debouncing = false,
            remainingDebounceMs = null,
        ),
    )

    init {
        scope.launch {
            heartDisplay.collect { render ->
                _heartDetail.value = render.detail
            }
        }
    }

    val heartEvaluation: StateFlow<HeartEvaluation> = heartDisplay
        .map { it.evaluation }
        .stateIn(
            scope,
            SharingStarted.Eagerly,
            HeartEvaluation(HeartStatus.ALIVE, "初始化中..."),
        )

    /**
     * 五态语义脉搏的唯一出口：守护健康度 + PC 实时负载 + 服务端下发状态 + 告警中枢提示位。
     * 首页顶部态势胶囊、状态栏红心与锁屏红心都只读这一份判定结果。
     */
    val pulseEvaluation: StateFlow<PulseEvaluation> = combine(
        heartDisplay,
        pcLiveState,
        _alertPulseFlags,
        hookEvents,
        _quotaBurnPulse,
    ) { render, pc, alerts, events, burn ->
        val hooks = HookPulseSignals.from(events)
        PulseSemanticsEvaluator.evaluate(
            health = render.display.health,
            cpuPercent = pc.cpuPercent,
            memoryPercent = pc.memoryPercent,
            hasActiveWork = pc.phase == ConnectionPhase.CONNECTING || hooks.hasActiveWork,
            hasReadyWork = hooks.hasReadyWork,
            hasWarning = alerts.hasWarning || burn.hasWarning,
            hasCriticalAlert = alerts.hasCritical || hooks.hasCriticalAlert || burn.hasCritical,
            remotePulseState = pc.pulseState,
        )
    }.stateIn(
        scope,
        SharingStarted.Eagerly,
        PulseEvaluation(PulseSemantics.CALM, "静息中，当前没有待处理任务与告警"),
    )

    /** 由告警中枢在告警增删时回灌，参与 [pulseEvaluation] 的实时判定。 */
    fun updateAlertPulseFlags(hasWarning: Boolean, hasCritical: Boolean) {
        val next = AlertPulseFlags(hasWarning = hasWarning, hasCritical = hasCritical)
        if (_alertPulseFlags.value == next) return
        _alertPulseFlags.value = next
    }

    /** 由额度熔断哨兵回灌：预警驱动 WARNING，危急驱动 CRITICAL。 */
    fun updateQuotaBurnPulse(hasWarning: Boolean, hasCritical: Boolean) {
        val next = QuotaBurnPulseFlags(hasWarning = hasWarning, hasCritical = hasCritical)
        if (_quotaBurnPulse.value == next) return
        _quotaBurnPulse.value = next
    }

    /** 记录一条无人值守 Hook 事件：按 eventId 去重更新并保留最近 50 条。 */
    fun recordHookEvent(record: HookEventRecord) {
        hookEventStore.record(record)
    }

    /** 确认单条 Hook 事件；[eventId] 为 null 时确认全部，驱动红心自动复位。 */
    fun acknowledgeHookEvent(eventId: String?) {
        hookEventStore.acknowledge(eventId)
    }

    init {
        // One-time transparent migration: move any legacy plaintext PC_TOKEN into Keystore-backed
        // EncryptedSharedPreferences and purge it from DataStore immediately.
        scope.launch(Dispatchers.IO) {
            connectionLock.withLock {
                val committed = dataStore.edit { prefs ->
                    val legacy = prefs[Keys.LEGACY_PC_TOKEN] ?: return@edit
                    val key = tokenKey(prefs)
                    if (legacy.isBlank() || !secureVault.getString(key).isNullOrBlank() ||
                        secureVault.commitString(key, legacy.trim())) {
                        prefs.remove(Keys.LEGACY_PC_TOKEN)
                    }
                }
                _pcConnectionConfig.value = readConnection(committed)
            }
        }
    }

    /** 屏幕形态由无障碍/悬浮窗服务实时回灌（AOD / 锁屏 / 解锁 / 横屏全屏）。 */
    fun updateScreenMode(mode: ScreenMode) {
        if (_screenMode.value == mode) return
        _screenMode.value = mode
        _manualEvalPulse.value = System.currentTimeMillis()
    }

    /**
     * 由无障碍服务发布的「真实状态栏被隐藏」信号。
     *
     * 仅 [HeartLockOverlayService] 可写（它才能读取全局 `AccessibilityWindowInfo` 列表）；
     * 状态栏红心控制器只读该值，绝不使用局部悬浮窗的 Insets 自行误判全屏。
     */
    @Volatile
    var systemStatusBarHidden: Boolean = false
        private set

    fun updateSystemStatusBarHidden(hidden: Boolean) {
        if (systemStatusBarHidden == hidden) return
        systemStatusBarHidden = hidden
    }

    /** VPS 探针结果回灌，参与联合守护判定。 */
    fun updateVpsGuards(guards: List<VpsGuardSnapshot>) {
        _vpsGuards.value = guards
        _manualEvalPulse.value = System.currentTimeMillis()
    }

    fun triggerEvaluationNow(): HeartEvaluation {
        val now = System.currentTimeMillis()
        _manualEvalPulse.value = now
        val guard = HeartStateEvaluator.evaluate(
            visualConfig = visualConfig.value,
            connectionConfig = pcConnectionConfig.value,
            pcState = pcLiveState.value,
            vpsGuards = _vpsGuards.value,
            nowMillis = now,
        )
        val render = displayController.update(_screenMode.value, guard, now, forceImmediate = true)
        _heartDetail.value = render.detail
        return render.evaluation
    }

    /** 首页状态条点击后的当前守护明细（含各节点实时状态）。 */
    fun currentGuardDetail(): HeartGuardDetail = _heartDetail.value

    /**
     * 把跨端同步链接中的载荷写入 Keystore 保险库（密文落盘，零明文日志）。
     * 具体模块在下次 `ensureLoaded()` 时读取生效。
     */
    fun importEncryptedSyncPayload(vaultKey: String, payloadJson: String) {
        val trimmed = payloadJson.trim()
        if (trimmed.isEmpty()) return
        secureVault.putString(vaultKey, trimmed)
    }

    fun setLockOverlayConnected(connected: Boolean) {
        _lockOverlayConnected.value = connected
    }

    fun setForegroundMonitorRunning(running: Boolean) {
        _foregroundMonitorRunning.value = running
    }

    fun updatePcLiveState(transform: (PcLiveState) -> PcLiveState) {
        _pcLiveState.update(transform)
        _manualEvalPulse.value = System.currentTimeMillis()
    }

    suspend fun togglePrivacyShield() {
        dataStore.edit { prefs ->
            prefs[Keys.PRIVACY_SCREEN_PROTECTION] = !(prefs[Keys.PRIVACY_SCREEN_PROTECTION] ?: false)
        }
    }

    suspend fun updateVisualConfig(transform: (HeartVisualConfig) -> HeartVisualConfig) {
        val next = transform(visualConfig.value)
        dataStore.edit { prefs ->
            prefs[Keys.VERTICAL_OFFSET] = next.verticalOffsetPercent
                .coerceIn(HeartLayoutLimits.MIN_VERTICAL_OFFSET, HeartLayoutLimits.MAX_VERTICAL_OFFSET)
            prefs[Keys.HEART_SCALE] = next.heartScale.coerceIn(0.6f, 1.6f)
            prefs[Keys.BPM] = next.bpm.coerceIn(45, 130)
            prefs[Keys.VIBRATE_ON_BREAK] = next.vibrateOnBreak
            prefs[Keys.STATIC_FALLBACK] = next.staticFallbackEnabled
            prefs[Keys.BG_IMAGE_PATH] = next.backgroundImagePath.orEmpty()
            prefs[Keys.BG_DIM_ALPHA] = next.backgroundDimAlpha.coerceIn(0f, 0.85f)
            prefs[Keys.GRACE_PERIOD_SEC] = next.gracePeriodSec.coerceIn(3, 120)
            prefs[Keys.MANUAL_OVERRIDE] = next.manualOverride.name
            prefs[Keys.SCREEN_OFF_MONITOR] = next.screenOffMonitorEnabled
            prefs[Keys.SCREEN_OFF_PROBE_SEC] = next.screenOffProbeIntervalSec.coerceIn(15, 120)
            prefs[Keys.WAKE_BRIEF_AOD] = next.wakeBriefOnAodChange
            prefs[Keys.STATUS_BAR_HEART_MODE] = next.statusBarHeartMode.name
            prefs[Keys.STATUS_BAR_OFFSET_X_DP] = next.statusBarOffsetXdp.coerceIn(-40, 80)
            prefs[Keys.STATUS_BAR_OFFSET_Y_DP] = next.statusBarOffsetYdp.coerceIn(-12, 12)
            prefs[Keys.STATUS_BAR_HIDE_LANDSCAPE] = next.statusBarHideInLandscape
            prefs[Keys.PRIVACY_SCREEN_PROTECTION] = next.privacyScreenProtectionEnabled
            prefs[Keys.PRIVACY_SECURE_RUMI_TAB] = next.privacySecureRumiTabEnabled
            prefs[Keys.GUARD_SOURCE_MODE] = next.guardSourceMode.name
            prefs[Keys.GUARD_VPS_NODE_IDS] = next.guardVpsNodeIds.distinct().joinToString(",")
            prefs[Keys.HIDE_HEART_IN_FULLSCREEN] = next.hideHeartInFullscreen
        }
    }

    // Store only a random vault reference alongside the endpoint. Readers see one complete
    // profile, even when pairing replaces both the endpoint and its credentials.
    suspend fun updatePcConnectionConfig(transform: (PcConnectionConfig) -> PcConnectionConfig): Boolean =
        withContext(Dispatchers.IO) {
            connectionLock.withLock {
                var retiredKey: String? = null
                var saved = true
                val committed = try {
                    dataStore.edit { prefs ->
                        val current = readConnection(prefs)
                        val next = transform(current)
                        val token = next.token.trim()
                        if (token != current.token || prefs.contains(Keys.LEGACY_PC_TOKEN)) {
                            val old = tokenKey(prefs)
                            val slot = UUID.randomUUID().toString()
                            if (token.isNotEmpty() &&
                                !secureVault.commitString("${HajimiSecureVault.KEY_PC_TOKEN}_$slot", token)) {
                                saved = false
                                return@edit
                            }
                            prefs[Keys.PC_TOKEN_SLOT] = slot
                            retiredKey = old
                        }
                        prefs[Keys.PC_ENABLED] = next.enabled
                        prefs[Keys.PC_HOST] = next.host.trim()
                        prefs[Keys.PC_PORT] = next.port.coerceIn(1, 65535)
                        prefs.remove(Keys.LEGACY_PC_TOKEN)
                        prefs[Keys.PC_DEVICE_NAME] = next.deviceName.trim()
                        prefs[Keys.PC_USE_TLS] = next.useTls
                        prefs[Keys.PC_CERT_FINGERPRINT] = next.certFingerprint.trim().lowercase()
                    }
                } catch (_: IOException) {
                    return@withLock false
                }
                _pcConnectionConfig.value = readConnection(committed)
                retiredKey?.takeUnless { it == tokenKey(committed) }?.let { secureVault.commitString(it, null) }
                saved
            }
        }
}
