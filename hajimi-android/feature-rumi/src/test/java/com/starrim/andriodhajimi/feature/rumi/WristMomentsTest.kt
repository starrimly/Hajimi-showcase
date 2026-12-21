package com.starrim.andriodhajimi.feature.rumi

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class WristMomentsTest {
    private val row = WristReceipt("8472c975-ba46-4af5-8153-8130d8378484", "Idea", 100L, 0L, "paired-only")
    private val undo = row.copy(deleted = 200L)
    private val saved = row.copy(result = "pc")
    private fun ack(result: String, deleted: Long = 0L) =
        """{"ok":true,"wrist_v":1,"id":"${row.id}","kind":"Idea","millis":100,"deleted":$deleted,"result":"$result"}"""

    @Test fun watchLabelsMatchTheDesktopSchema() {
        assertEquals("有灵感", row.note().title)
        assertEquals("卡住了", row.copy(kind = "Blocked").note().content)
        assertEquals("完成了", row.copy(kind = "Done").note().content)
        assertEquals("如蜜一刻", row.note().tag)
        assertEquals(100L, undo.note().createdAtMillis)
        assertEquals(200L, undo.note().updatedAtMillis)
        assertEquals(200L, undo.note().deletedAtMillis)
        assertEquals(0, row.note().moodScore)
        assertEquals(0, row.note().energyScore)
        for (bad in listOf(row.copy(id = "1-2-3-4-5"), row.copy(kind = "Edit"),
            row.copy(millis = 0L), row.copy(deleted = 99L), row.copy(deleted = 100L),
            row.copy(id = "00000000-0000-0000-0000-000000000000"))) {
            assertThrows(IllegalArgumentException::class.java) { bad.note() }
        }
    }

    @Test fun replayAfterReceiptOrUndoDoesNotResurrectAnEntry() {
        assertEquals(row, row.accept(null, null, false))
        assertEquals(row, row.accept(row, row.note(), false))
        assertEquals(saved, row.accept(saved, saved.note(), false))
        assertEquals(undo, undo.copy(peer = "replacement").accept(saved, saved.note(), false))
        assertEquals(undo, undo.accept(null, null, false))
        assertEquals(undo, undo.accept(undo, undo.note(), false))
        assertNull(row.accept(undo, undo.note(), false))
        assertNull(undo.copy(deleted = 300L).accept(undo, undo.note(), false))
    }

    @Test fun ownershipComesFromReceiptAndUntouchedNoteNotFromTagAlone() {
        val initial = row.note()
        assertNull(undo.accept(null, initial, false))
        assertNull(undo.accept(saved, initial, true))
        assertNull(undo.accept(saved, null, false))
        assertNull(undo.copy(kind = "Done").accept(saved, initial, false))
        assertNull(undo.copy(millis = 99).accept(saved, initial, false))
        assertNull(undo.accept(row.copy(result = "conflict"), initial, false))
        for (edited in listOf(initial.copy(content = "changed"), initial.copy(updatedAtMillis = 101),
            initial.copy(moodScore = 2), initial.copy(deletedAtMillis = 101))) {
            assertNull(undo.accept(saved, edited, false))
            assertNull(row.accept(saved, edited, false))
        }
    }

    @Test fun onlyTheExpectedRevisionCanCompleteTheQueueItem() {
        assertEquals(saved, row.acknowledge(ack("pc")))
        assertEquals("conflict", undo.acknowledge(ack("conflict", 200)).result)
        assertThrows(IllegalStateException::class.java) { undo.acknowledge(ack("pc")) }
        for (bad in listOf("""{"ok":true,"server_ts":1,"entries":[]}""", ack("phone"),
            ack("pc").replace(row.id, "other"), ack("pc").replace("Idea", "Done"),
            ack("pc").replace("true", "false"), ack("pc").replace("100", "999"))) {
            assertThrows(IllegalStateException::class.java) { row.acknowledge(bad) }
        }
    }

    @Test fun ordinarySyncCannotBypassPendingUndoOrSendPrivatePayloads() {
        val body = Json.parseToJsonElement(row.request()).jsonObject
        assertTrue(body.getValue("entries").jsonArray.isEmpty())
        assertEquals(setOf("id", "kind", "millis", "deleted"), body.getValue("wrist").jsonObject.keys)
        assertFalse(row.request().contains(row.peer))
        assertTrue(undo.protectFromPush(undo.note()))
        assertTrue(undo.copy(result = "conflict").protectFromPush(row.note()))
        assertTrue(saved.protectFromPush(saved.note()))
        assertFalse(saved.protectFromPush(saved.note().copy(content = "用户补写", updatedAtMillis = 301L)))
    }
}
