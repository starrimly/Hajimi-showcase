package com.starrim.andriodhajimi.feature.pclink

import com.starrim.andriodhajimi.core.state.ConnectionPhase
import com.starrim.andriodhajimi.core.state.PcConnectionConfig
import com.starrim.andriodhajimi.core.state.PcLiveState
import com.starrim.andriodhajimi.core.state.PulseSemantics
import com.starrim.andriodhajimi.core.state.WatchedProcessInfo
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URLDecoder

@Serializable
data class PcStatusPayload(
    val type: String = "status",
    @SerialName("protocol_version")
    val protocolVersion: Int = 1,
    @SerialName("host_name")
    val hostName: String = "",
    val timestamp: Double = 0.0,
    @SerialName("cpu_percent")
    val cpuPercent: Float = 0f,
    @SerialName("memory_percent")
    val memoryPercent: Float = 0f,
    @SerialName("uptime_sec")
    val uptimeSec: Long = 0L,
    @SerialName("watched_processes")
    val watchedProcesses: List<WatchedProcessInfo> = emptyList(),
    @SerialName("all_healthy")
    val allHealthy: Boolean = true,
    val reason: String = "",
    // Protocol v3 可选字段：服务端下发的五态语义脉搏；旧版电脑端缺失时保持 null。
    @SerialName("pulse_state")
    val pulseState: String? = null,
    @SerialName("battery_percent") val batteryPercent: Int? = null,
    @SerialName("battery_charging") val batteryCharging: Boolean? = null,
    @SerialName("user_active") val userActive: Boolean? = null,
) {
    /** 容错映射到强类型五态；未知或缺失时返回 null，由本机继续自行判定。 */
    val pulseSemantics: PulseSemantics?
        get() = PulseSemantics.fromWireName(pulseState)
}

@Serializable
data class WsPongPayload(
    val type: String = "",
    @SerialName("client_ts")
    val clientTs: Long? = null,
)

@Serializable
data class UpdateProcessesRequest(
    val processes: List<String>,
)

/**
 * `GET /api/processes/running` 的响应体。
 *
 * 兼容三种形态，全部统一折算为去重排序后的进程名列表：
 * - `{"processes": ["chrome.exe", "Code.exe"]}`
 * - `{"processes": [{"name": "chrome.exe"}, {"process_name": "Code.exe"}]}`
 * - 直接返回 `["chrome.exe", "Code.exe"]`
 */
@Serializable
data class RunningProcessesResponse(
    val processes: List<RunningProcessItem> = emptyList(),
    val total: Int = 0,
)

@Serializable
data class RunningProcessItem(
    val name: String = "",
    @SerialName("process_name")
    val processName: String = "",
    @SerialName("pid_count")
    val pidCount: Int = 0,
) {
    val effectiveName: String get() = name.ifBlank { processName }
}

/** 运行中进程列表的纯函数式归一化，便于 JVM 单测覆盖三种响应形态。 */
object RunningProcessCodec {

    private const val MAX_PROCESS_NAME = 128
    private const val MAX_PROCESS_COUNT = 500

    private val json = Json { ignoreUnknownKeys = true }

    fun parse(body: String): Result<List<String>> = runCatching {
        normalize(decode(body))
    }

    private fun decode(body: String): List<String> {
        val element = json.parseToJsonElement(body)
        return when (element) {
            is kotlinx.serialization.json.JsonArray -> element.mapNotNull { entry -> nameOf(entry) }

            is kotlinx.serialization.json.JsonObject -> {
                // 兼容 data / result 包一层的形式
                val container = (element["data"] as? kotlinx.serialization.json.JsonObject) ?: element
                val arr = container["processes"] as? kotlinx.serialization.json.JsonArray
                    ?: element["processes"] as? kotlinx.serialization.json.JsonArray
                    ?: throw IllegalArgumentException("电脑返回的进程列表缺少 processes 字段")
                arr.mapNotNull { entry -> nameOf(entry) }
            }

            else -> throw IllegalArgumentException("电脑返回的进程列表格式无法识别")
        }
    }

