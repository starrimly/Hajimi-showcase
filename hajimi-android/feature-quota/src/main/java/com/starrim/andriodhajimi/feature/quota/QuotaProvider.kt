package com.starrim.andriodhajimi.feature.quota

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit

interface QuotaProvider {
    val platformType: QuotaPlatformType
    val supportsAutoFetch: Boolean
    suspend fun fetch(account: QuotaAccountConfig): QuotaSnapshot
}

class QuotaProviderRegistry(
    httpClient: OkHttpClient = defaultQuotaHttpClient(),
) {
    private val providers: Map<QuotaPlatformType, QuotaProvider> = listOf(
        DeepSeekQuotaProvider(httpClient),
        CommandCodeGoatQuotaProvider(httpClient),
        OpenCodeGoQuotaProvider(httpClient),
        OpenCodeZenQuotaProvider(),
        CustomManualQuotaProvider(),
    ).associateBy { it.platformType }

    fun get(type: QuotaPlatformType): QuotaProvider {
        return providers[type] ?: CustomManualQuotaProvider()
    }

    companion object {
        fun defaultQuotaHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .addInterceptor(com.starrim.andriodhajimi.core.state.LanSecurityPolicy.StrictTransportInterceptor(allowPrivateLanCleartext = false))
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(8, TimeUnit.SECONDS)
            .build()
    }
}

