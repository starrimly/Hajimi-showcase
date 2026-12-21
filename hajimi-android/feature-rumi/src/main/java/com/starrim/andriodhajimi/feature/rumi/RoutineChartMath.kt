package com.starrim.andriodhajimi.feature.rumi

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 如蜜「周 / 月作息与情绪曲线」的纯 Kotlin 计算层。
 *
 * 与 Compose 渲染完全解耦，JVM 单测可以直接断言摘要口径、坐标映射与贝塞尔控制点。
 */
object RoutineChartMath {

    /** 一天分钟数。 */
    const val MINUTES_PER_DAY = 24 * 60

    /** 情绪档位上限（1..5）。 */
    const val MAX_ENERGY_LEVEL = 5

    /** 情绪曲线 Y 轴语义标签（自上而下）。 */
    val ENERGY_AXIS_LABELS = listOf("5 充沛", "3 平稳", "1 充电")

    /** 作息节律图固定时间刻度（分钟）。 */
    val ROUTINE_AXIS_MINUTES = listOf(6 * 60, 12 * 60, 18 * 60, 24 * 60)

    /** 一条带日期索引的情绪点。 */
    data class EnergyPoint(
        val dayIndex: Int,
        val score: Int,
        val dateLabel: String,
        val highlight: String = "",
    )

    /** 一条带日期索引的作息点（分钟数，0..1439）。 */
    data class MinutePoint(
        val dayIndex: Int,
        val minuteOfDay: Int,
        val dateLabel: String,
    )

    /** 顶部三枚摘要胶囊的数据。 */
    data class InsightSummary(
        val averageEnergy: Float?,
        val energyRecordedDays: Int,
        val routineAchievementRate: Float,
        val effectiveRecordDays: Int,
    ) {
        val averageEnergyText: String
            get() = averageEnergy?.let { "%.1f / 5".format(it) } ?: "-- / 5"

        val achievementText: String
            get() = "${(routineAchievementRate * 100f).roundToInt()}%"

        val recordDaysText: String get() = "$effectiveRecordDays 天"
    }

    /** `MM-dd` 日期刻度。 */
    fun dateLabelOf(dateKey: String): String {
        val parts = dateKey.split('-')
        if (parts.size != 3) return dateKey.takeLast(5)
        val month = parts[1]
        val day = parts[2]
        return "$month-$day"
    }

    /**
     * 自适应 X 轴刻度：至少 3 个、最多 5 个，且首尾一定包含，
     * 让 `11-26`、`11-29`、`12-02` 这种跨月刻度也能正确显示。
     */
    fun axisTickIndexes(totalDays: Int, maxTicks: Int = 5): List<Int> {
        if (totalDays <= 0) return emptyList()
        if (totalDays == 1) return listOf(0)
        val maxAllowed = maxTicks.coerceIn(2, 6)
        val tickCount = totalDays.coerceAtMost(maxAllowed)
        if (tickCount == 2) return listOf(0, totalDays - 1)
        val step = (totalDays - 1).toFloat() / (tickCount - 1).toFloat()
        val ticks = ArrayList<Int>(tickCount)
        for (i in 0 until tickCount) {
            ticks.add((i * step).roundToInt())
        }
        if (ticks.last() != totalDays - 1) {
            ticks[ticks.size - 1] = totalDays - 1
        }
        return ticks.distinct()
    }

    /** 情绪档位 -> 0..1 的归一化高度（1 在底部，5 在顶部）。 */
    fun energyFraction(score: Int): Float {
        val clamped = score.coerceIn(1, MAX_ENERGY_LEVEL)
        return (clamped - 1).toFloat() / (MAX_ENERGY_LEVEL - 1).toFloat()
    }

    /** 情绪档位语义文案，用于点击详情条。 */
    fun energyLabel(score: Int): String = when (score.coerceIn(1, 5)) {
        1 -> "充电"
        2 -> "疲惫"
        3 -> "平稳"
        4 -> "良好"
        else -> "充沛"
    }

