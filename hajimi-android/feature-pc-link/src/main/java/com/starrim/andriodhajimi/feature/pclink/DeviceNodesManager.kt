package com.starrim.andriodhajimi.feature.pclink

import android.content.Context
import android.os.SystemClock
import com.starrim.andriodhajimi.core.state.HajimiSecureVault
import com.starrim.andriodhajimi.core.state.HajimiStateRepository
import com.starrim.andriodhajimi.core.state.HeartGuardSourceMode
import com.starrim.andriodhajimi.core.state.LanSecurityPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 个人节点统一管理（多 VPS 只读探针 + New 3DS LL 局域网像素灯）。
 *
 * 安全边界：
 * - 彻底移除 SSH / 密码 / 私钥入口，仅保留只读 HTTPS 探针（私网可豁免明文 HTTP）。
 * - 所有地址、Bearer Token 与 HMAC 密钥只存 [HajimiSecureVault]（Keystore AES-256-GCM）。
 * - 后台不常驻轮询，仅低频退避与手动刷新。
 */
class DeviceNodesManager internal constructor(
    context: Context,
    private val httpClient: OkHttpClient,
) {
    constructor(context: Context) : this(context, defaultProbeHttpClient())

    private val appContext = context.applicationContext
    private val vault = HajimiSecureVault.getInstance(appContext)
    private val vpsMutex = Mutex()
    private val n3dsMutex = Mutex()

    private var autoRefreshJob: Job? = null
    private var autoRefreshScope: CoroutineScope? = null
    private var autoRefreshRepository: HajimiStateRepository? = null

    @Volatile
    private var lastProbeFailed: Boolean = false

    @Volatile
    private var consecutiveFailures: Int = 0

    @Volatile
    private var lastRefreshAtMillis: Long = 0L

    private val _vpsNodes = MutableStateFlow(loadVpsNodes())
    val vpsNodes: StateFlow<List<VpsNodeConfig>> = _vpsNodes.asStateFlow()

    /** 兼容旧调用方：始终暴露首个节点。 */
    @Deprecated("请改用 vpsNodes（多节点）", ReplaceWith("vpsNodes"))
    val vpsConfig: StateFlow<List<VpsNodeConfig>> get() = vpsNodes

    private val _vpsLiveById = MutableStateFlow<Map<String, VpsLiveSnapshot>>(emptyMap())
    val vpsLiveById: StateFlow<Map<String, VpsLiveSnapshot>> = _vpsLiveById.asStateFlow()

    private val _vpsBusy = MutableStateFlow(false)
    val vpsBusy: StateFlow<Boolean> = _vpsBusy.asStateFlow()

    private val _n3dsConfig = MutableStateFlow(loadN3dsConfig())
    val n3dsConfig: StateFlow<N3dsNodeConfig> = _n3dsConfig.asStateFlow()

    private val _n3dsLive = MutableStateFlow(N3dsLiveState())
    val n3dsLive: StateFlow<N3dsLiveState> = _n3dsLive.asStateFlow()

    private val _n3dsBusy = MutableStateFlow(false)
    val n3dsBusy: StateFlow<Boolean> = _n3dsBusy.asStateFlow()

    fun snapshotOf(nodeId: String): VpsLiveSnapshot {
        return _vpsLiveById.value[nodeId] ?: VpsLiveSnapshot()
    }

    /** 保存单个节点（新增或更新），返回保存后的节点列表。 */
    suspend fun saveVpsNode(config: VpsNodeConfig): Result<List<VpsNodeConfig>> = withContext(Dispatchers.IO) {
        if (config.isConfigured) {
            val checked = LanSecurityPolicy.validateProbeEndpoint(config.probeUrl)
            if (checked.isFailure) {
                return@withContext Result.failure(checked.exceptionOrNull() ?: SecurityException("探针地址不符合安全策略"))
            }
            if (config.bearerToken.isBlank() && config.hmacSecret.isBlank()) {
                return@withContext Result.failure(
                    IllegalArgumentException("请填写只读 Bearer Token 或 HMAC 密钥，探针不接受匿名访问"),
                )
            }
        }
        val cleaned = config.copy(
            probeMode = VpsProbeAuthMode.HTTPS_READONLY_PROBE.name,
            displayName = config.displayName.trim().ifBlank { "VPS 节点" },
            probeUrl = config.probeUrl.trim(),
            bearerToken = config.bearerToken.trim(),
            hmacSecret = config.hmacSecret.trim(),
            certFingerprint = PinnedLanTlsFactory.normalizeFingerprint(config.certFingerprint),
            trackedProcesses = config.trackedProcesses.map { it.trim() }.filter { it.isNotBlank() }.distinct(),
            hostLabel = config.hostLabel.trim(),
        )
        val current = _vpsNodes.value
        val next = if (current.any { it.id == cleaned.id }) {
            current.map { if (it.id == cleaned.id) cleaned else it }
        } else {
            current + cleaned
        }
        if (!persistNodes(current, next)) return@withContext Result.failure(
            IllegalStateException("节点已变更或保存失败，请重试"))
        Result.success(next)
    }

    suspend fun removeVpsNode(nodeId: String): List<VpsNodeConfig> = withContext(Dispatchers.IO) {
        val current = _vpsNodes.value
        val next = current.filterNot { it.id == nodeId }
        if (!persistNodes(current, next)) return@withContext _vpsNodes.value
        _vpsLiveById.value = _vpsLiveById.value - nodeId
        next
    }

    /** 旧入口兼容：等价于保存单个节点。 */
    suspend fun saveVpsConfig(config: VpsNodeConfig): Result<List<VpsNodeConfig>> = saveVpsNode(config)

    @Synchronized
    fun commitProfileUpdate(expected: List<VpsNodeConfig>, nodes: List<VpsNodeConfig>, quotaPayload: String): Boolean {
        if (_vpsNodes.value != expected) return false
        val raw = vault.getString(HajimiSecureVault.KEY_VPS_NODES_JSON)
        if (raw != null && VpsNodeCodec.decodeList(raw).isEmpty() && raw.trim() != "[]") return false
        if (!vault.commitProfiles(quotaPayload, VpsNodeCodec.encodeList(nodes))) return false
        _vpsNodes.value = nodes
        val unchanged = nodes.filter { it in expected }.map { it.id }.toSet()
        _vpsLiveById.update { it.filterKeys { id -> id in unchanged } }
        return true
    }

    @Synchronized
    private fun persistNodes(expected: List<VpsNodeConfig>, nodes: List<VpsNodeConfig>): Boolean {
        if (_vpsNodes.value != expected || !vault.commitString(
                HajimiSecureVault.KEY_VPS_NODES_JSON, VpsNodeCodec.encodeList(nodes))) return false
        _vpsNodes.value = nodes
        // 清理旧版单节点键，避免陈旧凭据残留
        vault.remove(HajimiSecureVault.KEY_VPS_CONFIG)
        vault.remove(HajimiSecureVault.KEY_VPS_SSH_ED25519_KEY)
        return true
    }

    suspend fun refreshVpsOnHomeOpenIfStale() {
        val configured = _vpsNodes.value.filter { it.isConfigured }
        if (configured.isEmpty()) return
        val now = System.currentTimeMillis()
        val stale = configured.filter { node ->
            val live = _vpsLiveById.value[node.id]
            live == null || now - live.checkedAtMillis >= HOME_OPEN_STALE_MS
        }
        if (stale.isEmpty()) return
        refreshVpsNow(nodeIds = stale.map { it.id }.toSet())
    }

    /** 刷新全部或指定节点。采用低频退避，避免网络抖动时反复请求。 */
    suspend fun refreshVpsNow(nodeIds: Set<String>? = null): Map<String, VpsLiveSnapshot> {
        return refreshVpsInternal(nodeIds = nodeIds, silent = false)
    }

    /**
     * 静默刷新：供自适应自动轮询使用。
     *
     * 关键行为：**绝不**把 [vpsBusy] 置为 true（否则首页会闪出加载圈），也不会清空
     * [_vpsLiveById] 中的旧快照，数字 / 进度条 / 服务状态点全部就地平滑更新，零闪烁。
     */
    suspend fun refreshVpsSilently(nodeIds: Set<String>? = null): Map<String, VpsLiveSnapshot> {
        return refreshVpsInternal(nodeIds = nodeIds, silent = true)
    }

    private suspend fun refreshVpsInternal(
        nodeIds: Set<String>?,
        silent: Boolean,
    ): Map<String, VpsLiveSnapshot> = vpsMutex.withLock {
        val targets = _vpsNodes.value.filter { it.isConfigured && (nodeIds == null || it.id in nodeIds) }
        if (targets.isEmpty()) {
            if (!silent) _vpsLiveById.value = emptyMap()
            lastProbeFailed = false
            return@withLock emptyMap()
        }
        if (!silent) _vpsBusy.value = true
        try {
            val result = LinkedHashMap<String, VpsLiveSnapshot>()
            for (node in targets) {
                val snap = withContext(Dispatchers.IO) { executeReadOnlyProbe(node) }
                result[node.id] = NodeTrends.advance(_vpsLiveById.value[node.id]?.trend.orEmpty(), snap)
                if (result.size < targets.size) {
                    delay(PROBE_INTERVAL_MS)
                }
            }
            synchronized(this@DeviceNodesManager) {
                val current = _vpsNodes.value
                result.keys.retainAll(targets.filter { it in current }.map { it.id }.toSet())
                _vpsLiveById.value = _vpsLiveById.value + result
            }
            lastProbeFailed = result.values.none { it.reachable }
            lastRefreshAtMillis = System.currentTimeMillis()
            result
        } finally {
            if (!silent) _vpsBusy.value = false
        }
    }

    /** 单节点刷新，供卡片内手动按钮使用。 */
    suspend fun refreshVpsNode(nodeId: String): VpsLiveSnapshot? {
        return refreshVpsNow(setOf(nodeId))[nodeId]
    }

    /** 自动轮询状态：最近一次静默刷新时间与是否处于网络异常退避。 */
    private val _autoRefreshState = MutableStateFlow(VpsAutoRefreshState())
    val autoRefreshState: StateFlow<VpsAutoRefreshState> = _autoRefreshState.asStateFlow()

    /** 是否已启动自适应自动低耗轮询器（幂等）。 */
    fun isAutoRefreshRunning(): Boolean = autoRefreshJob != null

    /** 用户可在卡片上关闭自动同步，关闭后立即停止后台轮询。 */
    fun setAutoRefreshEnabled(enabled: Boolean) {
        _autoRefreshState.update { it.copy(enabled = enabled) }
        val job = autoRefreshJob
        if (!enabled) {
            job?.cancel()
            autoRefreshJob = null
        } else if (job == null) {
            startAutoRefresh(scope = autoRefreshScope ?: return, repository = autoRefreshRepository ?: return)
        }
    }

    /**
     * 低耗自适应自动轮询器（幂等，可在 Application.onCreate 直接调用）。
     *
     * 节奏：
     * - 前台查看首页：20 秒；
     * - 后台亮屏且守护源为 VPS_ONLY / COMBINED：30 秒；
     * - 息屏：180 秒（3 分钟）；
     * - 网络异常：指数退避，上限 180 秒。
     *
     * 全程走 [refreshVpsSilently]：不闪加载圈、不清空旧数据，并把结果同步回
     * `repository.updateVpsGuards(...)`，让红心判定与首页明细共用同一份数据。
     */
    fun startAutoRefresh(scope: CoroutineScope, repository: HajimiStateRepository) {
        autoRefreshScope = scope
        autoRefreshRepository = repository
        if (autoRefreshJob?.isActive == true) return
        autoRefreshJob = scope.launch {
            while (isActive) {
                val state = _autoRefreshState.value
                if (!state.enabled) {
                    delay(AUTO_REFRESH_BACKGROUND_MS)
                    continue
                }
                val nodes = _vpsNodes.value.filter { it.isConfigured }
                if (nodes.isEmpty()) {
                    delay(AUTO_REFRESH_BACKGROUND_MS)
                    continue
                }
                val interval = resolveAutoRefreshInterval(repository)
                if (repository.visualConfig.value.guardSourceMode != HeartGuardSourceMode.PC_ONLY) {
                    val bound = repository.visualConfig.value.guardVpsNodeIds
                    val targets = if (bound.isEmpty()) null else bound.toSet()
                    runCatching { refreshVpsSilently(targets) }
                    runCatching { repository.updateVpsGuards(guardSnapshots()) }
                } else {
                    runCatching { refreshVpsSilently(null) }
                }

                val failed = lastProbeFailed
                consecutiveFailures = if (failed) {
                    (consecutiveFailures + 1).coerceAtMost(8)
                } else {
                    0
                }
                _autoRefreshState.update {
                    it.copy(
                        lastRefreshAtMillis = System.currentTimeMillis(),
                        backoff = failed,
                        consecutiveFailures = consecutiveFailures,
                    )
                }
                // 指数退避：interval * 2^n，上限 180 秒。
                val nextDelay = if (failed) {
                    val factor = 1L shl consecutiveFailures.coerceIn(1, 4)
                    (interval * factor).coerceAtMost(AUTO_REFRESH_MAX_MS)
                } else {
                    interval
                }
                delay(nextDelay)
            }
        }
    }

    /** 立即触发一次静默刷新（扫码 / 保存节点后调用），并同步回守护快照。 */
    suspend fun refreshAfterNodeSaved(repository: HajimiStateRepository, nodeId: String? = null) {
        val targets = nodeId?.let { setOf(it) }
        runCatching { refreshVpsSilently(targets) }
        repository.updateVpsGuards(guardSnapshots())
    }

    private fun resolveAutoRefreshInterval(repository: HajimiStateRepository): Long {
        val power = appContext.getSystemService(android.os.PowerManager::class.java)
        val interactive = power?.isInteractive == true
        if (!interactive) return AUTO_REFRESH_SCREEN_OFF_MS
        val foreground = isAppForeground()
        val guardMode = repository.visualConfig.value.guardSourceMode
        return when {
            foreground -> AUTO_REFRESH_FOREGROUND_MS
            guardMode != HeartGuardSourceMode.PC_ONLY -> AUTO_REFRESH_BACKGROUND_MS
            else -> AUTO_REFRESH_BACKGROUND_MS
        }
    }

    private fun isAppForeground(): Boolean = appForegroundProvider?.invoke() ?: true

    @Volatile
    var appForegroundProvider: (() -> Boolean)? = null

    /** 供红心守护判定读取的 VPS 快照列表。 */
    fun guardSnapshots(): List<com.starrim.andriodhajimi.core.state.VpsGuardSnapshot> {
        return _vpsNodes.value.filter { it.isConfigured }.map { node ->
            snapshotOf(node.id).toGuardSnapshot(node.id, node.displayName)
        }
    }

    private fun executeReadOnlyProbe(cfg: VpsNodeConfig): VpsLiveSnapshot {
        val now = System.currentTimeMillis()
        val validatedUrl = LanSecurityPolicy.validateProbeEndpoint(cfg.probeUrl).getOrElse { err ->
            return VpsLiveSnapshot(
                reachable = false,
                host = cfg.displayName,
                checkedAtMillis = now,
                statusMessage = err.message ?: "探针地址不符合安全策略",
            )
        }

        val reqBuilder = Request.Builder()
            .url(validatedUrl)
            .header("Accept", "application/json")
            .get()

        if (cfg.bearerToken.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer ${cfg.bearerToken}")
        }
        if (cfg.hmacSecret.isNotBlank()) {
            val tsSec = (now / 1000L).toString()
            val sig = computeHmacSha256Hex(cfg.hmacSecret, "GET:$tsSec")
            reqBuilder.header("X-Hajimi-Timestamp", tsSec)
            reqBuilder.header("X-Hajimi-Signature", sig)
        }

        val startMs = SystemClock.elapsedRealtime()
        return runCatching {
            val client = httpClient.newBuilder()
                .followRedirects(false).followSslRedirects(false)
            if (cfg.certFingerprint.isNotBlank()) {
                val expected = PinnedLanTlsFactory.normalizeFingerprint(cfg.certFingerprint)
                client.addNetworkInterceptor { chain ->
                    val cert = chain.connection()?.handshake()?.peerCertificates?.firstOrNull()
                    if (cert == null || PinnedLanTlsFactory.sha256FingerprintHex(cert.encoded) != expected) {
                        throw javax.net.ssl.SSLPeerUnverifiedException("节点证书指纹不匹配")
                    }
                    chain.proceed(chain.request())
                }
            }
            client.build().newCall(reqBuilder.build()).execute().use { resp ->
                val rtt = (SystemClock.elapsedRealtime() - startMs).toInt().coerceAtLeast(1)
                when (resp.code) {
                    in 200..299 -> {
                        val source = requireNotNull(resp.body).source()
                        require(!source.request(512 * 1024L + 1))
                        val body = source.readUtf8()
                        DeviceNodesManager.parseProbeResponse(body, cfg.trackedProcesses).copy(
                            reachable = true,
                            latencyMs = rtt,
                            checkedAtMillis = now,
                            statusMessage = "只读心跳正常",
                        )
                    }
                    401, 403 -> VpsLiveSnapshot(
                        reachable = false,
                        host = cfg.displayName,
                        checkedAtMillis = now,
                        statusMessage = "探针鉴权失败（HTTP ${resp.code}），请核对只读 Token / HMAC",
                    )
                    else -> VpsLiveSnapshot(
                        reachable = false,
                        host = cfg.displayName,
                        checkedAtMillis = now,
                        statusMessage = "探针返回异常（HTTP ${resp.code}）",
                    )
                }
            }
        }.getOrElse { err ->
            VpsLiveSnapshot(
                reachable = false,
                host = cfg.displayName,
                checkedAtMillis = now,
                statusMessage = "离线或不可达：${err.message?.take(48) ?: "连接超时"}",
            )
        }
    }

    // --- New 3DS LL (Luma3DS) One-Shot LAN Pixel Light ---

    suspend fun saveN3dsConfig(config: N3dsNodeConfig): Result<Unit> = withContext(Dispatchers.IO) {
        val trimmedIp = config.lanIp.trim()
        if (config.enabled && trimmedIp.isNotBlank() && !LanSecurityPolicy.isPrivateOrLoopbackHost(trimmedIp)) {
            return@withContext Result.failure(SecurityException("3DS 像素灯仅允许探测局域网私有 IP（如 192.168.x.x）"))
        }
        val cleaned = config.copy(
            label = config.label.trim().ifBlank { "New 3DS LL" },
            lanIp = trimmedIp,
            port = config.port.coerceIn(1, 65535),
        )
        vault.putString(HajimiSecureVault.KEY_N3DS_CONFIG, json.encodeToString(N3dsNodeConfig.serializer(), cleaned))
        _n3dsConfig.value = cleaned
        if (!cleaned.enabled) {
            _n3dsLive.value = N3dsLiveState(online = false, statusMessage = "3DS 局域网探测已关闭")
        }
        Result.success(Unit)
    }

    /**
     * Performs ONE single short-timeout (<=750ms) TCP connect probe to the 3DS LAN IP + FTPD port.
     * No retries, no background timer, zero idle battery drain.
     */
    suspend fun probeN3dsOnce(): N3dsLiveState = n3dsMutex.withLock {
        val cfg = _n3dsConfig.value
        if (!cfg.isConfigured) {
            val idle = N3dsLiveState(online = false, statusMessage = "未配置 3DS 局域网 IP")
            _n3dsLive.value = idle
            return@withLock idle
        }
        if (!LanSecurityPolicy.isPrivateOrLoopbackHost(cfg.lanIp)) {
            val blocked = N3dsLiveState(online = false, statusMessage = "仅限局域网私有地址探测")
            _n3dsLive.value = blocked
            return@withLock blocked
        }

        _n3dsBusy.value = true
        try {
            val res = withContext(Dispatchers.IO) {
                val start = SystemClock.elapsedRealtime()
                val ok = runCatching {
                    Socket().use { socket ->
                        socket.connect(InetSocketAddress(cfg.lanIp, cfg.port), N3DS_TCP_TIMEOUT_MS)
                        true
                    }
                }.getOrDefault(false)
                val rtt = (SystemClock.elapsedRealtime() - start).toInt().coerceAtLeast(1)
                if (ok) {
                    N3dsLiveState(
                        online = true,
                        latencyMs = rtt,
                        checkedAtMillis = System.currentTimeMillis(),
                        statusMessage = "3DS 在线 (${rtt}ms)",
                    )
                } else {
                    N3dsLiveState(
                        online = false,
                        latencyMs = null,
                        checkedAtMillis = System.currentTimeMillis(),
                        statusMessage = "当前离线（未开启 FTPD 或不在同一局域网）",
                    )
                }
            }
            _n3dsLive.value = res
            res
        } finally {
            _n3dsBusy.value = false
        }
    }

    private fun loadVpsNodes(): List<VpsNodeConfig> {
        val stored = vault.getString(HajimiSecureVault.KEY_VPS_NODES_JSON)
        val decoded = VpsNodeCodec.decodeList(stored)
        if (decoded.isNotEmpty()) return decoded
        val legacy = VpsNodeCodec.decodeLegacy(vault.getString(HajimiSecureVault.KEY_VPS_CONFIG))
        if (legacy.isNotEmpty()) {
            vault.putString(HajimiSecureVault.KEY_VPS_NODES_JSON, VpsNodeCodec.encodeList(legacy))
            vault.remove(HajimiSecureVault.KEY_VPS_CONFIG)
        }
        return legacy
    }

    private fun loadN3dsConfig(): N3dsNodeConfig {
        val raw = vault.getString(HajimiSecureVault.KEY_N3DS_CONFIG) ?: return N3dsNodeConfig()
        return runCatching { json.decodeFromString(N3dsNodeConfig.serializer(), raw) }.getOrDefault(N3dsNodeConfig())
    }

    companion object {
        private const val HOME_OPEN_STALE_MS = 60_000L
        private const val N3DS_TCP_TIMEOUT_MS = 750 // Strictly <= 800ms
        private const val PROBE_INTERVAL_MS = 400L

        /** 前台查看首页：20 秒静默自动刷新。 */
        const val AUTO_REFRESH_FOREGROUND_MS = 20_000L

        /** 后台亮屏（VPS_ONLY / COMBINED 守护源）：30 秒低耗静默刷新。 */
        const val AUTO_REFRESH_BACKGROUND_MS = 30_000L

        /** 息屏降频：180 秒（3 分钟）。 */
        const val AUTO_REFRESH_SCREEN_OFF_MS = 180_000L

        /** 网络异常指数退避上限：180 秒。 */
        const val AUTO_REFRESH_MAX_MS = 180_000L
        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        fun defaultProbeHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .addInterceptor(LanSecurityPolicy.StrictTransportInterceptor(allowPrivateLanCleartext = true))
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .writeTimeout(4, TimeUnit.SECONDS)
            .build()

        fun computeHmacSha256Hex(secret: String, message: String): String {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
            val bytes = mac.doFinal(message.toByteArray(Charsets.UTF_8))
            return bytes.joinToString("") { "%02x".format(it) }
        }

        /**
         * 解析 v1 / v2 / v3 探针响应：
         * - v2 / v3 `services[]` 优先，缺失时回落 v1 `processes[]`。
         * - `cpu_pct` 缺失时由 `load_1m` 折算，保证首页胶囊进度条恒有值。
         * - 兼容旧版嵌套 `system.memory.used_percent` / `system.disk.used_percent` /
         *   `system.uptime_seconds`。
         * - v3 `security_summary`（字符串或对象）自动折算为一张自定义指标卡片。
         */
        fun parseProbeResponse(
            body: String,
            trackedWhitelist: List<String> = emptyList(),
        ): VpsLiveSnapshot {
            val payload = json.decodeFromString(VpsProbeJsonPayload.serializer(), body)
            val rawServices = if (payload.services.isNotEmpty()) payload.services else payload.processes
            val services = if (trackedWhitelist.isEmpty()) {
                rawServices
            } else {
                val byLower = rawServices.associateBy { svc ->
                    (svc.process.ifBlank { svc.name }).lowercase()
                }
                val matched = trackedWhitelist.map { wanted ->
                    byLower[wanted.lowercase()] ?: VpsProcessPayload(
                        name = wanted,
                        alive = false,
                        uptimeSec = 0L,
                        process = wanted,
                    )
                }
                val extras = rawServices.filter { svc ->
                    trackedWhitelist.none {
                        it.equals(svc.process, ignoreCase = true) || it.equals(svc.name, ignoreCase = true)
                    }
                }
                matched + extras
            }
            val cpu = payload.cpuPct
                ?: payload.system?.cpuPercent
                ?: (payload.load1m.coerceAtLeast(0f) * 100f / 4f)
            val mem = payload.memPct.takeIf { it > 0f }
                ?: payload.system?.memory?.effectivePercent
                ?: payload.memPct
            val disk = payload.diskPct.takeIf { it > 0f }
                ?: payload.system?.disk?.effectivePercent
                ?: payload.diskPct
            val uptime = payload.uptimeSec.coerceAtLeast(0L).takeIf { it > 0L }
                ?: payload.system?.uptimeSeconds?.coerceAtLeast(0L)
                ?: payload.uptimeSec.coerceAtLeast(0L)
            val customCards = buildList {
                addAll(payload.customCards)
                securitySummaryCard(payload.securitySummary)?.let { add(it) }
            }
            return VpsLiveSnapshot(
                reachable = true,
                host = payload.nodeName.ifBlank { payload.hostname.ifBlank { payload.host } },
                uptimeSec = uptime,
                load1m = payload.load1m.coerceAtLeast(0f),
                cpuPct = cpu.coerceIn(0f, 100f),
                memPct = mem.coerceIn(0f, 100f),
                diskPct = disk.coerceIn(0f, 100f),
                services = services,
                processes = if (payload.services.isEmpty()) services else payload.processes,
                customCards = customCards,
                net = payload.net,
                version = when {
                    payload.version >= 3 -> 3
                    payload.version >= 2 || payload.services.isNotEmpty() || payload.nodeName.isNotBlank() -> 2
                    else -> 1
                },
            )
        }

        /**
         * v3 的 `security_summary` 既可能是纯字符串（如 `"HTTPS 证书剩余 42 天"`），
         * 也可能是对象（`{"title": "...", "value": "...", "status": "ok"}`），统一折算为自定义卡片。
         */
        fun securitySummaryCard(element: kotlinx.serialization.json.JsonElement?): VpsCustomCardPayload? {
            if (element == null) return null
            val primitive = runCatching { element.jsonPrimitive }.getOrNull()
            if (primitive != null) {
                val text = runCatching { primitive.content }.getOrNull().orEmpty().trim()
                if (text.isBlank()) return null
                return VpsCustomCardPayload(
                    title = "安全总结",
                    value = text,
                    status = inferSecurityStatus(text),
                )
            }
            val obj = runCatching { element.jsonObject }.getOrNull() ?: return null
            fun str(key: String): String = runCatching {
                obj[key]?.let { value -> value.jsonPrimitive.content }
            }.getOrNull().orEmpty().trim()
            val title = str("title").ifBlank { "安全总结" }
            val value = str("value").ifBlank { str("summary") }.ifBlank { str("detail") }
            val status = str("status").ifBlank { inferSecurityStatus("$title $value") }
            if (value.isBlank()) return null
            return VpsCustomCardPayload(title = title.take(16), value = value.take(48), status = status)
        }

        private fun inferSecurityStatus(text: String): String {
            val lower = text.lowercase()
            return when {
                lower.contains("即将") || lower.contains("临期") || lower.contains("expiring") ||
                    lower.contains("剩余") || lower.contains("warn") -> "warn"
                lower.contains("fail") || lower.contains("失败") || lower.contains("error") ||
                    lower.contains("过期") || lower.contains("异常") || lower.contains("expired") -> "error"
                lower.contains("ok") || lower.contains("正常") || lower.contains("通过") ||
                    lower.contains("healthy") -> "ok"
                else -> "info"
            }
        }

        fun formatUptime(uptimeSec: Long): String {
            val safe = uptimeSec.coerceAtLeast(0L)
            val days = safe / 86_400L
            val hours = (safe % 86_400L) / 3_600L
            val mins = (safe % 3_600L) / 60L
            return when {
                days > 0 -> "${days}d ${hours}h"
                hours > 0 -> "${hours}h ${mins}m"
                else -> "${mins}m"
            }
        }

        /** 中文运行天数文本，如「运行 15 天」。 */
        fun formatRunningDays(uptimeSec: Long): String {
            val days = uptimeSec.coerceAtLeast(0L) / 86_400L
            return if (days >= 1) {
                "运行 $days 天"
            } else {
                val hours = uptimeSec.coerceAtLeast(0L) / 3_600L
                "运行 $hours 小时"
            }
        }
    }
}
