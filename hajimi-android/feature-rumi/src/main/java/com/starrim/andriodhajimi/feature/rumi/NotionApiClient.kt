package com.starrim.andriodhajimi.feature.rumi

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

data class RemoteGtdTask(
    val pageId: String,
    val title: String,
    val completed: Boolean,
    val status: String,
    val priority: String,
    val dueDate: String?,
    val lastEditedTimeIso: String?,
)

data class RemoteDailyReview(
    val pageId: String,
    val title: String,
    val dateKey: String,
    val wakeEarly: Boolean,
    val mealsRegular: Boolean,
    val sleepOnTime: Boolean,
    val exercised: Boolean,
    val moodEnergy: String?,
    val highlightGratitude: String,
    val reviewStatus: String,
    val lastEditedTimeIso: String?,
)

data class RemoteKindleExcerpt(
    val pageId: String,
    val title: String,
    val tags: List<String>,
    val lastEditedTimeIso: String?,
)

data class NotionConnectionCheckResult(
    val ok: Boolean,
    val summary: String,
)

/**
 * Official Notion REST API client (Notion-Version: 2022-06-28).
 * - Rate-limited to <= 2.8 req/s (Notion ceiling is 3 req/s average).
 * - Handles HTTP 429 with Retry-After / exponential backoff.
 * - Never logs the integration token.
 */
