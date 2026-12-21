package com.starrim.andriodhajimi.feature.rumi

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.starrim.andriodhajimi.core.state.HajimiSecureVault
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import java.io.File

@Entity(
    tableName = "gtd_tasks",
    indices = [Index(value = ["notionPageId"], unique = false)],
)
@Serializable
data class GtdTaskEntity(
    @PrimaryKey val localId: String,
    val notionPageId: String? = null,
    val title: String,
    val completed: Boolean = false,
    val status: String = RumiNotionConstants.GTD_STATUS_INBOX,
    val priority: String = "",
    val dueDate: String? = null,
    val lastEditedTimeIso: String? = null,
    val localUpdatedAtMillis: Long = System.currentTimeMillis(),
    val pendingSync: Boolean = false,
)

/**
 * Fine-grained routine log stored STRICTLY locally inside SQLCipher-encrypted Room DB.
 */
@Entity(
    tableName = "routine_logs",
    indices = [Index(value = ["dateKey", "slot"], unique = true)],
)
@Serializable
data class RoutineLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val dateKey: String,
    val slot: String,
    val scheduledMinuteOfDay: Int,
    val status: String = RoutineActionStatus.PENDING.name,
    val snoozeCount: Int = 0,
    val respondedAtMillis: Long? = null,
    val onTime: Boolean = false,
    val note: String? = null,
)

@Entity(tableName = "daily_reviews")
@Serializable
data class DailyReviewEntity(
    @PrimaryKey val dateKey: String,
    val notionPageId: String? = null,
    val title: String,
    val wakeEarly: Boolean = false,
    val mealsRegular: Boolean = false,
    val sleepOnTime: Boolean = false,
    val exercised: Boolean = false,
    val stepsCount: Int = 0,
    val exerciseNote: String = "",
    val moodEnergy: String? = null,
    val highlightGratitude: String = "",
    val reviewStatus: String = RumiNotionConstants.DAILY_STATUS_MORNING,
    val lastEditedTimeIso: String? = null,
    val localUpdatedAtMillis: Long = System.currentTimeMillis(),
    // v2: 10-second Emotion Thermometer (1..5 local energy level + optional factual one-liner)
    val energyLevel: Int? = null,
    val factualNote: String = "",
)

@Entity(tableName = "ideas")
@Serializable
data class IdeaEntity(
    @PrimaryKey val localId: String,
    val notionPageId: String? = null,
    val title: String,
    val content: String,
    val localOnly: Boolean = false,
    val domainTag: String? = null,
    val createdAtMillis: Long = System.currentTimeMillis(),
    val syncedToNotion: Boolean = false,
    // v2: KPW6 Kindle reading excerpt flag & source tag ("IDEA" / "KINDLE_EXCERPT")
    val sourceType: String = "IDEA",
    val isKindleExcerpt: Boolean = false,
)

/**
 * 篝火速记：本地加密的 Majula 私密心智舱条目。
 * 软删除墓碑 (`deletedAtMillis > 0`) 参与增量同步，绝不物理删除对端尚未看到的记录。
 */
@Entity(tableName = "majula_entries")
@Serializable
data class MajulaEntryEntity(
    @PrimaryKey val uuid: String,
    val title: String,
    val content: String,
    val tag: String = "想法",
    val moodScore: Int = 0,
    val energyScore: Int = 0,
    val wellnessNote: String = "",
    val createdAtMillis: Long,
    val updatedAtMillis: Long,
    val deletedAtMillis: Long = 0L,
    val syncedToNotion: Boolean = false,
)

// Photos stay in SQLCipher. Never include them in the PC or Notion payload.
@Entity(tableName = "majula_photos")
class MajulaPhoto(@PrimaryKey val uuid: String, val jpeg: ByteArray)

@Entity(
    tableName = "sync_outbox",
    indices = [Index(value = ["opType", "entityId"])],
)
data class SyncOutboxEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val opType: String,
    val entityId: String,
    val payloadJson: String,
    val attemptCount: Int = 0,
    val nextRetryAtMillis: Long = 0L,
    val lastError: String? = null,
    val createdAtMillis: Long = System.currentTimeMillis(),
)

@Dao
interface GtdTaskDao {
    @Query("SELECT * FROM gtd_tasks ORDER BY completed ASC, localUpdatedAtMillis DESC")
    fun observeAll(): Flow<List<GtdTaskEntity>>

    @Query("SELECT * FROM gtd_tasks WHERE localId = :localId LIMIT 1")
    suspend fun getByLocalId(localId: String): GtdTaskEntity?

    @Query("SELECT * FROM gtd_tasks WHERE notionPageId = :pageId LIMIT 1")
    suspend fun getByNotionPageId(pageId: String): GtdTaskEntity?

