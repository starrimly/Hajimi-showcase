package com.starrim.andriodhajimi.feature.rumi

import kotlinx.serialization.Serializable
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs

enum class RoutineSlot(
    val displayName: String,
    val defaultHour: Int,
    val defaultMinute: Int,
    val reminderPrompt: String,
    val toleranceMinutes: Int,
) {
    WAKE_UP("起床", 7, 30, "起床时间到了", 45),
    BREAKFAST("早餐", 8, 15, "早餐时间到了", 60),
    LUNCH("午餐", 12, 15, "午饭时间到了", 60),
    DINNER("晚餐", 18, 30, "晚饭时间到了", 60),
    SLEEP("睡觉", 23, 0, "准备入睡", 45),
    ;

    val defaultMinuteOfDay: Int get() = defaultHour * 60 + defaultMinute
}

enum class RoutineActionStatus(val label: String) {
    PENDING("待记录"),
    COMPLETED("已完成"),
    SNOOZED("已推迟"),
    SKIPPED("已跳过"),
    MISSED("未反馈"),
}

enum class WelcomeScene(val label: String) {
    MORNING_SUN("朝阳"),
    BRIGHT_SUN("烈日"),
    RAIN("细雨"),
    SNOW("落雪"),
    SUNSET_GLOW("晚霞"),
    SUNSET("夕阳"),
    STARRY_NIGHT("星空"),
}

enum class WeatherLocationMode {
    UNSET,
    COARSE_LOCATION,
    MANUAL_CITY,
    TIME_ONLY,
}

/**
 * 10-second Emotion Thermometer (1..5 scale) grounded in behavioral activation & Adult ego state.
 * Levels 1 & 2 automatically surface the low-energy "先只看 1 件最小的事" focus switch.
 */
enum class EnergyThermometerLevel(
    val score: Int,
    val shortLabel: String,
    val notionMoodOption: String,
    val isLowEnergy: Boolean,
) {
    LEVEL_1(1, "1 充电", "🌧️ 需要充电", true),
    LEVEL_2(2, "2 疲惫", "😶 略感疲惫", true),
    LEVEL_3(3, "3 平稳", "🙂 平稳专注", false),
    LEVEL_4(4, "4 良好", "🙂 平稳专注", false),
    LEVEL_5(5, "5 充沛", "⚡ 精力充沛", false),
    ;

    companion object {
        fun fromScore(score: Int?): EnergyThermometerLevel? = entries.firstOrNull { it.score == score }

        fun isLowEnergyState(energyLevel: Int?, moodEnergy: String?): Boolean {
            if (energyLevel != null) return energyLevel <= 2
            return moodEnergy == "😶 略感疲惫" || moodEnergy == "🌧️ 需要充电"
        }
    }
}

@Serializable
data class RoutineScheduleConfig(
    val slotName: String,
    val enabled: Boolean = true,
    val hour: Int,
    val minute: Int,
) {
    val minuteOfDay: Int get() = hour.coerceIn(0, 23) * 60 + minute.coerceIn(0, 59)
}

@Serializable
data class WeatherSnapshot(
    val cityName: String = "本地时段",
    val temperatureC: Double? = null,
    val weatherCode: Int? = null,
    val conditionLabel: String = "",
    val fetchedAtMillis: Long = 0L,
)

@Serializable
data class RumiSettingsPayload(
    val version: Int = 2,
    val notionToken: String = "",
    val gtdDatabaseId: String = RumiNotionConstants.DEFAULT_GTD_DB_ID,
    val dailyReviewDatabaseId: String = RumiNotionConstants.DEFAULT_DAILY_REVIEW_DB_ID,
    val ideasDatabaseId: String = RumiNotionConstants.DEFAULT_IDEAS_DB_ID,
    val syncIntervalMinutes: Int = 45,
    val weatherLocationConfigured: Boolean = false,
    val weatherLocationMode: String = WeatherLocationMode.UNSET.name,
    val weatherCityName: String = "",
    val weatherLatitude: Double = 39.9042,
    val weatherLongitude: Double = 116.4074,
    val kindleEmail: String = "",
    val showN3dsPlayCard: Boolean = true,
    val routineSchedules: List<RoutineScheduleConfig> = RoutineSlot.entries.map {
        RoutineScheduleConfig(
            slotName = it.name,
            enabled = true,
            hour = it.defaultHour,
            minute = it.defaultMinute,
        )
    },
    val lastSyncAtMillis: Long = 0L,
    val lastMajulaSyncAtMillis: Long = 0L,
    val lastSyncMessage: String = "本地离线模式（可在设置中连接 Notion）",
) {
    val isNotionConfigured: Boolean get() = notionToken.isNotBlank()

    val resolvedWeatherMode: WeatherLocationMode
        get() = runCatching { WeatherLocationMode.valueOf(weatherLocationMode) }
            .getOrDefault(WeatherLocationMode.UNSET)

    fun scheduleFor(slot: RoutineSlot): RoutineScheduleConfig {
        return routineSchedules.firstOrNull { it.slotName == slot.name }
            ?: RoutineScheduleConfig(slot.name, true, slot.defaultHour, slot.defaultMinute)
    }
}

