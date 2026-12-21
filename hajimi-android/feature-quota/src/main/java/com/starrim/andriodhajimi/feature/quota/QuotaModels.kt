package com.starrim.andriodhajimi.feature.quota

import kotlinx.serialization.Serializable
import java.util.UUID

@Serializable
enum class QuotaBoardStyle {
    PROGRESS_BARS,
    HEATMAP_SNAKE,
}

@Serializable
enum class QuotaPlatformType(
    val displayTitle: String,
    val shortBadge: String,
    val defaultCurrency: String,
    val defaultConsoleUrl: String,
    val supportsApiKey: Boolean,
    val defaultModelsEndpoint: String = "",
    val modelsSourceDescription: String = "",
    val customUserAgent: String = "",
) {
    DEEPSEEK_OFFICIAL(
        displayTitle = "DeepSeek 官方 API",
        shortBadge = "DS",
        defaultCurrency = "CNY",
        defaultConsoleUrl = "https://platform.deepseek.com/usage",
        supportsApiKey = true,
        defaultModelsEndpoint = "https://api.deepseek.com/models",
        modelsSourceDescription = "DeepSeek 官方 OpenAI 兼容 GET /models 接口",
    ),
    COMMAND_CODE_GOAT(
        displayTitle = "Command Code GOAT",
        shortBadge = "CC",
        defaultCurrency = "USD",
        defaultConsoleUrl = "https://commandcode.ai",
        supportsApiKey = true,
        defaultModelsEndpoint = "https://api.commandcode.ai/provider/v1/models",
        modelsSourceDescription = "Command Code GET /provider/v1/models 接口（User-Agent: cli）",
        customUserAgent = "cli",
    ),
    OPENCODE_GO(
        displayTitle = "OpenCode Go",
        shortBadge = "GO",
        defaultCurrency = "USD",
        defaultConsoleUrl = "https://opencode.ai/zen",
        supportsApiKey = true,
        defaultModelsEndpoint = "https://opencode.ai/zen/v1/models",
        modelsSourceDescription = "OpenCode GET /zen/v1/models 接口",
    ),
    OPENCODE_ZEN(
        displayTitle = "OpenCode Zen / Console",
        shortBadge = "ZN",
        defaultCurrency = "USD",
        defaultConsoleUrl = "https://opencode.ai/zen",
        supportsApiKey = false,
        defaultModelsEndpoint = "https://opencode.ai/zen/v1/models",
        modelsSourceDescription = "OpenCode Zen GET /zen/v1/models 接口",
    ),
    CUSTOM_MANUAL(
        displayTitle = "自定义 / 兼容平台",
        shortBadge = "AI",
        defaultCurrency = "USD",
        defaultConsoleUrl = "",
        supportsApiKey = false,
        defaultModelsEndpoint = "",
        modelsSourceDescription = "自定义 OpenAI 兼容 /models 接口",
    ),
}

@Serializable
enum class QuotaFetchStatus {
    NEVER_SYNCED,
    OK,
    DEGRADED_MANUAL,
    AUTH_ERROR,
    ERROR,
}

@Serializable
data class QuotaWindowUsage(
    val label: String,
    val percent: Int,
    val resetsAtIso: String? = null,
    val status: String = "ok",
)

@Serializable
data class QuotaSnapshot(
    val fetchStatus: QuotaFetchStatus = QuotaFetchStatus.NEVER_SYNCED,
    val isAvailable: Boolean = true,
    val currency: String = "CNY",
    val totalBalance: Double? = null,
    val toppedUpBalance: Double? = null,
    val grantedBalance: Double? = null,
    val windows: List<QuotaWindowUsage> = emptyList(),
    val subscriptionTier: String? = null,
    val subscriptionResetAtIso: String? = null,
    val periodSummary: String? = null,
    val statusMessage: String = "尚未刷新",
    val consoleUrl: String? = null,
    val updatedAtMillis: Long = 0L,
)

@Serializable
data class QuotaAccountConfig(
    val id: String = UUID.randomUUID().toString(),
    val platform: QuotaPlatformType,
    val displayName: String,
    val apiKey: String = "",
    val currency: String = platform.defaultCurrency,
    val manualBalance: Double? = null,
    val referenceBudget: Double? = null,
    val lowBalanceThreshold: Double? = null,
    val highUsagePercentThreshold: Int = 85,
    val customConsoleUrl: String = "",
    val customModelsEndpoint: String = "",
    val customApiBaseUrl: String = "",
    val customCreditsPath: String = "",
    val customUsageSummaryPath: String = "",
    val customSubscriptionsPath: String = "",
    val notes: String = "",
    val snapshot: QuotaSnapshot = QuotaSnapshot(
        fetchStatus = if (platform.supportsApiKey) QuotaFetchStatus.NEVER_SYNCED else QuotaFetchStatus.DEGRADED_MANUAL,
        currency = platform.defaultCurrency,
        totalBalance = manualBalance,
        consoleUrl = platform.defaultConsoleUrl.ifBlank { null },
        statusMessage = if (platform.supportsApiKey) "等待刷新" else "本地手动记账模式",
    ),
    val enabled: Boolean = true,
)

@Serializable
data class ProviderModelItem(
    val id: String,
    val ownedBy: String = "",
    val isNew: Boolean = false,
    val firstSeenAtMillis: Long = 0L,
)

@Serializable
data class ProviderModelCatalog(
    val providerKey: String,
    val providerName: String,
    val badge: String,
    val sourceDescription: String,
    val modelsEndpoint: String,
    val models: List<ProviderModelItem> = emptyList(),
    val knownModelIds: List<String> = emptyList(),
    val updatedAtMillis: Long = 0L,
    val statusMessage: String = "尚未拉取模型列表",
)

