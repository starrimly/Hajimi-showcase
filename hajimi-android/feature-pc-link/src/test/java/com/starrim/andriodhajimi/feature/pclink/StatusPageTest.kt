package com.starrim.andriodhajimi.feature.pclink

import org.junit.Assert.*
import org.junit.Test

class StatusPageTest {
    private val info = """{"publicGroupList":[{"monitorList":[{"id":2,"name":"B"},{"id":1,"name":"A"},{"id":2}]}]}"""
    private fun parse(beat: String, now: Long = 100) =
        StatusPage.parse(info, """{"heartbeatList":{"2":[{"status":0},$beat]}}""", now)

    @Test fun historyUsesRecentUniqueDefiniteStatesInTimeOrder() {
        val items = parse("""{"time":"1970-01-01 00:01:30","status":1},
            {"time":"1970-01-01 00:01:20","status":1},
            {"time":"1970-01-01 00:01:20","status":0},
            {"time":"1970-01-01 00:01:21","status":3},
            {"time":"1970-01-01 00:01:44","status":1}""")
        assertEquals(listOf(80L to false, 90L to true), items.first { it.name == "B" }.samples)
    }

    @Test fun validatesOriginAndPath() {
        val root = "https://localhost"
        assertEquals("$root/api/status-page/heartbeat/demo", StatusPage.endpoints("$root/status/demo/").second)
        for (url in listOf("http://localhost/status/a", "$root/status/..", "$root/status/a?x", "$root/status/a#x",
            "https://u@localhost/status/a", "$root/status/a/b", "$root/status/%2f")) {
            assertThrows(IllegalArgumentException::class.java) { StatusPage.endpoints(url) }
        }
    }

    @Test fun latestBeatWinsAndMissingStaysUnknown() {
        val items = parse("""{"status":1,"time":"1970-01-01 00:01:00.123","ping":23}""")
        assertEquals(2, items.size)
        assertEquals(ServiceState.Unknown, items.first().state)
        assertEquals("B", items.last().name)
        assertEquals(23, items.last().ping)
        assertEquals(ServiceState.Up, items.last().state)
    }

    @Test fun choosesMostRecentEvenIfHistoryIsOutOfOrder() {
        val beats = """{"heartbeatList":{"2":[{"time":"1970-01-01T01:01:00+01:00","status":1},
            {"time":"1970-01-01T00:00:50Z","status":0}]}}"""
        assertEquals(ServiceState.Up, StatusPage.parse(info, beats, 100).last().state)
    }

    @Test fun handlesMaintenanceFailureAndStaleData() {
        fun state(code: Int, now: Long = 100) =
            parse("""{"status":$code,"time":"1970-01-01 00:01:30"}""", now).first { it.name == "B" }.state
        assertEquals(ServiceState.Down, state(0))
        assertEquals(ServiceState.Pending, state(2))
        assertEquals(ServiceState.Maintenance, state(3))
        assertEquals(ServiceState.Unknown, state(9))
        assertEquals(ServiceState.Unknown, state(1, 0))
        assertEquals(ServiceState.Stale, state(1, 391))
        assertEquals(ServiceState.Unknown, parse("""{"status":1}""").first().state)
        assertThrows(Exception::class.java) { StatusPage.parse("{}", "{}", 0) }
    }
}
