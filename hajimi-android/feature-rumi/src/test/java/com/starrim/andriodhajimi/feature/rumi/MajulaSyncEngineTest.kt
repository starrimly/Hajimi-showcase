package com.starrim.andriodhajimi.feature.rumi

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MajulaSyncEngineTest {

    private fun entry(
        uuid: String,
        updatedAt: Long,
        title: String = "标题",
        content: String = "正文",
        tag: String = "想法",
        mood: Int = 0,
        energy: Int = 0,
        wellness: String = "",
        created: Long = updatedAt,
        deleted: Long = 0L,
    ) = MajulaSyncEntryDto(
        uuid = uuid,
        title = title,
        content = content,
        tag = tag,
        moodScore = mood,
        energyScore = energy,
        wellnessNote = wellness,
        createdAtMs = created,
        updatedAtMs = updatedAt,
        deletedAtMs = deleted,
    )

    @Test
    fun newRemoteEntriesAreMergedAndQueuedForLocalWrite() {
        val remote = listOf(entry("a", 100, title = "晨间散步", content = "风很轻"))
        val outcome = MajulaSyncEngine.merge(local = emptyList(), remote = remote)

        assertEquals(1, outcome.merged.size)
        assertEquals(listOf("a"), outcome.toUpsertLocal.map { it.uuid })
        assertEquals("晨间散步", outcome.merged.single().title)
    }

    @Test
    fun higherUpdatedTimestampWinsEvenWhenOldPacketArrivesLate() {
        val local = listOf(entry("a", 300, content = "新版本"))
        val staleRemote = listOf(entry("a", 100, content = "旧版本"))
        val outcome = MajulaSyncEngine.merge(local, staleRemote)

        assertEquals("新版本", outcome.merged.single().content)
        assertTrue("本地已是最新时无需回写", outcome.toUpsertLocal.isEmpty())
    }

    @Test
    fun remoteEditWithNewerTimestampOverwritesLocal() {
        val local = listOf(entry("a", 100, content = "手机端旧稿"))
        val remote = listOf(entry("a", 200, content = "电脑端新稿"))
        val outcome = MajulaSyncEngine.merge(local, remote)

        assertEquals("电脑端新稿", outcome.merged.single().content)
        assertEquals(listOf("a"), outcome.toUpsertLocal.map { it.uuid })
    }

    @Test
    fun softDeleteTombstonePropagatesThroughMerge() {
        val active = entry("a", 100, content = "离线时仍可见")
        val tombstone = entry("a", 200, content = "离线时仍可见", deleted = 200)
        val outcome = MajulaSyncEngine.merge(listOf(active), listOf(tombstone))

        assertTrue(outcome.merged.single().deletedAtMs > 0L)
        assertEquals(listOf("a"), outcome.toUpsertLocal.map { it.uuid })
    }

    @Test
    fun tombstoneWinsTieAgainstActiveAndLargerDeletedTimestampWins() {
        val active = entry("a", 200, content = "仍在本地")
        val tombstone = entry("a", 200, deleted = 150)
        assertEquals(tombstone.deletedAtMs, MajulaSyncEngine.merge(listOf(active), listOf(tombstone)).merged.single().deletedAtMs)

        val olderDelete = entry("a", 200, deleted = 100)
        val newerDelete = entry("a", 200, deleted = 210)
        assertEquals(
            newerDelete.deletedAtMs,
            MajulaSyncEngine.merge(listOf(olderDelete), listOf(newerDelete)).merged.single().deletedAtMs,
        )
    }

    @Test
    fun equalTimestampConvergesDeterministicallyByLengthThenLexicographic() {
        val short = entry("a", 200, title = "短", content = "abc")
        val long = entry("a", 200, title = "较长", content = "abcdef")
        assertEquals(
            long,
            MajulaSyncEngine.merge(listOf(short), listOf(long)).merged.single(),
        )
        assertEquals(
            long,
            MajulaSyncEngine.merge(listOf(long), listOf(short)).merged.single(),
        )

        val alpha = entry("b", 200, title = "Alpha", content = "same")
        val beta = entry("b", 200, title = "Bravo", content = "same")
        val forward = MajulaSyncEngine.merge(listOf(alpha), listOf(beta)).merged.single()
        val backward = MajulaSyncEngine.merge(listOf(beta), listOf(alpha)).merged.single()
        assertEquals(forward, backward)
        assertEquals("Bravo", forward.title)
    }

    @Test
    fun offlineReconnectMergesBothDirectionsWithoutLosingEitherSide() {
        val localOnly = entry("phone", 100, content = "手机离线写下")
        val remoteOnly = entry("pc", 110, content = "电脑离线写下")
        val localEdited = entry("shared", 120, content = "手机改过")
        val remoteStale = entry("shared", 90, content = "电脑旧稿")

        val outcome = MajulaSyncEngine.merge(
            local = listOf(localOnly, localEdited),
            remote = listOf(remoteOnly, remoteStale),
        )

        assertEquals(3, outcome.merged.size)
        assertEquals("手机改过", outcome.merged.first { it.uuid == "shared" }.content)
        assertEquals(setOf("pc"), outcome.toUpsertLocal.map { it.uuid }.toSet())
    }

    @Test
    fun scoresAreClampedAndBlankTagFallsBackToIdea() {
        val normalized = MajulaSyncEngine.normalize(
            entry("a", 100, tag = "   ", mood = 99, energy = -5),
        )
        assertEquals("想法", normalized.tag)
        assertEquals(5, normalized.moodScore)
        assertEquals(0, normalized.energyScore)
    }

    @Test
    fun jsonUsesExactSnakeCaseContractOfPcSyncEndpoint() {
        val dto = entry(
            uuid = "0f2c",
            updatedAt = 1796136900000L,
            title = "晨间散步",
            content = "风很轻",
            tag = "状态",
            mood = 4,
            energy = 3,
            wellness = "睡眠 7 小时",
            created = 1796135000000L,
        )
        val encoded = MajulaSyncEngine.encodeEntries(listOf(dto))
        val obj = Json.parseToJsonElement(encoded).let { it.toString() }
        assertTrue(obj.contains("\"mood_score\":4"))
        assertTrue(obj.contains("\"energy_score\":3"))
        assertTrue(obj.contains("\"wellness_note\":\"睡眠 7 小时\""))
        assertTrue(obj.contains("\"created_at_ms\":1796135000000"))
        assertTrue(obj.contains("\"updated_at_ms\":1796136900000"))
        assertTrue(obj.contains("\"deleted_at_ms\":0"))
        assertFalse(obj.contains("moodScore"))

        // 与 PC 端协议文档中的响应样例 100% 互操作（响应条目允许仅含增量字段）
        val pcResponse = """
            {"ok":true,"server_ts":1796136901000,"merged_count":1,
             "entries":[{"uuid":"0f2c","updated_at_ms":1796136900000}]}
        """.trimIndent()
        val parsed = MajulaSyncEngine.decodeResponse(pcResponse)
        assertTrue(parsed.ok)
        assertEquals(1796136901000L, parsed.serverTs)
        assertEquals(1, parsed.mergedCount)
        assertEquals("0f2c", parsed.entries.single().uuid)
    }

    @Test
    fun requestJsonMatchesPcPayloadShape() {
        val request = MajulaSyncRequest(
            sinceMs = 1796136000000L,
            entries = listOf(entry("a", 1796136900000L)),
        )
        val encoded = MajulaSyncEngine.encodeRequest(request)
        val obj = Json.parseToJsonElement(encoded).jsonObject
        assertEquals(1796136000000L, obj.getValue("since_ms").jsonPrimitive.content.toLong())
        assertTrue(obj.getValue("entries").toString().contains("\"uuid\":\"a\""))
        val decoded = MajulaSyncEngine.decodeRequest(encoded)
        assertEquals(1, decoded.entries.size)
        assertNull(decoded.entries.single().wellnessNote.ifBlank { null })
    }
}