class NotionApiClient(
    private val client: OkHttpClient = defaultNotionHttpClient(),
) {
    private val rateLimitMutex = Mutex()
    private var lastRequestCompletedAtMs = 0L

    suspend fun testConnection(
        token: String,
        gtdDbId: String,
        dailyDbId: String,
        ideasDbId: String,
    ): NotionConnectionCheckResult = withContext(Dispatchers.IO) {
        if (token.isBlank()) {
            return@withContext NotionConnectionCheckResult(false, "请先填写 Notion Internal Integration Token")
        }

        val meResp = executeRequest(token, "GET", "/users/me", null)
        if (meResp.isFailure) {
            return@withContext NotionConnectionCheckResult(false, "无法连接 Notion：${meResp.exceptionOrNull()?.message}")
        }
        val (meCode, _) = meResp.getOrThrow()
        if (meCode == 401) {
            return@withContext NotionConnectionCheckResult(false, "Token 无效或已失效（HTTP 401）")
        }
        if (meCode !in 200..299) {
            return@withContext NotionConnectionCheckResult(false, "Notion 鉴权失败（HTTP $meCode）")
        }

        val checks = listOf(
            "GTD 任务库" to gtdDbId,
            "每日检视" to dailyDbId,
            "灵感卡片库" to ideasDbId,
        )
        val details = ArrayList<String>()
        var allOk = true
        for ((label, rawId) in checks) {
            val id = RumiNotionConstants.normalizeUuid(rawId)
            val resp = executeRequest(token, "GET", "/databases/$id", null)
            val code = resp.getOrNull()?.first ?: -1
            if (code in 200..299) {
                details.add("$label：正常")
            } else {
                allOk = false
                val hint = if (code == 404) "未授权该库（请在 Notion 页面右上角「更多」菜单中选择「连接」添加此 Integration）" else "HTTP $code"
                details.add("$label：$hint")
            }
        }
        NotionConnectionCheckResult(
            ok = allOk,
            summary = if (allOk) {
                "连接成功！3 个数据库均已授权可用"
            } else {
                details.joinToString("\n")
            },
        )
    }

    suspend fun queryTodayGtdTasks(
        token: String,
        gtdDbId: String,
        todayIso: String,
    ): Result<List<RemoteGtdTask>> = withContext(Dispatchers.IO) {
        val dbId = RumiNotionConstants.normalizeUuid(gtdDbId)
        val body = buildTodayGtdQueryBody(todayIso).toString()
        executeRequest(token, "POST", "/databases/$dbId/query", body).mapCatching { (code, respBody) ->
            if (code !in 200..299) {
                throw IOException("查询 GTD 失败（HTTP $code）")
            }
            parseGtdQueryResponse(respBody)
        }
    }

    suspend fun createGtdTask(
        token: String,
        gtdDbId: String,
        title: String,
        dueDateIso: String?,
    ): Result<Pair<String, String?>> = withContext(Dispatchers.IO) {
        val body = buildCreateGtdTaskBody(gtdDbId, title, dueDateIso).toString()
        executeRequest(token, "POST", "/pages", body).mapCatching { (code, respBody) ->
            if (code !in 200..299) {
                throw IOException("创建 GTD 任务失败（HTTP $code）")
            }
            val obj = json.parseToJsonElement(respBody).jsonObject
            val pageId = obj["id"]?.jsonPrimitive?.contentOrNull
                ?: throw IOException("创建成功但未返回页面 ID")
            val edited = obj["last_edited_time"]?.jsonPrimitive?.contentOrNull
            pageId to edited
        }
    }

    suspend fun updateGtdTaskCompletion(
        token: String,
        pageId: String,
        completed: Boolean,
    ): Result<String?> = withContext(Dispatchers.IO) {
        val body = buildUpdateGtdCompletionBody(completed).toString()
        val normId = RumiNotionConstants.normalizeUuid(pageId)
        executeRequest(token, "PATCH", "/pages/$normId", body).mapCatching { (code, respBody) ->
            if (code !in 200..299) {
                throw IOException("更新 GTD 任务失败（HTTP $code）")
            }
            val obj = json.parseToJsonElement(respBody).jsonObject
            obj["last_edited_time"]?.jsonPrimitive?.contentOrNull
        }
    }

    suspend fun findDailyReviewByDate(
        token: String,
        dailyDbId: String,
        dateKey: String,
    ): Result<RemoteDailyReview?> = withContext(Dispatchers.IO) {
        val dbId = RumiNotionConstants.normalizeUuid(dailyDbId)
        val body = buildJsonObject {
            putJsonObject("filter") {
                put("property", RumiNotionConstants.DAILY_PROP_DATE)
                putJsonObject("date") {
                    put("equals", dateKey)
                }
            }
            put("page_size", 1)
        }.toString()
        executeRequest(token, "POST", "/databases/$dbId/query", body).mapCatching { (code, respBody) ->
            if (code !in 200..299) {
                throw IOException("查询每日检视失败（HTTP $code）")
            }
            parseDailyReviewQueryResponse(respBody, dateKey)
        }
    }

    suspend fun upsertDailyReview(
        token: String,
        dailyDbId: String,
        review: DailyReviewEntity,
    ): Result<Pair<String, String?>> = withContext(Dispatchers.IO) {
        val existingPageId = review.notionPageId?.takeIf { it.isNotBlank() }
            ?: findDailyReviewByDate(token, dailyDbId, review.dateKey).getOrNull()?.pageId

        if (existingPageId != null) {
            val patchBody = buildDailyReviewPatchBody(review).toString()
            val normId = RumiNotionConstants.normalizeUuid(existingPageId)
            executeRequest(token, "PATCH", "/pages/$normId", patchBody).mapCatching { (code, respBody) ->
                if (code !in 200..299) {
                    throw IOException("更新每日检视失败（HTTP $code）")
                }
                val obj = json.parseToJsonElement(respBody).jsonObject
                existingPageId to obj["last_edited_time"]?.jsonPrimitive?.contentOrNull
            }
        } else {
            val createBody = buildDailyReviewCreateBody(dailyDbId, review).toString()
            executeRequest(token, "POST", "/pages", createBody).mapCatching { (code, respBody) ->
                if (code !in 200..299) {
                    throw IOException("新建每日检视失败（HTTP $code）")
                }
                val obj = json.parseToJsonElement(respBody).jsonObject
                val id = obj["id"]?.jsonPrimitive?.contentOrNull
                    ?: throw IOException("新建每日检视未返回页面 ID")
                id to obj["last_edited_time"]?.jsonPrimitive?.contentOrNull
            }
        }
    }

    suspend fun createIdeaCard(
        token: String,
        ideasDbId: String,
        content: String,
        domainTag: String?,
    ): Result<String> = withContext(Dispatchers.IO) {
        val body = buildCreateIdeaBody(ideasDbId, content, domainTag).toString()
        executeRequest(token, "POST", "/pages", body).mapCatching { (code, respBody) ->
            if (code !in 200..299) {
                throw IOException("同步灵感卡片失败（HTTP $code）")
            }
            val obj = json.parseToJsonElement(respBody).jsonObject
            obj["id"]?.jsonPrimitive?.contentOrNull
                ?: throw IOException("灵感卡片创建未返回页面 ID")
        }
    }

    /**
     * Queries Notion's Inspiration & Knowledge Library for KPW6 / Kindle reading excerpts
     * tagged with "Kindle" or "读书摘录".
     */
    suspend fun queryKindleExcerpts(
        token: String,
        ideasDbId: String,
    ): Result<List<RemoteKindleExcerpt>> = withContext(Dispatchers.IO) {
        val dbId = RumiNotionConstants.normalizeUuid(ideasDbId)
        val body = buildKindleExcerptQueryBody().toString()
        executeRequest(token, "POST", "/databases/$dbId/query", body).mapCatching { (code, respBody) ->
            if (code !in 200..299) {
                throw IOException("拉取读书摘录失败（HTTP $code）")
            }
            parseKindleExcerptResponse(respBody)
        }
    }

    private suspend fun executeRequest(
        token: String,
        method: String,
        path: String,
        jsonBody: String?,
    ): Result<Pair<Int, String>> {
        var attempt = 0
        var backoffMs = 1_500L

        while (attempt < 3) {
            attempt++
            throttleRateLimit()

            val url = "${RumiNotionConstants.NOTION_API_BASE}$path"
            val builder = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer ${token.trim()}")
                .header("Notion-Version", RumiNotionConstants.NOTION_VERSION)
                .header("Accept", "application/json")

            val reqBody = jsonBody?.toRequestBody(JSON_MEDIA_TYPE)
            when (method) {
                "GET" -> builder.get()
                "POST" -> builder.post(reqBody ?: "{}".toRequestBody(JSON_MEDIA_TYPE))
                "PATCH" -> builder.patch(reqBody ?: "{}".toRequestBody(JSON_MEDIA_TYPE))
            }

            val outcome = runCatching {
                client.newCall(builder.build()).execute().use { resp ->
                    val code = resp.code
                    val retryAfterSec = resp.header("Retry-After")?.toLongOrNull()
                    val respText = resp.body?.string().orEmpty()
                    Triple(code, retryAfterSec, respText)
                }
            }

            if (outcome.isFailure) {
                if (attempt >= 3) return Result.failure(outcome.exceptionOrNull()!!)
                delay(backoffMs)
                backoffMs *= 2
                continue
            }

            val (code, retryAfterSec, respText) = outcome.getOrThrow()
            if (code == 429 && attempt < 3) {
                val waitMs = ((retryAfterSec ?: 2L) * 1000L).coerceIn(1_000L, 10_000L)
                delay(waitMs)
                continue
            }
            return Result.success(code to respText)
        }
        return Result.failure(IOException("Notion 请求重试次数已用尽"))
    }

    private suspend fun throttleRateLimit() {
        rateLimitMutex.withLock {
            val now = System.currentTimeMillis()
            val elapsed = now - lastRequestCompletedAtMs
            if (elapsed < MIN_REQUEST_INTERVAL_MS) {
                delay(MIN_REQUEST_INTERVAL_MS - elapsed)
            }
            lastRequestCompletedAtMs = System.currentTimeMillis()
        }
    }

    companion object {
        private const val MIN_REQUEST_INTERVAL_MS = 360L // <= 2.78 req/s (< Notion 3 req/s limit)
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val json = Json { ignoreUnknownKeys = true }

        fun defaultNotionHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .addInterceptor(com.starrim.andriodhajimi.core.state.LanSecurityPolicy.StrictTransportInterceptor(allowPrivateLanCleartext = false))
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .build()

        fun buildKindleExcerptQueryBody(): JsonObject = buildJsonObject {
            putJsonObject("filter") {
                putJsonArray("or") {
                    add(
                        buildJsonObject {
                            put("property", RumiNotionConstants.IDEA_PROP_TAGS)
                            putJsonObject("multi_select") {
                                put("contains", "Kindle")
                            }
                        },
                    )
                    add(
                        buildJsonObject {
                            put("property", RumiNotionConstants.IDEA_PROP_TAGS)
                            putJsonObject("multi_select") {
                                put("contains", "读书摘录")
                            }
                        },
                    )
                }
            }
            put("page_size", 25)
        }

        fun parseKindleExcerptResponse(body: String): List<RemoteKindleExcerpt> {
            val root = json.parseToJsonElement(body).jsonObject
            val results = root["results"]?.jsonArray ?: return emptyList()
            return results.mapNotNull { elem ->
                runCatching {
                    val page = elem.jsonObject
                    val pageId = page["id"]?.jsonPrimitive?.contentOrNull ?: return@runCatching null
                    val edited = page["last_edited_time"]?.jsonPrimitive?.contentOrNull
                    val props = page["properties"]?.jsonObject ?: return@runCatching null
                    val title = extractRichPlainText(props[RumiNotionConstants.IDEA_PROP_TITLE]?.jsonObject, "title")
                        .ifBlank { "Kindle 读书摘录" }
                    val tags = props[RumiNotionConstants.IDEA_PROP_TAGS]?.jsonObject
                        ?.get("multi_select")?.let { runCatching { it.jsonArray }.getOrNull() }
                        ?.mapNotNull { runCatching { it.jsonObject["name"]?.jsonPrimitive?.contentOrNull }.getOrNull() }
                        .orEmpty()
                    RemoteKindleExcerpt(
                        pageId = pageId,
                        title = title,
                        tags = tags,
                        lastEditedTimeIso = edited,
                    )
                }.getOrNull()
            }
        }

        fun buildTodayGtdQueryBody(todayIso: String): JsonObject = buildJsonObject {
            putJsonObject("filter") {
                putJsonArray("and") {
                    add(
                        buildJsonObject {
                            put("property", RumiNotionConstants.GTD_PROP_DONE)
                            putJsonObject("checkbox") {
                                put("equals", false)
                            }
                        },
                    )
                    add(
                        buildJsonObject {
                            putJsonArray("or") {
                                add(
                                    buildJsonObject {
                                        put("property", RumiNotionConstants.GTD_PROP_DO_DATE)
                                        putJsonObject("date") {
                                            put("equals", todayIso)
                                        }
                                    },
                                )
                                add(
                                    buildJsonObject {
                                        put("property", RumiNotionConstants.GTD_PROP_PRIORITY)
                                        putJsonObject("select") {
                                            put("equals", RumiNotionConstants.GTD_PRIORITY_MIT)
                                        }
                                    },
                                )
                            }
                        },
                    )
                }
            }
            put("page_size", 50)
        }

        fun buildCreateGtdTaskBody(
            gtdDbId: String,
            title: String,
            dueDateIso: String?,
        ): JsonObject = buildJsonObject {
            putJsonObject("parent") {
                put("database_id", RumiNotionConstants.normalizeUuid(gtdDbId))
            }
            putJsonObject("properties") {
                putJsonObject(RumiNotionConstants.GTD_PROP_TITLE) {
                    putJsonArray("title") {
                        add(textSpan(title))
                    }
                }
                putJsonObject(RumiNotionConstants.GTD_PROP_STATUS) {
                    putJsonObject("status") {
                        put("name", RumiNotionConstants.GTD_STATUS_INBOX)
                    }
                }
                if (!dueDateIso.isNullOrBlank()) {
                    putJsonObject(RumiNotionConstants.GTD_PROP_DO_DATE) {
                        putJsonObject("date") {
                            put("start", dueDateIso)
                        }
                    }
                }
            }
        }

        fun buildUpdateGtdCompletionBody(completed: Boolean): JsonObject = buildJsonObject {
            putJsonObject("properties") {
                putJsonObject(RumiNotionConstants.GTD_PROP_DONE) {
                    put("checkbox", completed)
                }
                putJsonObject(RumiNotionConstants.GTD_PROP_STATUS) {
                    putJsonObject("status") {
                        put(
                            "name",
                            if (completed) RumiNotionConstants.GTD_STATUS_DONE else RumiNotionConstants.GTD_STATUS_NEXT,
                        )
                    }
                }
            }
        }

        fun buildDailyReviewCreateBody(
            dailyDbId: String,
            review: DailyReviewEntity,
        ): JsonObject = buildJsonObject {
            putJsonObject("parent") {
                put("database_id", RumiNotionConstants.normalizeUuid(dailyDbId))
            }
            put("properties", buildDailyReviewProperties(review, includeTitleAndDate = true))
        }

        fun buildDailyReviewPatchBody(review: DailyReviewEntity): JsonObject = buildJsonObject {
            put("properties", buildDailyReviewProperties(review, includeTitleAndDate = false))
        }

        private fun buildDailyReviewProperties(
            review: DailyReviewEntity,
            includeTitleAndDate: Boolean,
        ): JsonObject = buildJsonObject {
            if (includeTitleAndDate) {
                putJsonObject(RumiNotionConstants.DAILY_PROP_TITLE) {
                    putJsonArray("title") {
                        add(textSpan(review.title))
                    }
                }
                putJsonObject(RumiNotionConstants.DAILY_PROP_DATE) {
                    putJsonObject("date") {
                        put("start", review.dateKey)
                    }
                }
            }
            putJsonObject(RumiNotionConstants.DAILY_PROP_WAKE_EARLY) {
                put("checkbox", review.wakeEarly)
            }
            putJsonObject(RumiNotionConstants.DAILY_PROP_MEALS_REGULAR) {
                put("checkbox", review.mealsRegular)
            }
            putJsonObject(RumiNotionConstants.DAILY_PROP_SLEEP_ON_TIME) {
                put("checkbox", review.sleepOnTime)
            }
            putJsonObject(RumiNotionConstants.DAILY_PROP_EXERCISE) {
                put("checkbox", review.exercised)
            }
            putJsonObject(RumiNotionConstants.DAILY_PROP_STATUS) {
                putJsonObject("status") {
                    put("name", review.reviewStatus)
                }
            }
            if (!review.moodEnergy.isNullOrBlank()) {
                putJsonObject(RumiNotionConstants.DAILY_PROP_MOOD) {
                    putJsonObject("select") {
                        put("name", review.moodEnergy)
                    }
                }
            }
            if (review.highlightGratitude.isNotBlank()) {
                putJsonObject(RumiNotionConstants.DAILY_PROP_HIGHLIGHT) {
                    putJsonArray("rich_text") {
                        add(textSpan(review.highlightGratitude.take(1800)))
                    }
                }
            }
        }

        fun buildCreateIdeaBody(
            ideasDbId: String,
            content: String,
            domainTag: String?,
        ): JsonObject = buildJsonObject {
            val trimmed = content.trim()
            val titleText = trimmed.replace('\n', ' ').take(30).ifBlank { "随手想法" }

            putJsonObject("parent") {
                put("database_id", RumiNotionConstants.normalizeUuid(ideasDbId))
            }
            putJsonObject("properties") {
                putJsonObject(RumiNotionConstants.IDEA_PROP_TITLE) {
                    putJsonArray("title") {
                        add(textSpan(titleText))
                    }
                }
                putJsonObject(RumiNotionConstants.IDEA_PROP_TYPE) {
                    putJsonObject("select") {
                        put("name", RumiNotionConstants.IDEA_TYPE_INSPIRATION)
                    }
                }
                putJsonObject(RumiNotionConstants.IDEA_PROP_STATUS) {
                    putJsonObject("status") {
                        put("name", RumiNotionConstants.IDEA_STATUS_TO_ORGANIZE)
                    }
                }
                if (!domainTag.isNullOrBlank()) {
                    putJsonObject(RumiNotionConstants.IDEA_PROP_TAGS) {
                        putJsonArray("multi_select") {
                            add(buildJsonObject { put("name", domainTag) })
                        }
                    }
                }
            }
            // Write full idea text into the Notion page body paragraphs
            putJsonArray("children") {
                val paragraphs = trimmed.split('\n').filter { it.isNotBlank() }.ifEmpty { listOf(titleText) }
                paragraphs.forEach { para ->
                    para.chunked(1800).forEach { chunk ->
                        add(
                            buildJsonObject {
                                put("object", "block")
                                put("type", "paragraph")
                                putJsonObject("paragraph") {
                                    putJsonArray("rich_text") {
                                        add(textSpan(chunk))
                                    }
                                }
                            },
                        )
                    }
                }
            }
        }

        fun parseGtdQueryResponse(body: String): List<RemoteGtdTask> {
            val root = json.parseToJsonElement(body).jsonObject
            val results = root["results"]?.jsonArray ?: return emptyList()
            return results.mapNotNull { elem ->
                runCatching {
                    val page = elem.jsonObject
                    val pageId = page["id"]?.jsonPrimitive?.contentOrNull ?: return@runCatching null
                    val edited = page["last_edited_time"]?.jsonPrimitive?.contentOrNull
                    val props = page["properties"]?.jsonObject ?: return@runCatching null

                    val title = extractRichPlainText(props[RumiNotionConstants.GTD_PROP_TITLE]?.jsonObject, "title")
                        .ifBlank { "未命名任务" }
                    val done = props[RumiNotionConstants.GTD_PROP_DONE]?.jsonObject?.get("checkbox")?.jsonPrimitive?.booleanOrNull ?: false
                    val status = props[RumiNotionConstants.GTD_PROP_STATUS]?.jsonObject?.get("status")
                        ?.let { runCatching { it.jsonObject["name"]?.jsonPrimitive?.contentOrNull }.getOrNull() }
                        ?: RumiNotionConstants.GTD_STATUS_INBOX
                    val priority = props[RumiNotionConstants.GTD_PROP_PRIORITY]?.jsonObject?.get("select")
                        ?.let { runCatching { it.jsonObject["name"]?.jsonPrimitive?.contentOrNull }.getOrNull() }
                        ?: ""
                    val dueDate = props[RumiNotionConstants.GTD_PROP_DO_DATE]?.jsonObject?.get("date")
                        ?.let { runCatching { it.jsonObject["start"]?.jsonPrimitive?.contentOrNull }.getOrNull() }

                    RemoteGtdTask(
                        pageId = pageId,
                        title = title,
                        completed = done,
                        status = status,
                        priority = priority,
                        dueDate = dueDate,
                        lastEditedTimeIso = edited,
                    )
                }.getOrNull()
            }.sortedBy { RumiNotionConstants.priorityRank(it.priority) }
        }

        fun parseDailyReviewQueryResponse(body: String, fallbackDateKey: String): RemoteDailyReview? {
            val root = json.parseToJsonElement(body).jsonObject
            val page = root["results"]?.jsonArray?.firstOrNull()?.jsonObject ?: return null
            val pageId = page["id"]?.jsonPrimitive?.contentOrNull ?: return null
            val edited = page["last_edited_time"]?.jsonPrimitive?.contentOrNull
            val props = page["properties"]?.jsonObject ?: return null

            val title = extractRichPlainText(props[RumiNotionConstants.DAILY_PROP_TITLE]?.jsonObject, "title")
            val date = props[RumiNotionConstants.DAILY_PROP_DATE]?.jsonObject?.get("date")
                ?.let { runCatching { it.jsonObject["start"]?.jsonPrimitive?.contentOrNull }.getOrNull() }
                ?: fallbackDateKey
            val wakeEarly = props[RumiNotionConstants.DAILY_PROP_WAKE_EARLY]?.jsonObject?.get("checkbox")?.jsonPrimitive?.booleanOrNull ?: false
            val mealsRegular = props[RumiNotionConstants.DAILY_PROP_MEALS_REGULAR]?.jsonObject?.get("checkbox")?.jsonPrimitive?.booleanOrNull ?: false
            val sleepOnTime = props[RumiNotionConstants.DAILY_PROP_SLEEP_ON_TIME]?.jsonObject?.get("checkbox")?.jsonPrimitive?.booleanOrNull ?: false
            val exercised = props[RumiNotionConstants.DAILY_PROP_EXERCISE]?.jsonObject?.get("checkbox")?.jsonPrimitive?.booleanOrNull ?: false
            val status = props[RumiNotionConstants.DAILY_PROP_STATUS]?.jsonObject?.get("status")
                ?.let { runCatching { it.jsonObject["name"]?.jsonPrimitive?.contentOrNull }.getOrNull() }
                ?: RumiNotionConstants.DAILY_STATUS_MORNING
            val mood = props[RumiNotionConstants.DAILY_PROP_MOOD]?.jsonObject?.get("select")
                ?.let { runCatching { it.jsonObject["name"]?.jsonPrimitive?.contentOrNull }.getOrNull() }
            val highlight = extractRichPlainText(props[RumiNotionConstants.DAILY_PROP_HIGHLIGHT]?.jsonObject, "rich_text")

            return RemoteDailyReview(
                pageId = pageId,
                title = title,
                dateKey = date,
                wakeEarly = wakeEarly,
                mealsRegular = mealsRegular,
                sleepOnTime = sleepOnTime,
                exercised = exercised,
                moodEnergy = mood,
                highlightGratitude = highlight,
                reviewStatus = status,
                lastEditedTimeIso = edited,
            )
        }

        private fun textSpan(content: String): JsonObject = buildJsonObject {
            put("type", "text")
            putJsonObject("text") {
                put("content", content)
            }
        }

        private fun extractRichPlainText(propObj: JsonObject?, arrayKey: String): String {
            val arr: JsonArray = propObj?.get(arrayKey)?.let { runCatching { it.jsonArray }.getOrNull() }
                ?: return ""
            return arr.mapNotNull { elem ->
                runCatching { elem.jsonObject["plain_text"]?.jsonPrimitive?.contentOrNull }.getOrNull()
            }.joinToString("")
        }
    }
}
