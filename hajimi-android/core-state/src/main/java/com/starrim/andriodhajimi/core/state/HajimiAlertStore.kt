package com.starrim.andriodhajimi.core.state

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

/** 告警级别。 */
@Serializable
enum class AlertSeverity {
    ERROR,
    WARN,
    ;

    val label: String get() = if (this == ERROR) "错误" else "警告"
}

/** 告警来源模块。 */
@Serializable
enum class AlertSource {
    PC,
    VPS,
    QUOTA,
    SECURITY,
    ;

    val label: String
        get() = when (this) {
            PC -> "电脑"
            VPS -> "VPS 节点"
            QUOTA -> "AI 额度"
            SECURITY -> "安全"
        }
}

/**
 * 一条本地持久化告警记录。
 *
 * 仅保存可读的标题、原因与去重键，绝不写入任何 Token、密钥或真实地址凭据。
 */
@Serializable
data class HajimiAlertRecord(
    val id: String,
    val timestampMillis: Long,
    val severity: AlertSeverity,
    val source: AlertSource,
    val title: String,
    val message: String,
    val dedupKey: String,
    val acknowledged: Boolean = false,
    val active: Boolean = true,
    // Dismissing a continuing condition is distinct from observing its recovery.
    val dismissedWhileActive: Boolean = false,
) {
    val isConnectionAlert: Boolean
        get() = source == AlertSource.PC && (dedupKey == "pc:offline" || dedupKey == "pc:auth")

    val isTestNotification: Boolean
        get() = dedupKey == "test:notification" || dedupKey == "remote:test"

    internal fun dismissed(): HajimiAlertRecord = copy(
        active = false, acknowledged = true,
        // Only pollers with an explicit recovery event can clear this marker.
        dismissedWhileActive = isConnectionAlert || dedupKey.startsWith("pc:process:") ||
            dedupKey.startsWith("vps:") || (dedupKey.startsWith("quota:") && !dedupKey.startsWith("quota:burn:")),
    )
}

/** Compare consecutive unread snapshots. An older row resurfacing after dismissal must not ring. */
class AlertNotificationCursor(initial: List<HajimiAlertRecord>) {
    private var previous = initial.filter { it.active && !it.acknowledged }

    /** Missing key means unchanged, null cancels a category and a record announces a new revision. */
    fun advance(active: List<HajimiAlertRecord>): Map<AlertKind, HajimiAlertRecord?> {
        val current = active.filter { it.active && !it.acknowledged }
        val changes = mutableMapOf<AlertKind, HajimiAlertRecord?>()
        for (kind in AlertKind.entries) {
            val old = previous.firstOrNull { AlertKind.of(it) == kind }
            val next = current.firstOrNull { AlertKind.of(it) == kind }
            if (next == old) continue
            changes[kind] = next?.takeUnless { it in previous }
        }
        previous = current
        return changes
    }
}

/** 告警记录落盘接口，测试可注入内存实现。 */
interface HajimiAlertPersistence {
    fun read(): String?
    fun write(text: String)
}

/** 纯函数编解码器，便于 JVM 单测覆盖持久化结构。 */
object HajimiAlertCodec {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    const val MAX_RECORDS = 200

    @Serializable
    private data class Envelope(
        val version: Int = 1,
        val alerts: List<HajimiAlertRecord> = emptyList(),
    )

    fun encode(records: List<HajimiAlertRecord>): String =
        json.encodeToString(Envelope(alerts = records.take(MAX_RECORDS)))

    fun decode(raw: String?): List<HajimiAlertRecord> {
        if (raw.isNullOrBlank()) return emptyList()
        val envelope = runCatching { json.decodeFromString<Envelope>(raw) }.getOrNull() ?: return emptyList()
        return envelope.alerts
            .filter { it.id.isNotBlank() && it.title.isNotBlank() && it.dedupKey.isNotBlank() }
            .sortedByDescending { it.timestampMillis }
            .take(MAX_RECORDS)
    }
}

/** 基于应用私有目录的 JSON 持久化（加密迁移旧记录）。 */
class FileHajimiAlertPersistence(private val filesDir: File, private val vault: HajimiSecureVault? = null) : HajimiAlertPersistence {
    override fun read(): String? {
        vault?.getString(FILE_NAME)?.let { return it }
        val file = File(filesDir, FILE_NAME)
        if (!file.exists()) return null
        val raw = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return null
        if (vault != null && raw.isNotBlank()) write(raw)
        return raw
    }

    override fun write(text: String) {
        runCatching {
            val file = File(filesDir, FILE_NAME)
            if (vault != null) {
                if (vault.commitString(FILE_NAME, text)) file.delete()
                return
            }
            val tmp = File(filesDir, "$FILE_NAME.tmp")
            tmp.writeText(text, Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(text, Charsets.UTF_8)
                runCatching { tmp.delete() }
            }
        }
    }

    companion object {
        const val FILE_NAME = "hajimi_alerts.json"
    }
}

/**
 * 本地告警单一出口：所有真实异常都经 [postAlert] 写入，UI 只读 [alerts] / [activeAlerts]。
 *
 * - 同一 `dedupKey` 的未关闭告警只更新时间戳与文案，不刷屏、不新增条目。
 * - 仅保留最近 [HajimiAlertCodec.MAX_RECORDS] 条，避免无限增长。
 * - 记录落盘在独立 JSON 文件，绝不含密钥 / Token。
 */
