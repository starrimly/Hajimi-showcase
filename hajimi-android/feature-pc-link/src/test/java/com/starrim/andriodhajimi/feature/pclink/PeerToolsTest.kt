package com.starrim.andriodhajimi.feature.pclink

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class PeerToolsTest {
    @Test fun powerAlertsLatchBetweenThresholdCrossings() {
        val latch = BatteryLatch()
        assertFalse(latch.update(null, null, 20))
        assertFalse(latch.update(0, true, 20))
        assertFalse(latch.update(10, null, 20))
        assertTrue(latch.update(20, false, 20))
        assertFalse(latch.update(19, false, 20))
        assertFalse(latch.update(21, false, 20))
        assertFalse(latch.update(19, false, 20))
        assertFalse(latch.update(26, false, 20))
        assertTrue(latch.update(15, false, 20))
        assertFalse(latch.update(0, false, 0))
    }

    @Test fun statusCompatibleAndAlertAckBounded() {
        val legacy = Json.decodeFromString<PcStatusPayload>("{}")
        assertNull(legacy.batteryPercent)
        val live = Json.decodeFromString<PcStatusPayload>(
            """{"battery_percent":8,"battery_charging":false,"user_active":true}"""
        )
        assertEquals(8, live.batteryPercent)
        assertEquals(true, live.userActive)
        assertEquals(false, live.batteryCharging)
        fun ack(payload: String) = PeerAck.parse(Json.parseToJsonElement(payload).jsonObject, 1000L)
        assertEquals(PeerAck("test", 900L), ack("""{"dedup_key":"test","ts":900}"""))
        assertNull(ack("""{"dedup_key":"test","ts":5000000}"""))
        assertNull(ack("""{"ts":1}"""))
    }

    @Test fun historyExpiresAndStarredItemsSurviveOnlyExplicitly() {
        val first = ClipEntry("a", true, 0L)
        assertTrue(ClipPolicy.update(emptyList(), 0, 0, first).isEmpty())
        assertEquals(listOf(first), ClipPolicy.update(emptyList(), 0, 1, first))
        assertTrue(ClipPolicy.update(listOf(first), ClipPolicy.HOUR, 1).isEmpty())
        val favorite = first.copy(starred = true)
        assertEquals(listOf(favorite), ClipPolicy.update(listOf(favorite), ClipPolicy.HOUR, 0))
        val duplicate = ClipPolicy.update(listOf(favorite), 200L, 1, first.copy(time = 200L))
        assertEquals(1, duplicate.size)
        assertTrue(duplicate.first().starred)
        assertEquals(200L, duplicate.first().time)
        assertFalse(favorite.toString().contains("text="))
    }

    @Test fun historyLimitsAndInvalidData() {
        val samples = (0..59).map { ClipEntry(it.toString(), true, it.toLong(), it < 20) }
        val valid = ClipPolicy.update(samples, 60L, 1)
        assertEquals(ClipPolicy.MAX_RECENTS + ClipPolicy.MAX_FAVORITES, valid.size)
        assertEquals("59", valid.first { !it.starred }.text)
        assertTrue(ClipPolicy.update(listOf(ClipEntry(" ", true, 0L)), 1, 1).isEmpty())
    }
}
