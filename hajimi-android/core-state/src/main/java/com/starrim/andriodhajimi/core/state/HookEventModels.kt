package com.starrim.andriodhajimi.core.state

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

/**
 * 无人值守 Hook 任务事件的四态。
 *
 * 线上名称与桌面端协议保持一致；解析时同时兼容枚举名与全小写写法。
 */
enum class HookEventState(
    val wireName: String,
    val label: String,
) {
    RUNNING("running", "执行中"),
    COMPLETED("completed", "已完成"),
    WAITING_INPUT("waiting_input", "等待输入"),
    FAILED("failed", "失败"),
    ;

    companion object {
        /** 容错解析：忽略首尾空白、大小写与连字符，未知值返回 null。 */
        fun fromWireName(raw: String?): HookEventState? {
            val normalized = raw?.trim()?.lowercase()?.replace('-', '_').orEmpty()
            if (normalized.isEmpty()) return null
            return entries.firstOrNull {
                it.wireName == normalized || it.name.lowercase() == normalized
            }
        }
    }
}

/**
 * 一条无人值守 Hook 任务事件。
 *
 * 仅包含展示与安全干预所需的元数据，绝不含命令内容、密钥或任意可执行参数。
 */
data class HookEventRecord(
    val eventId: String,
    val source: String,
    val state: HookEventState,
    val title: String,
    val summary: String = "",
    val tailLines: List<String> = emptyList(),
    val pid: Int? = null,
    val durationSec: Int? = null,
    val allowStop: Boolean = false,
    val tsMillis: Long = System.currentTimeMillis(),
    val acknowledged: Boolean = false,
    val taskId: String = "",
    val sessionId: String = "",
    val model: String = "",
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
    val cacheReadTokens: Long = 0,
    val costUsd: Double = 0.0,
    val allowPause: Boolean = false,
    val paused: Boolean = false,
) {
    val wristCard: WristCard? get() = WristCard.parse(this)
    val displaySummary: String get() = wristCard?.description ?: summary
}

/** Validate the redacted envelope once for both human-readable alerts and the watch feed. */
data class WristCard private constructor(
    val source: String, val id: String, val task: String, val kind: String, val tool: String, val at: Long,
) {
    val pending get() = kind == "approval" || kind == "question"
    val description: String get() = when (kind) {
        "approval" -> {
            val label = when (tool) {
                "shell" -> "运行命令"
                "edit" -> "编辑文件"
                "mcp" -> "调用工具"
                else -> "工具操作"
            }
            "$label · 请在 $source 核对"
        }
        "question" -> "请在 $source 回答问题"
        "done" -> "回合结束 · 请在 $source 查看结果"
        "interrupted" -> "任务中断 · 请在 $source 查看详情"
        else -> "任务出错 · 请在 $source 查看详情"
    }

    companion object {
        private val pattern = Regex("""X3M1\|(DSH|Codex)\|([a-f0-9]{16})\|([a-f0-9]{4})\|(approval|question|done|error|interrupted)\|(shell|edit|mcp|other)\|([0-9]{1,12})""")

        fun parse(record: HookEventRecord): WristCard? {
            val match = pattern.matchEntire(record.summary) ?: return null
            val (source, id, task, kind, tool, stamp) = match.destructured
            if (record.source != source || record.taskId != "x3mini-$id" || record.sessionId != task ||
                record.eventId != record.taskId) return null
            val expected = when (kind) {
                "approval", "question" -> HookEventState.WAITING_INPUT
                "done" -> HookEventState.COMPLETED
                else -> HookEventState.FAILED
            }
            if (record.state != expected) return null
            return WristCard(source, id, task, kind, tool, stamp.toLong())
        }
    }
}

/** Each event contains a cumulative snapshot, never add older reports from the same task. */
data class HookUsageSummary(
    val taskCount: Int,
    val inputTokens: Long,
    val outputTokens: Long,
    val cacheReadTokens: Long,
    val costUsd: Double,
) {
    val totalTokens get() = inputTokens + outputTokens + cacheReadTokens

    companion object {
        fun latest(records: List<HookEventRecord>, sinceMs: Long = 0L) =
            records.filter { it.tsMillis >= sinceMs }
                .sortedByDescending { it.tsMillis }
                .distinctBy { if (it.taskId.isBlank()) "event/" + it.eventId else "task/" + it.taskId }

        fun from(records: List<HookEventRecord>, sinceMs: Long = 0L): HookUsageSummary {
            val tasks = latest(records, sinceMs)
            return HookUsageSummary(
                tasks.size,
                tasks.sumOf { it.inputTokens },
                tasks.sumOf { it.outputTokens },
                tasks.sumOf { it.cacheReadTokens },
                tasks.sumOf { it.costUsd },
            )
        }
    }
}

