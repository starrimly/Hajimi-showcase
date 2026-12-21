package com.starrim.andriodhajimi.core.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RelayPagingTest {
    private fun row(index: Int, topic: String = "inbox") =
        """{"event":"message","topic":"$topic","message":"HJM1.$index","id":"msg${index.toString().padStart(9,'0')}"}"""

    @Test fun pagingContinuesAfterTheLastCompleteOuterRecord() {
        val received = mutableListOf<String>()
        val page1 = RelayCodec.readPage((1..530).joinToString("\n") { row(it) }.byteInputStream(), "inbox", "1h") {
            received.add(it)
        }
        assertTrue(page1.more)
        assertEquals("msg000000128", page1.cursor)
        assertEquals(128, received.size)
        val page2 = RelayCodec.readPage(row(129).byteInputStream(), "inbox", page1.cursor!!) { received.add(it) }
        assertFalse(page2.more)
        assertEquals("msg000000129", page2.cursor)
        assertEquals("HJM1.129", received.last())
    }

    @Test fun oversizedAndUnrelatedRowsCannotHideAFollowingMessage() {
        val body = listOf("x".repeat(600_000), row(1, "elsewhere"), "bad json", row(2), "").joinToString("\n")
        val received = mutableListOf<String>()
        val page = RelayCodec.readPage(body.byteInputStream(), "inbox", "1h") { received.add(it) }
        assertEquals(listOf("HJM1.2"), received)
        assertEquals("msg000000002", page.cursor)
    }

    @Test fun invalidOrStaleCursorsFallBackToOneHour() {
        val now = 10_000_000L
        assertEquals("1h", RelayCodec.since("bad&poll=0", now, now))
        assertEquals("1h", RelayCodec.since("msg000000001", now - RelayCodec.MAX_AGE_MS - 1, now))
        assertEquals("1h", RelayCodec.since("msg000000001", now + 1, now))
        assertEquals("msg000000001", RelayCodec.since("msg000000001", now - 1, now))
    }

    private val task = RelayCodec.Event("x", 50L, "hook:a:failed", "title", "", AlertSeverity.ERROR, AlertSource.PC)
    private val alert = HajimiAlertRecord("a", 50L, AlertSeverity.ERROR, AlertSource.PC, "title", "", task.key)

    @Test fun matchingLocalHistoryOnlySuppressesAnEqualOrOlderTask() {
        val prior = listOf(alert.copy(active = false, acknowledged = true))
        assertFalse(RelayCodec.shouldNotify(task, prior, emptyList()))
        assertTrue(RelayCodec.shouldNotify(task.copy(time = 51L), prior, emptyList()))
        val local = HookEventParser.fromPayloadJson("""{"event_id":"a","state":"failed","ts_millis":50}""")!!
        assertTrue(RelayCodec.shouldNotify(task, emptyList(), listOf(local)))
        assertFalse(RelayCodec.shouldNotify(task, emptyList(), listOf(local.copy(acknowledged = true))))
        assertFalse(RelayCodec.shouldNotify(task, emptyList(), listOf(local.copy(tsMillis = 51L))))
    }

    @Test fun remoteKeysCannotOverwriteLocalAlertsOrTests() {
        val key = RelayCodec.alertKey("pc:offline", "x")
        assertEquals("remote:alert:pc:offline", key)
        assertEquals("remote:alert:test", RelayCodec.alertKey("test", "x"))
        assertEquals("remote:x", RelayCodec.alertKey("", "x"))
        val direct = listOf(alert.copy(dedupKey = "pc:offline"))
        assertFalse(RelayCodec.shouldNotify(task.copy(key = key), direct, emptyList()))
        assertTrue(RelayCodec.shouldNotify(task.copy(key = key, time = 60L), direct, emptyList()))
    }
}
