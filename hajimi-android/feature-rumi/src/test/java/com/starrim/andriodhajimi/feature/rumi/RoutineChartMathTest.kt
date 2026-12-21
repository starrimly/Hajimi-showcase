package com.starrim.andriodhajimi.feature.rumi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/**
 * 如蜜周 / 月图表计算层：摘要口径、坐标映射与贝塞尔控制点。
 */
class RoutineChartMathTest {

    private val dateKeys = listOf(
        "2025-11-26",
        "2025-11-27",
        "2025-11-28",
        "2025-11-29",
        "2025-11-30",
        "2025-12-01",
        "2025-12-02",
    )

    @Test
    fun dateLabelIsMonthDayWithCrossMonthSupport() {
        assertEquals("11-26", RoutineChartMath.dateLabelOf("2025-11-26"))
        assertEquals("12-02", RoutineChartMath.dateLabelOf("2025-12-02"))
    }

    @Test
    fun axisTickIndexesAlwaysIncludeFirstAndLast() {
        for (days in 2..30) {
            val ticks = RoutineChartMath.axisTickIndexes(days)
            assertTrue("days=$days 至少 2 个刻度", ticks.size >= 2)
            assertTrue("days=$days 刻度数上限 5", ticks.size <= 5)
            assertEquals("days=$days 首刻度必须为 0", 0, ticks.first())
            assertEquals("days=$days 末刻度必须为最后一天", days - 1, ticks.last())
            assertEquals("days=$days 刻度不得重复", ticks.distinct().size, ticks.size)
        }
    }

    @Test
    fun axisTickIndexesHandleSingleDayAndEmptyRange() {
        assertEquals(listOf(0), RoutineChartMath.axisTickIndexes(1))
        assertTrue(RoutineChartMath.axisTickIndexes(0).isEmpty())
        assertTrue(RoutineChartMath.axisTickIndexes(-3).isEmpty())
    }

    @Test
    fun energyFractionMapsOneToFiveOntoZeroToOne() {
        assertEquals(0f, RoutineChartMath.energyFraction(1), 0.0001f)
        assertEquals(0.5f, RoutineChartMath.energyFraction(3), 0.0001f)
        assertEquals(1f, RoutineChartMath.energyFraction(5), 0.0001f)
        // 越界钳制
        assertEquals(0f, RoutineChartMath.energyFraction(-10), 0.0001f)
        assertEquals(1f, RoutineChartMath.energyFraction(99), 0.0001f)
    }

    @Test
    fun energyLabelsMatchThermometerSemantics() {
        assertEquals("充电", RoutineChartMath.energyLabel(1))
        assertEquals("平稳", RoutineChartMath.energyLabel(3))
        assertEquals("充沛", RoutineChartMath.energyLabel(5))
    }

    @Test
    fun formatMinuteOfDayProducesPaddedClockText() {
        assertEquals("07:30", RoutineChartMath.formatMinuteOfDay(7 * 60 + 30))
        assertEquals("23:40", RoutineChartMath.formatMinuteOfDay(23 * 60 + 40))
        assertEquals("00:00", RoutineChartMath.formatMinuteOfDay(0))
        assertEquals("23:59", RoutineChartMath.formatMinuteOfDay(99999))
    }

    @Test
    fun averageEnergyIgnoresMissingDays() {
        assertNull("完全无记录时不应给出平均值", RoutineChartMath.averageEnergy(emptyList()))
        assertEquals(3.5f, RoutineChartMath.averageEnergy(listOf(3, 4))!!, 0.0001f)
        assertEquals(5f, RoutineChartMath.averageEnergy(listOf(5))!!, 0.0001f)
    }

    @Test
    fun routineAchievementRateCountsWakeAndSleepSlots() {
        val rate = RoutineChartMath.routineAchievementRate(
            rangeDays = 7,
            dateKeys = dateKeys,
            wakeMinutes = mapOf("2025-11-26" to 450, "2025-11-27" to 445),
            sleepMinutes = mapOf("2025-11-26" to 1400),
        )
        // 3 个核心打卡 / (7 天 * 2 槽) = 21.4%
        assertEquals(3f / 14f, rate, 0.001f)
    }

    @Test
    fun routineAchievementRateIsZeroWithoutAnyRecord() {
        assertEquals(
            0f,
            RoutineChartMath.routineAchievementRate(7, dateKeys, emptyMap(), emptyMap()),
            0.0001f,
        )
    }

