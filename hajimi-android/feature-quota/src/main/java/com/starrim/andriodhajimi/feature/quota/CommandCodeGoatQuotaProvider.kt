package com.starrim.andriodhajimi.feature.quota

import com.starrim.andriodhajimi.core.state.LanSecurityPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.time.Instant
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Quota provider for Command Code GOAT subscription & credits API.
 *
 * Endpoints (all paths customizable in Advanced Settings):
 * - GET /alpha/billing/credits       -> remaining credits + rolling 5h & weekly windows
 * - GET /alpha/usage/summary         -> current period cost / tokens / request summary
 * - GET /alpha/billing/subscriptions -> GOAT plan recognition & next cycle reset countdown
 *
 * Security & Reliability:
 * - Always enforces `User-Agent: cli` to prevent Cloudflare 403/1010 blocks.
 * - Enforces HTTPS-only base URL via [LanSecurityPolicy.validateExternalHttpsOnly].
 * - Retains last-known-good cached values whenever upstream returns 429/404/5xx or network error.
 */
class CommandCodeGoatQuotaProvider(
    private val client: OkHttpClient,
) : QuotaProvider {
    override val platformType: QuotaPlatformType = QuotaPlatformType.COMMAND_CODE_GOAT
    override val supportsAutoFetch: Boolean = true

    override suspend fun fetch(account: QuotaAccountConfig): QuotaSnapshot = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val consoleUrl = account.customConsoleUrl.ifBlank { platformType.defaultConsoleUrl }
        val apiKey = account.apiKey.trim()
        val prev = account.snapshot

        if (apiKey.isBlank()) {
            return@withContext prev.copy(
                fetchStatus = QuotaFetchStatus.AUTH_ERROR,
                isAvailable = false,
                currency = account.currency,
                statusMessage = "请先在 AI 额度设置中填写 Command Code API Key",
                consoleUrl = consoleUrl,
                updatedAtMillis = now,
            )
        }

        val rawBase = account.customApiBaseUrl.trim().ifBlank { DEFAULT_BASE_URL }.trimEnd('/')
        val validBase = LanSecurityPolicy.validateExternalHttpsOnly(rawBase).getOrElse { err ->
            return@withContext retainCacheWithStatus(
                prev = prev,
                account = account,
                consoleUrl = consoleUrl,
                status = QuotaFetchStatus.ERROR,
                message = err.message ?: "Command Code 接口地址必须为 HTTPS",
                nowMillis = now,
            )
        }.trimEnd('/')

        val creditsUrl = "$validBase${normalizePath(account.customCreditsPath, DEFAULT_CREDITS_PATH)}"
        val summaryUrl = "$validBase${normalizePath(account.customUsageSummaryPath, DEFAULT_USAGE_SUMMARY_PATH)}"
        val subsUrl = "$validBase${normalizePath(account.customSubscriptionsPath, DEFAULT_SUBSCRIPTIONS_PATH)}"

        val (creditsRes, summaryRes, subsRes) = coroutineScope {
            val cJob = async { fetchJsonEndpoint(creditsUrl, apiKey) }
            val sJob = async { fetchJsonEndpoint(summaryUrl, apiKey) }
            val bJob = async { fetchJsonEndpoint(subsUrl, apiKey) }
            Triple(cJob.await(), sJob.await(), bJob.await())
        }

        val results = listOf(creditsRes, summaryRes, subsRes)
        val authErr = results.firstOrNull { it.httpCode == 401 || it.httpCode == 403 }
        if (authErr != null && results.none { it.isSuccess }) {
            val isCfBlock = authErr.httpCode == 403 &&
                (authErr.body.contains("1010", ignoreCase = true) || authErr.body.contains("cloudflare", ignoreCase = true))
            val msg = if (isCfBlock) {
                "请求触发风控拦截（HTTP 403/1010），已附带 User-Agent: cli，请稍后重试或检查网络"
            } else {
                "Command Code API Key 无效或权限受限（HTTP ${authErr.httpCode}），请核对密钥"
            }
            return@withContext retainCacheWithStatus(
                prev = prev,
                account = account,
                consoleUrl = consoleUrl,
                status = QuotaFetchStatus.AUTH_ERROR,
                message = msg,
                nowMillis = now,
                forceUnavailable = !isCfBlock,
            )
        }

        if (results.none { it.isSuccess }) {
            val rateLimited = results.any { it.httpCode == 429 }
            val notFound = results.any { it.httpCode == 404 || it.httpCode == 410 }
            val firstCode = results.firstNotNullOfOrNull { it.httpCode }
            val firstErr = results.firstNotNullOfOrNull { it.errorMessage }
            val msg = when {
                rateLimited -> "Command Code 接口限流（HTTP 429），已保留上次成功缓存，请稍后再试"
                notFound -> "上游端点路径暂不可用（HTTP $firstCode），已保留缓存，可在高级设置微调路径"
                firstCode != null -> "Command Code 服务暂异常（HTTP $firstCode），已保留上次缓存"
                else -> "网络连接异常（${firstErr ?: "无法连接"}），已保留上次缓存"
            }
            return@withContext retainCacheWithStatus(
                prev = prev,
                account = account,
                consoleUrl = consoleUrl,
                status = QuotaFetchStatus.ERROR,
                message = msg,
                nowMillis = now,
            )
        }

        parseCombinedResponses(
            creditsBody = creditsRes.body.takeIf { creditsRes.isSuccess },
            summaryBody = summaryRes.body.takeIf { summaryRes.isSuccess },
            subscriptionsBody = subsRes.body.takeIf { subsRes.isSuccess },
            failedCount = results.count { !it.isSuccess },
            account = account,
            consoleUrl = consoleUrl,
            nowMillis = now,
        )
    }

    private fun fetchJsonEndpoint(url: String, apiKey: String): EndpointResult {
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $apiKey")
            .header("Accept", "application/json")
            .header("User-Agent", USER_AGENT)
            .get()
            .build()

        return runCatching {
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                EndpointResult(
                    httpCode = resp.code,
                    body = body,
                    isSuccess = resp.code in 200..299,
                    errorMessage = if (resp.code in 200..299) null else "HTTP ${resp.code}",
                )
            }
        }.getOrElse { err ->
            EndpointResult(
                httpCode = null,
                body = "",
                isSuccess = false,
                errorMessage = sanitizeNetError(err.message),
            )
        }
    }

    private data class EndpointResult(
        val httpCode: Int?,
        val body: String,
        val isSuccess: Boolean,
        val errorMessage: String?,
    )

    companion object {
        const val USER_AGENT = "cli"
        const val DEFAULT_BASE_URL = "https://api.commandcode.ai"
        const val DEFAULT_CREDITS_PATH = "/alpha/billing/credits"
        const val DEFAULT_USAGE_SUMMARY_PATH = "/alpha/usage/summary"
        const val DEFAULT_SUBSCRIPTIONS_PATH = "/alpha/billing/subscriptions"

        private val json = Json { ignoreUnknownKeys = true }

        fun normalizePath(customPath: String, defaultPath: String): String {
            val cleaned = customPath.trim().ifBlank { defaultPath }
            return if (cleaned.startsWith("/")) cleaned else "/$cleaned"
        }

        fun parseCombinedResponses(
            creditsBody: String?,
            summaryBody: String?,
            subscriptionsBody: String?,
            failedCount: Int = 0,
            account: QuotaAccountConfig,
            consoleUrl: String,
            nowMillis: Long,
        ): QuotaSnapshot {
            val prev = account.snapshot
            val parsedCredits = creditsBody?.let { parseCreditsPayload(it) }
            val parsedSummary = summaryBody?.let { parseUsageSummaryPayload(it) }
            val parsedSub = subscriptionsBody?.let { parseSubscriptionsPayload(it) }

            val anyStructuredData = parsedCredits != null || parsedSummary != null || parsedSub != null
            if (!anyStructuredData) {
                return retainCacheWithStatus(
                    prev = prev,
                    account = account,
                    consoleUrl = consoleUrl,
                    status = QuotaFetchStatus.ERROR,
                    message = "Command Code 返回数据格式变更或非 JSON，已保留上次缓存，可在高级设置微调端点",
                    nowMillis = nowMillis,
                )
            }

            val mergedBalance = parsedCredits?.remainingBalance ?: prev.totalBalance ?: account.manualBalance
            val mergedGranted = parsedCredits?.grantedBalance ?: prev.grantedBalance
            val mergedToppedUp = parsedCredits?.purchasedBalance ?: prev.toppedUpBalance
            val mergedCurrency = parsedCredits?.currency?.takeIf { it.isNotBlank() } ?: account.currency
            val mergedWindows = parsedCredits?.windows?.takeIf { it.isNotEmpty() } ?: prev.windows
            val mergedTier = parsedSub?.tier?.takeIf { it.isNotBlank() } ?: prev.subscriptionTier
            val mergedResetIso = parsedSub?.resetAtIso?.takeIf { it.isNotBlank() } ?: prev.subscriptionResetAtIso
            val mergedSummary = parsedSummary?.takeIf { it.isNotBlank() } ?: prev.periodSummary

            val isAvailable = (parsedCredits?.isAvailable ?: true) &&
                mergedWindows.none { it.status.equals("exceeded", ignoreCase = true) || it.percent >= 100 }

            val tierLabel = mergedTier?.takeIf { it.isNotBlank() } ?: "Command Code"
            val resetText = formatResetCountdown(mergedResetIso, nowMillis)
            val statusMessage = buildString {
                if (!isAvailable) {
                    append("$tierLabel 额度已触达限额")
                } else if (failedCount > 0) {
                    append("$tierLabel 部分同步成功（其余保留缓存）")
                } else {
                    append("$tierLabel 订阅实时同步正常")
                }
                if (resetText != null) {
                    append(" | 周期$resetText")
                }
            }

            return QuotaSnapshot(
                fetchStatus = QuotaFetchStatus.OK,
                isAvailable = isAvailable,
                currency = mergedCurrency,
                totalBalance = mergedBalance,
                toppedUpBalance = mergedToppedUp,
                grantedBalance = mergedGranted,
                windows = mergedWindows,
                subscriptionTier = mergedTier,
                subscriptionResetAtIso = mergedResetIso,
                periodSummary = mergedSummary,
                statusMessage = statusMessage,
                consoleUrl = consoleUrl,
                updatedAtMillis = nowMillis,
            )
        }

        private data class CreditsParsed(
            val remainingBalance: Double?,
            val purchasedBalance: Double?,
            val grantedBalance: Double?,
            val currency: String?,
            val isAvailable: Boolean,
            val windows: List<QuotaWindowUsage>,
        )

        private data class SubscriptionParsed(
            val tier: String?,
            val status: String?,
            val resetAtIso: String?,
        )

        private fun parseCreditsPayload(body: String): CreditsParsed? {
            val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null
            val data = root.obj("data") ?: root.obj("billing") ?: root
            val creditsObj = data.obj("credits") ?: data

            val currency = creditsObj.str("currency") ?: data.str("currency") ?: root.str("currency")

            val remaining = firstDouble(
                creditsObj,
                "available", "remaining", "remaining_credits", "remainingCredits",
                "available_credits", "availableCredits", "balance", "total_balance", "totalBalance",
                "credits_remaining", "creditsRemaining",
            ) ?: firstDouble(
                data,
                "available", "remaining", "remaining_credits", "remainingCredits",
                "available_credits", "availableCredits", "balance", "credits",
            ) ?: firstCentsToDollars(
                creditsObj,
                "available_cents", "availableCents", "remaining_cents", "remainingCents", "balance_cents", "balanceCents",
            ) ?: firstCentsToDollars(
                data,
                "available_cents", "availableCents", "remaining_cents", "remainingCents", "balance_cents", "balanceCents",
            )

            val purchased = firstDouble(creditsObj, "purchased", "topped_up", "toppedUp", "paid")
                ?: firstCentsToDollars(creditsObj, "purchased_cents", "topped_up_cents")
            val granted = firstDouble(creditsObj, "granted", "bonus", "included", "subscription_credits")
                ?: firstCentsToDollars(creditsObj, "granted_cents", "bonus_cents")

            val windows = ArrayList<QuotaWindowUsage>()
            val limitsObj = data.obj("limits") ?: data.obj("windows") ?: data.obj("rate_limits") ?: data.obj("rateLimits") ?: data

            extractFlexibleWindow(
                limitsObj,
                listOf("five_hour", "fiveHour", "rolling_5h", "rolling5h", "rolling", "5h", "window_5h", "short_window"),
                "5小时",
            )?.let(windows::add)

            extractFlexibleWindow(
                limitsObj,
                listOf("weekly", "week", "7d", "rolling_7d", "rolling7d", "weekly_limit", "weeklyLimit"),
                "每周",
            )?.let(windows::add)

            extractFlexibleWindow(
                limitsObj,
                listOf("monthly", "month", "30d", "billing_cycle"),
                "本月",
            )?.let(windows::add)

            if (windows.isEmpty()) {
                val arr = data.arr("windows") ?: data.arr("limits") ?: data.arr("rate_limits") ?: data.arr("rateLimits")
                arr?.forEach { elem ->
                    val obj = runCatching { elem.jsonObject }.getOrNull() ?: return@forEach
                    val rawName = obj.str("label") ?: obj.str("name") ?: obj.str("window") ?: obj.str("type") ?: ""
                    val label = when {
                        rawName.contains("5", ignoreCase = true) || rawName.contains("five", ignoreCase = true) ||
                            rawName.contains("rolling", ignoreCase = true) -> "5小时"
                        rawName.contains("week", ignoreCase = true) || rawName.contains("7d", ignoreCase = true) -> "每周"
                        rawName.contains("month", ignoreCase = true) || rawName.contains("30d", ignoreCase = true) -> "本月"
                        rawName.isNotBlank() -> rawName.take(8)
                        else -> return@forEach
                    }
                    parseWindowObject(obj, label)?.let(windows::add)
                }
            }

            if (remaining == null && windows.isEmpty() && purchased == null && granted == null) {
                return null
            }

            val explicitAvail = creditsObj["is_available"]?.jsonPrimitive?.booleanOrNull
                ?: data["is_available"]?.jsonPrimitive?.booleanOrNull
                ?: true
            val isAvailable = explicitAvail && (remaining == null || remaining > 0.0)

            return CreditsParsed(
                remainingBalance = remaining,
                purchasedBalance = purchased,
                grantedBalance = granted,
                currency = currency,
                isAvailable = isAvailable,
                windows = windows,
            )
        }

        private fun parseUsageSummaryPayload(body: String): String? {
            val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null
            val data = root.obj("data") ?: root.obj("summary") ?: root.obj("usage") ?: root

            val cost = firstDouble(
                data,
                "total_cost", "totalCost", "cost_usd", "costUsd", "spent", "total_spent", "totalSpent",
                "credits_used", "creditsUsed", "used_credits", "usedCredits", "cost",
            ) ?: firstCentsToDollars(data, "total_cost_cents", "cost_cents", "spent_cents")

            val tokens = firstLong(data, "total_tokens", "totalTokens", "tokens")
            val requests = firstLong(data, "total_requests", "totalRequests", "requests", "request_count", "requestCount")

            val parts = ArrayList<String>()
            if (cost != null) {
                parts.add("当期已用 ${QuotaFormatting.formatMoney(cost, "USD")}")
            }
            if (tokens != null && tokens > 0L) {
                parts.add("${formatCompactCount(tokens)} tokens")
            }
            if (requests != null && requests > 0L) {
                parts.add("$requests 次请求")
            }
            return parts.takeIf { it.isNotEmpty() }?.joinToString(" | ")
        }

        private fun parseSubscriptionsPayload(body: String): SubscriptionParsed? {
            val rootEl = runCatching { json.parseToJsonElement(body) }.getOrNull() ?: return null
            val candidates = ArrayList<JsonObject>()
            when (rootEl) {
                is JsonArray -> rootEl.mapNotNullTo(candidates) { runCatching { it.jsonObject }.getOrNull() }
                is JsonObject -> {
                    val subArr = rootEl.arr("subscriptions")
                        ?: rootEl.arr("data")
                        ?: rootEl.obj("data")?.arr("subscriptions")
                        ?: rootEl.arr("items")
                    if (subArr != null) {
                        subArr.mapNotNullTo(candidates) { runCatching { it.jsonObject }.getOrNull() }
                    } else {
                        val single = rootEl.obj("subscription") ?: rootEl.obj("data") ?: rootEl
                        candidates.add(single)
                    }
                }
                else -> return null
            }

            if (candidates.isEmpty()) return null

            // Prefer active GOAT subscription if multiple exist
            val chosen = candidates.firstOrNull { obj ->
                val tier = extractTierName(obj).orEmpty()
                val st = (obj.str("status") ?: "").lowercase()
                tier.contains("goat", ignoreCase = true) && (st.isBlank() || st == "active" || st == "trialing")
            } ?: candidates.firstOrNull { obj ->
                val st = (obj.str("status") ?: "").lowercase()
                st == "active" || st == "trialing"
            } ?: candidates.first()

            val rawTier = extractTierName(chosen)
            val normalizedTier = when {
                rawTier == null -> null
                rawTier.contains("goat", ignoreCase = true) -> "GOAT"
                else -> rawTier.trim().take(18)
            }
            val status = chosen.str("status")
            val resetIso = extractIsoTimestamp(
                chosen,
                "current_period_end", "currentPeriodEnd", "renews_at", "renewsAt",
                "resets_at", "resetsAt", "next_reset_at", "nextResetAt",
                "billing_cycle_end", "billingCycleEnd", "period_end", "periodEnd",
            )

            if (normalizedTier == null && resetIso == null && status == null) return null
            return SubscriptionParsed(tier = normalizedTier, status = status, resetAtIso = resetIso)
        }

        private fun extractTierName(obj: JsonObject): String? {
            return obj.str("plan_name")
                ?: obj.str("planName")
                ?: obj.str("tier")
                ?: obj.str("subscription_tier")
                ?: obj.str("product_name")
                ?: obj.str("productName")
                ?: obj.str("name")
                ?: obj.str("plan")
                ?: obj.obj("plan")?.let { it.str("name") ?: it.str("tier") ?: it.str("id") }
                ?: obj.obj("product")?.let { it.str("name") ?: it.str("tier") }
        }

        private fun extractFlexibleWindow(
            container: JsonObject,
            keys: List<String>,
            label: String,
        ): QuotaWindowUsage? {
            for (k in keys) {
                val obj = container.obj(k) ?: continue
                parseWindowObject(obj, label)?.let { return it }
            }
            return null
        }

        private fun parseWindowObject(obj: JsonObject, label: String): QuotaWindowUsage? {
            val directPct = firstDouble(obj, "percent", "used_percent", "usedPercent", "percentage", "usage_percent", "utilization")
            val computedPct = when {
                directPct != null -> {
                    // Handle 0..1 normalized ratios vs 0..100 percentages
                    if (directPct > 0.0 && directPct <= 1.0 && obj["utilization"] != null) {
                        (directPct * 100.0).roundToInt()
                    } else {
                        directPct.roundToInt()
                    }
                }
                else -> {
                    val limit = firstDouble(obj, "limit", "max", "quota", "total", "cap")
                    val used = firstDouble(obj, "used", "consumed", "spent", "current")
                    val remaining = firstDouble(obj, "remaining", "available")
                    when {
                        limit != null && limit > 0.0 && used != null -> ((used / limit) * 100.0).roundToInt()
                        limit != null && limit > 0.0 && remaining != null -> (((limit - remaining) / limit) * 100.0).roundToInt()
                        else -> null
                    }
                }
            } ?: return null

            val resetsAt = extractIsoTimestamp(obj, "resets_at", "resetsAt", "reset_at", "resetAt", "next_reset_at", "nextResetAt")
            val status = obj.str("status") ?: if (computedPct >= 100) "exceeded" else "ok"
            return QuotaWindowUsage(
                label = label,
                percent = computedPct.coerceIn(0, 100),
                resetsAtIso = resetsAt,
                status = status,
            )
        }

        private fun extractIsoTimestamp(obj: JsonObject, vararg keys: String): String? {
            for (k in keys) {
                val el = obj[k] ?: continue
                val prim = runCatching { el.jsonPrimitive }.getOrNull() ?: continue
                val str = prim.contentOrNull?.trim()
                if (!str.isNullOrBlank()) {
                    if (runCatching { Instant.parse(str) }.isSuccess) {
                        return str
                    }
                    val epoch = str.toLongOrNull()
                    if (epoch != null && epoch > 0L) {
                        val ms = if (epoch < 10_000_000_000L) epoch * 1000L else epoch
                        return Instant.ofEpochMilli(ms).toString()
                    }
                }
                val num = prim.longOrNull
                if (num != null && num > 0L) {
                    val ms = if (num < 10_000_000_000L) num * 1000L else num
                    return Instant.ofEpochMilli(ms).toString()
                }
            }
            return null
        }

        private fun retainCacheWithStatus(
            prev: QuotaSnapshot,
            account: QuotaAccountConfig,
            consoleUrl: String,
            status: QuotaFetchStatus,
            message: String,
            nowMillis: Long,
            forceUnavailable: Boolean = false,
        ): QuotaSnapshot {
            return QuotaSnapshot(
                fetchStatus = status,
                isAvailable = if (forceUnavailable) false else prev.isAvailable,
                currency = prev.currency.ifBlank { account.currency },
                totalBalance = prev.totalBalance ?: account.manualBalance,
                toppedUpBalance = prev.toppedUpBalance,
                grantedBalance = prev.grantedBalance,
                windows = prev.windows,
                subscriptionTier = prev.subscriptionTier,
                subscriptionResetAtIso = prev.subscriptionResetAtIso,
                periodSummary = prev.periodSummary,
                statusMessage = message,
                consoleUrl = consoleUrl,
                updatedAtMillis = nowMillis,
            )
        }

        private fun JsonObject.obj(key: String): JsonObject? =
            this[key]?.let { runCatching { it.jsonObject }.getOrNull() }

        private fun JsonObject.arr(key: String): JsonArray? =
            this[key]?.let { runCatching { it.jsonArray }.getOrNull() }

        private fun JsonObject.str(key: String): String? =
            this[key]?.let { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() }?.takeIf { it.isNotBlank() }

        private fun firstDouble(obj: JsonObject, vararg keys: String): Double? {
            for (k in keys) {
                val prim = obj[k]?.let { runCatching { it.jsonPrimitive }.getOrNull() } ?: continue
                prim.doubleOrNull?.let { return it }
                prim.contentOrNull?.toDoubleOrNull()?.let { return it }
            }
            return null
        }

        private fun firstCentsToDollars(obj: JsonObject, vararg keys: String): Double? {
            val cents = firstDouble(obj, *keys) ?: return null
            return cents / 100.0
        }

        private fun firstLong(obj: JsonObject, vararg keys: String): Long? {
            for (k in keys) {
                val prim = obj[k]?.let { runCatching { it.jsonPrimitive }.getOrNull() } ?: continue
                prim.longOrNull?.let { return it }
                prim.intOrNull?.toLong()?.let { return it }
                prim.contentOrNull?.toLongOrNull()?.let { return it }
            }
            return null
        }

        private fun formatCompactCount(n: Long): String {
            return when {
                n >= 1_000_000L -> String.format(Locale.US, "%.1fM", n / 1_000_000.0)
                n >= 1_000L -> String.format(Locale.US, "%.1fK", n / 1_000.0)
                else -> n.toString()
            }
        }

        private fun sanitizeNetError(raw: String?): String {
            val msg = raw.orEmpty()
            return when {
                msg.contains("timeout", ignoreCase = true) -> "连接超时"
                msg.contains("UnknownHost", ignoreCase = true) -> "域名解析失败"
                msg.contains("SSL", ignoreCase = true) -> "TLS 握手失败"
                msg.isBlank() -> "网络不可达"
                else -> msg.take(48)
            }
        }
    }
}