    @Query("SELECT * FROM gtd_tasks")
    suspend fun getAllSnapshot(): List<GtdTaskEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: GtdTaskEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entities: List<GtdTaskEntity>)

    @Query("DELETE FROM gtd_tasks WHERE localId = :localId")
    suspend fun deleteByLocalId(localId: String)
}

@Dao
interface RoutineLogDao {
    @Query("SELECT * FROM routine_logs")
    suspend fun snapshot(): List<RoutineLogEntity>

    @Query("SELECT * FROM routine_logs WHERE dateKey = :dateKey")
    fun observeForDate(dateKey: String): Flow<List<RoutineLogEntity>>

    @Query("SELECT * FROM routine_logs WHERE dateKey >= :fromDateKey ORDER BY dateKey ASC, scheduledMinuteOfDay ASC")
    fun observeSince(fromDateKey: String): Flow<List<RoutineLogEntity>>

    @Query("SELECT * FROM routine_logs WHERE dateKey = :dateKey AND slot = :slot LIMIT 1")
    suspend fun getByDateAndSlot(dateKey: String, slot: String): RoutineLogEntity?

    @Query("SELECT * FROM routine_logs WHERE dateKey = :dateKey")
    suspend fun getForDateSnapshot(dateKey: String): List<RoutineLogEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: RoutineLogEntity): Long
}

@Dao
interface DailyReviewDao {
    @Query("SELECT * FROM daily_reviews")
    suspend fun snapshot(): List<DailyReviewEntity>

    @Query("SELECT * FROM daily_reviews WHERE dateKey = :dateKey LIMIT 1")
    fun observeByDate(dateKey: String): Flow<DailyReviewEntity?>

    @Query("SELECT * FROM daily_reviews WHERE dateKey = :dateKey LIMIT 1")
    suspend fun getByDate(dateKey: String): DailyReviewEntity?

    @Query("SELECT * FROM daily_reviews WHERE dateKey >= :fromDateKey ORDER BY dateKey ASC")
    fun observeRecent(fromDateKey: String): Flow<List<DailyReviewEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: DailyReviewEntity)
}

@Dao
interface IdeaDao {
    @Query("SELECT * FROM ideas")
    suspend fun snapshot(): List<IdeaEntity>

    @Query("SELECT * FROM ideas ORDER BY createdAtMillis DESC LIMIT 120")
    fun observeRecent(): Flow<List<IdeaEntity>>

    @Query("SELECT * FROM ideas WHERE localId = :localId LIMIT 1")
    suspend fun getById(localId: String): IdeaEntity?

    @Query("SELECT * FROM ideas WHERE notionPageId = :pageId LIMIT 1")
    suspend fun getByNotionPageId(pageId: String): IdeaEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: IdeaEntity)

    @Query("DELETE FROM ideas WHERE localId = :localId")
    suspend fun deleteById(localId: String)
}

@Dao
interface MajulaEntryDao {
    @Query("SELECT * FROM majula_entries WHERE uuid = :uuid LIMIT 1")
    suspend fun byId(uuid: String): MajulaEntryEntity?

    @Query("SELECT uuid FROM majula_photos")
    fun observePhotos(): Flow<List<String>>

    @Query("SELECT jpeg FROM majula_photos WHERE uuid = :uuid LIMIT 1")
    suspend fun photo(uuid: String): ByteArray?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun savePhoto(photo: MajulaPhoto)

    @Query("DELETE FROM majula_photos WHERE uuid = :uuid")
    suspend fun deletePhoto(uuid: String)

    @Query("SELECT * FROM majula_entries WHERE deletedAtMillis = 0 ORDER BY updatedAtMillis DESC")
    fun observeActiveEntries(): Flow<List<MajulaEntryEntity>>

    @Query(
        "SELECT * FROM majula_entries WHERE deletedAtMillis = 0 AND " +
            "(title LIKE '%' || :query || '%' OR content LIKE '%' || :query || '%' OR " +
            "wellnessNote LIKE '%' || :query || '%' OR tag LIKE '%' || :query || '%') " +
            "ORDER BY updatedAtMillis DESC",
    )
    fun searchActiveEntries(query: String): Flow<List<MajulaEntryEntity>>

    @Query("SELECT * FROM majula_entries ORDER BY updatedAtMillis ASC")
    suspend fun getAllEntries(): List<MajulaEntryEntity>

    @Query("SELECT * FROM majula_entries WHERE updatedAtMillis > :sinceMs ORDER BY updatedAtMillis ASC")
    suspend fun getEntriesUpdatedAfter(sinceMs: Long): List<MajulaEntryEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entry: MajulaEntryEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entries: List<MajulaEntryEntity>)

    @Query(
        "UPDATE majula_entries SET deletedAtMillis = :deletedAtMillis, updatedAtMillis = :updatedAtMillis " +
            "WHERE uuid = :uuid",
    )
    suspend fun softDelete(uuid: String, deletedAtMillis: Long, updatedAtMillis: Long)
}