    private fun nameOf(entry: kotlinx.serialization.json.JsonElement): String? {
        val prim = runCatching { entry.jsonPrimitive }.getOrNull()
        if (prim != null) return prim.content
        return runCatching {
            val obj = entry.jsonObject
            obj["name"]?.jsonPrimitive?.content
                ?: obj["process_name"]?.jsonPrimitive?.content
        }.getOrNull()
    }

    fun normalize(rawNames: List<String>): List<String> {
        return rawNames.asSequence()
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .map { it.take(MAX_PROCESS_NAME) }
            .distinctBy { it.lowercase() }
            .take(MAX_PROCESS_COUNT)
            .sortedBy { it.lowercase() }
            .toList()
    }

    /**
     * 合并已监控进程与本次勾选结果：保留用户勾选项，去重后仍按字母序输出，
     * 确保 `PUT /api/config/processes` 的载荷稳定可预期。
     */
    fun mergeSelection(
        currentlyWatched: List<String>,
        selected: Collection<String>,
        keepUnselectedExisting: Boolean,
    ): List<String> {
        val base = if (keepUnselectedExisting) currentlyWatched else emptyList()
        return normalize(base + selected)
    }
}

@Serializable
data class PairCodeRequest(
    val code: String,
    @SerialName("client_name")
    val clientName: String = "Hajimi Android",
)

@Serializable
data class PairTokenExchangeRequest(
    @SerialName("pair_token")
    val pairToken: String,
    @SerialName("client_name")
    val clientName: String = "Hajimi Android",
)

@Serializable
data class PairCodeResponse(
    val token: String = "",
    @SerialName("shared_key")
    val sharedKey: String = "",
    @SerialName("host_name")
    val hostName: String = "",
    val port: Int = 8765,
    val tls: Boolean = false,
    @SerialName("cert_fingerprint")
    val certFingerprint: String = "",
    val hosts: List<String> = emptyList(),
) {
    val effectiveSharedKey: String
        get() = sharedKey.trim().ifBlank { token.trim() }
}

data class DiscoveredPc(
    val serviceName: String,
    val hostName: String,
    val ipAddress: String,
    val port: Int,
    val useTls: Boolean = false,
    val certFingerprint: String = "",
)

data class ParsedQrPairPayload(
    val protocolVersion: Int = 1,
    val deviceName: String,
    val port: Int,
    val token: String,
    val oneTimePairToken: String = "",
    val useTls: Boolean = false,
    val certFingerprint: String = "",
    val hosts: List<String>,
) {
    companion object {
        fun parse(raw: String): Result<ParsedQrPairPayload> = runCatching {
            val trimmed = raw.trim()
            require(trimmed.startsWith("hajimilink://pair", ignoreCase = true)) {
                "不是有效的 Hajimi 配对二维码，请扫描电脑端 Hajimi Desktop 主界面的二维码"
            }

            val query = trimmed.substringAfter('?', missingDelimiterValue = "")
            val params = parseQueryParams(query)

            val version = params["v"]?.toIntOrNull() ?: 1
            val directToken = params["t"].orEmpty().trim()
            val oneTimeToken = params["pt"].orEmpty().trim()
            val tlsFlag = params["tls"]?.trim()
            val useTls = tlsFlag == "1" || tlsFlag.equals("true", ignoreCase = true)
            val certFp = PinnedLanTlsFactory.normalizeFingerprint(params["fp"].orEmpty())
            val port = params["p"]?.toIntOrNull()?.coerceIn(1, 65535) ?: 8765
            val name = params["n"].orEmpty().trim()
            val hosts = params["h"]
                .orEmpty()
                .split(',')
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .distinct()

            require(hosts.isNotEmpty()) { "二维码缺少可用电脑地址" }
            if (useTls) {
                require(PinnedLanTlsFactory.isValidSha256Hex(certFp)) {
                    "加密配对二维码缺少有效证书指纹（fp），请在电脑端刷新二维码后重试"
                }
            }
            require(oneTimeToken.isNotBlank() || directToken.isNotBlank()) {
                "二维码缺少配对凭证，请刷新电脑端二维码后重试"
            }

            ParsedQrPairPayload(
                protocolVersion = if (oneTimeToken.isNotBlank() || useTls || version >= 2) 2 else 1,
                deviceName = name.ifBlank { hosts.first() },
                port = port,
                token = directToken,
                oneTimePairToken = oneTimeToken,
                useTls = useTls,
                certFingerprint = certFp,
                hosts = hosts,
            )
        }

        private fun parseQueryParams(query: String): Map<String, String> {
            if (query.isBlank()) return emptyMap()
            val map = LinkedHashMap<String, String>()
            query.split('&').forEach { pair ->
                if (pair.isBlank()) return@forEach
                val idx = pair.indexOf('=')
                val rawKey = if (idx >= 0) pair.substring(0, idx) else pair
                val rawVal = if (idx >= 0) pair.substring(idx + 1) else ""
                val key = runCatching { URLDecoder.decode(rawKey, "UTF-8") }.getOrDefault(rawKey)
                val value = runCatching { URLDecoder.decode(rawVal, "UTF-8") }.getOrDefault(rawVal)
                if (key.isNotBlank()) {
                    map[key] = value
                }
            }
            return map
        }
    }
}

