package com.starrim.andriodhajimi.feature.pclink

import com.starrim.andriodhajimi.core.state.HeartGuardNodeState
import com.starrim.andriodhajimi.core.state.LanSecurityPolicy
import com.starrim.andriodhajimi.core.state.VpsGuardSnapshot
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** VPS 节点接入方式。彻底移除 SSH / 密码 / 私钥入口，仅保留只读 HTTPS 探针。 */
enum class VpsProbeAuthMode {
    HTTPS_READONLY_PROBE,
    SSH_ED25519_READONLY;

    companion object {
        /**
         * 旧版本可能持久化过 SSH 模式，这里统一回落到只读 HTTPS 探针，保证不再要求任何私钥。
         */
        fun sanitize(raw: String?): VpsProbeAuthMode {
            val parsed = runCatching { valueOf(raw.orEmpty()) }.getOrDefault(HTTPS_READONLY_PROBE)
            return if (parsed == SSH_ED25519_READONLY) HTTPS_READONLY_PROBE else parsed
        }
    }
}

@Serializable
data class VpsNodeConfig(
    val id: String = "vps-default",
    val enabled: Boolean = false,
    val displayName: String = "VPS 节点",
    val probeMode: String = VpsProbeAuthMode.HTTPS_READONLY_PROBE.name,
    val probeUrl: String = "",
    val bearerToken: String = "",
    val hmacSecret: String = "",
    val certFingerprint: String = "",
    val trackedProcesses: List<String> = listOf("dsh-agent", "fun-bot"),
    /** 仅记录节点主机展示名，不保存任何 SSH 用户名 / 端口 / 私钥。 */
    val hostLabel: String = "",
) {
    val resolvedMode: VpsProbeAuthMode
        get() = VpsProbeAuthMode.sanitize(probeMode)

    val isConfigured: Boolean
        get() = enabled && probeUrl.isNotBlank()
}

@Serializable
data class VpsProcessPayload(
    val name: String = "",
    val alive: Boolean = false,
    @SerialName("uptime_sec")
    val uptimeSec: Long = 0L,
    /** v2：服务稳定 ID。 */
    val id: String = "",
    /** v2：服务昵称。 */
    val label: String = "",
    /** v2：图标标识（emoji 或短名）。 */
    val icon: String = "",
    /** v2：实际进程名。 */
    val process: String = "",
) {
    val displayLabel: String get() = label.ifBlank { name.ifBlank { process.ifBlank { id } } }

    val displayIcon: String get() = icon.trim().ifBlank { if (alive) "●" else "○" }
}

@Serializable
data class VpsCustomCardPayload(
    val title: String = "",
    val value: String = "",
    val status: String = "info",
) {
    val normalizedStatus: String
        get() = status.trim().lowercase().let {
            if (it in setOf("ok", "warn", "error", "info")) it else "info"
        }
}

/**
 * 旧版探针的嵌套 `system{}` 段（v1 / 早期 v2 探针会这样返回）。
 *
 * 对应字段：`system.memory.used_percent`、`system.disk.used_percent`、`system.uptime_seconds`。
 */
@Serializable
data class VpsSystemMemoryPayload(
    @SerialName("used_percent")
    val usedPercent: Float? = null,
    val percent: Float? = null,
) {
    val effectivePercent: Float? get() = usedPercent ?: percent
}

@Serializable
data class VpsSystemDiskPayload(
    @SerialName("used_percent")
    val usedPercent: Float? = null,
    val percent: Float? = null,
) {
    val effectivePercent: Float? get() = usedPercent ?: percent
}

@Serializable
data class VpsSystemPayload(
    val memory: VpsSystemMemoryPayload? = null,
    val disk: VpsSystemDiskPayload? = null,
    @SerialName("uptime_seconds")
    val uptimeSeconds: Long? = null,
    @SerialName("cpu_percent")
    val cpuPercent: Float? = null,
)

/**
 * 兼容 v1 / v2 / v3 的探针响应体。
 *
 * v1: `host / uptime_sec / load_1m / mem_pct / processes[]`
 * v2: `node_name / uptime_sec / cpu_pct / mem_pct / disk_pct / services[] / custom_cards[]`
 * v3: 在 v2 基础上追加 `security_summary`（字符串或对象），并可能把内存 / 磁盘 / 运行时长
 *     放在嵌套的 `system{}` 段中。
 */