@Dao
interface SyncOutboxDao {
    @Query("SELECT COUNT(*) FROM sync_outbox")
    fun observePendingCount(): Flow<Int>

    @Query("SELECT * FROM sync_outbox WHERE nextRetryAtMillis <= :nowMillis ORDER BY createdAtMillis ASC LIMIT 30")
    suspend fun getDueItems(nowMillis: Long): List<SyncOutboxEntity>

    @Query("DELETE FROM sync_outbox WHERE opType = :opType AND entityId = :entityId")
    suspend fun deleteDuplicates(opType: String, entityId: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entity: SyncOutboxEntity): Long

    @Query("UPDATE sync_outbox SET attemptCount = :attempts, nextRetryAtMillis = :nextRetryAt, lastError = :error WHERE id = :id")
    suspend fun markFailed(id: Long, attempts: Int, nextRetryAt: Long, error: String?)

    @Query("DELETE FROM sync_outbox WHERE id = :id")
    suspend fun deleteById(id: Long)
}

@Database(
    entities = [
        GtdTaskEntity::class,
        RoutineLogEntity::class,
        DailyReviewEntity::class,
        IdeaEntity::class,
        MajulaEntryEntity::class,
        MajulaPhoto::class,
        WristReceipt::class,
        SyncOutboxEntity::class,
    ],
    version = 5,
    exportSchema = false,
)
abstract class RumiDatabase : RoomDatabase() {
    abstract fun gtdTaskDao(): GtdTaskDao
    abstract fun routineLogDao(): RoutineLogDao
    abstract fun dailyReviewDao(): DailyReviewDao
    abstract fun ideaDao(): IdeaDao
    abstract fun majulaEntryDao(): MajulaEntryDao
    abstract fun wristDao(): WristDao
    abstract fun syncOutboxDao(): SyncOutboxDao