    @Test
    fun effectiveRecordDaysCountsAnyActivity() {
        val days = RoutineChartMath.effectiveRecordDays(
            dateKeys = dateKeys,
            energyByDate = mapOf("2025-11-26" to 4, "2025-12-02" to 5),
            wakeMinutes = mapOf("2025-11-29" to 450),
            sleepMinutes = mapOf("2025-11-26" to 1400),
        )
        // 11-26、11-29、12-02 共 3 天
        assertEquals(3, days)
    }

    @Test
    fun summaryCapsuleTextsAreExact() {
        val summary = RoutineChartMath.buildSummary(
            rangeDays = 7,
            dateKeys = dateKeys,
            energyByDate = mapOf("2025-11-26" to 4, "2025-11-27" to 5),
            wakeMinutes = mapOf("2025-11-26" to 450, "2025-11-27" to 450),
            sleepMinutes = mapOf("2025-11-26" to 1400),
        )
        assertEquals("4.5 / 5", summary.averageEnergyText)
        // 有效记录天数 = 有任一记录的日期并集：energy/wake 覆盖 11-26、11-27，sleep 仅 11-26 → 2 天
        assertEquals("2 天", summary.recordDaysText)
        assertEquals(2, summary.energyRecordedDays)
        assertEquals("21%", summary.achievementText)
    }

    @Test
    fun emptySummaryUsesFriendlyPlaceholders() {
        val summary = RoutineChartMath.buildSummary(
            rangeDays = 7,
            dateKeys = dateKeys,
            energyByDate = emptyMap(),
            wakeMinutes = emptyMap(),
            sleepMinutes = emptyMap(),
        )
        assertEquals("-- / 5", summary.averageEnergyText)
        assertEquals("0 天", summary.recordDaysText)
        assertEquals("0%", summary.achievementText)
        assertNull(summary.averageEnergy)
    }

    @Test
    fun bezierControlOffsetsAreSymmetricAndFinite() {
        val ys = listOf(10f, 30f, 20f, 50f)
        val offsets = RoutineChartMath.bezierControlOffsets(ys)
        assertEquals("n 个点应有 n-1 段", ys.size - 1, offsets.size)
        offsets.forEach { (c1, c2) ->
            assertTrue(c1.isFinite())
            assertTrue(c2.isFinite())
        }
        // 线性数据时控制点应落在同一条直线上：对于等距 y，第一段与第二段控制量一致
        val linear = RoutineChartMath.bezierControlOffsets(listOf(0f, 10f, 20f, 30f))
        assertEquals(linear[0].first, linear[1].first, 0.0001f)
    }

    @Test
    fun bezierControlOffsetsHandleDegenerateInput() {
        assertTrue(RoutineChartMath.bezierControlOffsets(emptyList()).isEmpty())
        assertTrue(RoutineChartMath.bezierControlOffsets(listOf(1f)).isEmpty())
        assertEquals(1, RoutineChartMath.bezierControlOffsets(listOf(1f, 2f)).size)
    }

    @Test
    fun flatSeriesProducesFlatControlPoints() {
        val offsets = RoutineChartMath.bezierControlOffsets(listOf(5f, 5f, 5f, 5f))
        offsets.forEach { (c1, c2) ->
            assertEquals(0f, c1, 0.0001f)
            assertEquals(0f, c2, 0.0001f)
        }
    }

    @Test
    fun routineAxisMinutesCoverMorningNoonEveningMidnight() {
        assertEquals(listOf(360, 720, 1080, 1440), RoutineChartMath.ROUTINE_AXIS_MINUTES)
        assertEquals("06:00", RoutineChartMath.formatMinuteOfDay(360))
        assertEquals("12:00", RoutineChartMath.formatMinuteOfDay(720))
        assertEquals("18:00", RoutineChartMath.formatMinuteOfDay(1080))
    }

    @Test
    fun energyAxisLabelsMatchSpec() {
        assertEquals(listOf("5 充沛", "3 平稳", "1 充电"), RoutineChartMath.ENERGY_AXIS_LABELS)
    }

    @Test
    fun closeInTimeHandlesMidnightWraparound() {
        assertTrue(RoutineChartMath.isCloseInTime(23 * 60 + 50, 5))
        assertTrue(RoutineChartMath.isCloseInTime(7 * 60 + 30, 7 * 60 + 40))
        assertTrue(!RoutineChartMath.isCloseInTime(7 * 60, 12 * 60))
    }