@Serializable
data class VpsProbeJsonPayload(
    val host: String = "",
    val hostname: String = "",
    @SerialName("node_name")
    val nodeName: String = "",
    @SerialName("uptime_sec")
    val uptimeSec: Long = 0L,
    @SerialName("load_1m")
    val load1m: Float = 0f,
    @SerialName("cpu_pct")
    val cpuPct: Float? = null,
    @SerialName("mem_pct")
    val memPct: Float = 0f,
    @SerialName("disk_pct")
    val diskPct: Float = 0f,
    val processes: List<VpsProcessPayload> = emptyList(),
    val services: List<VpsProcessPayload> = emptyList(),
    @SerialName("custom_cards")
    val customCards: List<VpsCustomCardPayload> = emptyList(),
    val version: Int = 1,
    @SerialName("security_summary")
    val securitySummary: kotlinx.serialization.json.JsonElement? = null,
    val system: VpsSystemPayload? = null,
    val net: NetworkCounters? = null,
)

data class VpsLiveSnapshot(
    val reachable: Boolean = false,
    val host: String = "",
    val uptimeSec: Long = 0L,
    val load1m: Float = 0f,
    val cpuPct: Float = 0f,
    val memPct: Float = 0f,
    val diskPct: Float = 0f,
    val processes: List<VpsProcessPayload> = emptyList(),
    val services: List<VpsProcessPayload> = emptyList(),
    val customCards: List<VpsCustomCardPayload> = emptyList(),
    val latencyMs: Int? = null,
    val checkedAtMillis: Long = 0L,
    val statusMessage: String = "下拉或点击刷新按需拉取（后台零轮询）",
    val version: Int = 1,
    val net: NetworkCounters? = null,
    val trend: List<NodePoint> = emptyList(),
) {
    val displayName: String get() = host.ifBlank { "VPS" }

    /** 运行天数文本，如「运行 15 天」。 */
    val runningDays: Long get() = uptimeSec.coerceAtLeast(0L) / 86_400L

    /** 转换为守护判定所需的快照；仅当启用并绑定后才参与红心判定。 */
    fun toGuardSnapshot(nodeId: String, nodeLabel: String): VpsGuardSnapshot {
        val serviceNodes = services.map { svc ->
            HeartGuardNodeState(
                id = "${nodeId}:${svc.id.ifBlank { svc.name }}",
                label = svc.displayLabel,
                kind = "VPS",
                online = svc.alive,
                detail = if (svc.alive) {
                    if (svc.uptimeSec > 0L) "已运行 ${DeviceNodesManager.formatUptime(svc.uptimeSec)}" else "服务存活"
                } else {
                    "服务已退出"
                },
                uptimeSec = svc.uptimeSec,
            )
        }
        return VpsGuardSnapshot(
            nodeId = nodeId,
            nodeLabel = nodeLabel.ifBlank { displayName },
            reachable = reachable,
            latencyMs = latencyMs,
            uptimeSec = uptimeSec,
            services = serviceNodes,
            checkedAtMillis = checkedAtMillis,
        )
    }
}

@Serializable
data class N3dsNodeConfig(
    val enabled: Boolean = false,
    val label: String = "New 3DS LL",
    val lanIp: String = "",
    val port: Int = 5000, // Standard Luma3DS / FTPD port
) {
    val isConfigured: Boolean get() = enabled && lanIp.isNotBlank()
}

data class N3dsLiveState(
    val online: Boolean = false,
    val latencyMs: Int? = null,
    val checkedAtMillis: Long = 0L,
    val statusMessage: String = "点右侧探测一次（≤800ms 短超时，不自动重试）",
)

/**
 * VPS 自适应自动轮询的可观测状态，供首页展示「自动低耗同步中（每 20s）」与退避提示。
 */
