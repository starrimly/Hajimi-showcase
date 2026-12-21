package com.starrim.andriodhajimi.feature.rumi

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

class RumiExtrasTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val today = LocalDate.of(2028, 2, 29)
    private val password = UUID.randomUUID().toString().toCharArray()

    private fun note(
        text: String, date: LocalDate = today, deleted: Boolean = false,
    ): MajulaEntryEntity {
        val created = date.atStartOfDay(zone).toInstant().toEpochMilli()
        return MajulaEntryEntity(
            uuid = UUID.randomUUID().toString(), title = "日记", content = text,
            createdAtMillis = created, updatedAtMillis = created, deletedAtMillis = if (deleted) created + 1 else 0L,
        )
    }

    @Test fun leapDayHistoryMatchesOnlyRealEarlierLeapDays() {
        val earlier = note("今天下雪", today.minusYears(4))
        val entries = listOf(
            earlier, note("昨天", today.minusYears(1)), note("今天"),
            note("删除", today.minusYears(8), deleted = true), note("未来", today.plusYears(4)),
        )
        assertEquals(listOf(earlier), previousAnniversaries(entries, today, zone))
    }

    @Test fun recapIsExtractiveAndIgnoresDeletedAndOutOfRange() {
        val rows = listOf(
            note("散步经过湖边。傍晚去买了花"), note("散步经过湖边", today.minusDays(6)),
            note("已删除的行程", deleted = true), note("几周前", today.minusDays(7)), note("未来", today.plusDays(1)),
        )
        assertEquals(listOf("散步经过湖边", "傍晚去买了花"), RumiRecap.summarize(rows, today, zone))
    }

    @Test fun recapHasAtMostThreeUniqueExcerpts() {
        val recap = RumiRecap.summarize(listOf(note("一二三。四五六。七八九。照片。写代码。写代码")), today, zone)
        assertEquals(3, recap.toSet().size)
        assertFalse("照片" in recap)
    }

    private val sample = note("松鼠和枫树")
    private val photo = ByteArray(24000) { (it % 251).toByte() }
    private suspend fun archive(): ByteArray = ByteArrayOutputStream().apply {
        RumiBackup.write(this, password) { write ->
            write(RumiBackup.Kind.NOTE, Json.encodeToString(sample).toByteArray())
            write(RumiBackup.Kind.PHOTO, photo)
        }
    }.toByteArray()

    @Test fun noteAndPhotoRoundTrip() = runBlocking {
        val archive = archive()
        assertFalse(archive.decodeToString().contains(sample.content))
        var count = 0
        RumiBackup.read(archive.inputStream(), password) { kind, bytes ->
            when (count++) {
                0 -> {
                    assertEquals(RumiBackup.Kind.NOTE, kind)
                    assertEquals(sample, Json.decodeFromString<MajulaEntryEntity>(bytes.decodeToString()))
                }
                1 -> {
                    assertEquals(RumiBackup.Kind.PHOTO, kind)
                    assertArrayEquals(photo, bytes)
                }
                else -> error("unexpected record")
            }
        }
        assertEquals(2, count)
    }

    @Test fun rejectOversizedFramesBeforeAllocation() = runBlocking {
        val archive = archive()
        java.nio.ByteBuffer.wrap(archive).putInt(5 + 16, Int.MAX_VALUE)
        val invalidSize = runCatching {
            RumiBackup.read(archive.inputStream(), password) { _, _ -> error("unexpected data") }
        }
        assertTrue(invalidSize.exceptionOrNull() is IllegalArgumentException)
        val tooMuchText = runCatching {
            RumiBackup.write(ByteArrayOutputStream(), password) { write ->
                write(RumiBackup.Kind.LOG, ByteArray(512 * 1024 + 1))
            }
        }
        assertTrue(tooMuchText.exceptionOrNull() is IllegalArgumentException)
    }

    @Test fun restoreRejectsBadPasswordTamperingAndTruncation() = runBlocking {
        val source = archive()
        suspend fun rejected(input: ByteArray, key: CharArray = password) {
            val result = runCatching { RumiBackup.read(input.inputStream(), key) { _, _ -> } }
            assertTrue(result.isFailure)
        }
        rejected(source, UUID.randomUUID().toString().toCharArray())
        rejected(source.copyOf().also { it[70] = (it[70].toInt() xor 1).toByte() })
        rejected(source.copyOf(source.size - 1))
        rejected(source + 0.toByte())
    }

    @Test fun noImageBytesOrPhotoMetadataInSyncPayload() {
        val wire = MajulaSyncEngine.encodeEntries(listOf(MajulaSyncEngine.fromEntity(sample)))
        assertFalse(wire.contains("jpeg"))
        assertFalse(wire.contains("photo"))
        assertFalse(wire.contains("syncedToNotion"))
    }
}