/** 未确认 Hook 事件对五态脉搏的纯函数投影。 */
data class HookPulseSignals(
    val hasActiveWork: Boolean = false,
    val hasReadyWork: Boolean = false,
    val hasCriticalAlert: Boolean = false,
) {
    companion object {
        /** 已确认事件不参与脉搏判定；全部确认后自然回到无信号状态。 */
        fun from(events: List<HookEventRecord>): HookPulseSignals {
            val unacknowledged = events.filter { !it.acknowledged }
            return HookPulseSignals(
                hasActiveWork = unacknowledged.any { it.state == HookEventState.RUNNING },
                hasReadyWork = unacknowledged.any {
                    it.state == HookEventState.COMPLETED || it.state == HookEventState.WAITING_INPUT
                },
                hasCriticalAlert = unacknowledged.any { it.state == HookEventState.FAILED },
            )
        }
    }
}

/**
 * Hook 事件载荷容错解析器。
 *
 * - 兼容 `tail_lines` 数组、`tailLines` 数组与换行字符串三种形态；
 * - 本地二次兜底截断：最多 20 行、总计最多 2048 字符；
 * - 非法 JSON、缺失事件 ID 或无法识别的状态返回 null，绝不猜测执行。
 */
object HookEventParser {

    const val MAX_TAIL_LINES = 20
    const val MAX_TAIL_CHARS = 2048

    private val json = Json { ignoreUnknownKeys = true }

    fun fromPayloadJson(payloadJson: String): HookEventRecord? {
        if (payloadJson.isBlank()) return null
        val root = runCatching { json.parseToJsonElement(payloadJson) }.getOrNull() as? JsonObject
            ?: return null

        val ts = root.longValue("ts_millis")
            ?: root.longValue("tsMillis")
            ?: root.longValue("ts")
            ?: System.currentTimeMillis()
        val eventId = root.stringValue("event_id")
            ?: root.stringValue("eventId")
            ?: root.stringValue("id")
            ?: if (ts > 0L) "hook-$ts" else null
        if (eventId.isNullOrBlank()) return null

        val state = HookEventState.fromWireName(root.stringValue("state")) ?: return null
        val source = root.stringValue("source")?.trim().orEmpty().ifBlank { "watch" }
        val title = root.stringValue("title")?.trim().orEmpty().ifBlank { "无人值守任务" }
        val summary = root.stringValue("summary")?.trim().orEmpty()
        val tailLines = parseTailLines(root["tail_lines"] ?: root["tailLines"])
        val pid = root.intValue("pid")?.takeIf { it > 0 }
        val durationSec = root.intValue("duration_sec")
            ?: root.intValue("durationSec")
            ?: root.intValue("duration")
        val allowStop = root.booleanValue("allow_stop")
            ?: root.booleanValue("allowStop")
            ?: false
        val acknowledged = root.booleanValue("acknowledged")
            ?: root.booleanValue("ack")
            ?: false

        return HookEventRecord(
            eventId = eventId.trim(),
            source = source,
            state = state,
            title = title,
            summary = summary,
            tailLines = sanitizeTailLines(tailLines),
            pid = pid,
            durationSec = durationSec?.takeIf { it >= 0 },
            allowStop = allowStop,
            tsMillis = ts,
            acknowledged = acknowledged,
            taskId = root.stringValue("task_id").orEmpty().trim().take(128),
            sessionId = root.stringValue("session_id").orEmpty().trim().take(128),
            model = root.stringValue("model").orEmpty().trim().take(96),
            inputTokens = root.tokenCount("input_tokens"),
            outputTokens = root.tokenCount("output_tokens"),
            cacheReadTokens = root.tokenCount("cache_read_tokens"),
            costUsd = root.stringValue("cost_usd")?.toDoubleOrNull()?.takeIf { it in 0.0..1e9 } ?: 0.0,
            allowPause = root.booleanValue("allow_pause") == true && state == HookEventState.RUNNING,
            paused = root.booleanValue("paused") == true && state == HookEventState.RUNNING,
        )
    }

