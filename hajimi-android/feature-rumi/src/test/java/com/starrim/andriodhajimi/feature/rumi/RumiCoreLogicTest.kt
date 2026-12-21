package com.starrim.andriodhajimi.feature.rumi

import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class RumiCoreLogicTest {

    @Test
    fun formatsDailyReviewTitleMatchingStarrimConvention() {
        val tuesday = LocalDate.of(2026, 12, 1)
        assertEquals("2026-12-01 周二｜每日检视", RumiNotionConstants.formatDailyReviewTitle(tuesday))
        val sunday = LocalDate.of(2026, 12, 6)
        assertEquals("2026-12-06 周日｜每日检视", RumiNotionConstants.formatDailyReviewTitle(sunday))
    }

    @Test
    fun buildsStrictGtdQueryAndCompletionPayloadWithStatusType() {
        val query = NotionApiClient.buildTodayGtdQueryBody("2026-12-01")
        val andArr = query["filter"]!!.jsonObject["and"]!!.jsonArray
        assertEquals(2, andArr.size)
        assertEquals("已完成", andArr[0].jsonObject["property"]!!.jsonPrimitive.contentOrNull)
        assertEquals(false, andArr[0].jsonObject["checkbox"]!!.jsonObject["equals"]!!.jsonPrimitive.booleanOrNull)

        val update = NotionApiClient.buildUpdateGtdCompletionBody(completed = true)
        val props = update["properties"]!!.jsonObject
        assertEquals(true, props["已完成"]!!.jsonObject["checkbox"]!!.jsonPrimitive.booleanOrNull)
        // Must use Notion "status" property type, NOT "select"
        assertEquals("已完成", props["状态"]!!.jsonObject["status"]!!.jsonObject["name"]!!.jsonPrimitive.contentOrNull)
    }

    @Test
    fun dailyReviewPayloadOnlySyncsSummaryCheckboxesNeverFineGrainedDetails() {
        val review = DailyReviewEntity(
            dateKey = "2026-12-01",
            title = "2026-12-01 周二｜每日检视",
            wakeEarly = true,
            mealsRegular = true,
            sleepOnTime = false,
            exercised = true,
            stepsCount = 8642,
            exerciseNote = "private detail",
            moodEnergy = "🙂 平稳专注",
            highlightGratitude = "完成了 Hajimi 0.0.1",
            reviewStatus = RumiNotionConstants.DAILY_STATUS_DONE_EVENING,
        )
        val body = NotionApiClient.buildDailyReviewCreateBody(RumiNotionConstants.DEFAULT_DAILY_REVIEW_DB_ID, review)
        val props = body["properties"]!!.jsonObject

        assertEquals(true, props["早起"]!!.jsonObject["checkbox"]!!.jsonPrimitive.booleanOrNull)
        assertEquals(true, props["三餐规律"]!!.jsonObject["checkbox"]!!.jsonPrimitive.booleanOrNull)
        assertEquals(false, props["按时入睡"]!!.jsonObject["checkbox"]!!.jsonPrimitive.booleanOrNull)
        assertEquals(true, props["运动"]!!.jsonObject["checkbox"]!!.jsonPrimitive.booleanOrNull)
        assertEquals("已完成晚间回顾", props["状态"]!!.jsonObject["status"]!!.jsonObject["name"]!!.jsonPrimitive.contentOrNull)
        assertEquals("🙂 平稳专注", props["心情与能量"]!!.jsonObject["select"]!!.jsonObject["name"]!!.jsonPrimitive.contentOrNull)
        // Privacy check: fine-grained steps/exerciseNote must NOT leak into Notion JSON
        assertFalse(body.toString().contains("8642"))
        assertFalse(body.toString().contains("private detail"))
    }

    @Test
    fun buildsIdeaCardTruncatingTitleTo30CharsAndPuttingFullTextInChildren() {
        val longIdea = "这是一段超过三十个字的灵感想象记录用来测试前三十字截取标题并且全文完整写入页面正文段落区块"
        val body = NotionApiClient.buildCreateIdeaBody(
            ideasDbId = RumiNotionConstants.DEFAULT_IDEAS_DB_ID,
            content = longIdea,
            domainTag = "工具效率",
        )
        val props = body["properties"]!!.jsonObject
        val title = props["卡片标题"]!!.jsonObject["title"]!!.jsonArray[0].jsonObject["text"]!!.jsonObject["content"]!!.jsonPrimitive.contentOrNull!!
        assertEquals(30, title.length)
        assertEquals("💡 灵感想法", props["类型"]!!.jsonObject["select"]!!.jsonObject["name"]!!.jsonPrimitive.contentOrNull)
        assertEquals("待整理", props["卡片状态"]!!.jsonObject["status"]!!.jsonObject["name"]!!.jsonPrimitive.contentOrNull)

        val children = body["children"]!!.jsonArray
        assertEquals(1, children.size)
        val paraText = children[0].jsonObject["paragraph"]!!.jsonObject["rich_text"]!!.jsonArray[0]
            .jsonObject["text"]!!.jsonObject["content"]!!.jsonPrimitive.contentOrNull
        assertEquals(longIdea, paraText)
    }

    @Test
    fun parsesGtdQueryAndSortsByPriorityRank() {
        val sample = """
            {
              "results": [
                {
                  "id": "p-low",
                  "last_edited_time": "2026-12-01T01:00:00.000Z",
                  "properties": {
                    "任务名称": { "title": [{ "plain_text": "低优事项" }] },
                    "已完成": { "checkbox": false },
                    "状态": { "status": { "name": "下一步行动" } },
                    "优先级": { "select": { "name": "🌿 低优先" } },
                    "执行日期": { "date": { "start": "2026-12-01" } }
                  }
                },
                {
                  "id": "p-mit",
                  "last_edited_time": "2026-12-01T02:00:00.000Z",
                  "properties": {
                    "任务名称": { "title": [{ "plain_text": "今日核心 MIT" }] },
                    "已完成": { "checkbox": false },
                    "状态": { "status": { "name": "进行中" } },
                    "优先级": { "select": { "name": "🔥 今日必做 MIT" } },
                    "执行日期": { "date": { "start": "2026-12-01" } }
                  }
                }
              ]
            }
        """.trimIndent()
        val parsed = NotionApiClient.parseGtdQueryResponse(sample)
        assertEquals(2, parsed.size)
        assertEquals("p-mit", parsed[0].pageId)
        assertEquals("今日核心 MIT", parsed[0].title)
        assertEquals("p-low", parsed[1].pageId)
    }

    @Test
    fun resolvesAllSevenWelcomeScenesAndCircularMinutes() {
        assertEquals(WelcomeScene.MORNING_SUN, RumiNotionConstants.resolveWelcomeScene(7, 0))
        assertEquals(WelcomeScene.BRIGHT_SUN, RumiNotionConstants.resolveWelcomeScene(13, 0))
        assertEquals(WelcomeScene.RAIN, RumiNotionConstants.resolveWelcomeScene(13, 61))
        assertEquals(WelcomeScene.SNOW, RumiNotionConstants.resolveWelcomeScene(9, 73))
        assertEquals(WelcomeScene.SUNSET_GLOW, RumiNotionConstants.resolveWelcomeScene(17, 2))
        assertEquals(WelcomeScene.SUNSET, RumiNotionConstants.resolveWelcomeScene(17, 0))
        assertEquals(WelcomeScene.STARRY_NIGHT, RumiNotionConstants.resolveWelcomeScene(22, 0))

        // Midnight wrap-around: 23:50 vs 00:10 -> 20 minutes apart
        assertEquals(20, RumiRepository.computeCircularMinuteDiff(23 * 60 + 50, 10))
        assertNotNull(RumiRepository.parseIsoMillis("2026-12-01T02:00:00.000Z"))
    }

    @Test
    fun generatesNeutralFactualObservationsAndLowEnergyActivation() {
        val today = LocalDate.of(2026, 12, 1)
        val yesterday = today.minusDays(1)
        val zone = java.time.ZoneId.of("Asia/Shanghai")
        // Yesterday slept at 23:40, today slept at 23:15 -> 25 minutes earlier
        val yestSleepMs = yesterday.atTime(23, 40).atZone(zone).toInstant().toEpochMilli()
        val todaySleepMs = today.atTime(23, 15).atZone(zone).toInstant().toEpochMilli()

        val logs = listOf(
            RoutineLogEntity(dateKey = today.toString(), slot = RoutineSlot.BREAKFAST.name, scheduledMinuteOfDay = 495, status = RoutineActionStatus.COMPLETED.name),
            RoutineLogEntity(dateKey = today.toString(), slot = RoutineSlot.LUNCH.name, scheduledMinuteOfDay = 735, status = RoutineActionStatus.COMPLETED.name),
            RoutineLogEntity(dateKey = today.toString(), slot = RoutineSlot.DINNER.name, scheduledMinuteOfDay = 1110, status = RoutineActionStatus.COMPLETED.name),
            RoutineLogEntity(dateKey = yesterday.toString(), slot = RoutineSlot.SLEEP.name, scheduledMinuteOfDay = 1380, status = RoutineActionStatus.COMPLETED.name, respondedAtMillis = yestSleepMs),
            RoutineLogEntity(dateKey = today.toString(), slot = RoutineSlot.SLEEP.name, scheduledMinuteOfDay = 1380, status = RoutineActionStatus.COMPLETED.name, respondedAtMillis = todaySleepMs),
        )
        val tasks = listOf(
            GtdTaskEntity(localId = "1", title = "A", completed = true),
            GtdTaskEntity(localId = "2", title = "B", completed = false),
        )
        val obs = RumiFactObserver.buildObservations(today, logs, emptyList(), tasks, zone)
        assertTrue(obs.any { it.contains("规律三餐 1/7 天") })
        assertTrue(obs.any { it.contains("今天比昨天早睡 25 分钟") })
        assertTrue(obs.any { it.contains("1/2") })

        assertTrue(EnergyThermometerLevel.isLowEnergyState(2, null))
        assertTrue(EnergyThermometerLevel.isLowEnergyState(null, "🌧️ 需要充电"))
        assertFalse(EnergyThermometerLevel.isLowEnergyState(4, "🙂 平稳专注"))
    }

    @Test
    fun parsesKindleClippingsAndGeocodingAndN3dsPlayLogs() {
        val rawClippings = """
            蛤蟆先生去看心理医生 (Robert de Board)
            - 您在位置 #420-423的标注 | 添加于 2026年11月30日
            
            成人自我状态是指用理性、客观而非情绪化的方式处理当下现实。
            ==========
            蛤蟆先生去看心理医生 (Robert de Board)
            - 您在位置 #420-423的标注 | 添加于 2026年11月30日
            
            成人自我状态是指用理性、客观而非情绪化的方式处理当下现实。
            ==========
        """.trimIndent()
        val clips = KindleHelper.parseMyClippings(rawClippings)
        assertEquals(1, clips.size)
        assertTrue(clips[0].quoteText.contains("成人自我状态"))

        val jsonLog = """
            {"games":[
              {"title":"Monster Hunter 4G","minutes":320,"last_played":"2026-11-30"},
              {"title":"Fire Emblem Awakening","minutes":145,"last_played":"2026-11-29"},
              {"title":"Animal Crossing: New Leaf","minutes":90,"last_played":"2026-11-28"},
              {"title":"Mario Kart 7","minutes":45,"last_played":"2026-11-20"}
            ]}
        """.trimIndent()
        val parsedJson = N3dsPlayLogParser.parse(jsonLog).getOrThrow()
        assertEquals(3, parsedJson.recentTopGames.size)
        assertEquals("Monster Hunter 4G", parsedJson.recentTopGames[0].title)
        assertEquals(600, parsedJson.totalMinutes)
        assertEquals("10h", N3dsPlayLogParser.formatDuration(600))

        val csvLog = """
            title,minutes,last_played
            Pokemon Ultra Moon,2:30,2026-11-30
            Zelda A Link Between Worlds,95,2026-11-27
        """.trimIndent()
        val parsedCsv = N3dsPlayLogParser.parse(csvLog).getOrThrow()
        assertEquals(2, parsedCsv.recentTopGames.size)
        assertEquals(150, parsedCsv.recentTopGames[0].minutesPlayed)
        assertEquals(245, parsedCsv.totalMinutes)

        val geoJson = """{"results":[{"name":"苏州","latitude":31.299,"longitude":120.585,"admin1":"江苏省","country":"中国"}]}"""
        val cities = WeatherService.parseGeocodingResponse(geoJson)
        assertEquals(1, cities.size)
        assertEquals("苏州", cities[0].name)
    }
}