class DeepSeekQuotaProvider(
    private val client: OkHttpClient,
) : QuotaProvider {
    override val platformType: QuotaPlatformType = QuotaPlatformType.DEEPSEEK_OFFICIAL
    override val supportsAutoFetch: Boolean = true

    override suspend fun fetch(account: QuotaAccountConfig): QuotaSnapshot = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val consoleUrl = account.customConsoleUrl.ifBlank { platformType.defaultConsoleUrl }
        val apiKey = account.apiKey.trim()
        if (apiKey.isBlank()) {
            return@withContext QuotaSnapshot(
                fetchStatus = QuotaFetchStatus.AUTH_ERROR,
                isAvailable = false,
                currency = account.currency,
                statusMessage = "请先填写 DeepSeek API Key",
                consoleUrl = consoleUrl,
                updatedAtMillis = now,
            )
        }

        val req = Request.Builder()
            .url(ENDPOINT)
            .header("Authorization", "Bearer $apiKey")
            .header("Accept", "application/json")
            .get()
            .build()

        runCatching {
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                when (resp.code) {
                    in 200..299 -> parseResponseBody(
                        body = body,
                        preferredCurrency = account.currency,
                        consoleUrl = consoleUrl,
                        nowMillis = now,
                    )
                    401, 403 -> QuotaSnapshot(
                        fetchStatus = QuotaFetchStatus.AUTH_ERROR,
                        isAvailable = false,
                        currency = account.currency,
                        statusMessage = "API Key 无效或权限受限（HTTP ${resp.code}），请核对 DeepSeek 密钥",
                        consoleUrl = consoleUrl,
                        updatedAtMillis = now,
                    )
                    429 -> QuotaSnapshot(
                        fetchStatus = QuotaFetchStatus.ERROR,
                        isAvailable = true,
                        currency = account.currency,
                        totalBalance = account.snapshot.totalBalance,
                        toppedUpBalance = account.snapshot.toppedUpBalance,
                        grantedBalance = account.snapshot.grantedBalance,
                        statusMessage = "请求过于频繁（HTTP 429），请稍后再刷新",
                        consoleUrl = consoleUrl,
                        updatedAtMillis = now,
                    )
                    else -> QuotaSnapshot(
                        fetchStatus = QuotaFetchStatus.ERROR,
                        isAvailable = true,
                        currency = account.currency,
                        totalBalance = account.snapshot.totalBalance,
                        statusMessage = "DeepSeek 服务返回异常（HTTP ${resp.code}）",
                        consoleUrl = consoleUrl,
                        updatedAtMillis = now,
                    )
                }
            }
        }.getOrElse { err ->
            QuotaSnapshot(
                fetchStatus = QuotaFetchStatus.ERROR,
                isAvailable = account.snapshot.isAvailable,
                currency = account.currency,
                totalBalance = account.snapshot.totalBalance,
                toppedUpBalance = account.snapshot.toppedUpBalance,
                grantedBalance = account.snapshot.grantedBalance,
                statusMessage = "网络连接失败：${sanitizeErrorMessage(err.message)}",
                consoleUrl = consoleUrl,
                updatedAtMillis = now,
            )
        }
    }

    companion object {
        const val ENDPOINT = "https://api.deepseek.com/user/balance"
        private val json = Json { ignoreUnknownKeys = true }

        fun parseResponseBody(
            body: String,
            preferredCurrency: String,
            consoleUrl: String,
            nowMillis: Long,
        ): QuotaSnapshot {
            return runCatching {
                val root = json.parseToJsonElement(body).jsonObject
                val isAvailable = root["is_available"]?.jsonPrimitive?.booleanOrNull ?: true
                val infos = root["balance_infos"]?.jsonArray.orEmpty().mapNotNull {
                    runCatching { it.jsonObject }.getOrNull()
                }
                val chosen = infos.firstOrNull {
                    it["currency"]?.jsonPrimitive?.contentOrNull.equals(preferredCurrency, ignoreCase = true)
                } ?: infos.firstOrNull()

                val currency = chosen?.get("currency")?.jsonPrimitive?.contentOrNull ?: preferredCurrency
                val total = chosen?.get("total_balance")?.jsonPrimitive?.contentOrNull?.toDoubleOrNull()
                val granted = chosen?.get("granted_balance")?.jsonPrimitive?.contentOrNull?.toDoubleOrNull()
                val toppedUp = chosen?.get("topped_up_balance")?.jsonPrimitive?.contentOrNull?.toDoubleOrNull()

                QuotaSnapshot(
                    fetchStatus = QuotaFetchStatus.OK,
                    isAvailable = isAvailable,
                    currency = currency,
                    totalBalance = total,
                    toppedUpBalance = toppedUp,
                    grantedBalance = granted,
                    statusMessage = if (isAvailable) "官方接口实时同步正常" else "账号当前不可用或余额不足",
                    consoleUrl = consoleUrl,
                    updatedAtMillis = nowMillis,
                )
            }.getOrElse {
                QuotaSnapshot(
                    fetchStatus = QuotaFetchStatus.ERROR,
                    isAvailable = true,
                    currency = preferredCurrency,
                    statusMessage = "DeepSeek 返回数据解析失败",
                    consoleUrl = consoleUrl,
                    updatedAtMillis = nowMillis,
                )
            }
        }
    }
}