class HajimiAlertStore(
    private val persistence: HajimiAlertPersistence,
    private val scope: CoroutineScope,
    private val nowProvider: () -> Long = System::currentTimeMillis,
) {
    var onLocalRead: ((String) -> Unit)? = null

    private val _alerts = MutableStateFlow(loadFromDisk())
    val alerts: StateFlow<List<HajimiAlertRecord>> = _alerts.asStateFlow()

    private val _activeAlerts = MutableStateFlow(_alerts.value.filter { it.active })
    val activeAlerts: StateFlow<List<HajimiAlertRecord>> = _activeAlerts.asStateFlow()

    private val _unreadCount = MutableStateFlow(_alerts.value.count { it.active && !it.acknowledged })
    val unreadCount: StateFlow<Int> = _unreadCount.asStateFlow()

    private fun loadFromDisk(): List<HajimiAlertRecord> {
        return HajimiAlertCodec.decode(persistence.read())
    }

    /**
     * 写入一条告警；返回落库后的记录（同类未关闭记录会沿用原 id）。
     */
    @Synchronized
    fun postAlert(
        severity: AlertSeverity,
        source: AlertSource,
        title: String,
        message: String,
        dedupKey: String,
        timestampMillis: Long = nowProvider(),
    ): HajimiAlertRecord {
        val safeTitle = title.trim().ifBlank { "${source.label}异常" }
        val safeMessage = message.trim()
        val key = dedupKey.trim().ifBlank { "${source.name}:${safeTitle.take(24)}" }
        val current = _alerts.value
        // 同 dedupKey 的历史记录（无论是否已被手动关闭）都复用同一条，
        // 避免「关闭 -> 再次触发」不断膨胀列表；已在本次重新触发时复活为待处理。
        val existing = current.firstOrNull { it.dedupKey == key }

        if (existing != null && (existing.active || existing.dismissedWhileActive) &&
            existing.severity == severity && existing.title == safeTitle &&
            existing.message == safeMessage && !existing.isTestNotification) return existing
        val record = if (existing != null) {
            existing.copy(
                // Multiple test taps, or recovery and recurrence, can share a clock tick.
                timestampMillis = if (timestampMillis <= existing.timestampMillis && existing.timestampMillis < Long.MAX_VALUE)
                    existing.timestampMillis + 1 else timestampMillis,
                severity = severity,
                source = source,
                title = safeTitle,
                message = safeMessage,
                acknowledged = false,
                active = true,
                dismissedWhileActive = false,
            )
        } else {
            HajimiAlertRecord(
                id = UUID.randomUUID().toString(),
                timestampMillis = timestampMillis,
                severity = severity,
                source = source,
                title = safeTitle,
                message = safeMessage,
                dedupKey = key,
                acknowledged = false,
                active = true,
            )
        }

        // For equal timestamps stable sorting keeps the latest arrival first.
        val next = listOf(record) + current.filterNot { it.id == record.id }
        apply(next)
        return record
    }

    /** Connection recovery closes only connection alerts, retaining history and unrelated failures. */
    @Synchronized
    fun resolvePcConnectionAlerts() {
        resolveWhere { it.isConnectionAlert }
    }

    @Synchronized
    fun resolveWhere(predicate: (HajimiAlertRecord) -> Boolean) {
        val current = _alerts.value
        val next = current.map {
            if ((it.active || it.dismissedWhileActive) && predicate(it))
                it.copy(active = false, acknowledged = true, dismissedWhileActive = false)
            else it
        }
        if (next != current) apply(next)
    }

    @Synchronized
    fun acknowledgeRemote(key: String, timestamp: Long) {
        if (timestamp > nowProvider() + 60_000L) return
        val current = _alerts.value
        val next = current.map {
            if (it.active && it.dedupKey == key && it.timestampMillis <= timestamp) it.dismissed() else it
        }
        if (next != current) apply(next)
    }

    /** 手动关闭（已知晓）单条告警。 */
    @Synchronized
    fun dismissAlert(id: String, expectedTimestamp: Long? = null) {
        val current = _alerts.value
        val item = current.firstOrNull { it.id == id && it.active } ?: return
        if (expectedTimestamp != null && item.timestampMillis != expectedTimestamp) return
        apply(current.map { if (it.id == id) it.dismissed() else it })
        if (!item.acknowledged) onLocalRead?.invoke(item.dedupKey)
    }

    /** 一键全部标记为已读（保留记录，便于回看）。 */
    @Synchronized
    fun markAllRead() {
        val current = _alerts.value
        if (current.none { !it.acknowledged }) return
        apply(current.map { it.copy(acknowledged = true) })
        current.filter { it.active && !it.acknowledged }.forEach { onLocalRead?.invoke(it.dedupKey) }
    }

    /** 清空全部记录与持久化文件内容。 */
    @Synchronized
    fun clearAll() {
        apply(emptyList())
    }

    /** 当前是否有用户尚未关闭的告警。 */
    fun hasActiveAlert(): Boolean = _activeAlerts.value.isNotEmpty()

    private val writeLock = Any()

    private fun apply(next: List<HajimiAlertRecord>) {
        val normalized = next
            .sortedByDescending { it.timestampMillis }
            .take(HajimiAlertCodec.MAX_RECORDS)
        _alerts.value = normalized
        _activeAlerts.value = normalized.filter { it.active }
        _unreadCount.value = normalized.count { it.active && !it.acknowledged }
        val encoded = HajimiAlertCodec.encode(normalized)
        // 由调用方注入的 scope 决定调度器（生产环境为 IO scope，测试可注入 Unconfined）。
        scope.launch {
            synchronized(writeLock) {
                if (_alerts.value == normalized) persistence.write(encoded)
            }
        }
    }

    companion object {
        fun create(context: Context, scope: CoroutineScope): HajimiAlertStore {
            return HajimiAlertStore(
                persistence = FileHajimiAlertPersistence(context.applicationContext.filesDir, HajimiSecureVault.getInstance(context)),
                // 生产环境统一走 IO 调度器，避免文件写盘阻塞主线程。
                scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            )
        }
    }
}