    /** 分钟数 -> `07:30` 形式的精准时刻。 */
    fun formatMinuteOfDay(minuteOfDay: Int): String {
        val clamped = minuteOfDay.coerceIn(0, MINUTES_PER_DAY - 1)
        return "%02d:%02d".format(clamped / 60, clamped % 60)
    }

    /**
     * 三段式平滑三次贝塞尔（Catmull-Rom 转 Cubic Bezier）。
     *
     * 返回每个相邻点之间的两个控制点偏移，保证曲线连续、无过冲突变。
     * 端点的外向控制点按相邻段斜率镜像，避免首尾"翘尾"。
     */
    fun bezierControlOffsets(ys: List<Float>, tension: Float = 0.5f): List<Pair<Float, Float>> {
        if (ys.size < 2) return emptyList()
        val t = tension.coerceIn(0f, 1f)
        val out = ArrayList<Pair<Float, Float>>(ys.size - 1)
        for (i in 0 until ys.size - 1) {
            val curr = ys[i]
            val next = ys[i + 1]
            // 端点按相邻段斜率镜像（反射虚拟邻点），保证线性序列各段控制量一致，避免首尾"翘尾"。
            val prev = if (i > 0) ys[i - 1] else 2f * curr - next
            val after = if (i + 2 < ys.size) ys[i + 2] else 2f * next - curr
            val slope1 = (next - prev) * 0.5f
            val slope2 = (after - curr) * 0.5f
            out.add(Pair(slope1 * t, -slope2 * t))
        }
        return out
    }

    /**
     * 有效记录天数：当天有心情绪记录，或有起床 / 入睡作息打卡，都算一天。
     */
    fun effectiveRecordDays(
        dateKeys: List<String>,
        energyByDate: Map<String, Int>,
        wakeMinutes: Map<String, Int>,
        sleepMinutes: Map<String, Int>,
    ): Int {
        return dateKeys.count { key ->
            energyByDate.containsKey(key) || wakeMinutes.containsKey(key) || sleepMinutes.containsKey(key)
        }
    }

    /**
     * 作息达成率：起床 + 入睡两个核心作息的完成占比（中性呈现，不打分）。
     *
     * 至少要有一次记录才有意义；完全无记录时返回 0。
     */
    fun routineAchievementRate(
        rangeDays: Int,
        dateKeys: List<String>,
        wakeMinutes: Map<String, Int>,
        sleepMinutes: Map<String, Int>,
    ): Float {
        if (rangeDays <= 0 || dateKeys.isEmpty()) return 0f
        val recorded = dateKeys.count {
            wakeMinutes.containsKey(it) || sleepMinutes.containsKey(it)
        }
        if (recorded == 0) return 0f
        val completedSlots = wakeMinutes.keys.count { it in dateKeys } + sleepMinutes.keys.count { it in dateKeys }
        return (completedSlots.toFloat() / (rangeDays * 2f)).coerceIn(0f, 1f)
    }

    /** 平均能量：只统计有记录的日期，保留 1 位小数。 */
    fun averageEnergy(scores: List<Int>): Float? {
        if (scores.isEmpty()) return null
        return scores.sum().toFloat() / scores.size.toFloat()
    }

    /** 全量摘要。 */
    fun buildSummary(
        rangeDays: Int,
        dateKeys: List<String>,
        energyByDate: Map<String, Int>,
        wakeMinutes: Map<String, Int>,
        sleepMinutes: Map<String, Int>,
    ): InsightSummary {
        val scores = dateKeys.mapNotNull { energyByDate[it] }
        return InsightSummary(
            averageEnergy = averageEnergy(scores),
            energyRecordedDays = scores.size,
            routineAchievementRate = routineAchievementRate(rangeDays, dateKeys, wakeMinutes, sleepMinutes),
            effectiveRecordDays = effectiveRecordDays(dateKeys, energyByDate, wakeMinutes, sleepMinutes),
        )
    }

    /** 温柔复盘曲线上的一个日点。 */
    data class GentleTrendPoint(
        val dayIndex: Int,
        val dateLabel: String,
        val moodAvg: Float?,
        val energyAvg: Float?,
    )