class OpenCodeGoQuotaProvider(
    private val client: OkHttpClient,
) : QuotaProvider {
    override val platformType: QuotaPlatformType = QuotaPlatformType.OPENCODE_GO
    override val supportsAutoFetch: Boolean = true

    override suspend fun fetch(account: QuotaAccountConfig): QuotaSnapshot = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val consoleUrl = account.customConsoleUrl.ifBlank { platformType.defaultConsoleUrl }
        val apiKey = account.apiKey.trim()

        if (apiKey.isBlank()) {
            return@withContext QuotaSnapshot(
                fetchStatus = QuotaFetchStatus.DEGRADED_MANUAL,
                isAvailable = true,
                currency = account.currency,
                totalBalance = account.manualBalance,
                statusMessage = "未填写 OpenCode Key，当前为手动记账 / 控制台模式",
                consoleUrl = consoleUrl,
                updatedAtMillis = now,
            )
        }

        val req = Request.Builder()
            .url(ENDPOINT)
            .header("Authorization", "Bearer $apiKey")
            .header("Accept", "application/json")
            .get()
            .build()

        runCatching {
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                when (resp.code) {
                    in 200..299 -> parseResponseBody(
                        body = body,
                        account = account,
                        consoleUrl = consoleUrl,
                        nowMillis = now,
                    )
                    401, 403 -> QuotaSnapshot(
                        fetchStatus = QuotaFetchStatus.AUTH_ERROR,
                        isAvailable = false,
                        currency = account.currency,
                        totalBalance = account.manualBalance,
                        statusMessage = "OpenCode Go 凭证校验失败（HTTP ${resp.code}），请核对 Key",
                        consoleUrl = consoleUrl,
                        updatedAtMillis = now,
                    )
                    404, 410 -> degradedSnapshot(
                        account = account,
                        consoleUrl = consoleUrl,
                        nowMillis = now,
                        reason = "OpenCode Go 非官方用量接口已变动（HTTP ${resp.code}），已自动降级为手动/控制台模式",
                    )
                    else -> degradedSnapshot(
                        account = account,
                        consoleUrl = consoleUrl,
                        nowMillis = now,
                        reason = "OpenCode Go 接口暂不可用（HTTP ${resp.code}），已降级显示本地记录",
                    )
                }
            }
        }.getOrElse { err ->
            degradedSnapshot(
                account = account,
                consoleUrl = consoleUrl,
                nowMillis = now,
                reason = "无法连接 OpenCode Go（${sanitizeErrorMessage(err.message)}），已降级显示本地记录",
            )
        }
    }

    companion object {
        const val ENDPOINT = "https://opencode.ai/inference/go/v1/usage"
        private val json = Json { ignoreUnknownKeys = true }

        fun parseResponseBody(
            body: String,
            account: QuotaAccountConfig,
            consoleUrl: String,
            nowMillis: Long,
        ): QuotaSnapshot {
            return runCatching {
                val root = json.parseToJsonElement(body).jsonObject
                val container = root["usage"]?.let { runCatching { it.jsonObject }.getOrNull() }
                    ?: root["data"]?.let { runCatching { it.jsonObject }.getOrNull() }
                    ?: root

                val windows = ArrayList<QuotaWindowUsage>()
                extractWindow(container, listOf("rolling", "fiveHour", "five_hour", "5h"), "5小时")?.let(windows::add)
                extractWindow(container, listOf("weekly", "week", "7d"), "每周")?.let(windows::add)
                extractWindow(container, listOf("monthly", "month", "30d"), "本月")?.let(windows::add)

                if (windows.isEmpty()) {
                    return degradedSnapshot(
                        account = account,
                        consoleUrl = consoleUrl,
                        nowMillis = nowMillis,
                        reason = "OpenCode Go 返回格式与预期不符，已自动降级为手动/控制台模式",
                    )
                }

                val available = windows.none { it.status.equals("exceeded", ignoreCase = true) || it.percent >= 100 }
                QuotaSnapshot(
                    fetchStatus = QuotaFetchStatus.OK,
                    isAvailable = available,
                    currency = account.currency,
                    totalBalance = account.manualBalance,
                    windows = windows,
                    statusMessage = if (available) "OpenCode Go 窗口额度同步正常" else "部分滚动窗口已触达上限",
                    consoleUrl = consoleUrl,
                    updatedAtMillis = nowMillis,
                )
            }.getOrElse {
                degradedSnapshot(
                    account = account,
                    consoleUrl = consoleUrl,
                    nowMillis = nowMillis,
                    reason = "OpenCode Go 非官方接口返回非 JSON 内容，已自动降级为手动/控制台模式",
                )
            }
        }

        private fun extractWindow(
            container: JsonObject,
            candidateKeys: List<String>,
            label: String,
        ): QuotaWindowUsage? {
            for (key in candidateKeys) {
                val obj = container[key]?.let { runCatching { it.jsonObject }.getOrNull() } ?: continue
                val percent = obj["percent"]?.jsonPrimitive?.intOrNull
                    ?: obj["percent"]?.jsonPrimitive?.doubleOrNull?.toInt()
                    ?: obj["usedPercent"]?.jsonPrimitive?.intOrNull
                    ?: obj["percentage"]?.jsonPrimitive?.intOrNull
                    ?: continue
                val resetsAt = obj["resetsAt"]?.jsonPrimitive?.contentOrNull
                    ?: obj["resets_at"]?.jsonPrimitive?.contentOrNull
                    ?: obj["resetAt"]?.jsonPrimitive?.contentOrNull
                val status = obj["status"]?.jsonPrimitive?.contentOrNull ?: "ok"
                return QuotaWindowUsage(
                    label = label,
                    percent = percent.coerceIn(0, 100),
                    resetsAtIso = resetsAt,
                    status = status,
                )
            }
            return null
        }

        private fun degradedSnapshot(
            account: QuotaAccountConfig,
            consoleUrl: String,
            nowMillis: Long,
            reason: String,
        ): QuotaSnapshot {
            return QuotaSnapshot(
                fetchStatus = QuotaFetchStatus.DEGRADED_MANUAL,
                isAvailable = true,
                currency = account.currency,
                totalBalance = account.manualBalance,
                windows = account.snapshot.windows,
                statusMessage = reason,
                consoleUrl = consoleUrl,
                updatedAtMillis = nowMillis,
            )
        }
    }
}