data class VpsAutoRefreshState(
    val enabled: Boolean = true,
    val lastRefreshAtMillis: Long = 0L,
    val backoff: Boolean = false,
    val consecutiveFailures: Int = 0,
    val foregroundIntervalMs: Long = DeviceNodesManager.AUTO_REFRESH_FOREGROUND_MS,
    val backgroundIntervalMs: Long = DeviceNodesManager.AUTO_REFRESH_BACKGROUND_MS,
    val screenOffIntervalMs: Long = DeviceNodesManager.AUTO_REFRESH_SCREEN_OFF_MS,
) {
    /** 卡片上的一句话说明。 */
    val summaryText: String
        get() = when {
            !enabled -> "自动低耗同步已关闭，仅手动刷新"
            backoff -> "网络异常，已降频退避（最长 180 秒后重试）"
            else -> "自动低耗同步中（前台每 20s，息屏 180s）"
        }
}

/**
 * 多节点 VPS 配置仓库的纯 Kotlin 序列化辅助：便于 JVM 单测覆盖升级与安全清理逻辑。
 */
object VpsNodeCodec {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    /** 迁移旧版单节点配置（键名 vps_node_config_json），并剥离任何遗留 SSH 字段。 */
    fun decodeLegacy(raw: String?): List<VpsNodeConfig> {
        if (raw.isNullOrBlank()) return emptyList()
        val single = runCatching { json.decodeFromString<VpsNodeConfig>(raw) }.getOrNull()
        return if (single == null) emptyList() else listOf(sanitize(single))
    }

    fun decodeList(raw: String?): List<VpsNodeConfig> {
        if (raw.isNullOrBlank()) return emptyList()
        val list = runCatching {
            json.decodeFromString(
                kotlinx.serialization.builtins.ListSerializer(VpsNodeConfig.serializer()),
                raw,
            )
        }.getOrNull() ?: return decodeLegacy(raw)
        return list.map(::sanitize)
    }

    fun encodeList(nodes: List<VpsNodeConfig>): String =
        json.encodeToString(kotlinx.serialization.builtins.ListSerializer(VpsNodeConfig.serializer()), nodes)

    private fun sanitize(node: VpsNodeConfig): VpsNodeConfig {
        return node.copy(
            id = node.id.trim().ifBlank { "vps-${node.displayName.hashCode().toUInt()}" },
            probeMode = VpsProbeAuthMode.HTTPS_READONLY_PROBE.name,
            probeUrl = node.probeUrl.trim(),
            bearerToken = node.bearerToken.trim(),
            hmacSecret = node.hmacSecret.trim(),
            displayName = node.displayName.trim().ifBlank { "VPS 节点" },
            trackedProcesses = node.trackedProcesses.map { it.trim() }.filter { it.isNotBlank() }.distinct(),
            hostLabel = node.hostLabel.trim(),
        )
    }
}

/** VPS 探针 URI 与跨端同步 URI 的解析结果。 */
sealed interface HajimiLinkPayload {
    data class PcPair(val raw: String) : HajimiLinkPayload

    /**
     * VPS 只读探针导入：`hajimilink://vps?v=1&n=<name>&u=<url>&t=<token>&h=<optionalHmac>&fp=<optionalFp>`
     */
    data class VpsImport(
        val version: Int,
        val name: String,
        val url: String,
        val token: String,
        val hmac: String,
        val certFingerprint: String,
    ) : HajimiLinkPayload

    /**
     * 跨端配置同步：`hajimilink://sync?v=1&m=<quota|rumi|vps|nodes>&p=<base64urlJson>`
     */
    data class SyncImport(
        val version: Int,
        val module: SyncModule,
        val payloadJson: String,
    ) : HajimiLinkPayload

    /** 已知但缺失必要字段的 URI。 */
    data class Invalid(val message: String) : HajimiLinkPayload
}

enum class SyncModule(val wireName: String, val displayName: String) {
    QUOTA("quota", "AI 额度"),
    RUMI("rumi", "如蜜与 Notion"),
    VPS("vps", "VPS 节点"),
    NODES("nodes", "设备节点");

    companion object {
        fun fromWire(raw: String?): SyncModule? = entries.firstOrNull { it.wireName == raw?.trim()?.lowercase() }
    }
}

/** 跨端同步导入的可读结果。 */
data class SyncImportResult(
    val success: Boolean,
    val message: String,
)