@Serializable
data class CityPreset(
    val name: String,
    val latitude: Double,
    val longitude: Double,
    val region: String = "",
)

/**
 * Neutral, concrete, non-judgmental Adult-ego-state observation generator.
 * Produces strictly factual counts and time deltas without scoring, scolding, or pep-talk.
 */
object RumiFactObserver {

    fun buildObservations(
        today: LocalDate,
        recentRoutineLogs: List<RoutineLogEntity>,
        recentReviews: List<DailyReviewEntity>,
        todayTasks: List<GtdTaskEntity>,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): List<String> {
        val out = ArrayList<String>(4)
        val last7Keys = (0..6).map { today.minusDays(it.toLong()).toString() }.toSet()

        // 1. Weekly regular meals count (all 3 meals completed on the same day)
        val logs7 = recentRoutineLogs.filter { it.dateKey in last7Keys }
        val byDate = logs7.groupBy { it.dateKey }
        val regularMealDays = byDate.values.count { dayLogs ->
            val completedSlots = dayLogs
                .filter { it.status == RoutineActionStatus.COMPLETED.name }
                .map { it.slot }
                .toSet()
            RoutineSlot.BREAKFAST.name in completedSlots &&
                RoutineSlot.LUNCH.name in completedSlots &&
                RoutineSlot.DINNER.name in completedSlots
        }
        val reviewMealDays = recentReviews.count { it.dateKey in last7Keys && it.mealsRegular }
        val mealsCount = maxOf(regularMealDays, reviewMealDays)
        out.add("近 7 天规律三餐 $mealsCount/7 天")

        // 2. Sleep time delta vs previous recorded day (e.g. "今天比昨天早睡 25 分钟")
        val todayKey = today.toString()
        val yesterdayKey = today.minusDays(1).toString()
        val todaySleepMin = extractRelativeSleepMinute(logs7, todayKey, zoneId)
        val yesterdaySleepMin = extractRelativeSleepMinute(logs7, yesterdayKey, zoneId)
        if (todaySleepMin != null && yesterdaySleepMin != null) {
            val diff = todaySleepMin - yesterdaySleepMin
            when {
                diff < -2 -> out.add("今天比昨天早睡 ${abs(diff)} 分钟")
                diff > 2 -> out.add("今天比昨天晚睡 $diff 分钟")
                else -> out.add("今天入睡时间与昨天基本持平")
            }
        } else {
            val onTimeWakeDays = logs7.count {
                it.slot == RoutineSlot.WAKE_UP.name &&
                    it.status == RoutineActionStatus.COMPLETED.name &&
                    it.onTime
            }
            out.add("近 7 天按时起床 $onTimeWakeDays/7 天")
        }

        // 3. Today's concrete GTD completion count
        if (todayTasks.isNotEmpty()) {
            val done = todayTasks.count { it.completed }
            out.add("今日已完成待办 $done/${todayTasks.size} 项")
        }

        return out.take(3)
    }

    /**
     * Converts a sleep log timestamp to minutes relative to 18:00 (so 23:00 = 300, 01:00 = 420),
     * making midnight wrap-around comparisons exact.
     */
    private fun extractRelativeSleepMinute(
        logs: List<RoutineLogEntity>,
        dateKey: String,
        zoneId: ZoneId,
    ): Int? {
        val log = logs.firstOrNull {
            it.dateKey == dateKey &&
                it.slot == RoutineSlot.SLEEP.name &&
                it.status == RoutineActionStatus.COMPLETED.name
        } ?: return null
        val rawMin = log.respondedAtMillis?.let { ts ->
            val lt = Instant.ofEpochMilli(ts).atZone(zoneId).toLocalTime()
            lt.hour * 60 + lt.minute
        } ?: log.scheduledMinuteOfDay
        return if (rawMin < 12 * 60) rawMin + 24 * 60 else rawMin
    }
}

object RumiNotionConstants {
    const val NOTION_API_BASE = "https://api.notion.com/v1"
    const val NOTION_VERSION = "2022-06-28"

    const val DEFAULT_GTD_DB_ID = "427c6f632b1281d68cfadf6eb4ddbf2c"
    const val DEFAULT_DAILY_REVIEW_DB_ID = "427c6f632b128169aabec02370adec6b"
    const val DEFAULT_IDEAS_DB_ID = "427c6f632b1281f4af60ff3eff854847"

    // Exact property names & option names verified against Starrim's Notion databases
    const val GTD_PROP_TITLE = "任务名称"
    const val GTD_PROP_DONE = "已完成"
    const val GTD_PROP_STATUS = "状态"
    const val GTD_PROP_PRIORITY = "优先级"
    const val GTD_PROP_DO_DATE = "执行日期"

    const val GTD_PRIORITY_MIT = "🔥 今日必做 MIT"
    const val GTD_STATUS_INBOX = "收集箱 Inbox"
    const val GTD_STATUS_NEXT = "下一步行动"
    const val GTD_STATUS_DONE = "已完成"

