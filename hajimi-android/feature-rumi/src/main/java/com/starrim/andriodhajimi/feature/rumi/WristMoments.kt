package com.starrim.andriodhajimi.feature.rumi

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.withTransaction
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** A durable receipt is also the outbox job. It is committed alongside the note in SQLCipher. */
@Entity(tableName = "wrist_receipts", indices = [Index(value = ["result", "millis"])])
data class WristReceipt(
    @PrimaryKey val id: String,
    val kind: String,
    val millis: Long,
    val deleted: Long,
    val peer: String,
    val result: String = "phone",
) {
    internal fun note(): MajulaEntryEntity {
        val uuid = UUID.fromString(id)
        require(uuid != UUID(0, 0) && uuid.toString() == id)
        require(millis > 0L && (deleted == 0L || deleted > millis))
        val label = when (kind) {
            "Idea" -> "有灵感"
            "Blocked" -> "卡住了"
            "Done" -> "完成了"
            else -> throw IllegalArgumentException("未知的腕表记录类型")
        }
        return MajulaEntryEntity(
            uuid = id, title = label, content = label, tag = "如蜜一刻",
            createdAtMillis = millis, updatedAtMillis = maxOf(millis, deleted), deletedAtMillis = deleted,
        )
    }

    /** Only a known, untouched watch entry may transition from creation to undo. */
    internal fun accept(old: WristReceipt?, local: MajulaEntryEntity?, photo: Boolean): WristReceipt? {
        if (photo) return null
        if (old == null) return takeIf { local == null }
        if (old.result == "conflict" || old.id != id || old.note() != local || old.kind != kind || old.millis != millis) return null
        if (old.deleted == deleted) return old
        if (old.deleted != 0L) return null
        return copy(peer = old.peer.ifEmpty { peer })
    }

    internal fun protectFromPush(local: MajulaEntryEntity): Boolean =
        result == "phone" || local == note() || (result == "conflict" && local == copy(deleted = 0L).note())

    // An older desktop sees an empty push with no useful delta. No note or peer secret is serialized.
    internal fun request(): String = buildJsonObject {
        put("wrist_v", 1)
        put("since_ms", 9007199254740991L)
        put("entries", JsonArray(emptyList()))
        putJsonObject("wrist") {
            put("id", id)
            put("kind", kind)
            put("millis", millis)
            put("deleted", deleted)
        }
    }.toString()

    internal fun acknowledge(raw: String): WristReceipt {
        val ack = Json.parseToJsonElement(raw).jsonObject
        check(ack["ok"] == JsonPrimitive(true) && ack["wrist_v"] == JsonPrimitive(1))
        check(ack["id"] == JsonPrimitive(id) && ack["kind"] == JsonPrimitive(kind))
        check(ack["millis"] == JsonPrimitive(millis) && ack["deleted"] == JsonPrimitive(deleted))
        return copy(result = when (ack["result"]) {
            JsonPrimitive("pc") -> "pc"
            JsonPrimitive("conflict") -> "conflict"
            else -> error("未收到电脑保存回执")
        })
    }
}

@Dao
interface WristDao {
    @Query("SELECT * FROM wrist_receipts WHERE id = :id")
    suspend fun byId(id: String): WristReceipt?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun save(receipt: WristReceipt)

    @Query("SELECT * FROM wrist_receipts WHERE result = 'phone' AND (peer = '' OR peer = :peer) ORDER BY millis, id LIMIT 1")
    fun next(peer: String): Flow<WristReceipt?>

    @Query("SELECT * FROM wrist_receipts")
    suspend fun all(): List<WristReceipt>

    @Query("SELECT id FROM wrist_receipts WHERE result = 'phone'")
    suspend fun pendingIds(): List<String>

    @Query("SELECT peer FROM wrist_receipts WHERE result = 'phone'")
    fun pendingPeers(): Flow<List<String>>

    @Query("SELECT EXISTS(SELECT 1 FROM majula_photos WHERE uuid = :id)")
    suspend fun hasPhoto(id: String): Boolean
}

class WristMoments internal constructor(private val db: RumiDatabase) {
    private val queue = db.wristDao()
    private val notes = db.majulaEntryDao()

    fun pendingPeers(): Flow<List<String>> = queue.pendingPeers()

    suspend fun receive(id: String, kind: String, millis: Long, deleted: Long, peer: String): String {
        require(maxOf(millis, deleted) <= System.currentTimeMillis() + 300_000L)
        val incoming = WristReceipt(id, kind, millis, deleted, peer)
        val note = incoming.note()
        return db.withTransaction {
            val old = queue.byId(id)
            val accepted = incoming.accept(old, notes.byId(id), queue.hasPhoto(id))
                ?: return@withTransaction "conflict"
            if (accepted != old) {
                notes.upsert(note)
                queue.save(accepted)
            }
            accepted.result
        }
    }

    /** Suspend on Room invalidations when idle. Never hold a database transaction across a network call. */
    suspend fun forwardNext(peer: String, send: suspend (String) -> String): WristReceipt? {
        val next = queue.next(peer).filterNotNull().first()
        val claimed = db.withTransaction {
            if (queue.byId(next.id) != next) return@withTransaction null
            if (notes.byId(next.id) != next.note() || queue.hasPhoto(next.id)) {
                queue.save(next.copy(result = "conflict"))
                return@withTransaction null
            }
            if (next.peer.isEmpty()) next.copy(peer = peer).also { queue.save(it) } else next
        } ?: return null
        val ack = claimed.acknowledge(send(claimed.request()))
        return db.withTransaction {
            // A late creation ACK cannot complete a newer undo or take ownership of a local edit.
            if (queue.byId(claimed.id) != claimed) return@withTransaction null
            val untouched = notes.byId(claimed.id) == claimed.note() && !queue.hasPhoto(claimed.id)
            val final = if (untouched) ack else claimed.copy(result = "conflict")
            queue.save(final)
            if (untouched && ack.result == "conflict" && claimed.deleted != 0L) {
                // PC edits win over the watch undo. Do not keep a later local tombstone that can win a full sync.
                notes.upsert(claimed.copy(deleted = 0L).note())
            }
            final
        }
    }
}
