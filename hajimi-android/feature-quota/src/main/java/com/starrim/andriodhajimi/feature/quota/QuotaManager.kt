package com.starrim.andriodhajimi.feature.quota

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.LocalDate

data class QuotaRefreshOutcome(
    val refreshedCount: Int,
    val throttled: Boolean = false,
    val alertedAccounts: List<QuotaAccountConfig> = emptyList(),
    val message: String,
)

class QuotaManager internal constructor(
    val repository: QuotaRepository,
    private val registry: QuotaProviderRegistry,
    private val modelsFetcher: ProviderModelsFetcher,
) {
    constructor(repository: QuotaRepository) : this(
        repository = repository,
        sharedClient = QuotaProviderRegistry.defaultQuotaHttpClient(),
    )

    private constructor(
        repository: QuotaRepository,
        sharedClient: okhttp3.OkHttpClient,
    ) : this(
        repository = repository,
        registry = QuotaProviderRegistry(sharedClient),
        modelsFetcher = ProviderModelsFetcher(sharedClient),
    )
    private val refreshMutex = Mutex()
    private val modelsMutex = Mutex()

    private val burnMonitor = QuotaBurnMonitor(
        persistence = repository.burnSamplePersistence(),
    )

    /** 烧钱熔断告警回调：由 App 层写入告警中枢并驱动红心脉搏。 */
    var onBurnAlerts: ((List<QuotaBurnAlert>) -> Unit)? = null

    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing: StateFlow<Boolean> = _isRefreshing.asStateFlow()

    private val _isRefreshingModels = MutableStateFlow(false)
    val isRefreshingModels: StateFlow<Boolean> = _isRefreshingModels.asStateFlow()

    @Volatile
    private var lastManualRefreshAtMs: Long = 0L

    @Volatile
    var onScheduleBackgroundChanged: ((enabled: Boolean, intervalHours: Int) -> Unit)? = null

    suspend fun refreshOnTabOpenedIfStale() {
        repository.ensureLoaded()
        val accounts = repository.accounts.value
        val last = repository.settings.value.lastFullRefreshAtMillis
        val now = System.currentTimeMillis()
        if (accounts.isNotEmpty() && now - last >= AUTO_REFRESH_INTERVAL_MS) {
            refreshAll(force = true)
        } else if (repository.settings.value.providerCatalogs.isEmpty()) {
            refreshProviderModels(providerKeyFilter = null)
        }
    }

    suspend fun refreshManual(): QuotaRefreshOutcome {
        val now = System.currentTimeMillis()
        if (now - lastManualRefreshAtMs < MANUAL_THROTTLE_MS) {
            val waitSec = ((MANUAL_THROTTLE_MS - (now - lastManualRefreshAtMs)) / 1000L).coerceAtLeast(1L)
            return QuotaRefreshOutcome(
                refreshedCount = 0,
                throttled = true,
                message = "刷新过于频繁，请 ${waitSec} 秒后再试",
            )
        }
        lastManualRefreshAtMs = now
        val outcome = refreshAll(force = true)
        refreshProviderModels(providerKeyFilter = null)
        return outcome
    }

    suspend fun refreshAll(force: Boolean = true): QuotaRefreshOutcome = refreshMutex.withLock {
        repository.ensureLoaded()
        val accounts = repository.accounts.value
        if (accounts.isEmpty()) {
            onBurnAlerts?.invoke(emptyList())
            return@withLock QuotaRefreshOutcome(refreshedCount = 0, message = "尚未添加 AI 平台")
        }

        _isRefreshing.value = true
        try {
            val refreshed = withContext(Dispatchers.IO) {
                coroutineScope {
                    accounts.map { account ->
                        async {
                            if (!account.enabled) return@async account
                            val provider = registry.get(account.platform)
                            val snap = provider.fetch(account)
                            account.copy(snapshot = snap)
                        }
                    }.awaitAll()
                }
            }
            val updatedAccounts = refreshed.filter { it.enabled }
            val now = System.currentTimeMillis()
            val todayKey = LocalDate.now().toString()
            val currentLevels = repository.settings.value.dailyActivityLevels.toMutableMap()
            val maxRatio = updatedAccounts.maxOfOrNull { QuotaFormatting.computeProgressFraction(it) } ?: 0.3f
            val level = ((maxRatio * 4f).toInt().coerceIn(1, 4))
            currentLevels[todayKey] = maxOf(currentLevels[todayKey] ?: 0, level)
            // Keep at most 180 recent days to stay compact
            val trimmedLevels = currentLevels.entries
                .sortedByDescending { it.key }
                .take(180)
                .associate { it.key to it.value }

            val nextSettings = repository.settings.value.copy(
                lastFullRefreshAtMillis = now,
                dailyActivityLevels = trimmedLevels,
            )
            if (!repository.replaceAccountsAndSettings(refreshed, nextSettings, accounts)) {
                return@withLock QuotaRefreshOutcome(refreshedCount = 0, message = "平台配置已变更，请重新刷新")
            }

            // 余额快照喂入烧钱速率熔断哨兵：只传账户 ID 与数值，绝不传 API Key。
            val burnAlerts = updatedAccounts.flatMap { account ->
                val remaining = account.snapshot.totalBalance ?: account.manualBalance
                if (remaining == null) {
                    emptyList()
                } else {
                    burnMonitor.record(
                        QuotaBalanceSample(
                            accountId = account.id,
                            tsMillis = now,
                            remainingUsd = remaining,
                            usedUsd = 0.0,
                        ),
                    )
                }
            }
            onBurnAlerts?.invoke(burnAlerts)

            val alerts = updatedAccounts.filter { QuotaFormatting.isAlertTriggered(it) }
            QuotaRefreshOutcome(
                refreshedCount = updatedAccounts.size,
                alertedAccounts = alerts,
                message = if (alerts.isEmpty()) {
                    "已更新 ${updatedAccounts.size} 个平台额度"
                } else {
                    "已更新，${alerts.size} 个平台触发预警"
                },
            )
        } finally {
            _isRefreshing.value = false
        }
    }

    suspend fun refreshProviderModels(providerKeyFilter: String? = null): String = modelsMutex.withLock {
        repository.ensureLoaded()
        val targets = buildModelTargets(repository.accounts.value.filter { it.enabled })
            .filter { providerKeyFilter == null || it.providerKey == providerKeyFilter }
        if (targets.isEmpty()) return@withLock "暂无可拉取的模型厂商"

        _isRefreshingModels.value = true
        try {
            val existingByKey = repository.settings.value.providerCatalogs.associateBy { it.providerKey }
            val updatedList = withContext(Dispatchers.IO) {
                coroutineScope {
                    targets.map { target ->
                        async {
                            modelsFetcher.fetchCatalog(
                                target = target,
                                previous = existingByKey[target.providerKey],
                            )
                        }
                    }.awaitAll()
                }
            }
            val mergedMap = existingByKey.toMutableMap()
            updatedList.forEach { mergedMap[it.providerKey] = it }
            val orderedKeys = buildModelTargets(repository.accounts.value.filter { it.enabled }).map { it.providerKey }
            val finalList = orderedKeys.mapNotNull { mergedMap[it] } +
                mergedMap.values.filter { it.providerKey !in orderedKeys }

            repository.updateSettings { it.copy(providerCatalogs = finalList) }
            val newTotal = updatedList.sumOf { cat -> cat.models.count { it.isNew } }
            if (newTotal > 0) "模型列表已刷新，发现 $newTotal 个新模型" else "模型列表已刷新"
        } finally {
            _isRefreshingModels.value = false
        }
    }

    suspend fun markProviderModelsSeen(providerKey: String) {
        repository.ensureLoaded()
        repository.updateSettings { settings ->
            val updated = settings.providerCatalogs.map { cat ->
                if (cat.providerKey == providerKey) {
                    cat.copy(
                        models = cat.models.map { it.copy(isNew = false) },
                        statusMessage = "共 ${cat.models.size} 个模型（均已查看）",
                    )
                } else {
                    cat
                }
            }
            settings.copy(providerCatalogs = updated)
        }
    }

    suspend fun updateBoardAppearance(
        boardStyle: QuotaBoardStyle,
        snakeTrailEnabled: Boolean,
    ) {
        repository.updateSettings {
            it.copy(
                boardStyle = boardStyle,
                snakeTrailAnimationEnabled = snakeTrailEnabled,
            )
        }
    }

    suspend fun testAndSaveAccount(draft: QuotaAccountConfig): QuotaSnapshot {
        repository.ensureLoaded()
        val provider = registry.get(draft.platform)
        val snap = if (draft.enabled) provider.fetch(draft) else draft.snapshot
        val saved = draft.copy(snapshot = snap)
        repository.upsertAccount(saved)
        return snap
    }

    suspend fun updateManualBalance(accountId: String, newBalance: Double) {
        repository.ensureLoaded()
        val existing = repository.accounts.value.firstOrNull { it.id == accountId } ?: return
        val updated = existing.copy(
            manualBalance = newBalance,
            snapshot = existing.snapshot.copy(
                totalBalance = newBalance,
                currency = existing.currency,
                updatedAtMillis = System.currentTimeMillis(),
            ),
        )
        repository.upsertAccount(updated)
    }

    suspend fun deleteAccount(accountId: String) {
        repository.deleteAccount(accountId)
    }

    suspend fun updateBackgroundSchedule(enabled: Boolean, intervalHours: Int) {
        val clamped = intervalHours.coerceIn(1, 24)
        repository.updateSettings {
            it.copy(
                backgroundRefreshEnabled = enabled,
                backgroundRefreshIntervalHours = clamped,
            )
        }
        onScheduleBackgroundChanged?.invoke(enabled, clamped)
    }

    private fun buildModelTargets(accounts: List<QuotaAccountConfig>): List<ProviderModelsTarget> {
        val targets = ArrayList<ProviderModelsTarget>()

        // DeepSeek official catalog (uses configured key if present)
        val dsAccount = accounts.firstOrNull { it.platform == QuotaPlatformType.DEEPSEEK_OFFICIAL }
        targets.add(
            ProviderModelsTarget(
                providerKey = "deepseek",
                providerName = dsAccount?.displayName?.ifBlank { "DeepSeek 官方" } ?: "DeepSeek 官方",
                badge = "DS",
                modelsEndpoint = dsAccount?.customModelsEndpoint?.ifBlank { QuotaPlatformType.DEEPSEEK_OFFICIAL.defaultModelsEndpoint }
                    ?: QuotaPlatformType.DEEPSEEK_OFFICIAL.defaultModelsEndpoint,
                sourceDescription = "数据来源：DeepSeek 官方 GET /models 接口",
                apiKey = dsAccount?.apiKey.orEmpty(),
            ),
        )

        // Command Code GOAT catalog (always enforces User-Agent: cli to avoid Cloudflare 403/1010)
        val ccAccount = accounts.firstOrNull { it.platform == QuotaPlatformType.COMMAND_CODE_GOAT }
        targets.add(
            ProviderModelsTarget(
                providerKey = "commandcode",
                providerName = ccAccount?.displayName?.ifBlank { "Command Code GOAT" } ?: "Command Code GOAT",
                badge = "CC",
                modelsEndpoint = ccAccount?.customModelsEndpoint?.ifBlank {
                    QuotaPlatformType.COMMAND_CODE_GOAT.defaultModelsEndpoint
                } ?: QuotaPlatformType.COMMAND_CODE_GOAT.defaultModelsEndpoint,
                sourceDescription = "数据来源：Command Code GET /provider/v1/models 接口（User-Agent: cli）",
                apiKey = ccAccount?.apiKey.orEmpty(),
                customUserAgent = QuotaPlatformType.COMMAND_CODE_GOAT.customUserAgent,
            ),
        )

        // OpenCode catalog (shared across Go / Zen)
        val ocAccount = accounts.firstOrNull {
            it.platform == QuotaPlatformType.OPENCODE_GO || it.platform == QuotaPlatformType.OPENCODE_ZEN
        }
        targets.add(
            ProviderModelsTarget(
                providerKey = "opencode",
                providerName = "OpenCode",
                badge = "OC",
                modelsEndpoint = ocAccount?.customModelsEndpoint?.ifBlank { QuotaPlatformType.OPENCODE_GO.defaultModelsEndpoint }
                    ?: QuotaPlatformType.OPENCODE_GO.defaultModelsEndpoint,
                sourceDescription = "数据来源：OpenCode GET /zen/v1/models 接口",
                apiKey = ocAccount?.apiKey.orEmpty(),
            ),
        )

        // Any custom OpenAI-compatible accounts that configured a /models endpoint
        accounts.filter { it.platform == QuotaPlatformType.CUSTOM_MANUAL && it.customModelsEndpoint.isNotBlank() }
            .forEach { custom ->
                targets.add(
                    ProviderModelsTarget(
                        providerKey = "custom_${custom.id}",
                        providerName = custom.displayName.ifBlank { "自定义厂商" },
                        badge = custom.platform.shortBadge,
                        modelsEndpoint = custom.customModelsEndpoint.trim(),
                        sourceDescription = "数据来源：自定义 OpenAI 兼容 ${custom.customModelsEndpoint.trim()}",
                        apiKey = custom.apiKey,
                    ),
                )
            }

        return targets
    }

    companion object {
        private const val AUTO_REFRESH_INTERVAL_MS = 5 * 60_000L
        private const val MANUAL_THROTTLE_MS = 10_000L
    }
}
