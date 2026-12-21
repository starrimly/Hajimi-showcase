package com.starrim.andriodhajimi.wrist

import com.starrim.andriodhajimi.wrist.WristCheck.Status
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class WristCheckTest {
    @Test fun oldWatchNeverReceivesUnknownMessageTypes() {
        val session = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val sent = mutableListOf<String>()
            val probe = WristCheck(session) { sent.add(it) }
            probe.start()
            probe.negotiate(false)
            probe.start()
            assertEquals(Status.Legacy, probe.status.value)
            assertTrue(sent.isEmpty())
        } finally { session.cancel() }
    }

    @Test fun onlyTheMatchingReceiptCanFinishEachRequest() {
        val session = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val sent = mutableListOf<String>()
            val probe = WristCheck(session) { sent.add(it) }
            probe.negotiate(true, false)
            assertTrue(probe.feedRejected.value)
            probe.start()
            probe.start()
            val first = Json.parseToJsonElement(sent.single()).jsonObject
            assertEquals(setOf("type", "id"), first.keys)
            assertEquals("test", first.getValue("type").jsonPrimitive.content)
            val id = first.getValue("id").jsonPrimitive.content
            probe.receipt("wrong", "posted")
            probe.receipt(id, "unknown")
            probe.negotiate(true)
            assertFalse(probe.feedRejected.value)
            assertEquals(Status.Waiting, probe.status.value)
            probe.finish(id, Status.Timeout)
            assertEquals(Status.Timeout, probe.status.value)
            probe.start()
            val second = Json.parseToJsonElement(sent.last()).jsonObject.getValue("id").jsonPrimitive.content
            assertNotEquals(id, second)
            probe.receipt(id, "posted")
            assertEquals(Status.Waiting, probe.status.value)
            probe.receipt(second, "disabled")
            probe.receipt(second, "posted")
            assertEquals(Status.Disabled, probe.status.value)
        } finally { session.cancel() }
    }
}