class OpenCodeZenQuotaProvider : QuotaProvider {
    override val platformType: QuotaPlatformType = QuotaPlatformType.OPENCODE_ZEN
    override val supportsAutoFetch: Boolean = false

    override suspend fun fetch(account: QuotaAccountConfig): QuotaSnapshot {
        return QuotaSnapshot(
            fetchStatus = QuotaFetchStatus.DEGRADED_MANUAL,
            isAvailable = true,
            currency = account.currency,
            totalBalance = account.manualBalance,
            statusMessage = "官方暂未开放 API Key 余额查询，支持本地记账与一键跳转控制台",
            consoleUrl = account.customConsoleUrl.ifBlank { platformType.defaultConsoleUrl },
            updatedAtMillis = System.currentTimeMillis(),
        )
    }
}

class CustomManualQuotaProvider : QuotaProvider {
    override val platformType: QuotaPlatformType = QuotaPlatformType.CUSTOM_MANUAL
    override val supportsAutoFetch: Boolean = false

    override suspend fun fetch(account: QuotaAccountConfig): QuotaSnapshot {
        return QuotaSnapshot(
            fetchStatus = QuotaFetchStatus.DEGRADED_MANUAL,
            isAvailable = true,
            currency = account.currency,
            totalBalance = account.manualBalance,
            statusMessage = account.notes.ifBlank { "自定义平台（预留 SPI 扩展位，当前本地记账）" },
            consoleUrl = account.customConsoleUrl.ifBlank { null },
            updatedAtMillis = System.currentTimeMillis(),
        )
    }
}

fun formatResetCountdown(isoTime: String?, nowMillis: Long = System.currentTimeMillis()): String? {
    if (isoTime.isNullOrBlank()) return null
    val target = runCatching { Instant.parse(isoTime) }.getOrNull() ?: return null
    val diff = Duration.between(Instant.ofEpochMilli(nowMillis), target)
    val totalMinutes = diff.toMinutes()
    if (totalMinutes <= 0L) return "即将重置"
    val days = totalMinutes / (24 * 60)
    val hours = (totalMinutes % (24 * 60)) / 60
    val minutes = totalMinutes % 60
    return when {
        days > 0 -> "${days}天${hours}小时后重置"
        hours > 0 -> "${hours}小时${minutes}分后重置"
        else -> "${minutes}分钟后重置"
    }
}

private fun sanitizeErrorMessage(raw: String?): String {
    val msg = raw.orEmpty()
    return when {
        msg.contains("timeout", ignoreCase = true) -> "连接超时"
        msg.contains("UnknownHost", ignoreCase = true) -> "域名解析失败，请检查网络"
        msg.contains("SSL", ignoreCase = true) -> "TLS 安全握手失败"
        msg.isBlank() -> "请检查手机网络连接"
        else -> msg.take(60)
    }
}