    companion object {
        private const val LEGACY_PLAIN_DB_NAME = "hajimi_rumi.db"
        const val ENCRYPTED_DB_NAME = "hajimi_rumi_enc.db"

        @Volatile
        private var INSTANCE: RumiDatabase? = null

        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE daily_reviews ADD COLUMN energyLevel INTEGER")
                db.execSQL("ALTER TABLE daily_reviews ADD COLUMN factualNote TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE ideas ADD COLUMN sourceType TEXT NOT NULL DEFAULT 'IDEA'")
                db.execSQL("ALTER TABLE ideas ADD COLUMN isKindleExcerpt INTEGER NOT NULL DEFAULT 0")
            }
        }

        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `majula_entries` (" +
                        "`uuid` TEXT NOT NULL, `title` TEXT NOT NULL, `content` TEXT NOT NULL, " +
                        "`tag` TEXT NOT NULL, `moodScore` INTEGER NOT NULL, " +
                        "`energyScore` INTEGER NOT NULL, `wellnessNote` TEXT NOT NULL, " +
                        "`createdAtMillis` INTEGER NOT NULL, `updatedAtMillis` INTEGER NOT NULL, " +
                        "`deletedAtMillis` INTEGER NOT NULL, `syncedToNotion` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`uuid`))",
                )
            }
        }

        private val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS majula_photos (uuid TEXT NOT NULL PRIMARY KEY, jpeg BLOB NOT NULL)")
            }
        }

        private val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS wrist_receipts (" +
                        "id TEXT NOT NULL PRIMARY KEY, kind TEXT NOT NULL, millis INTEGER NOT NULL, " +
                        "deleted INTEGER NOT NULL, peer TEXT NOT NULL, result TEXT NOT NULL)",
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_wrist_receipts_result_millis ON wrist_receipts (result, millis)")
            }
        }

        fun getInstance(context: Context): RumiDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: buildEncryptedDatabase(context.applicationContext).also { INSTANCE = it }
            }
        }

        private fun buildEncryptedDatabase(appContext: Context): RumiDatabase {
            System.loadLibrary("sqlcipher")
            val passphrase = HajimiSecureVault.getInstance(appContext).getOrCreateDatabasePassphraseBytes()
            val factory = SupportOpenHelperFactory(passphrase)

            val db = Room.databaseBuilder(
                appContext,
                RumiDatabase::class.java,
                ENCRYPTED_DB_NAME,
            )
                .openHelperFactory(factory)
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5)
                .build()

            // One-time lossless migration from legacy plaintext Room DB if present on upgraded devices
            migrateLegacyPlaintextDbIfNeeded(appContext, db)
            return db
        }

        private fun migrateLegacyPlaintextDbIfNeeded(appContext: Context, targetDb: RumiDatabase) {
            val legacyFile = appContext.getDatabasePath(LEGACY_PLAIN_DB_NAME)
            if (!legacyFile.exists()) return
            runCatching {
                val plainDb = SQLiteDatabase.openDatabase(
                    legacyFile.absolutePath,
                    null,
                    SQLiteDatabase.OPEN_READONLY,
                )
                plainDb.use { src ->
                    val dst = targetDb.openHelper.writableDatabase
                    dst.beginTransaction()
                    try {
                        copyTableRows(
                            src = src,
                            dst = dst,
                            query = "SELECT localId, notionPageId, title, completed, status, priority, dueDate, lastEditedTimeIso, localUpdatedAtMillis, pendingSync FROM gtd_tasks",
                            insertSql = "INSERT OR IGNORE INTO gtd_tasks (localId, notionPageId, title, completed, status, priority, dueDate, lastEditedTimeIso, localUpdatedAtMillis, pendingSync) VALUES (?,?,?,?,?,?,?,?,?,?)",
                        )
                        copyTableRows(
                            src = src,
                            dst = dst,
                            query = "SELECT dateKey, slot, scheduledMinuteOfDay, status, snoozeCount, respondedAtMillis, onTime, note FROM routine_logs",
                            insertSql = "INSERT OR IGNORE INTO routine_logs (dateKey, slot, scheduledMinuteOfDay, status, snoozeCount, respondedAtMillis, onTime, note) VALUES (?,?,?,?,?,?,?,?)",
                        )
                        copyTableRows(
                            src = src,
                            dst = dst,
                            query = "SELECT dateKey, notionPageId, title, wakeEarly, mealsRegular, sleepOnTime, exercised, stepsCount, exerciseNote, moodEnergy, highlightGratitude, reviewStatus, lastEditedTimeIso, localUpdatedAtMillis FROM daily_reviews",
                            insertSql = "INSERT OR IGNORE INTO daily_reviews (dateKey, notionPageId, title, wakeEarly, mealsRegular, sleepOnTime, exercised, stepsCount, exerciseNote, moodEnergy, highlightGratitude, reviewStatus, lastEditedTimeIso, localUpdatedAtMillis) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                        )
                        copyTableRows(
                            src = src,
                            dst = dst,
                            query = "SELECT localId, notionPageId, title, content, localOnly, domainTag, createdAtMillis, syncedToNotion FROM ideas",
                            insertSql = "INSERT OR IGNORE INTO ideas (localId, notionPageId, title, content, localOnly, domainTag, createdAtMillis, syncedToNotion) VALUES (?,?,?,?,?,?,?,?)",
                        )
                        copyTableRows(
                            src = src,
                            dst = dst,
                            query = "SELECT opType, entityId, payloadJson, attemptCount, nextRetryAtMillis, lastError, createdAtMillis FROM sync_outbox",
                            insertSql = "INSERT OR IGNORE INTO sync_outbox (opType, entityId, payloadJson, attemptCount, nextRetryAtMillis, lastError, createdAtMillis) VALUES (?,?,?,?,?,?,?)",
                        )
                        dst.setTransactionSuccessful()
                    } finally {
                        dst.endTransaction()
                    }
                }
            }.onSuccess {
                // Keep the original intact for retry if any table failed to migrate.
                deleteDbFiles(legacyFile)
            }
        }

        private fun copyTableRows(
            src: SQLiteDatabase,
            dst: SupportSQLiteDatabase,
            query: String,
            insertSql: String,
        ) {
            val table = query.substringAfterLast(" FROM ")
            src.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?", arrayOf(table)).use {
                if (!it.moveToFirst()) return
            }
            src.rawQuery(query, null).use { cursor ->
                val colCount = cursor.columnCount
                while (cursor.moveToNext()) {
                    val bindArgs = arrayOfNulls<Any>(colCount)
                    for (i in 0 until colCount) {
                        bindArgs[i] = when (cursor.getType(i)) {
                            android.database.Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(i)
                            android.database.Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(i)
                            android.database.Cursor.FIELD_TYPE_STRING -> cursor.getString(i)
                            android.database.Cursor.FIELD_TYPE_BLOB -> cursor.getBlob(i)
                            else -> null
                        }
                    }
                    dst.execSQL(insertSql, bindArgs)
                }
            }
        }

        private fun deleteDbFiles(baseFile: File) {
            listOf(
                baseFile,
                File("${baseFile.absolutePath}-wal"),
                File("${baseFile.absolutePath}-shm"),
                File("${baseFile.absolutePath}-journal"),
            ).forEach { f -> runCatching { if (f.exists()) f.delete() } }
        }
    }
}
