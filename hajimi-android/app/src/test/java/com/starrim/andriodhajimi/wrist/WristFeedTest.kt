package com.starrim.andriodhajimi.wrist

import com.starrim.andriodhajimi.core.state.HookEventParser
import com.starrim.andriodhajimi.core.state.HookEventState
import com.starrim.andriodhajimi.core.state.HookEventStore
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class WristFeedTest {
    private val record = HookEventParser.fromPayloadJson("""{
        "source":"Codex","event_id":"x3mini-0011223344556677","task_id":"x3mini-0011223344556677",
        "session_id":"abcd","title":"private title","state":"waiting_input","ts":1000000,
        "summary":"X3M1|Codex|0011223344556677|abcd|approval|shell|1000","tail_lines":["private logs"]
    }""")!!
    @Test fun onlyAllowlistedActiveEventsReachTheWatch() {
        val wire = WristFeed.encode(listOf(record, record), true, 1000)
        assertTrue(wire.contains("\"test_v\":1"))
        assertFalse(wire.contains("private"))
        assertFalse(wire.contains("X3M1"))
        val event = Json.parseToJsonElement(wire).jsonObject.getValue("events").jsonArray.single().jsonObject
        assertEquals("approval", event.getValue("kind").jsonPrimitive.content)
        assertEquals("0011223344556677", event.getValue("id").jsonPrimitive.content)
        val ignored = listOf(record.copy(acknowledged = true), record.copy(summary = "private text"),
            record.copy(source = "DSH"), record.copy(state = HookEventState.RUNNING),record.copy(taskId = "unrelated"))
        for (item in ignored) assertTrue(WristFeed.encode(listOf(item), true, 1000).contains("\"events\":[]"))
        assertTrue(WristFeed.encode(listOf(record), false, 1900).contains("\"events\":[]"))
        assertTrue(WristFeed.encode(listOf(record), false, 1010).contains("\"pc\":false"))
    }

    @Test fun lateHistoryCannotResurrectAnAlreadyClosedRequest() {
        val store = HookEventStore()
        store.acknowledge(record.eventId)
        store.record(record)
        store.record(record.copy(tsMillis = record.tsMillis + 1))
        assertTrue(store.events.value.single().acknowledged)
        assertTrue(WristFeed.encode(store.events.value, true, 1010).contains("\"events\":[]"))
        store.acknowledge("ordinary")
        store.record(record.copy(eventId = "ordinary", summary = "ordinary", taskId = "task"))
        assertFalse(store.events.value.first { it.eventId == "ordinary" }.acknowledged)
    }

    @Test fun summaryIsForHumansAndDoesNotChangeTheWireData() {
        assertEquals("运行命令 · 请在 Codex 核对", record.displaySummary)
        assertTrue(record.summary.startsWith("X3M1|"))
        assertEquals("original", record.copy(summary = "original").displaySummary)
        assertNull(record.copy(sessionId = "ffff").wristCard)
        assertNull(record.copy(state = HookEventState.RUNNING).wristCard)
    }
}
