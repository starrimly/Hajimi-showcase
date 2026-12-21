package com.starrim.andriodhajimi.feature.quota

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request

data class ProviderModelsTarget(
    val providerKey: String,
    val providerName: String,
    val badge: String,
    val modelsEndpoint: String,
    val sourceDescription: String,
    val apiKey: String = "",
    val customUserAgent: String = "",
)

/**
 * Fetches OpenAI-compatible `/models` endpoints for configured AI providers and detects newly
 * appeared models by comparing against the cached baseline.
 */
class ProviderModelsFetcher(
    private val client: OkHttpClient = QuotaProviderRegistry.defaultQuotaHttpClient(),
) {
    suspend fun fetchCatalog(
        target: ProviderModelsTarget,
        previous: ProviderModelCatalog?,
        nowMillis: Long = System.currentTimeMillis(),
    ): ProviderModelCatalog = withContext(Dispatchers.IO) {
        val endpoint = target.modelsEndpoint.trim()
        if (endpoint.isBlank()) {
            return@withContext (previous ?: ProviderModelCatalog(
                providerKey = target.providerKey,
                providerName = target.providerName,
                badge = target.badge,
                sourceDescription = target.sourceDescription,
                modelsEndpoint = "",
            )).copy(
                statusMessage = "未配置 /models 接口地址",
                updatedAtMillis = nowMillis,
            )
        }

        val reqBuilder = Request.Builder()
            .url(endpoint)
            .header("Accept", "application/json")
            .get()
        if (target.customUserAgent.isNotBlank()) {
            reqBuilder.header("User-Agent", target.customUserAgent.trim())
        }
        if (target.apiKey.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer ${target.apiKey.trim()}")
        }

        runCatching {
            client.newCall(reqBuilder.build()).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (resp.code in 200..299) {
                    val parsed = parseOpenAiModelsResponse(body)
                    if (parsed.isEmpty()) {
                        (previous ?: emptyCatalog(target)).copy(
                            updatedAtMillis = nowMillis,
                            statusMessage = "接口响应成功但未解析到模型列表",
                        )
                    } else {
                        mergeCatalog(
                            target = target,
                            previous = previous,
                            fetched = parsed,
                            nowMillis = nowMillis,
                        )
                    }
                } else {
                    val reason = when (resp.code) {
                        401, 403 -> "需要有效 API Key（HTTP ${resp.code}）"
                        404 -> "接口路径不可用（HTTP 404）"
                        429 -> "请求频繁被限流（HTTP 429）"
                        else -> "服务返回 HTTP ${resp.code}"
                    }
                    (previous ?: emptyCatalog(target)).copy(
                        providerName = target.providerName,
                        badge = target.badge,
                        sourceDescription = target.sourceDescription,
                        modelsEndpoint = endpoint,
                        updatedAtMillis = nowMillis,
                        statusMessage = "刷新失败：$reason",
                    )
                }
            }
        }.getOrElse { err ->
            (previous ?: emptyCatalog(target)).copy(
                providerName = target.providerName,
                badge = target.badge,
                sourceDescription = target.sourceDescription,
                modelsEndpoint = endpoint,
                updatedAtMillis = nowMillis,
                statusMessage = "网络异常：${err.message?.take(48) ?: "无法连接"}",
            )
        }
    }

    private fun emptyCatalog(target: ProviderModelsTarget): ProviderModelCatalog {
        return ProviderModelCatalog(
            providerKey = target.providerKey,
            providerName = target.providerName,
            badge = target.badge,
            sourceDescription = target.sourceDescription,
            modelsEndpoint = target.modelsEndpoint,
        )
    }

    companion object {
        private const val NEW_BADGE_TTL_MS = 7L * 24L * 60L * 60L * 1000L
        private val json = Json { ignoreUnknownKeys = true }

        fun parseOpenAiModelsResponse(body: String): List<Pair<String, String>> {
            return runCatching {
                val root = json.parseToJsonElement(body)
                val arr: JsonArray = when {
                    root is JsonArray -> root
                    root.jsonObject["data"] is JsonArray -> root.jsonObject["data"]!!.jsonArray
                    root.jsonObject["models"] is JsonArray -> root.jsonObject["models"]!!.jsonArray
                    else -> return emptyList()
                }
                arr.mapNotNull { elem ->
                    runCatching {
                        val obj = elem.jsonObject
                        val id = obj["id"]?.jsonPrimitive?.contentOrNull
                            ?: obj["name"]?.jsonPrimitive?.contentOrNull
                            ?: return@runCatching null
                        val owner = obj["owned_by"]?.jsonPrimitive?.contentOrNull
                            ?: obj["provider"]?.jsonPrimitive?.contentOrNull
                            ?: ""
                        id.trim() to owner.trim()
                    }.getOrNull()
                }.filter { it.first.isNotBlank() }
                    .distinctBy { it.first }
                    .sortedBy { it.first.lowercase() }
            }.getOrDefault(emptyList())
        }

        fun mergeCatalog(
            target: ProviderModelsTarget,
            previous: ProviderModelCatalog?,
            fetched: List<Pair<String, String>>,
            nowMillis: Long,
        ): ProviderModelCatalog {
            val prevKnownSet = previous?.knownModelIds?.toSet().orEmpty()
            val prevItemsById = previous?.models?.associateBy { it.id }.orEmpty()
            val hasBaseline = prevKnownSet.isNotEmpty()

            val mergedItems = fetched.map { (id, owner) ->
                val prevItem = prevItemsById[id]
                val newlyDiscovered = hasBaseline && id !in prevKnownSet
                val stillFreshNew = prevItem != null &&
                    prevItem.isNew &&
                    prevItem.firstSeenAtMillis > 0L &&
                    (nowMillis - prevItem.firstSeenAtMillis) <= NEW_BADGE_TTL_MS

                ProviderModelItem(
                    id = id,
                    ownedBy = owner,
                    isNew = newlyDiscovered || stillFreshNew,
                    firstSeenAtMillis = when {
                        newlyDiscovered -> nowMillis
                        prevItem != null && prevItem.firstSeenAtMillis > 0L -> prevItem.firstSeenAtMillis
                        else -> nowMillis
                    },
                )
            }.sortedWith(compareByDescending<ProviderModelItem> { it.isNew }.thenBy { it.id.lowercase() })

            val nextKnown = (prevKnownSet + mergedItems.map { it.id }).sorted()
            val newCount = mergedItems.count { it.isNew }
            val msg = if (newCount > 0) {
                "共 ${mergedItems.size} 个模型，发现 $newCount 个新模型"
            } else {
                "共 ${mergedItems.size} 个模型（已同步）"
            }

            return ProviderModelCatalog(
                providerKey = target.providerKey,
                providerName = target.providerName,
                badge = target.badge,
                sourceDescription = target.sourceDescription,
                modelsEndpoint = target.modelsEndpoint,
                models = mergedItems,
                knownModelIds = nextKnown,
                updatedAtMillis = nowMillis,
                statusMessage = msg,
            )
        }
    }
}
