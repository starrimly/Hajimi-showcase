package com.starrim.andriodhajimi.core.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 无人值守 Hook 事件：解析、截断、四态驱动五态脉搏与确认复位。
 */
class HookEventStoreTest {

    private fun record(
        id: String,
        state: HookEventState,
        ts: Long = 1_000L,
        acknowledged: Boolean = false,
    ) = HookEventRecord(
        eventId = id,
        source = "dsh",
        state = state,
        title = "任务 $id",
        summary = "摘要",
        tailLines = listOf("line"),
        pid = 4321,
        durationSec = 30,
        allowStop = true,
        tsMillis = ts,
        acknowledged = acknowledged,
    )

    private fun evaluate(store: HookEventStore): PulseEvaluation {
        val signals = store.signals()
        return PulseSemanticsEvaluator.evaluate(
            hasActiveWork = signals.hasActiveWork,
            hasReadyWork = signals.hasReadyWork,
            hasCriticalAlert = signals.hasCriticalAlert,
        )
    }

    @Test
    fun parserHandlesArrayPayloadAndAllFields() {
        val payload = """
            {
              "event_id": "evt-1",
              "source": "dsh-agent",
              "state": "waiting_input",
              "title": "等待确认发布",
              "summary": "需要人工确认",
              "tail_lines": ["start", "build ok", "need input"],
              "pid": 1234,
              "duration_sec": 42,
              "allow_stop": true,
              "ts_millis": 1700000000000,
              "acknowledged": false
            }
        """.trimIndent()

        val parsed = requireNotNull(HookEventParser.fromPayloadJson(payload))
        assertNotNull(parsed)
        assertEquals("evt-1", parsed.eventId)
        assertEquals("dsh-agent", parsed.source)
        assertEquals(HookEventState.WAITING_INPUT, parsed.state)
        assertEquals("等待确认发布", parsed.title)
        assertEquals(listOf("start", "build ok", "need input"), parsed.tailLines)
        assertEquals(1234, parsed.pid)
        assertEquals(42, parsed.durationSec)
        assertTrue(parsed.allowStop)
        assertEquals(1700000000000L, parsed.tsMillis)
        assertFalse(parsed.acknowledged)
    }

    @Test
    fun parserAcceptsNewlineStringAndCamelCaseFields() {
        val payload = """
            {"eventId":"evt-2","state":"RUNNING","title":"运行中","tailLines":"a\nb\nc","allowStop":true}
        """.trimIndent()

        val parsed = HookEventParser.fromPayloadJson(payload)!!
        assertEquals(listOf("a", "b", "c"), parsed.tailLines)
        assertTrue(parsed.allowStop)
        assertEquals(HookEventState.RUNNING, parsed.state)
    }

    @Test
    fun parserTruncatesTailToTwentyLinesAndTwoKilobytes() {
        val manyLines = (0 until 40).joinToString("\n") { "log-$it" }
        val parsedMany = HookEventParser.fromPayloadJson(
            """{"event_id":"evt-3","state":"running","tail_lines":${jsonString(manyLines)}}""",
        )!!
        assertEquals(HookEventParser.MAX_TAIL_LINES, parsedMany.tailLines.size)
        assertEquals("log-20", parsedMany.tailLines.first())
        assertEquals("log-39", parsedMany.tailLines.last())

        val huge = "x".repeat(5000)
        val parsedHuge = HookEventParser.fromPayloadJson(
            """{"event_id":"evt-4","state":"running","tail_lines":["${huge}"]}""",
        )!!
        assertTrue(parsedHuge.tailLines.joinToString("\n").length <= HookEventParser.MAX_TAIL_CHARS)
    }

    @Test
    fun parserRejectsMalformedOrUnknownPayload() {
        assertNull(HookEventParser.fromPayloadJson(""))
        assertNull(HookEventParser.fromPayloadJson("not-json"))
        assertNull(HookEventParser.fromPayloadJson("{}"))
        assertNull(HookEventParser.fromPayloadJson("""{"event_id":"evt-5","state":"unknown"}"""))
    }

    @Test
    fun runningDrivesActivePulse() {
        val store = HookEventStore()
        store.record(record("run", HookEventState.RUNNING))

        assertTrue(store.signals().hasActiveWork)
        assertEquals(PulseSemantics.ACTIVE, evaluate(store).semantics)
    }

    @Test
    fun completedAndWaitingInputDriveReadyPulse() {
        val completed = HookEventStore()
        completed.record(record("done", HookEventState.COMPLETED))
        assertTrue(completed.signals().hasReadyWork)
        assertEquals(PulseSemantics.READY, evaluate(completed).semantics)

        val waiting = HookEventStore()
        waiting.record(record("wait", HookEventState.WAITING_INPUT))
        assertTrue(waiting.signals().hasReadyWork)
        assertEquals(PulseSemantics.READY, evaluate(waiting).semantics)
    }

    @Test
    fun failedDrivesCriticalPulse() {
        val store = HookEventStore()
        store.record(record("bad", HookEventState.FAILED))

        assertTrue(store.signals().hasCriticalAlert)
        assertEquals(PulseSemantics.CRITICAL, evaluate(store).semantics)
    }

    @Test
    fun acknowledgeSingleEventResetsPulseToCalm() {
        val store = HookEventStore()
        store.record(record("bad", HookEventState.FAILED))
        assertEquals(PulseSemantics.CRITICAL, evaluate(store).semantics)

        store.acknowledge("bad")

        assertFalse(store.signals().hasCriticalAlert)
        assertEquals(PulseSemantics.CALM, evaluate(store).semantics)
        assertTrue(store.events.value.single().acknowledged)
    }

    @Test
    fun acknowledgeNullMarksEveryEventRead() {
        val store = HookEventStore()
        store.record(record("run", HookEventState.RUNNING, ts = 1_000L))
        store.record(record("done", HookEventState.COMPLETED, ts = 2_000L))

        store.acknowledge(null)

        assertTrue(store.events.value.all { it.acknowledged })
        assertEquals(PulseSemantics.CALM, evaluate(store).semantics)
    }

    @Test
    fun recordDeduplicatesByEventIdAndKeepsLatestFifty() {
        val store = HookEventStore()
        store.record(record("same", HookEventState.RUNNING, ts = 1_000L))
        store.record(record("same", HookEventState.COMPLETED, ts = 2_000L))

        assertEquals(1, store.events.value.size)
        assertEquals(HookEventState.COMPLETED, store.events.value.single().state)
        assertEquals(2_000L, store.events.value.single().tsMillis)

        for (i in 0 until 60) {
            store.record(record("evt-$i", HookEventState.RUNNING, ts = 10_000L + i))
        }
        assertEquals(HookEventStore.MAX_EVENTS, store.events.value.size)
        assertEquals("evt-59", store.events.value.first().eventId)
    }

    private fun jsonString(value: String): String =
        "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\""
}