@Serializable
data class QuotaRefreshSettings(
    val backgroundRefreshEnabled: Boolean = false,
    val backgroundRefreshIntervalHours: Int = 3,
    val lastFullRefreshAtMillis: Long = 0L,
    val boardStyle: QuotaBoardStyle = QuotaBoardStyle.PROGRESS_BARS,
    val snakeTrailAnimationEnabled: Boolean = true,
    val providerCatalogs: List<ProviderModelCatalog> = emptyList(),
    val dailyActivityLevels: Map<String, Int> = emptyMap(),
)

@Serializable
data class QuotaVaultPayload(
    val version: Int = 2,
    val accounts: List<QuotaAccountConfig> = emptyList(),
    val settings: QuotaRefreshSettings = QuotaRefreshSettings(),
)

/**
 * Secret-free summary written for the Glance desktop widget.
 * Never contains API keys or sensitive credentials.
 */
@Serializable
data class QuotaWidgetItem(
    val id: String,
    val badge: String,
    val title: String,
    val headline: String,
    val subline: String,
    val isAlert: Boolean,
)

@Serializable
data class QuotaWidgetSummary(
    val items: List<QuotaWidgetItem> = emptyList(),
    val alertCount: Int = 0,
    val updatedAtMillis: Long = 0L,
)

object QuotaFormatting {

    fun maskApiKey(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return "未配置 Key"
        if (trimmed.length <= 8) return "****"
        val prefix = trimmed.take(3)
        val suffix = trimmed.takeLast(4)
        return "$prefix****$suffix"
    }

    fun currencySymbol(currency: String): String {
        return when (currency.uppercase()) {
            "CNY", "RMB" -> "¥"
            "USD" -> "$"
            "EUR" -> "€"
            else -> "$currency "
        }
    }

    fun formatMoney(amount: Double?, currency: String): String {
        if (amount == null) return "--"
        return "${currencySymbol(currency)}${"%.2f".format(amount)}"
    }

    fun computeProgressFraction(account: QuotaAccountConfig): Float {
        val snap = account.snapshot
        if (snap.windows.isNotEmpty()) {
            val maxPct = snap.windows.maxOfOrNull { it.percent } ?: 0
            return (maxPct.coerceIn(0, 100)) / 100f
        }
        val balance = snap.totalBalance ?: account.manualBalance ?: return 0f
        val reference = account.referenceBudget?.takeIf { it > 0.0 }
            ?: (account.lowBalanceThreshold?.takeIf { it > 0.0 }?.times(5.0))
            ?: maxOf(balance, 50.0)
        return (balance / reference).toFloat().coerceIn(0f, 1f)
    }

    fun isAlertTriggered(account: QuotaAccountConfig): Boolean {
        val snap = account.snapshot
        if (snap.fetchStatus == QuotaFetchStatus.AUTH_ERROR) return true
        if (!snap.isAvailable) return true

        val effectiveBalance = snap.totalBalance ?: account.manualBalance
        val lowThreshold = account.lowBalanceThreshold
        if (effectiveBalance != null && lowThreshold != null && effectiveBalance <= lowThreshold) {
            return true
        }

        val maxWindow = snap.windows.maxOfOrNull { it.percent }
        if (maxWindow != null && maxWindow >= account.highUsagePercentThreshold.coerceIn(50, 100)) {
            return true
        }
        return false
    }

    fun buildWidgetItem(account: QuotaAccountConfig): QuotaWidgetItem {
        val snap = account.snapshot
        val isAlert = isAlertTriggered(account)
        val headline = when {
            snap.fetchStatus == QuotaFetchStatus.AUTH_ERROR -> "Key 异常"
            snap.totalBalance != null && snap.windows.isNotEmpty() -> {
                val bal = formatMoney(snap.totalBalance, snap.currency)
                val tierPrefix = snap.subscriptionTier?.takeIf { it.isNotBlank() }?.let { "$it " }.orEmpty()
                "$tierPrefix$bal"
            }
            snap.windows.isNotEmpty() -> {
                val top = snap.windows.first()
                "${top.label} ${top.percent}%"
            }
            snap.totalBalance != null -> formatMoney(snap.totalBalance, snap.currency)
            account.manualBalance != null -> formatMoney(account.manualBalance, account.currency)
            snap.fetchStatus == QuotaFetchStatus.ERROR -> "拉取失败"
            else -> "待刷新"
        }

        val subline = when {
            snap.totalBalance != null && snap.windows.isNotEmpty() ->
                snap.windows.take(2).joinToString(" / ") { "${it.label} ${it.percent}%" }
            snap.windows.size >= 2 -> snap.windows.drop(1).take(2).joinToString(" / ") { "${it.label} ${it.percent}%" }
            snap.toppedUpBalance != null && snap.grantedBalance != null ->
                "充值 ${formatMoney(snap.toppedUpBalance, snap.currency)} / 赠 ${formatMoney(snap.grantedBalance, snap.currency)}"
            !snap.periodSummary.isNullOrBlank() -> snap.periodSummary.take(22)
            snap.fetchStatus == QuotaFetchStatus.DEGRADED_MANUAL -> "手动记账"
            else -> snap.statusMessage.take(18)
        }

        return QuotaWidgetItem(
            id = account.id,
            badge = account.platform.shortBadge,
            title = account.displayName.ifBlank { account.platform.displayTitle },
            headline = headline,
            subline = subline,
            isAlert = isAlert,
        )
    }
}