    /** 将任意日志尾部规整为最多 20 行、总计最多 2048 字符的精简片段。 */
    fun sanitizeTailLines(raw: List<String>): List<String> {
        if (raw.isEmpty()) return emptyList()
        val normalized = raw
            .flatMap { it.split('\n') }
            .map { it.trimEnd('\r') }
            .filter { it.isNotEmpty() }
            .takeLast(MAX_TAIL_LINES)
        if (normalized.isEmpty()) return emptyList()
        val joined = normalized.joinToString("\n")
        if (joined.length <= MAX_TAIL_CHARS) return normalized
        return joined.takeLast(MAX_TAIL_CHARS)
            .split('\n')
            .takeLast(MAX_TAIL_LINES)
    }

    private fun parseTailLines(element: JsonElement?): List<String> {
        return when (element) {
            is JsonArray -> element.mapNotNull { item ->
                (item as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
            }
            is JsonPrimitive -> element.content
                .replace("\r\n", "\n")
                .split('\n')
                .filter { it.isNotBlank() }
            else -> emptyList()
        }
    }

    private fun JsonObject.tokenCount(key: String): Long =
        longValue(key)?.takeIf { it in 0L..1_000_000_000_000L } ?: 0L

    private fun JsonObject.stringValue(key: String): String? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        if (primitive.content == "null") return null
        return primitive.content
    }

    private fun JsonObject.longValue(key: String): Long? =
        (this[key] as? JsonPrimitive)?.longOrNull

    private fun JsonObject.intValue(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull

    private fun JsonObject.booleanValue(key: String): Boolean? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        return primitive.booleanOrNull ?: when (primitive.content.trim().lowercase()) {
            "true", "1", "yes" -> true
            "false", "0", "no" -> false
            else -> null
        }
    }
}

/**
 * Hook 事件内存仓库纯实现：去重更新、保留最近 50 条、支持单条或全部确认。
 *
 * 不依赖 Android，可直接被 JVM 单测覆盖；生产环境由 [HajimiStateRepository] 持有一份。
 */
class HookEventStore(initial: List<HookEventRecord> = emptyList()) {

    private val _events = MutableStateFlow(normalize(initial))
    val events: StateFlow<List<HookEventRecord>> = _events.asStateFlow()
    // A live ACK can arrive before a reconnect's older HTTP history response.
    private val recentWristAcks = linkedSetOf<String>()

    @Synchronized
    fun record(record: HookEventRecord) {
        val current = _events.value
        val existing = current.firstOrNull { it.eventId == record.eventId }
        if (existing != null && existing.tsMillis > record.tsMillis) return
        val acknowledged = record.acknowledged || existing?.acknowledged == true ||
            (record.eventId in recentWristAcks && record.wristCard != null)
        val next = if (acknowledged == record.acknowledged) record else record.copy(acknowledged = acknowledged)
        val merged = if (existing == null) {
            listOf(next) + current
        } else {
            current.map { if (it.eventId == record.eventId) next else it }
        }
        _events.value = normalize(merged)
    }

    /** [eventId] 为 null 时确认全部事件，用于「确认已读（复位红心）」。 */
    @Synchronized
    fun acknowledge(eventId: String?) {
        val current = _events.value
        val target = eventId?.trim()
        if (target != null && wristId.matches(target)) {
            recentWristAcks.add(target)
            if (recentWristAcks.size > MAX_EVENTS) recentWristAcks.remove(recentWristAcks.first())
        }
        val next = if (target.isNullOrEmpty()) {
            current.map { it.copy(acknowledged = true) }
        } else {
            current.map { if (it.eventId == target) it.copy(acknowledged = true) else it }
        }
        if (next != current) _events.value = next
    }

    fun signals(): HookPulseSignals = HookPulseSignals.from(_events.value)

    private fun normalize(records: List<HookEventRecord>): List<HookEventRecord> =
        records
            .sortedByDescending { it.tsMillis }
            .distinctBy { it.eventId }
            .take(MAX_EVENTS)

    companion object {
        const val MAX_EVENTS = 50
        private val wristId = Regex("x3mini-[a-f0-9]{16}")
    }
}