object PcTroubleshooting {

    fun friendlyNetworkError(raw: String?): String {
        val msg = raw.orEmpty().lowercase()
        return when {
            msg.contains("证书") || msg.contains("certificate") || msg.contains("sslhandshake") ->
                "桌面端证书指纹与绑定记录不一致：若已重装 Hajimi Desktop，请重新扫码配对。"
            msg.contains("econnrefused") || msg.contains("failed to connect") ->
                "请打开电脑上的 Hajimi，并检查两台设备是否在同一网络。"
            msg.contains("timeout") || msg.contains("timed out") ->
                "连接超时，请确认两端网络可达，电脑端显示的端口已允许连接。"
            msg.contains("enetunreach") || msg.contains("ehostunreach") || msg.contains("unknownhost") ->
                "当前网络无法访问该电脑地址：请检查手机 Wi-Fi 是否开启，系统将自动通过局域网发现电脑最新 IP。"
            msg.contains("401") || msg.contains("token") || msg.contains("403") ->
                "配对凭证已失效：请点击下方「扫码配对」或输入电脑上的 6 位配对码重新配对。"
            else ->
                "连接中断：请确认电脑端 Hajimi Desktop 正在运行且网络畅通，系统会自动发现并重连。"
        }
    }

    fun buildAdvice(config: PcConnectionConfig, live: PcLiveState): String? {
        if (config.host.isBlank() || config.token.isBlank()) {
            return "尚未配对电脑：打开电脑端 Hajimi Desktop，点击「扫码配对」或输入 6 位配对码即可加密绑定。"
        }
        if (!config.enabled) {
            return "电脑联动当前已暂停，点击下方主按钮即可立即恢复连接。"
        }
        return when (live.phase) {
            ConnectionPhase.AUTH_ERROR ->
                "配对凭证不匹配：请点击「扫码配对」或输入电脑端新的 6 位配对码重新绑定。"
            ConnectionPhase.DISCONNECTED ->
                live.lastError ?: "无法连接到 ${config.deviceName.ifBlank { config.host }}：请确认电脑端 Hajimi Desktop 在运行且处于同一网络。"
            ConnectionPhase.CONNECTED -> {
                if (!live.allHealthy) {
                    val deadNames = live.watchedProcesses.filter { !it.alive }.joinToString("、") { it.name }
                    if (deadNames.isNotBlank()) {
                        "监控的进程 $deadNames 已退出，重新启动后会自动恢复。"
                    } else {
                        live.lastHealthyReason.ifBlank { "受监控进程已退出，请检查电脑端程序状态。" }
                    }
                } else {
                    null
                }
            }
            ConnectionPhase.CONNECTING, ConnectionPhase.IDLE -> null
        }
    }
}