    @Test
    fun summaryEnergyCountsOnlyRecordedDays() {
        val summary = RoutineChartMath.buildSummary(
            rangeDays = 30,
            dateKeys = dateKeys,
            energyByDate = mapOf("2025-11-26" to 3),
            wakeMinutes = emptyMap(),
            sleepMinutes = emptyMap(),
        )
        assertNotNull(summary.averageEnergy)
        assertEquals(1, summary.energyRecordedDays)
        assertEquals("3.0 / 5", summary.averageEnergyText)
    }

    // --- 温柔复盘 7 / 30 天趋势 ---

    private fun majula(
        uuid: String,
        dateKey: String,
        mood: Int = 0,
        energy: Int = 0,
        deletedAt: Long = 0L,
    ): MajulaEntryEntity {
        val millis = LocalDate.parse(dateKey)
            .atTime(12, 0)
            .atZone(ZoneId.systemDefault())
            .toInstant()
            .toEpochMilli()
        return MajulaEntryEntity(
            uuid = uuid,
            title = "速记",
            content = "正文",
            moodScore = mood,
            energyScore = energy,
            createdAtMillis = millis,
            updatedAtMillis = millis,
            deletedAtMillis = deletedAt,
        )
    }

    @Test
    fun gentleTrendSevenDayAveragesOnlyRecordedDays() {
        val entries = listOf(
            majula("a", "2025-12-02", mood = 5, energy = 4),
            majula("b", "2025-11-30", mood = 3, energy = 2),
        )
        val summary = RoutineChartMath.buildGentleTrend(entries, windowDays = 7, endDateKey = "2025-12-02")

        assertEquals(7, summary.daysCount)
        assertEquals(2, summary.recordedDays)
        assertEquals(4f, summary.avgMood!!, 0.0001f)
        assertEquals(3f, summary.avgEnergy!!, 0.0001f)
        assertTrue(summary.trendLabel.isNotBlank())
        assertFalse("温柔文案不得使用中间点", summary.trendLabel.contains("·"))
    }

    @Test
    fun gentleTrendThirtyDayHandlesEmptyAndPartiallyMissingDays() {
        val entries = listOf(
            majula("a", "2025-12-02", mood = 4),
            majula("b", "2025-11-20", energy = 2),
            majula("c", "2025-10-01", mood = 5, energy = 5), // 窗口外
            majula("d", "2025-11-25", mood = 5, energy = 5, deletedAt = 123L), // 墓碑不参与
        )
        val summary = RoutineChartMath.buildGentleTrend(entries, windowDays = 30, endDateKey = "2025-12-02")

        assertEquals(30, summary.daysCount)
        assertEquals(2, summary.recordedDays)
        assertEquals(4f, summary.avgMood!!, 0.0001f)
        assertEquals(2f, summary.avgEnergy!!, 0.0001f)
        assertFalse(summary.trendLabel.contains("·"))
    }

    @Test
    fun gentleTrendWithNoDataIsWarmAndHasNoAnxietyWording() {
        val summary = RoutineChartMath.buildGentleTrend(emptyList(), windowDays = 7, endDateKey = "2025-12-02")
        assertEquals(0, summary.recordedDays)
        assertNull(summary.avgMood)
        assertNull(summary.avgEnergy)
        assertTrue(summary.trendLabel.isNotBlank())
        listOf("焦虑", "落后", "失败", "·").forEach { word ->
            assertFalse("温柔文案不应包含 $word", summary.trendLabel.contains(word))
        }
    }

    @Test
    fun gentleTrendPointsKeepMissingDaysNull() {
        val entries = listOf(majula("a", "2025-12-01", mood = 3, energy = 2))
        val summary = RoutineChartMath.buildGentleTrend(entries, windowDays = 7, endDateKey = "2025-12-02")

        assertEquals(7, summary.points.size)
        val last = summary.points.last()
        assertEquals(6, last.dayIndex)
        assertEquals("12-02", last.dateLabel)
        assertNull("无记录的日期不应补零", last.moodAvg)
        assertNull(last.energyAvg)
        val recorded = summary.points.first { it.dateLabel == "12-01" }
        assertEquals(3f, recorded.moodAvg!!, 0.0001f)
        assertEquals(2f, recorded.energyAvg!!, 0.0001f)
    }
}
