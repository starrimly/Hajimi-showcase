package com.starrim.andriodhajimi.core.state

import org.junit.Assert.assertEquals
import org.junit.Test

class HookUsageSummaryTest {
    @Test fun cumulativeUsageUsesLatestSnapshotAndTimeRange() {
        val old = HookEventParser.fromPayloadJson("""{"event_id":"a","state":"running","task_id":"task","ts_millis":1,"input_tokens":1}""")!!
        val latest = HookEventParser.fromPayloadJson("""{"event_id":"b","state":"completed","task_id":"task","ts_millis":2,"input_tokens":10,"output_tokens":3,"cache_read_tokens":12,"cost_usd":0.05,"model":"m1","session_id":"s1"}""")!!
        assertEquals("m1", latest.model)
        assertEquals("s1", latest.sessionId)
        val records = listOf(old, latest, old.copy(eventId = "c", taskId = ""))
        val summary = HookUsageSummary.from(records, 2)
        assertEquals(1, summary.taskCount)
        assertEquals(25L, summary.totalTokens)
        assertEquals(0.05, summary.costUsd, 0.0001)
        assertEquals(26L, HookUsageSummary.from(records).totalTokens)
    }

    @Test fun invalidTelemetryCannotAffectTotalsOrOverwriteLiveEvents() {
        val event = HookEventParser.fromPayloadJson("""{"event_id":"a","state":"completed","ts_millis":2,"input_tokens":-9,"output_tokens":"inf","cost_usd":"NaN","cache_read_tokens":9223372036854775807}""")!!
        val summary = HookUsageSummary.from(listOf(event))
        assertEquals(0L, summary.totalTokens)
        assertEquals(0.0, summary.costUsd, 0.0)
        val store = HookEventStore(listOf(event))
        store.record(event.copy(tsMillis=1L, state=HookEventState.RUNNING))
        assertEquals(HookEventState.COMPLETED, store.events.value.single().state)
    }
}
