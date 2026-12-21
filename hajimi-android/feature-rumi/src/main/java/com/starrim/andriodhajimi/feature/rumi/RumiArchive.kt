package com.starrim.andriodhajimi.feature.rumi

import android.content.ContentResolver
import android.net.Uri
import androidx.room.withTransaction
import com.starrim.andriodhajimi.feature.rumi.RumiBackup.Kind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.coroutines.coroutineContext

internal class RumiArchive(private val db: RumiDatabase, private val resolver: ContentResolver) {
    private val notes = db.majulaEntryDao()
    private val json = Json { encodeDefaults = true }

    // Outbox jobs, cloud identifiers, credentials and tombstones never leave the device.
    suspend fun backup(uri: Uri, passphrase: CharArray) = withContext(Dispatchers.IO) {
        checkNotNull(resolver.openOutputStream(uri, "wt")).buffered().use { stream ->
            RumiBackup.write(stream, passphrase) { write ->
                db.withTransaction {
                    notes.getAllEntries().filter { it.deletedAtMillis == 0L }.forEach { row ->
                        coroutineContext.ensureActive()
                        write(Kind.NOTE, json.encodeToString(row.copy(syncedToNotion = false)).toByteArray())
                        notes.photo(row.uuid)?.let { write(Kind.PHOTO, it) }
                    }
                    db.routineLogDao().snapshot().forEach {
                        write(Kind.LOG, json.encodeToString(it.copy(id = 0)).toByteArray())
                    }
                    db.dailyReviewDao().snapshot().forEach {
                        write(Kind.REVIEW, json.encodeToString(it.copy(notionPageId = null)).toByteArray())
                    }
                    db.gtdTaskDao().getAllSnapshot().forEach {
                        write(Kind.TASK, json.encodeToString(it.copy(notionPageId = null, pendingSync = false)).toByteArray())
                    }
                    db.ideaDao().snapshot().forEach {
                        write(Kind.IDEA, json.encodeToString(it.copy(notionPageId = null, localOnly = true, syncedToNotion = false)).toByteArray())
                    }
                }
            }
        }
    }

    /** A merge only fills gaps. Never replace a newer edit, resurrect a tombstone or enqueue a remote write. */
    suspend fun restore(uri: Uri, passphrase: CharArray): Int = withContext(Dispatchers.IO) {
        checkNotNull(resolver.openInputStream(uri)).buffered().use { stream ->
            db.withTransaction {
                var inserted = 0
                var photoOwner: String? = null
                var previousNote = false
                RumiBackup.read(stream, passphrase) { kind, data ->
                    coroutineContext.ensureActive()
                    if (kind == Kind.PHOTO) {
                        require(previousNote && data.size in 1..RumiPhotoCodec.limit)
                        photoOwner?.takeIf { notes.photo(it) == null }?.let {
                            require(RumiPhotoCodec.isValid(data))
                            notes.savePhoto(MajulaPhoto(it, data))
                            inserted++
                        }
                        previousNote = false
                        return@read
                    }
                    previousNote = kind == Kind.NOTE
                    photoOwner = null
                    val text = data.decodeToString(throwOnInvalidSequence = true)
                    when (kind) {
                        Kind.NOTE -> {
                            val row = json.decodeFromString<MajulaEntryEntity>(text)
                            require(row.uuid.isNotBlank() && row.deletedAtMillis == 0L)
                            require(row.moodScore in 0..5 && row.energyScore in 0..5)
                            require(row.createdAtMillis > 0 && row.updatedAtMillis in 1 until Long.MAX_VALUE)
                            val existing = notes.byId(row.uuid)
                            if (existing == null) {
                                notes.upsert(row.copy(syncedToNotion = false))
                                photoOwner = row.uuid
                                inserted++
                            } else if (existing.deletedAtMillis == 0L &&
                                existing.updatedAtMillis == row.updatedAtMillis &&
                                existing.createdAtMillis == row.createdAtMillis
                            ) {
                                // PC sync may have restored the same revision without the local attachment.
                                photoOwner = row.uuid
                            }
                        }
                        Kind.LOG -> {
                            val row = json.decodeFromString<RoutineLogEntity>(text)
                            if (db.routineLogDao().getByDateAndSlot(row.dateKey, row.slot) == null) {
                                db.routineLogDao().upsert(row.copy(id = 0))
                                inserted++
                            }
                        }
                        Kind.REVIEW -> {
                            val row = json.decodeFromString<DailyReviewEntity>(text)
                            if (db.dailyReviewDao().getByDate(row.dateKey) == null) {
                                db.dailyReviewDao().upsert(row.copy(notionPageId = null))
                                inserted++
                            }
                        }
                        Kind.TASK -> {
                            val row = json.decodeFromString<GtdTaskEntity>(text)
                            require(row.localId.isNotBlank())
                            if (db.gtdTaskDao().getByLocalId(row.localId) == null) {
                                db.gtdTaskDao().upsert(row.copy(notionPageId = null, pendingSync = false))
                                inserted++
                            }
                        }
                        Kind.IDEA -> {
                            val row = json.decodeFromString<IdeaEntity>(text)
                            require(row.localId.isNotBlank())
                            if (db.ideaDao().getById(row.localId) == null) {
                                db.ideaDao().upsert(row.copy(notionPageId = null, localOnly = true, syncedToNotion = false))
                                inserted++
                            }
                        }
                        else -> error("备份记录异常")
                    }
                }
                inserted
            }
        }
    }

    suspend fun markdown(uri: Uri) = withContext(Dispatchers.IO) {
        val date = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault())
        checkNotNull(resolver.openOutputStream(uri, "wt")).bufferedWriter().use { writer ->
            writer.appendLine("# 如蜜速记")
            for (row in notes.getAllEntries().asReversed()) {
                if (row.deletedAtMillis > 0) continue
                writer.appendLine()
                writer.appendLine("## " + row.title.replace('\n', ' ').ifBlank { row.tag })
                writer.appendLine()
                writer.appendLine(buildList {
                    add(date.format(Instant.ofEpochMilli(row.createdAtMillis)))
                    add(row.tag)
                    if (row.moodScore != 0) add("心情 " + row.moodScore)
                    if (row.energyScore != 0) add("精力 " + row.energyScore)
                }.joinToString(" · "))
                writer.appendLine()
                writer.appendLine(row.content)
                if (row.wellnessNote.isNotBlank()) {
                    writer.appendLine()
                    writer.appendLine(row.wellnessNote.prependIndent("> "))
                }
            }
        }
    }
}