    /** 温柔复盘摘要：只用陪伴式描述，不评比、不催促。 */
    data class GentleTrendSummary(
        val daysCount: Int,
        val recordedDays: Int,
        val avgMood: Float?,
        val avgEnergy: Float?,
        val trendLabel: String,
        val points: List<GentleTrendPoint> = emptyList(),
    )

    /**
     * 构建 7 天 / 30 天温柔复盘趋势。
     *
     * 只统计未软删除的速记；某天没有记录时保持 `null`，不补零、不惩罚空档。
     * 文案避免任何焦虑、落后或评判性表达，也不使用中间点。
     */
    fun buildGentleTrend(
        entries: List<MajulaEntryEntity>,
        windowDays: Int,
        endDateKey: String,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): GentleTrendSummary {
        val days = windowDays.coerceIn(1, 90)
        val endDate = runCatching { LocalDate.parse(endDateKey) }.getOrElse { LocalDate.now(zoneId) }
        val startDate = endDate.minusDays((days - 1).toLong())
        val byDate = entries
            .asSequence()
            .filter { it.deletedAtMillis == 0L }
            .groupBy { entity ->
                runCatching {
                    Instant.ofEpochMilli(entity.createdAtMillis).atZone(zoneId).toLocalDate()
                }.getOrElse { endDate }
            }

        val points = ArrayList<GentleTrendPoint>(days)
        val allMoods = ArrayList<Float>(days)
        val allEnergies = ArrayList<Float>(days)
        var recordedDays = 0
        for (i in 0 until days) {
            val date = startDate.plusDays(i.toLong())
            val dayEntries = byDate[date].orEmpty()
            if (dayEntries.isNotEmpty()) recordedDays += 1
            val moods = dayEntries.map { it.moodScore }.filter { it in 1..MAX_ENERGY_LEVEL }
            val energies = dayEntries.map { it.energyScore }.filter { it in 1..MAX_ENERGY_LEVEL }
            val moodAvg = averageEnergy(moods)
            val energyAvg = averageEnergy(energies)
            if (moodAvg != null) allMoods.add(moodAvg)
            if (energyAvg != null) allEnergies.add(energyAvg)
            points.add(
                GentleTrendPoint(
                    dayIndex = i,
                    dateLabel = dateLabelOf(date.toString()),
                    moodAvg = moodAvg,
                    energyAvg = energyAvg,
                ),
            )
        }

        val avgMood = if (allMoods.isEmpty()) null else allMoods.average().toFloat()
        val avgEnergy = if (allEnergies.isEmpty()) null else allEnergies.average().toFloat()
        return GentleTrendSummary(
            daysCount = days,
            recordedDays = recordedDays,
            avgMood = avgMood,
            avgEnergy = avgEnergy,
            trendLabel = gentleTrendLabel(recordedDays, avgMood, avgEnergy),
            points = points,
        )
    }

    private fun gentleTrendLabel(recordedDays: Int, avgMood: Float?, avgEnergy: Float?): String {
        if (recordedDays == 0) return "这几天还空着，想写的时候再记一笔就好"
        val mood = avgMood ?: return "有记录就很好了，身体的感觉可以慢慢留意"
        val energy = avgEnergy ?: mood
        if (mood >= 4f && energy >= 4f) return "整体轻盈平稳，按自己的节奏继续就好"
        if (mood >= 3f) return "状态在可承受的范围内，记得给自己留一点休息的空隙"
        return "最近可能有些疲惫，先照顾好睡眠和身体，不必勉强"
    }

    /** 判断两个分钟数是否"接近"（用于同一天早晚打卡是否合理，避免跨日渲染穿越）。 */
    fun isCloseInTime(a: Int, b: Int, toleranceMinutes: Int = 30): Boolean {
        val diff = abs(a - b)
        return diff <= toleranceMinutes || diff >= MINUTES_PER_DAY - toleranceMinutes
    }
}
