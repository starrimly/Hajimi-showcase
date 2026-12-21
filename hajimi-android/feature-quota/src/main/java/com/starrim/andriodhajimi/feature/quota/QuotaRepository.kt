package com.starrim.andriodhajimi.feature.quota

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

class QuotaRepository(
    context: Context,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    private val appContext = context.applicationContext
    private val crypto = QuotaVaultCrypto(appContext)
    private val ioMutex = Mutex()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val _accounts = MutableStateFlow<List<QuotaAccountConfig>>(emptyList())
    val accounts: StateFlow<List<QuotaAccountConfig>> = _accounts.asStateFlow()

    private val _settings = MutableStateFlow(QuotaRefreshSettings())
    val settings: StateFlow<QuotaRefreshSettings> = _settings.asStateFlow()

    @Volatile
    private var loaded: Boolean = false
    private var readable = true

    @Volatile
    var onSummaryChanged: (suspend () -> Unit)? = null

    init {
        scope.launch {
            ensureLoaded()
        }
    }

    suspend fun ensureLoaded() {
        if (loaded) return
        ioMutex.withLock {
            if (loaded) return
            val payload = withContext(Dispatchers.IO) {
                val raw = crypto.readDecryptedUtf8()
                if (raw.isNullOrBlank()) {
                    QuotaVaultPayload()
                } else {
                    runCatching { json.decodeFromString<QuotaVaultPayload>(raw) }
                        .getOrElse { readable = false; QuotaVaultPayload() }
                }
            }
            _accounts.value = payload.accounts
            _settings.value = payload.settings
            loaded = true
            writeSanitizedWidgetSummaryLocked(payload.accounts, payload.settings)
        }
    }

    suspend fun upsertAccount(account: QuotaAccountConfig) {
        ensureLoaded()
        ioMutex.withLock {
            val current = _accounts.value.toMutableList()
            val idx = current.indexOfFirst { it.id == account.id }
            if (idx >= 0) {
                current[idx] = account
            } else {
                current.add(account)
            }
            persistLocked(current, _settings.value)
        }
        onSummaryChanged?.invoke()
    }

    suspend fun commitProfileUpdate(
        expected: List<QuotaAccountConfig>,
        accounts: List<QuotaAccountConfig>,
        writeBoth: (String) -> Boolean,
    ): Boolean {
        ensureLoaded()
        val accepted = ioMutex.withLock {
            if (!readable || _accounts.value != expected) return@withLock false
            val payload = QuotaVaultPayload(accounts = accounts, settings = _settings.value)
            if (!writeBoth(json.encodeToString(payload))) return@withLock false
            _accounts.value = accounts
            writeSanitizedWidgetSummaryLocked(accounts, _settings.value)
            true
        }
        if (accepted) onSummaryChanged?.invoke()
        return accepted
    }

    suspend fun replaceAccountsAndSettings(
        accounts: List<QuotaAccountConfig>,
        settings: QuotaRefreshSettings,
        expected: List<QuotaAccountConfig>? = null,
    ): Boolean {
        ensureLoaded()
        ioMutex.withLock {
            if (expected != null && expected != _accounts.value) return false
            persistLocked(accounts, settings)
        }
        onSummaryChanged?.invoke()
        return true
    }

    suspend fun deleteAccount(accountId: String) {
        ensureLoaded()
        ioMutex.withLock {
            val next = _accounts.value.filterNot { it.id == accountId }
            persistLocked(next, _settings.value)
        }
        onSummaryChanged?.invoke()
    }

    suspend fun updateSettings(transform: (QuotaRefreshSettings) -> QuotaRefreshSettings) {
        ensureLoaded()
        ioMutex.withLock {
            val next = transform(_settings.value)
            persistLocked(_accounts.value, next)
        }
        onSummaryChanged?.invoke()
    }

    /** 额度烧钱采样轻量持久化：仅保存数值与时间戳，绝不含 API Key。 */
    fun burnSamplePersistence(): QuotaBurnSamplePersistence =
        FileQuotaBurnSamplePersistence(appContext.filesDir)

    private suspend fun persistLocked(
        accounts: List<QuotaAccountConfig>,
        settings: QuotaRefreshSettings,
    ) {
        val payload = QuotaVaultPayload(accounts = accounts, settings = settings)
        withContext(Dispatchers.IO) {
            val encoded = json.encodeToString(payload)
            crypto.writeEncryptedUtf8(encoded)
            writeSanitizedWidgetSummaryLocked(accounts, settings)
        }
        _accounts.value = accounts
        _settings.value = settings
    }

    private fun writeSanitizedWidgetSummaryLocked(
        accounts: List<QuotaAccountConfig>,
        settings: QuotaRefreshSettings,
    ) {
        val items = accounts.map { QuotaFormatting.buildWidgetItem(it) }
        val alertCount = items.count { it.isAlert }
        val latestUpdate = maxOf(
            settings.lastFullRefreshAtMillis,
            accounts.maxOfOrNull { it.snapshot.updatedAtMillis } ?: 0L,
        )
        val summary = QuotaWidgetSummary(
            items = items,
            alertCount = alertCount,
            updatedAtMillis = latestUpdate,
        )
        val file = File(appContext.filesDir, WIDGET_SUMMARY_FILE)
        val tmp = File(appContext.filesDir, "$WIDGET_SUMMARY_FILE.tmp")
        val content = json.encodeToString(summary)
        runCatching {
            tmp.writeText(content, Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(content, Charsets.UTF_8)
                runCatching { tmp.delete() }
            }
        }
    }

    companion object {
        const val WIDGET_SUMMARY_FILE = "quota_widget_summary.json"
        private val widgetJson = Json { ignoreUnknownKeys = true }

        fun readWidgetSummary(context: Context): QuotaWidgetSummary {
            val file = File(context.applicationContext.filesDir, WIDGET_SUMMARY_FILE)
            if (!file.exists()) return QuotaWidgetSummary()
            return runCatching {
                widgetJson.decodeFromString<QuotaWidgetSummary>(file.readText(Charsets.UTF_8))
            }.getOrDefault(QuotaWidgetSummary())
        }
    }
}
