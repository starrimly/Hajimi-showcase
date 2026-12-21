package com.starrim.andriodhajimi.feature.rumi

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * 「如蜜 Majula」篝火速记跨端同步载荷。
 *
 * 字段名严格使用蛇形命名，与 PC 端 `POST /api/majula/sync` 100% 对齐。
 */
@Serializable
data class MajulaSyncEntryDto(
    val uuid: String = "",
    val title: String = "",
    val content: String = "",
    val tag: String = "想法",
    @SerialName("mood_score") val moodScore: Int = 0,
    @SerialName("energy_score") val energyScore: Int = 0,
    @SerialName("wellness_note") val wellnessNote: String = "",
    @SerialName("created_at_ms") val createdAtMs: Long = 0L,
    @SerialName("updated_at_ms") val updatedAtMs: Long = 0L,
    @SerialName("deleted_at_ms") val deletedAtMs: Long = 0L,
)

@Serializable
data class MajulaSyncRequest(
    @SerialName("since_ms") val sinceMs: Long = 0L,
    val entries: List<MajulaSyncEntryDto> = emptyList(),
)

@Serializable
data class MajulaSyncResponse(
    val ok: Boolean = true,
    @SerialName("server_ts") val serverTs: Long = 0L,
    @SerialName("merged_count") val mergedCount: Int = 0,
    val entries: List<MajulaSyncEntryDto> = emptyList(),
)

/** 纯函数合并结果：合并后全量列表 + 需要写回本地的变更集。 */
data class MajulaMergeOutcome(
    val merged: List<MajulaSyncEntryDto>,
    val toUpsertLocal: List<MajulaSyncEntryDto>,
)

/**
 * 双向增量同步纯函数引擎。任一端执行同一规则即可确定性收敛。
 */
object MajulaSyncEngine {

    const val DEFAULT_TAG = "想法"
    const val MIN_SCORE = 0
    const val MAX_SCORE = 5

    val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    /** 归一化：分值钳制 0..5，空标签回落为「想法」，避免两端无意义漂移。 */
    fun normalize(entry: MajulaSyncEntryDto): MajulaSyncEntryDto = entry.copy(
        tag = entry.tag.trim().ifBlank { DEFAULT_TAG },
        moodScore = entry.moodScore.coerceIn(MIN_SCORE, MAX_SCORE),
        energyScore = entry.energyScore.coerceIn(MIN_SCORE, MAX_SCORE),
    )

    /**
     * 按 uuid 归并本地与远端：
     * - 高 `updatedAtMs` 胜出，乱序旧时间戳绝不覆盖新版本；
     * - 时间相同则软删除墓碑优先，两个墓碑取较大 `deletedAtMs`；
     * - 其余相同时间戳按标题+正文长度大者优先，再按标题/正文/备注/标签字典序确定性收敛。
     */
    fun merge(
        local: List<MajulaSyncEntryDto>,
        remote: List<MajulaSyncEntryDto>,
    ): MajulaMergeOutcome {
        val localByUuid = local.map(::normalize).associateBy { it.uuid }
        val merged = LinkedHashMap<String, MajulaSyncEntryDto>(localByUuid)

        for (candidate in remote.map(::normalize)) {
            val current = merged[candidate.uuid]
            merged[candidate.uuid] = if (current == null) candidate else winner(current, candidate)
        }

        val ordered = merged.values.sortedWith(
            compareBy<MajulaSyncEntryDto> { it.updatedAtMs }.thenBy { it.uuid },
        )
        val upserts = ordered.filter { winner ->
            localByUuid[winner.uuid] != winner
        }
        return MajulaMergeOutcome(merged = ordered, toUpsertLocal = upserts)
    }

    /** 冲突裁决：返回值一定满足 merge 规则且与入参顺序无关。 */
    fun winner(a: MajulaSyncEntryDto, b: MajulaSyncEntryDto): MajulaSyncEntryDto {
        if (a.updatedAtMs != b.updatedAtMs) {
            return if (a.updatedAtMs > b.updatedAtMs) a else b
        }
        val aTombstone = a.deletedAtMs > 0L
        val bTombstone = b.deletedAtMs > 0L
        if (aTombstone != bTombstone) return if (aTombstone) a else b
        if (aTombstone) {
            if (a.deletedAtMs != b.deletedAtMs) {
                return if (a.deletedAtMs > b.deletedAtMs) a else b
            }
        }
        val aWeight = a.title.length + a.content.length
        val bWeight = b.title.length + b.content.length
        if (aWeight != bWeight) return if (aWeight > bWeight) a else b
        val aKey = "${a.title}\u0000${a.content}\u0000${a.wellnessNote}\u0000${a.tag}"
        val bKey = "${b.title}\u0000${b.content}\u0000${b.wellnessNote}\u0000${b.tag}"
        return when {
            aKey > bKey -> a
            bKey > aKey -> b
            else -> a
        }
    }

    fun fromEntity(entity: MajulaEntryEntity): MajulaSyncEntryDto = normalize(
        MajulaSyncEntryDto(
            uuid = entity.uuid,
            title = entity.title,
            content = entity.content,
            tag = entity.tag,
            moodScore = entity.moodScore,
            energyScore = entity.energyScore,
            wellnessNote = entity.wellnessNote,
            createdAtMs = entity.createdAtMillis,
            updatedAtMs = entity.updatedAtMillis,
            deletedAtMs = entity.deletedAtMillis,
        ),
    )

    fun toEntity(dto: MajulaSyncEntryDto, syncedToNotion: Boolean = false): MajulaEntryEntity {
        val safe = normalize(dto)
        return MajulaEntryEntity(
            uuid = safe.uuid,
            title = safe.title,
            content = safe.content,
            tag = safe.tag,
            moodScore = safe.moodScore,
            energyScore = safe.energyScore,
            wellnessNote = safe.wellnessNote,
            createdAtMillis = safe.createdAtMs,
            updatedAtMillis = safe.updatedAtMs,
            deletedAtMillis = safe.deletedAtMs,
            syncedToNotion = syncedToNotion,
        )
    }

    fun encodeEntries(entries: List<MajulaSyncEntryDto>): String = json.encodeToString(entries)

    fun decodeEntries(raw: String): List<MajulaSyncEntryDto> =
        json.decodeFromString<List<MajulaSyncEntryDto>>(raw).map(::normalize)

    fun encodeRequest(request: MajulaSyncRequest): String = json.encodeToString(request)

    fun decodeRequest(raw: String): MajulaSyncRequest = json.decodeFromString(raw)

    fun encodeResponse(response: MajulaSyncResponse): String = json.encodeToString(response)

    fun decodeResponse(raw: String): MajulaSyncResponse = json.decodeFromString(raw)
}
