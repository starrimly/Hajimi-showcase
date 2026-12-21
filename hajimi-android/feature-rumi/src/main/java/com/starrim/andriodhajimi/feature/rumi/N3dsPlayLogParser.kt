package com.starrim.andriodhajimi.feature.rumi

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.roundToInt

@Serializable
data class N3dsGamePlayEntry(
    val title: String,
    val minutesPlayed: Int,
    val lastPlayedDate: String = "",
)

@Serializable
data class N3dsPlayLogSummary(
    val recentTopGames: List<N3dsGamePlayEntry> = emptyList(),
    val totalMinutes: Int = 0,
    val sourceLabel: String = "",
    val importedAtMillis: Long = 0L,
)

/**
 * Pure Kotlin parser for lightweight New 3DS LL (Luma3DS) Activity Log exports
 * (supports JSON from Cthulhu / Activity Log Exporter / custom scripts and standard CSV).
 */
object N3dsPlayLogParser {

    private val json = Json { ignoreUnknownKeys = true }

    fun parse(rawContent: String, sourceLabel: String = "本地导入", nowMillis: Long = System.currentTimeMillis()): Result<N3dsPlayLogSummary> {
        val text = rawContent.trim().removePrefix("\uFEFF")
        if (text.isBlank()) {
            return Result.failure(IllegalArgumentException("文件内容为空"))
        }
        val entries = if (text.startsWith("{") || text.startsWith("[")) {
            parseJson(text)
        } else {
            parseCsv(text)
        }
        if (entries.isEmpty()) {
            return Result.failure(IllegalArgumentException("未识别到 3DS 游玩记录（支持 JSON 或 CSV 格式）"))
        }

        val merged = entries
            .groupBy { it.title.trim() }
            .map { (title, list) ->
                N3dsGamePlayEntry(
                    title = title,
                    minutesPlayed = list.sumOf { it.minutesPlayed.coerceAtLeast(0) },
                    lastPlayedDate = list.mapNotNull { it.lastPlayedDate.takeIf { d -> d.isNotBlank() } }.maxOrNull().orEmpty(),
                )
            }
            .sortedWith(
                compareByDescending<N3dsGamePlayEntry> { it.lastPlayedDate }
                    .thenByDescending { it.minutesPlayed },
            )

        return Result.success(
            N3dsPlayLogSummary(
                recentTopGames = merged.take(3),
                totalMinutes = merged.sumOf { it.minutesPlayed },
                sourceLabel = sourceLabel,
                importedAtMillis = nowMillis,
            ),
        )
    }

    fun formatDuration(minutes: Int): String {
        val safe = minutes.coerceAtLeast(0)
        val hours = safe / 60
        val mins = safe % 60
        return when {
            hours > 0 && mins > 0 -> "${hours}h ${mins}m"
            hours > 0 -> "${hours}h"
            else -> "${mins}m"
        }
    }

    private fun parseJson(text: String): List<N3dsGamePlayEntry> {
        return runCatching {
            val root = json.parseToJsonElement(text)
            val arr: JsonArray = when {
                root is JsonArray -> root
                root.jsonObject["games"] is JsonArray -> root.jsonObject["games"]!!.jsonArray
                root.jsonObject["titles"] is JsonArray -> root.jsonObject["titles"]!!.jsonArray
                root.jsonObject["entries"] is JsonArray -> root.jsonObject["entries"]!!.jsonArray
                else -> return emptyList()
            }
            arr.mapNotNull { elem ->
                runCatching {
                    val obj = elem.jsonObject
                    val title = obj["title"]?.jsonPrimitive?.contentOrNull
                        ?: obj["name"]?.jsonPrimitive?.contentOrNull
                        ?: obj["game"]?.jsonPrimitive?.contentOrNull
                        ?: return@runCatching null
                    val minutes = obj["minutes"]?.jsonPrimitive?.intOrNull
                        ?: obj["minutes_played"]?.jsonPrimitive?.intOrNull
                        ?: obj["playtime_minutes"]?.jsonPrimitive?.intOrNull
                        ?: obj["seconds"]?.jsonPrimitive?.intOrNull?.div(60)
                        ?: obj["hours"]?.jsonPrimitive?.doubleOrNull?.times(60.0)?.roundToInt()
                        ?: 0
                    val lastPlayed = obj["last_played"]?.jsonPrimitive?.contentOrNull
                        ?: obj["lastPlayed"]?.jsonPrimitive?.contentOrNull
                        ?: obj["date"]?.jsonPrimitive?.contentOrNull
                        ?: ""
                    if (title.isBlank()) null else N3dsGamePlayEntry(title.trim(), minutes.coerceAtLeast(0), lastPlayed.trim())
                }.getOrNull()
            }
        }.getOrDefault(emptyList())
    }

    private fun parseCsv(text: String): List<N3dsGamePlayEntry> {
        val lines = text.lines().map { it.trim() }.filter { it.isNotBlank() }
        if (lines.isEmpty()) return emptyList()
        val hasHeader = lines.first().lowercase().let {
            it.contains("title") || it.contains("game") || it.contains("name") || it.contains("游戏")
        }
        val dataLines = if (hasHeader) lines.drop(1) else lines
        return dataLines.mapNotNull { line ->
            val cols = line.split(',').map { it.trim().trim('"') }
            if (cols.size < 2 || cols[0].isBlank()) return@mapNotNull null
            val title = cols[0]
            val minutes = parseDurationColToMinutes(cols[1]) ?: return@mapNotNull null
            val date = cols.getOrNull(2).orEmpty()
            N3dsGamePlayEntry(title = title, minutesPlayed = minutes, lastPlayedDate = date)
        }
    }

    private fun parseDurationColToMinutes(raw: String): Int? {
        val cleaned = raw.trim().lowercase()
        cleaned.toIntOrNull()?.let { return it }
        cleaned.toDoubleOrNull()?.let { return it.roundToInt() }
        // Support "12:30" (H:MM) or "3h 20m"
        if (cleaned.contains(':')) {
            val parts = cleaned.split(':')
            val h = parts.getOrNull(0)?.toIntOrNull() ?: return null
            val m = parts.getOrNull(1)?.toIntOrNull() ?: 0
            return h * 60 + m
        }
        val hMatch = Regex("(\\d+)\\s*h").find(cleaned)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val mMatch = Regex("(\\d+)\\s*m").find(cleaned)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        if (hMatch > 0 || mMatch > 0) return hMatch * 60 + mMatch
        return null
    }
}