    const val DAILY_PROP_TITLE = "日志标题"
    const val DAILY_PROP_DATE = "日期"
    const val DAILY_PROP_WAKE_EARLY = "早起"
    const val DAILY_PROP_MEALS_REGULAR = "三餐规律"
    const val DAILY_PROP_SLEEP_ON_TIME = "按时入睡"
    const val DAILY_PROP_EXERCISE = "运动"
    const val DAILY_PROP_STATUS = "状态"
    const val DAILY_PROP_MOOD = "心情与能量"
    const val DAILY_PROP_HIGHLIGHT = "今日亮点与感恩"

    const val DAILY_STATUS_MORNING = "早上计划中"
    const val DAILY_STATUS_IN_PROGRESS = "今日执行中"
    const val DAILY_STATUS_DONE_EVENING = "已完成晚间回顾"

    val MOOD_ENERGY_OPTIONS = listOf(
        "⚡ 精力充沛",
        "🙂 平稳专注",
        "😶 略感疲惫",
        "🌧️ 需要充电",
    )

    const val IDEA_PROP_TITLE = "卡片标题"
    const val IDEA_PROP_TYPE = "类型"
    const val IDEA_PROP_STATUS = "卡片状态"
    const val IDEA_PROP_TAGS = "领域标签"

    const val IDEA_TYPE_INSPIRATION = "💡 灵感想法"
    const val IDEA_STATUS_TO_ORGANIZE = "待整理"

    val IDEA_DOMAIN_TAGS = listOf(
        "生活灵感",
        "工具效率",
        "专业技能",
        "时间管理",
        "学习方法",
        "Kindle",
        "读书摘录",
    )

    val CITY_PRESETS = listOf(
        CityPreset("北京", 39.9042, 116.4074, "北京"),
        CityPreset("上海", 31.2304, 121.4737, "上海"),
        CityPreset("深圳", 22.5431, 114.0579, "广东"),
        CityPreset("广州", 23.1291, 113.2644, "广东"),
        CityPreset("杭州", 30.2741, 120.1551, "浙江"),
        CityPreset("成都", 30.5728, 104.0668, "四川"),
        CityPreset("南京", 32.0603, 118.7969, "江苏"),
        CityPreset("武汉", 30.5928, 114.3055, "湖北"),
        CityPreset("西安", 34.3416, 108.9398, "陕西"),
        CityPreset("重庆", 29.5630, 106.5516, "重庆"),
        CityPreset("苏州", 31.2990, 120.5853, "江苏"),
        CityPreset("厦门", 24.4798, 118.0894, "福建"),
    )

    fun formatDailyReviewTitle(date: LocalDate): String {
        val weekLabel = when (date.dayOfWeek) {
            DayOfWeek.MONDAY -> "周一"
            DayOfWeek.TUESDAY -> "周二"
            DayOfWeek.WEDNESDAY -> "周三"
            DayOfWeek.THURSDAY -> "周四"
            DayOfWeek.FRIDAY -> "周五"
            DayOfWeek.SATURDAY -> "周六"
            DayOfWeek.SUNDAY -> "周日"
        }
        return "$date $weekLabel｜每日检视"
    }

    fun priorityRank(priority: String): Int {
        return when (priority.trim()) {
            GTD_PRIORITY_MIT -> 0
            "⚡ 高优先" -> 1
            "📌 中优先" -> 2
            "🌿 低优先" -> 3
            else -> 4
        }
    }

    fun normalizeUuid(rawId: String): String {
        val hex = rawId.trim().replace("-", "")
        if (hex.length != 32) return rawId.trim()
        return "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-${hex.substring(16, 20)}-${hex.substring(20, 32)}"
    }

    fun resolveWelcomeScene(hourOfDay: Int, weatherCode: Int?): WelcomeScene {
        if (weatherCode != null) {
            if (weatherCode in 71..77 || weatherCode in 85..86) return WelcomeScene.SNOW
            if (weatherCode in 51..67 || weatherCode in 80..82 || weatherCode in 95..99) return WelcomeScene.RAIN
        }
        val isCloudyOrMist = weatherCode != null && weatherCode in setOf(2, 3, 45, 48)
        return when (hourOfDay) {
            in 5..10 -> WelcomeScene.MORNING_SUN
            in 11..15 -> WelcomeScene.BRIGHT_SUN
            in 16..18 -> if (isCloudyOrMist) WelcomeScene.SUNSET_GLOW else WelcomeScene.SUNSET
            else -> WelcomeScene.STARRY_NIGHT
        }
    }

    fun greetingForHour(hourOfDay: Int): String {
        return when (hourOfDay) {
            in 5..10 -> "早安，starrim"
            in 11..13 -> "中午好，starrim"
            in 14..17 -> "下午好，starrim"
            in 18..21 -> "傍晚好，starrim"
            else -> "夜深了，starrim"
        }
    }

    fun formatMinuteOfDay(minuteOfDay: Int): String {
        val clamped = minuteOfDay.coerceIn(0, 23 * 60 + 59)
        return "%02d:%02d".format(clamped / 60, clamped % 60)
    }
}
