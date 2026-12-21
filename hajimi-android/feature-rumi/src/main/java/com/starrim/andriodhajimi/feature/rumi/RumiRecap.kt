package com.starrim.andriodhajimi.feature.rumi

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.sqrt

internal fun MajulaEntryEntity.writtenOn(zone: ZoneId): LocalDate =
    Instant.ofEpochMilli(createdAtMillis).atZone(zone).toLocalDate()

internal fun previousAnniversaries(
    entries: List<MajulaEntryEntity>, today: LocalDate, zone: ZoneId,
): List<MajulaEntryEntity> = entries.filter {
    val day = it.writtenOn(zone)
    it.deletedAtMillis == 0L && day.year < today.year &&
        day.month == today.month && day.dayOfMonth == today.dayOfMonth
}.sortedByDescending { it.createdAtMillis }

/** On-demand extractive TextRank. No network, generated claims or persistent index. */
internal object RumiRecap {
    private val punctuation = Regex("[。！？；\\n]+")
    private fun tokens(text: String) = text.lowercase().filter(Char::isLetterOrDigit).windowed(2).toSet()

    fun summarize(entries: List<MajulaEntryEntity>, today: LocalDate, zone: ZoneId): List<String> {
        val lines = entries.asSequence().filter { it.deletedAtMillis == 0L }
            .filter { it.writtenOn(zone) in today.minusDays(6)..today }
            .sortedByDescending { it.createdAtMillis }.take(100)
            .flatMap { punctuation.splitToSequence(it.content.take(900)) }
            .map { it.trim().take(140) }.filter { it.length >= 2 && it != "照片" }
            .distinct().take(96).toList()
        if (lines.size < 2) return lines
        val sets = lines.map(::tokens)
        val links = Array(lines.size) { DoubleArray(lines.size) }
        for (i in lines.indices) {
            for (j in 0 until i) {
                if (sets[i].isEmpty() || sets[j].isEmpty()) continue
                val common = sets[i].count { it in sets[j] }
                val score = common / sqrt((sets[i].size * sets[j].size).toDouble())
                links[i][j] = score
                links[j][i] = score
            }
        }
        val totals = links.map { it.sum() }
        var weights = DoubleArray(lines.size) { 1.0 }
        repeat(12) {
            weights = DoubleArray(lines.size) { i ->
                0.15 + 0.85 * lines.indices.sumOf { j ->
                    if (totals[j] == 0.0) 0.0 else weights[j] * links[i][j] / totals[j]
                }
            }
        }
        val chosen = mutableListOf<Int>()
        for (i in lines.indices.sortedByDescending { weights[it] }) {
            if (chosen.none { links[i][it] > 0.7 }) chosen += i
            if (chosen.size == 3) break
        }
        return chosen.map(lines::get)
    }
}
