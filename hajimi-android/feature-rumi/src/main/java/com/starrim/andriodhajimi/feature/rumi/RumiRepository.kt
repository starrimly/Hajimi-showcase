package com.starrim.andriodhajimi.feature.rumi

import android.content.Context
import androidx.room.withTransaction
import com.starrim.andriodhajimi.core.state.HajimiSecureVault
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.UUID
import kotlin.math.abs

data class RumiSyncOutcome(
    val ok: Boolean,
    val message: String,
    val shouldRetryLater: Boolean = false,
)

/**
 * Local-first repository for the "如蜜" personal assistant space.
 *
 * Guarantees:
 * - Every write commits to local Room database immediately so offline usage works seamlessly.
 * - Notion mutations go through SyncOutboxEntity + WorkManager (no persistent polling).
 * - Fine-grained routine logs & step counts stay strictly local; only summary booleans
 *   (`早起`, `三餐规律`, `按时入睡`, `运动`) and evening reflections sync to Notion Daily Review.
 * - Ideas marked `localOnly = true` never enter the outbox.
 * - Conflicts resolve by comparing `last_edited_time` (later writer wins).
 */
class RumiRepository(
    context: Context,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val apiClient: NotionApiClient = NotionApiClient(),
) {
    private val appContext = context.applicationContext
    private val db = RumiDatabase.getInstance(appContext)
    private val secureVault = HajimiSecureVault.getInstance(appContext)
    private val vault = RumiSecretVault(appContext)
    private val weatherService = WeatherService(appContext)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val settingsMutex = Mutex()
    private val syncMutex = Mutex()

    private val _settings = MutableStateFlow(RumiSettingsPayload())
    val settings: StateFlow<RumiSettingsPayload> = _settings.asStateFlow()

    private val _weather = MutableStateFlow<WeatherSnapshot?>(null)
    val weather: StateFlow<WeatherSnapshot?> = _weather.asStateFlow()

    private val _n3dsPlayLog = MutableStateFlow<N3dsPlayLogSummary?>(null)
    val n3dsPlayLog: StateFlow<N3dsPlayLogSummary?> = _n3dsPlayLog.asStateFlow()

    private val _isSyncing = MutableStateFlow(false)
    val isSyncing: StateFlow<Boolean> = _isSyncing.asStateFlow()

    @Volatile
    private var loaded: Boolean = false

    val todayTasks: Flow<List<GtdTaskEntity>> = db.gtdTaskDao().observeAll().map { list ->
        list.sortedWith(
            compareBy<GtdTaskEntity> { it.completed }
                .thenBy { RumiNotionConstants.priorityRank(it.priority) }
                .thenByDescending { it.localUpdatedAtMillis },
        )
    }

    val recentIdeas: Flow<List<IdeaEntity>> = db.ideaDao().observeRecent()

    val majulaEntries: Flow<List<MajulaEntryEntity>> = db.majulaEntryDao().observeActiveEntries()

    fun observeMajulaEntries(): Flow<List<MajulaEntryEntity>> = db.majulaEntryDao().observeActiveEntries()

    fun searchMajulaEntries(query: String): Flow<List<MajulaEntryEntity>> {
        val cleaned = query.trim()
        return if (cleaned.isEmpty()) {
            db.majulaEntryDao().observeActiveEntries()
        } else {
            db.majulaEntryDao().searchActiveEntries(cleaned)
        }
    }

    val pendingSyncCount: Flow<Int> = db.syncOutboxDao().observePendingCount()

    fun observeRoutineLogsForDate(dateKey: String): Flow<List<RoutineLogEntity>> {
        return db.routineLogDao().observeForDate(dateKey)
    }

    fun observeRoutineLogsSince(days: Int): Flow<List<RoutineLogEntity>> {
        val fromKey = LocalDate.now().minusDays((days - 1).coerceAtLeast(0).toLong()).toString()
        return db.routineLogDao().observeSince(fromKey)
    }

    fun observeDailyReview(dateKey: String): Flow<DailyReviewEntity?> {
        return db.dailyReviewDao().observeByDate(dateKey)
    }

    fun observeRecentDailyReviews(days: Int): Flow<List<DailyReviewEntity>> {
        val fromKey = LocalDate.now().minusDays((days - 1).coerceAtLeast(0).toLong()).toString()
        return db.dailyReviewDao().observeRecent(fromKey)
    }

    init {
        scope.launch {
            ensureLoaded()
        }
    }

    suspend fun ensureLoaded() {
        if (loaded) return
        settingsMutex.withLock {
            if (loaded) return
            val payload = withContext(Dispatchers.IO) {
                val raw = vault.readDecryptedUtf8()
                if (raw.isNullOrBlank()) {
                    RumiSettingsPayload()
                } else {
                    runCatching { json.decodeFromString<RumiSettingsPayload>(raw) }
                        .getOrDefault(RumiSettingsPayload())
                }
            }
            _settings.value = payload
            _weather.value = weatherService.readCached()
            _n3dsPlayLog.value = secureVault.getString(HajimiSecureVault.KEY_N3DS_PLAYLOG)?.let { raw ->
                runCatching { json.decodeFromString<N3dsPlayLogSummary>(raw) }.getOrNull()
            }
            loaded = true

            // Keep alarms & WorkManager periodic schedule aligned with persisted settings
            RoutineAlarmScheduler.scheduleAll(appContext, payload)
            RumiSyncScheduler.syncPeriodicSchedule(
                context = appContext,
                enabled = payload.isNotionConfigured,
                intervalMinutes = payload.syncIntervalMinutes,
            )
        }
    }

    suspend fun updateSettings(transform: (RumiSettingsPayload) -> RumiSettingsPayload) {
        ensureLoaded()
        val updated = settingsMutex.withLock {
            val next = transform(_settings.value)
            withContext(Dispatchers.IO) {
                vault.writeEncryptedUtf8(json.encodeToString(next))
            }
            _settings.value = next
            next
        }
        RoutineAlarmScheduler.scheduleAll(appContext, updated)
        RumiSyncScheduler.syncPeriodicSchedule(
            context = appContext,
            enabled = updated.isNotionConfigured,
            intervalMinutes = updated.syncIntervalMinutes,
        )
    }

    suspend fun testNotionConnection(
        token: String,
        gtdDbId: String,
        dailyDbId: String,
        ideasDbId: String,
    ): NotionConnectionCheckResult {
        return apiClient.testConnection(token, gtdDbId, dailyDbId, ideasDbId)
    }

    suspend fun refreshWeather(force: Boolean = false): WeatherSnapshot? {
        ensureLoaded()
        val cfg = _settings.value
        if (cfg.resolvedWeatherMode == WeatherLocationMode.TIME_ONLY ||
            (!cfg.weatherLocationConfigured && cfg.weatherCityName.isBlank())
        ) {
            _weather.value = null
            return null
        }
        val effectiveCity = cfg.weatherCityName.ifBlank { return null }
        val snap = weatherService.fetchIfStale(
            cityName = effectiveCity,
            latitude = cfg.weatherLatitude,
            longitude = cfg.weatherLongitude,
            force = force,
        )
        _weather.value = snap
        return snap
    }

    suspend fun searchCities(query: String): Result<List<CityPreset>> {
        return weatherService.searchCities(query)
    }

    suspend fun applyOneShotCoarseLocation(): Result<CityPreset> {
        val locRes = weatherService.fetchOneShotCoarseLocation()
        locRes.onSuccess { preset ->
            updateSettings {
                it.copy(
                    weatherLocationConfigured = true,
                    weatherLocationMode = WeatherLocationMode.COARSE_LOCATION.name,
                    weatherCityName = preset.name,
                    weatherLatitude = preset.latitude,
                    weatherLongitude = preset.longitude,
                )
            }
            refreshWeather(force = true)
        }
        return locRes
    }

    suspend fun selectManualCity(preset: CityPreset) {
        updateSettings {
            it.copy(
                weatherLocationConfigured = true,
                weatherLocationMode = WeatherLocationMode.MANUAL_CITY.name,
                weatherCityName = preset.name,
                weatherLatitude = preset.latitude,
                weatherLongitude = preset.longitude,
            )
        }
        refreshWeather(force = true)
    }

    suspend fun useTimeOnlyWeatherScene() {
        updateSettings {
            it.copy(
                weatherLocationConfigured = true,
                weatherLocationMode = WeatherLocationMode.TIME_ONLY.name,
                weatherCityName = "",
            )
        }
        _weather.value = null
    }

    fun computeTodayStepsFromSensor(todayKey: String, sensorTotal: Int): Int {
        val raw = secureVault.getString(HajimiSecureVault.KEY_RUMI_STEPS_BASELINE)
        val parts = raw?.split("|")
        val savedDate = parts?.getOrNull(0)
        val savedBase = parts?.getOrNull(1)?.toIntOrNull()
        val baseline = if (savedDate == todayKey && savedBase != null && savedBase <= sensorTotal) {
            savedBase
        } else {
            secureVault.putString(HajimiSecureVault.KEY_RUMI_STEPS_BASELINE, "$todayKey|$sensorTotal")
            sensorTotal
        }
        return (sensorTotal - baseline).coerceAtLeast(0)
    }

    // --- GTD Tasks (Local-First + Outbox) ---

    suspend fun addGtdTask(title: String, setDueDateToday: Boolean = true) {
        val cleaned = title.trim()
        if (cleaned.isBlank()) return
        val today = LocalDate.now().toString()
        val now = System.currentTimeMillis()
        val entity = GtdTaskEntity(
            localId = UUID.randomUUID().toString(),
            title = cleaned,
            completed = false,
            status = RumiNotionConstants.GTD_STATUS_INBOX,
            priority = "",
            dueDate = if (setDueDateToday) today else null,
            localUpdatedAtMillis = now,
            pendingSync = true,
        )
        db.gtdTaskDao().upsert(entity)
        enqueueOutbox(OP_CREATE_TASK, entity.localId)
    }

    suspend fun toggleGtdTaskCompleted(localId: String) {
        val existing = db.gtdTaskDao().getByLocalId(localId) ?: return
        val nextDone = !existing.completed
        val updated = existing.copy(
            completed = nextDone,
            status = if (nextDone) RumiNotionConstants.GTD_STATUS_DONE else RumiNotionConstants.GTD_STATUS_NEXT,
            localUpdatedAtMillis = System.currentTimeMillis(),
            pendingSync = true,
        )
        db.gtdTaskDao().upsert(updated)
        if (updated.notionPageId != null) {
            enqueueOutbox(OP_UPDATE_TASK, updated.localId)
        } else {
            enqueueOutbox(OP_CREATE_TASK, updated.localId)
        }
    }

    // --- Routine Logs (Fine-Grained Local Only) & Daily Review Summary ---

    suspend fun getRoutineLog(dateKey: String, slot: RoutineSlot): RoutineLogEntity? {
        return db.routineLogDao().getByDateAndSlot(dateKey, slot.name)
    }

    suspend fun ensureRoutineLogExists(
        dateKey: String,
        slot: RoutineSlot,
        scheduledMinuteOfDay: Int,
        snoozeCount: Int,
    ) {
        val existing = db.routineLogDao().getByDateAndSlot(dateKey, slot.name)
        if (existing == null) {
            db.routineLogDao().upsert(
                RoutineLogEntity(
                    dateKey = dateKey,
                    slot = slot.name,
                    scheduledMinuteOfDay = scheduledMinuteOfDay,
                    status = RoutineActionStatus.PENDING.name,
                    snoozeCount = snoozeCount,
                ),
            )
        }
    }

    suspend fun recordRoutineSnooze(
        dateKey: String,
        slot: RoutineSlot,
        scheduledMinuteOfDay: Int,
        snoozeCount: Int,
    ) {
        val existing = db.routineLogDao().getByDateAndSlot(dateKey, slot.name)
        db.routineLogDao().upsert(
            (existing ?: RoutineLogEntity(dateKey = dateKey, slot = slot.name, scheduledMinuteOfDay = scheduledMinuteOfDay)).copy(
                scheduledMinuteOfDay = scheduledMinuteOfDay,
                status = RoutineActionStatus.SNOOZED.name,
                snoozeCount = snoozeCount,
                respondedAtMillis = System.currentTimeMillis(),
            ),
        )
    }

    suspend fun recordRoutineFeedback(
        dateKey: String,
        slot: RoutineSlot,
        status: RoutineActionStatus,
        scheduledMinuteOfDay: Int? = null,
    ) {
        ensureLoaded()
        val cfgSched = _settings.value.scheduleFor(slot)
        val targetMin = scheduledMinuteOfDay ?: cfgSched.minuteOfDay
        val nowMs = System.currentTimeMillis()
        val nowTime = LocalTime.now(ZoneId.systemDefault())
        val nowMin = nowTime.hour * 60 + nowTime.minute
        val isOnTime = status == RoutineActionStatus.COMPLETED &&
            computeCircularMinuteDiff(nowMin, targetMin) <= slot.toleranceMinutes

        val existing = db.routineLogDao().getByDateAndSlot(dateKey, slot.name)
        db.routineLogDao().upsert(
            (existing ?: RoutineLogEntity(dateKey = dateKey, slot = slot.name, scheduledMinuteOfDay = targetMin)).copy(
                scheduledMinuteOfDay = targetMin,
                status = status.name,
                respondedAtMillis = nowMs,
                onTime = isOnTime,
            ),
        )

        // Automatically expire unresponded older snoozed/pending logs & recalculate daily summary booleans
        recalculateAndQueueDailyReviewSummary(dateKey, triggeredSlot = slot)
    }

    suspend fun saveEmotionThermometer(
        dateKey: String,
        level: EnergyThermometerLevel,
        factualNote: String? = null,
    ) {
        val current = getOrCreateLocalDailyReview(dateKey)
        val updated = current.copy(
            energyLevel = level.score,
            moodEnergy = level.notionMoodOption,
            factualNote = factualNote?.trim() ?: current.factualNote,
            reviewStatus = if (current.reviewStatus == RumiNotionConstants.DAILY_STATUS_MORNING) {
                RumiNotionConstants.DAILY_STATUS_IN_PROGRESS
            } else {
                current.reviewStatus
            },
            localUpdatedAtMillis = System.currentTimeMillis(),
        )
        db.dailyReviewDao().upsert(updated)
        enqueueOutbox(OP_UPSERT_DAILY_REVIEW, dateKey)
    }

    suspend fun saveEveningReflection(
        dateKey: String,
        moodEnergy: String?,
        highlightGratitude: String,
        energyLevel: Int? = null,
        factualNote: String? = null,
    ) {
        val current = getOrCreateLocalDailyReview(dateKey)
        val mappedMood = moodEnergy ?: EnergyThermometerLevel.fromScore(energyLevel)?.notionMoodOption ?: current.moodEnergy
        val review = current.copy(
            energyLevel = energyLevel ?: current.energyLevel,
            moodEnergy = mappedMood,
            factualNote = factualNote?.trim() ?: current.factualNote,
            highlightGratitude = highlightGratitude.trim(),
            reviewStatus = RumiNotionConstants.DAILY_STATUS_DONE_EVENING,
            localUpdatedAtMillis = System.currentTimeMillis(),
        )
        db.dailyReviewDao().upsert(review)
        enqueueOutbox(OP_UPSERT_DAILY_REVIEW, dateKey)
    }

    suspend fun updateExercise(
        dateKey: String,
        exercised: Boolean,
        stepsCount: Int? = null,
        exerciseNote: String? = null,
    ) {
        val current = getOrCreateLocalDailyReview(dateKey)
        val updated = current.copy(
            exercised = exercised,
            stepsCount = stepsCount ?: current.stepsCount,
            exerciseNote = exerciseNote ?: current.exerciseNote,
            localUpdatedAtMillis = System.currentTimeMillis(),
        )
        db.dailyReviewDao().upsert(updated)
        if (updated.exercised != current.exercised || exercised) {
            enqueueOutbox(OP_UPSERT_DAILY_REVIEW, dateKey)
        }
    }

    // --- Ideas (Floating Ball -> Local + Optional Notion Inspiration Library) ---

    suspend fun addIdea(
        content: String,
        localOnly: Boolean,
        domainTag: String?,
    ) {
        val cleaned = content.trim()
        if (cleaned.isBlank()) return
        val entity = IdeaEntity(
            localId = UUID.randomUUID().toString(),
            title = cleaned.replace('\n', ' ').take(30),
            content = cleaned,
            localOnly = localOnly,
            domainTag = domainTag?.takeIf { it.isNotBlank() },
            createdAtMillis = System.currentTimeMillis(),
            syncedToNotion = false,
        )
        db.ideaDao().upsert(entity)
        if (!localOnly) {
            enqueueOutbox(OP_CREATE_IDEA, entity.localId)
        }
    }

    suspend fun deleteIdea(localId: String) {
        db.ideaDao().deleteById(localId)
        db.syncOutboxDao().deleteDuplicates(OP_CREATE_IDEA, localId)
    }

    suspend fun importKindleClippings(rawText: String): Result<Int> = withContext(Dispatchers.IO) {
        val parsed = KindleHelper.parseMyClippings(rawText)
        if (parsed.isEmpty()) {
            return@withContext Result.failure(IllegalArgumentException("未识别到有效的 Kindle 标注内容"))
        }
        val now = System.currentTimeMillis()
        parsed.take(50).forEachIndexed { idx, clip ->
            val stableId = "kindle_local_${(clip.bookTitle + "|" + clip.quoteText).hashCode().toUInt()}"
            db.ideaDao().upsert(
                IdeaEntity(
                    localId = stableId,
                    title = clip.bookTitle.take(30),
                    content = "《${clip.bookTitle}》\n${clip.quoteText}",
                    localOnly = true,
                    domainTag = "Kindle",
                    createdAtMillis = now - idx * 1000L,
                    syncedToNotion = false,
                    sourceType = "KINDLE_EXCERPT",
                    isKindleExcerpt = true,
                ),
            )
        }
        Result.success(parsed.size.coerceAtMost(50))
    }

    suspend fun importN3dsPlayLog(rawText: String, sourceLabel: String = "本地文件"): Result<N3dsPlayLogSummary> {
        val res = N3dsPlayLogParser.parse(rawText, sourceLabel = sourceLabel)
        res.onSuccess { summary ->
            withContext(Dispatchers.IO) {
                secureVault.putString(HajimiSecureVault.KEY_N3DS_PLAYLOG, json.encodeToString(summary))
            }
            _n3dsPlayLog.value = summary
        }
        return res
    }

    // --- Majula 篝火速记（本地加密 + 手机↔PC 双向增量同步） ---

    internal val majulaPhotos = db.majulaEntryDao().observePhotos().map { it.toSet() }
    internal suspend fun majulaPhoto(uuid: String): ByteArray? = db.majulaEntryDao().photo(uuid)
    internal val archive by lazy { RumiArchive(db, appContext.contentResolver) }
    val wristMoments by lazy { WristMoments(db) }

    suspend fun saveQuickMajulaEntry(
        content: String,
        title: String = "",
        tag: String = MajulaSyncEngine.DEFAULT_TAG,
        moodScore: Int = 0,
        energyScore: Int = 0,
        wellnessNote: String = "",
        photo: ByteArray? = null,
    ): String? {
        val cleaned = content.trim()
        if (cleaned.isBlank()) return null
        val now = System.currentTimeMillis()
        val uuid = UUID.randomUUID().toString()
        val entry = MajulaEntryEntity(
            uuid = uuid,
            title = title.trim().ifBlank { cleaned.replace('\n', ' ').take(24) },
            content = cleaned,
            tag = tag.trim().ifBlank { MajulaSyncEngine.DEFAULT_TAG },
            moodScore = moodScore.coerceIn(0, 5),
            energyScore = energyScore.coerceIn(0, 5),
            wellnessNote = wellnessNote.trim(),
            createdAtMillis = now,
            updatedAtMillis = now,
            deletedAtMillis = 0L,
            syncedToNotion = false,
        )
        db.withTransaction {
            db.majulaEntryDao().upsert(entry)
            if (photo != null) db.majulaEntryDao().savePhoto(MajulaPhoto(uuid, photo))
        }
        return uuid
    }

    suspend fun updateMajulaEntry(
        uuid: String,
        content: String,
        title: String = "",
        tag: String = MajulaSyncEngine.DEFAULT_TAG,
        moodScore: Int = 0,
        energyScore: Int = 0,
        wellnessNote: String = "",
        photo: ByteArray? = null,
        removePhoto: Boolean = false,
    ): Unit = db.withTransaction {
        val existing = db.majulaEntryDao().byId(uuid)
        check(existing != null && existing.deletedAtMillis == 0L) { "记录不存在或已被删除" }
        val cleaned = content.trim()
        require(cleaned.isNotBlank())
        db.majulaEntryDao().upsert(
            existing.copy(
                title = title.trim().ifBlank { cleaned.replace('\n', ' ').take(24) },
                content = cleaned,
                tag = tag.trim().ifBlank { MajulaSyncEngine.DEFAULT_TAG },
                moodScore = moodScore.coerceIn(0, 5),
                energyScore = energyScore.coerceIn(0, 5),
                wellnessNote = wellnessNote.trim(),
                updatedAtMillis = maxOf(System.currentTimeMillis(), existing.updatedAtMillis + 1),
                deletedAtMillis = 0L,
            ),
        )
        if (photo != null) db.majulaEntryDao().savePhoto(MajulaPhoto(uuid, photo))
        else if (removePhoto) db.majulaEntryDao().deletePhoto(uuid)
        Unit
    }

    suspend fun softDeleteMajulaEntry(uuid: String) = db.withTransaction {
        val now = maxOf(System.currentTimeMillis(), (db.majulaEntryDao().byId(uuid)?.updatedAtMillis ?: 0L) + 1)
        db.majulaEntryDao().softDelete(uuid, deletedAtMillis = now, updatedAtMillis = now)
        db.majulaEntryDao().deletePhoto(uuid)
    }

    /**
     * 双向增量同步：把本地全量（含墓碑）交给加密局域网通道，与 PC 合并结果落盘。
     *
     * [syncTransport] 通常由 App 层注入 `PcLinkManager::syncMajulaEntries`；
     * 首参为上次同步时间，次参为蛇形命名的 entries JSON 数组。
     */
    suspend fun syncMajulaWithPc(
        syncTransport: suspend (sinceMs: Long, entriesJson: String) -> Result<String>,
    ): Result<String> = withContext(Dispatchers.IO) {
        ensureLoaded()
        runCatching {
            val sinceMs = _settings.value.lastMajulaSyncAtMillis
            // The regular last-writer-wins endpoint must never bypass watch ownership checks.
            val localDtos = db.withTransaction {
                val wrist = db.wristDao().all().associateBy { it.id }
                db.majulaEntryDao().getAllEntries().filterNot { row ->
                    wrist[row.uuid]?.protectFromPush(row) == true
                }.map(MajulaSyncEngine::fromEntity)
            }
            val rawResponse = syncTransport(
                sinceMs,
                MajulaSyncEngine.encodeEntries(localDtos),
            ).getOrThrow()
            val response = MajulaSyncEngine.decodeResponse(rawResponse)
            check(response.ok && response.serverTs > 0L) { "电脑未保存本次同步，请检查本地仓库" }
            val (changed, deferred) = db.withTransaction {
                // The editor may have saved new data while the network request was running.
                val latest = db.majulaEntryDao().getAllEntries()
                val pending = db.wristDao().pendingIds().toHashSet()
                val ready = response.entries.filterNot { it.uuid in pending }
                val outcome = MajulaSyncEngine.merge(latest.map(MajulaSyncEngine::fromEntity), ready)
                val updates = outcome.toUpsertLocal.filter { it.uuid.isNotBlank() }.map { MajulaSyncEngine.toEntity(it) }
                if (updates.isNotEmpty()) db.majulaEntryDao().upsertAll(updates)
                updates.filter { it.deletedAtMillis > 0 }.forEach { db.majulaEntryDao().deletePhoto(it.uuid) }
                updates.size to (ready.size != response.entries.size)
            }
            if (!deferred) updateSettings { it.copy(lastMajulaSyncAtMillis = response.serverTs) }
            "已同步 $changed 条速记（含远端更新）"
        }
    }

    // --- Outbox Flush + Bidirectional Notion Sync ---

    suspend fun syncNow(pullRemote: Boolean = true): RumiSyncOutcome = syncMutex.withLock {
        ensureLoaded()
        val cfg = _settings.value
        if (!cfg.isNotionConfigured) {
            return@withLock RumiSyncOutcome(ok = true, message = "本地模式运行中（未配置 Notion Token）")
        }

        _isSyncing.value = true
        var anyFailed = false
        var lastErrMsg: String? = null
        try {
            val now = System.currentTimeMillis()
            val dueItems = db.syncOutboxDao().getDueItems(now)
            for (item in dueItems) {
                val res = processOutboxItem(item, cfg)
                if (res.isSuccess) {
                    db.syncOutboxDao().deleteById(item.id)
                } else {
                    anyFailed = true
                    lastErrMsg = res.exceptionOrNull()?.message
                    val nextAttempt = item.attemptCount + 1
                    val delaySec = (15L * (1L shl nextAttempt.coerceAtMost(5))).coerceAtMost(900L)
                    db.syncOutboxDao().markFailed(
                        id = item.id,
                        attempts = nextAttempt,
                        nextRetryAt = System.currentTimeMillis() + delaySec * 1000L,
                        error = lastErrMsg?.take(120),
                    )
                }
            }

            if (pullRemote) {
                val todayIso = LocalDate.now().toString()
                pullTodayGtdFromNotion(cfg, todayIso).onFailure { err ->
                    anyFailed = true
                    lastErrMsg = err.message
                }
                pullTodayDailyReviewFromNotion(cfg, todayIso).onFailure { err ->
                    anyFailed = true
                    lastErrMsg = err.message
                }
                pullKindleExcerptsFromNotion(cfg)
            }

            val summaryMsg = if (!anyFailed) {
                "Notion 已同步"
            } else {
                "部分同步待重试：${lastErrMsg?.take(42) ?: "请检查网络"}"
            }
            updateSettings {
                it.copy(
                    lastSyncAtMillis = System.currentTimeMillis(),
                    lastSyncMessage = summaryMsg,
                )
            }
            RumiSyncOutcome(
                ok = !anyFailed,
                message = summaryMsg,
                shouldRetryLater = anyFailed,
            )
        } finally {
            _isSyncing.value = false
        }
    }

    private suspend fun processOutboxItem(
        item: SyncOutboxEntity,
        cfg: RumiSettingsPayload,
    ): Result<Unit> {
        return when (item.opType) {
            OP_CREATE_TASK -> {
                val task = db.gtdTaskDao().getByLocalId(item.entityId) ?: return Result.success(Unit)
                if (task.notionPageId != null) {
                    // Already created remotely; update completion state instead
                    return apiClient.updateGtdTaskCompletion(cfg.notionToken, task.notionPageId, task.completed).map { edited ->
                        db.gtdTaskDao().upsert(task.copy(lastEditedTimeIso = edited ?: task.lastEditedTimeIso, pendingSync = false))
                    }
                }
                apiClient.createGtdTask(cfg.notionToken, cfg.gtdDatabaseId, task.title, task.dueDate).map { (pageId, edited) ->
                    var finalEdited = edited
                    if (task.completed) {
                        finalEdited = apiClient.updateGtdTaskCompletion(cfg.notionToken, pageId, true).getOrNull() ?: edited
                    }
                    db.gtdTaskDao().upsert(
                        task.copy(
                            notionPageId = pageId,
                            lastEditedTimeIso = finalEdited,
                            pendingSync = false,
                        ),
                    )
                }
            }

            OP_UPDATE_TASK -> {
                val task = db.gtdTaskDao().getByLocalId(item.entityId) ?: return Result.success(Unit)
                val pageId = task.notionPageId ?: return Result.success(Unit)
                apiClient.updateGtdTaskCompletion(cfg.notionToken, pageId, task.completed).map { edited ->
                    db.gtdTaskDao().upsert(
                        task.copy(
                            lastEditedTimeIso = edited ?: task.lastEditedTimeIso,
                            pendingSync = false,
                        ),
                    )
                }
            }

            OP_UPSERT_DAILY_REVIEW -> {
                val review = db.dailyReviewDao().getByDate(item.entityId) ?: return Result.success(Unit)
                apiClient.upsertDailyReview(cfg.notionToken, cfg.dailyReviewDatabaseId, review).map { (pageId, edited) ->
                    db.dailyReviewDao().upsert(
                        review.copy(
                            notionPageId = pageId,
                            lastEditedTimeIso = edited ?: review.lastEditedTimeIso,
                        ),
                    )
                }
            }

            OP_CREATE_IDEA -> {
                val idea = db.ideaDao().getById(item.entityId) ?: return Result.success(Unit)
                if (idea.localOnly || idea.syncedToNotion) return Result.success(Unit)
                apiClient.createIdeaCard(cfg.notionToken, cfg.ideasDatabaseId, idea.content, idea.domainTag).map { pageId ->
                    db.ideaDao().upsert(idea.copy(notionPageId = pageId, syncedToNotion = true))
                }
            }

            else -> Result.success(Unit)
        }
    }

    private suspend fun pullTodayGtdFromNotion(cfg: RumiSettingsPayload, todayIso: String): Result<Unit> {
        return apiClient.queryTodayGtdTasks(cfg.notionToken, cfg.gtdDatabaseId, todayIso).map { remoteList ->
            val localAll = db.gtdTaskDao().getAllSnapshot()
            val byPageId = localAll.filter { it.notionPageId != null }.associateBy { it.notionPageId!! }

            for (remote in remoteList) {
                val local = byPageId[remote.pageId]
                val remoteEditedMs = parseIsoMillis(remote.lastEditedTimeIso)
                if (local == null) {
                    db.gtdTaskDao().upsert(
                        GtdTaskEntity(
                            localId = "notion_${remote.pageId}",
                            notionPageId = remote.pageId,
                            title = remote.title,
                            completed = remote.completed,
                            status = remote.status,
                            priority = remote.priority,
                            dueDate = remote.dueDate,
                            lastEditedTimeIso = remote.lastEditedTimeIso,
                            localUpdatedAtMillis = remoteEditedMs ?: System.currentTimeMillis(),
                            pendingSync = false,
                        ),
                    )
                } else if (!local.pendingSync || (remoteEditedMs != null && remoteEditedMs > local.localUpdatedAtMillis)) {
                    // Last-write-wins using Notion last_edited_time
                    db.gtdTaskDao().upsert(
                        local.copy(
                            title = remote.title,
                            completed = remote.completed,
                            status = remote.status,
                            priority = remote.priority,
                            dueDate = remote.dueDate,
                            lastEditedTimeIso = remote.lastEditedTimeIso,
                            localUpdatedAtMillis = remoteEditedMs ?: local.localUpdatedAtMillis,
                            pendingSync = false,
                        ),
                    )
                }
            }
        }
    }

    private suspend fun pullTodayDailyReviewFromNotion(cfg: RumiSettingsPayload, todayIso: String): Result<Unit> {
        return apiClient.findDailyReviewByDate(cfg.notionToken, cfg.dailyReviewDatabaseId, todayIso).map { remote ->
            if (remote == null) return@map
            val local = db.dailyReviewDao().getByDate(todayIso)
            val remoteEditedMs = parseIsoMillis(remote.lastEditedTimeIso)
            if (local == null) {
                db.dailyReviewDao().upsert(
                    DailyReviewEntity(
                        dateKey = todayIso,
                        notionPageId = remote.pageId,
                        title = remote.title.ifBlank { RumiNotionConstants.formatDailyReviewTitle(LocalDate.parse(todayIso)) },
                        wakeEarly = remote.wakeEarly,
                        mealsRegular = remote.mealsRegular,
                        sleepOnTime = remote.sleepOnTime,
                        exercised = remote.exercised,
                        moodEnergy = remote.moodEnergy,
                        highlightGratitude = remote.highlightGratitude,
                        reviewStatus = remote.reviewStatus,
                        lastEditedTimeIso = remote.lastEditedTimeIso,
                        localUpdatedAtMillis = remoteEditedMs ?: System.currentTimeMillis(),
                    ),
                )
            } else if (remoteEditedMs != null && remoteEditedMs > local.localUpdatedAtMillis) {
                db.dailyReviewDao().upsert(
                    local.copy(
                        notionPageId = remote.pageId,
                        wakeEarly = remote.wakeEarly,
                        mealsRegular = remote.mealsRegular,
                        sleepOnTime = remote.sleepOnTime,
                        exercised = remote.exercised,
                        moodEnergy = remote.moodEnergy ?: local.moodEnergy,
                        highlightGratitude = remote.highlightGratitude.ifBlank { local.highlightGratitude },
                        reviewStatus = remote.reviewStatus,
                        lastEditedTimeIso = remote.lastEditedTimeIso,
                        localUpdatedAtMillis = remoteEditedMs,
                    ),
                )
            } else if (local.notionPageId == null) {
                db.dailyReviewDao().upsert(local.copy(notionPageId = remote.pageId))
            }
        }
    }

    private suspend fun pullKindleExcerptsFromNotion(cfg: RumiSettingsPayload) {
        apiClient.queryKindleExcerpts(cfg.notionToken, cfg.ideasDatabaseId).onSuccess { excerpts ->
            for (item in excerpts) {
                val existing = db.ideaDao().getByNotionPageId(item.pageId)
                val ts = parseIsoMillis(item.lastEditedTimeIso) ?: System.currentTimeMillis()
                if (existing == null) {
                    db.ideaDao().upsert(
                        IdeaEntity(
                            localId = "notion_kindle_${item.pageId}",
                            notionPageId = item.pageId,
                            title = item.title.take(30),
                            content = item.title,
                            localOnly = false,
                            domainTag = item.tags.firstOrNull() ?: "Kindle",
                            createdAtMillis = ts,
                            syncedToNotion = true,
                            sourceType = "KINDLE_EXCERPT",
                            isKindleExcerpt = true,
                        ),
                    )
                } else {
                    db.ideaDao().upsert(
                        existing.copy(
                            title = item.title.take(30),
                            isKindleExcerpt = true,
                            sourceType = "KINDLE_EXCERPT",
                            syncedToNotion = true,
                        ),
                    )
                }
            }
        }
    }

    private suspend fun recalculateAndQueueDailyReviewSummary(
        dateKey: String,
        triggeredSlot: RoutineSlot,
    ) {
        val logs = db.routineLogDao().getForDateSnapshot(dateKey).associateBy { it.slot }
        val wakeLog = logs[RoutineSlot.WAKE_UP.name]
        val breakfastLog = logs[RoutineSlot.BREAKFAST.name]
        val lunchLog = logs[RoutineSlot.LUNCH.name]
        val dinnerLog = logs[RoutineSlot.DINNER.name]
        val sleepLog = logs[RoutineSlot.SLEEP.name]

        val wakeEarly = wakeLog?.status == RoutineActionStatus.COMPLETED.name && wakeLog.onTime
        val mealsRegular = listOf(breakfastLog, lunchLog, dinnerLog).all {
            it?.status == RoutineActionStatus.COMPLETED.name
        }
        val sleepOnTime = sleepLog?.status == RoutineActionStatus.COMPLETED.name && sleepLog.onTime

        val current = getOrCreateLocalDailyReview(dateKey)
        val nextStatus = when {
            current.reviewStatus == RumiNotionConstants.DAILY_STATUS_DONE_EVENING -> current.reviewStatus
            triggeredSlot == RoutineSlot.WAKE_UP && wakeLog?.status == RoutineActionStatus.COMPLETED.name ->
                RumiNotionConstants.DAILY_STATUS_IN_PROGRESS
            else -> current.reviewStatus
        }

        val updated = current.copy(
            wakeEarly = wakeEarly || current.wakeEarly,
            mealsRegular = mealsRegular,
            sleepOnTime = sleepOnTime || current.sleepOnTime,
            reviewStatus = nextStatus,
            localUpdatedAtMillis = System.currentTimeMillis(),
        )
        db.dailyReviewDao().upsert(updated)
        enqueueOutbox(OP_UPSERT_DAILY_REVIEW, dateKey)
    }

    private suspend fun getOrCreateLocalDailyReview(dateKey: String): DailyReviewEntity {
        db.dailyReviewDao().getByDate(dateKey)?.let { return it }
        val parsed = runCatching { LocalDate.parse(dateKey) }.getOrElse { LocalDate.now() }
        val created = DailyReviewEntity(
            dateKey = dateKey,
            title = RumiNotionConstants.formatDailyReviewTitle(parsed),
            reviewStatus = RumiNotionConstants.DAILY_STATUS_MORNING,
            localUpdatedAtMillis = System.currentTimeMillis(),
        )
        db.dailyReviewDao().upsert(created)
        return created
    }

    private suspend fun enqueueOutbox(opType: String, entityId: String) {
        db.syncOutboxDao().deleteDuplicates(opType, entityId)
        db.syncOutboxDao().insert(
            SyncOutboxEntity(
                opType = opType,
                entityId = entityId,
                payloadJson = "{}",
                createdAtMillis = System.currentTimeMillis(),
            ),
        )
        if (_settings.value.isNotionConfigured) {
            RumiSyncScheduler.enqueueImmediate(appContext)
        }
    }

    companion object {
        private const val OP_CREATE_TASK = "CREATE_TASK"
        private const val OP_UPDATE_TASK = "UPDATE_TASK"
        private const val OP_UPSERT_DAILY_REVIEW = "UPSERT_DAILY_REVIEW"
        private const val OP_CREATE_IDEA = "CREATE_IDEA"

        @Volatile
        private var FALLBACK_INSTANCE: RumiRepository? = null

        internal fun getFallbackInstance(context: Context): RumiRepository {
            return FALLBACK_INSTANCE ?: synchronized(this) {
                FALLBACK_INSTANCE ?: RumiRepository(context.applicationContext).also { FALLBACK_INSTANCE = it }
            }
        }

        fun computeCircularMinuteDiff(minA: Int, minB: Int): Int {
            val raw = abs(minA - minB) % 1440
            return minOf(raw, 1440 - raw)
        }

        fun parseIsoMillis(iso: String?): Long? {
            if (iso.isNullOrBlank()) return null
            return runCatching { Instant.parse(iso).toEpochMilli() }.getOrNull()
        }
    }
}
