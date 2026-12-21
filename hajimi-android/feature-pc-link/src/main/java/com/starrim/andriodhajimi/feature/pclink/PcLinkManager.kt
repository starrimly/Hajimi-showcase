package com.starrim.andriodhajimi.feature.pclink

import android.os.Build
import android.os.SystemClock
import com.starrim.andriodhajimi.core.state.ConnectionPhase
import com.starrim.andriodhajimi.core.state.HajimiStateRepository
import com.starrim.andriodhajimi.core.state.HookEventParser
import com.starrim.andriodhajimi.core.state.HookEventRecord
import com.starrim.andriodhajimi.core.state.HeartEvaluation
import com.starrim.andriodhajimi.core.state.HeartStatus
import com.starrim.andriodhajimi.core.state.PcConnectionConfig
import com.starrim.andriodhajimi.core.state.ProtocolRealm
import com.starrim.andriodhajimi.core.state.ProtocolV3Envelope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit

data class ScreenOffProbeResult(
    val reachable: Boolean,
    val evaluation: HeartEvaluation,
    val recommendedNextDelayMs: Long?,
)

class PcLinkManager(
    private val repository: HajimiStateRepository,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val clipboardBridge: ClipboardBridge? = null,
) {
    private val peer = PeerSignals(clipboardBridge?.appContext)
    val plannedOffline = peer.reason.asStateFlow()
    val intentionalDisconnectAt = peer.intentionalAt.asStateFlow()
    val pcActive = peer.active.asStateFlow()
    val desktopBattery = peer.level.asStateFlow()
    val desktopCharging = peer.charging.asStateFlow()
    val routeLabel = peer.route.asStateFlow()
    val batteryThreshold = peer.threshold.asStateFlow()
    val sharePhonePower = peer.sharePower.asStateFlow()
    internal val clipboardShelf get() = clipboardBridge?.shelf
    internal val clipboardPreviews = clipboardBridge?.previews?.asStateFlow()
        ?: kotlinx.coroutines.flow.MutableStateFlow<ClipboardPreview?>(null).asStateFlow()

    @Volatile var onLowBattery: ((Int) -> Unit)? = null
    @Volatile var onPeerAlertAck: ((String, Long) -> Unit)? = null
    @Volatile var onHookAck: ((String?) -> Unit)? = null

    private fun PcConnectionConfig.pinned() =
        useTls && PinnedLanTlsFactory.isValidSha256Hex(certFingerprint)

    suspend fun exchangeProfiles(cfg: PcConnectionConfig, payload: String): Pair<Int, String> =
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            require(cfg.enabled && cfg.pinned() && cfg.token.isNotBlank() && cfg == repository.pcConnectionConfig.value)
            val bytes = payload.toByteArray()
            require(bytes.size <= 512 * 1024)
            val req = Request.Builder().url(routedUrl(cfg, "api/profiles/sync"))
                .header("X-Auth-Token", cfg.token.trim())
                .post(bytes.toRequestBody("application/json".toMediaType())).build()
            val transport = shortClientFor(true, cfg.certFingerprint).newBuilder()
                .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build()
            transport.newCall(req).execute().use { res ->
                check(cfg == repository.pcConnectionConfig.value)
                val source = requireNotNull(res.body).source()
                require(!source.request(512 * 1024L + 1L))
                res.code to if (res.isSuccessful) source.readUtf8() else ""
            }
        }

    fun configurePower(limit: Int, share: Boolean) {
        peer.configure(limit, share)
        reportPower(force = true)
    }

    private fun reportPower(force: Boolean = false) {
        if (activeWebSocket == null || !repository.pcConnectionConfig.value.pinned()) return
        runCatching {
            peer.powerPayload(force)?.let { sendV3Envelope(ProtocolRealm.WATCH, "power", it) }
        }
    }

    fun sendAlertAck(dedupKey: String): Boolean {
        if (!repository.pcConnectionConfig.value.pinned() || dedupKey.isBlank() || dedupKey.length > 180) return false
        return sendV3Envelope(ProtocolRealm.WATCH, "alert_ack", buildJsonObject {
            put("dedup_key", dedupKey)
            put("ts", System.currentTimeMillis())
        }.toString())
    }

    private fun receiveWatchEvent(event: ProtocolV3Envelope) {
        val data = json.parseToJsonElement(event.payloadJson) as? JsonObject ?: return
        when (event.action) {
            "going_offline" -> peer.goingOffline(data)
            "alert_ack" -> PeerAck.parse(data, System.currentTimeMillis())?.let {
                onPeerAlertAck?.invoke(it.key, it.timestamp)
            }
            "hook_ack" -> {
                val id = (data["event_id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: return
                repository.acknowledgeHookEvent(id)
                onHookAck?.invoke(id)
            }
            "hook_event" -> HookEventParser.fromPayloadJson(event.payloadJson)?.let { record ->
                val previous = repository.hookEvents.value.find { it.eventId == record.eventId }
                if (previous != null && previous.tsMillis > record.tsMillis) return
                repository.recordHookEvent(record)
                val stored = repository.hookEvents.value.firstOrNull { it.eventId == record.eventId }
                if (stored == record && !stored.acknowledged && previous?.state != record.state) {
                    onHookEvent?.invoke(record)
                }
            }
        }
    }

    // Restore missed events for the same device, without notifying again about old tasks.
    private fun refreshHookHistory(config: PcConnectionConfig, socket: WebSocket) {
        if (!config.pinned()) return
        scope.launch(Dispatchers.IO) {
            runCatching {
                val request = Request.Builder().url(routedUrl(config, "api/hook/events"))
                    .header("X-Auth-Token", config.token.trim()).get().build()
                shortClientFor(true, config.certFingerprint).newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@use
                    val source = response.body?.source() ?: return@use
                    if (source.request(512L * 1024L + 1)) return@use
                    val root = json.parseToJsonElement(source.readUtf8()) as? JsonObject ?: return@use
                    val events = root["events"] as? JsonArray ?: return@use
                    for (event in events.take(50).asReversed()) {
                        if (socket !== activeWebSocket || config != repository.pcConnectionConfig.value) return@use
                        val record = HookEventParser.fromPayloadJson(event.toString()) ?: continue
                        val current = repository.hookEvents.value.find { it.eventId == record.eventId }
                        if (current == null || current.tsMillis <= record.tsMillis) {
                            repository.recordHookEvent(record)
                            if (record.acknowledged && current?.acknowledged == false) onHookAck?.invoke(record.eventId)
                        }
                    }
                }
            }
        }
    }

    private val json = Json { ignoreUnknownKeys = true }
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    // Single shared root OkHttpClient to avoid spawning redundant thread/connection pools.
    // Enforces strict HTTPS for public endpoints while permitting private LAN / loopback pairing.
    private val sharedBaseClient = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .addInterceptor(com.starrim.andriodhajimi.core.state.LanSecurityPolicy.StrictTransportInterceptor(allowPrivateLanCleartext = true))
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .writeTimeout(5, TimeUnit.SECONDS)
        .build()

    private val client = sharedBaseClient.newBuilder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS)
        .pingInterval(15, TimeUnit.SECONDS)
        .build()

    private val shortHttpClient = sharedBaseClient.newBuilder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .writeTimeout(5, TimeUnit.SECONDS)
        .build()

    private val fastProbeClient = sharedBaseClient.newBuilder()
        .connectTimeout(1800, TimeUnit.MILLISECONDS)
        .readTimeout(2200, TimeUnit.MILLISECONDS)
        .writeTimeout(2200, TimeUnit.MILLISECONDS)
        .build()

    private val screenOffProbeClient = sharedBaseClient.newBuilder()
        .connectTimeout(3500, TimeUnit.MILLISECONDS)
        .readTimeout(4000, TimeUnit.MILLISECONDS)
        .writeTimeout(4000, TimeUnit.MILLISECONDS)
        .build()

    // Cached pinned TLS clients derived from sharedBaseClient (reuses same dispatcher & pool)
    @Volatile
    private var cachedPinFingerprint: String = ""
    @Volatile
    private var cachedPinnedWsClient: OkHttpClient? = null
    @Volatile
    private var cachedPinnedShortClient: OkHttpClient? = null
    @Volatile
    private var cachedPinnedFastClient: OkHttpClient? = null
    @Volatile
    private var cachedPinnedScreenOffClient: OkHttpClient? = null

    @Volatile
    private var activeWebSocket: WebSocket? = null

    // Protocol v3 信封总线上限固定为 32 条，订阅方来不及时丢弃最旧一条，绝不阻塞 WebSocket 线程。
    private val _v3Envelopes = MutableSharedFlow<ProtocolV3Envelope>(
        extraBufferCapacity = 32,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** 供 Stage 2 / 3 模块订阅的 Protocol v3 统一事件流。 */
    val v3Envelopes: SharedFlow<ProtocolV3Envelope> = _v3Envelopes.asSharedFlow()

    /** 可选告警钩子：收到并写入 Hook 事件后回调，由 App 层落告警与通知。 */
    var onHookEvent: ((HookEventRecord) -> Unit)? = null

    /** PC 端广播 `realm == majula && action == sync_updated` 时回调，App 层据此增量拉取。 */
    var onMajulaSyncUpdated: (() -> Unit)? = null

    @Volatile
    private var screenIsOn: Boolean = true

    @Volatile
    private var asleepForPowerSave: Boolean = false

    @Volatile private var reconnectJob: Job? = null
    private var pingLoopJob: Job? = null
    private var screenOffSleepJob: Job? = null
    private var backoffIndex = 0
    private var consecutiveFailures = 0

    // 指数退避：2s -> 4s -> 8s -> 16s -> 30s 上限，避免离线时高频重连耗电。
    private val backoffScheduleMs = longArrayOf(2_000L, 4_000L, 8_000L, 16_000L, 30_000L)

    /** 息屏时把重连/心跳间隔拉长，进一步降低功耗。 */
    private fun effectiveBackoffMs(baseMs: Long): Long {
        if (screenIsOn) return baseMs
        return (baseMs * SCREEN_OFF_BACKOFF_MULTIPLIER).coerceAtMost(SCREEN_OFF_BACKOFF_CAP_MS)
    }

    @Synchronized
    private fun ensurePinnedClients(fingerprint: String) {
        val norm = PinnedLanTlsFactory.normalizeFingerprint(fingerprint)
        if (norm == cachedPinFingerprint && cachedPinnedWsClient != null) return
        cachedPinFingerprint = norm
        cachedPinnedWsClient = PinnedLanTlsFactory.buildPinnedClient(client, norm)
        cachedPinnedShortClient = PinnedLanTlsFactory.buildPinnedClient(shortHttpClient, norm)
        cachedPinnedFastClient = PinnedLanTlsFactory.buildPinnedClient(fastProbeClient, norm)
        cachedPinnedScreenOffClient = PinnedLanTlsFactory.buildPinnedClient(screenOffProbeClient, norm)
    }

    @Synchronized
    private fun wsClientFor(useTls: Boolean, certFingerprint: String): OkHttpClient {
        if (!useTls || !PinnedLanTlsFactory.isValidSha256Hex(certFingerprint)) return client
        ensurePinnedClients(certFingerprint)
        return cachedPinnedWsClient ?: client
    }

    @Synchronized
    private fun shortClientFor(useTls: Boolean, certFingerprint: String): OkHttpClient {
        if (!useTls || !PinnedLanTlsFactory.isValidSha256Hex(certFingerprint)) return shortHttpClient
        ensurePinnedClients(certFingerprint)
        return cachedPinnedShortClient ?: shortHttpClient
    }

    @Synchronized
    private fun fastClientFor(useTls: Boolean, certFingerprint: String): OkHttpClient {
        if (!useTls || !PinnedLanTlsFactory.isValidSha256Hex(certFingerprint)) return fastProbeClient
        ensurePinnedClients(certFingerprint)
        return cachedPinnedFastClient ?: fastProbeClient
    }

    @Synchronized
    private fun screenOffClientFor(useTls: Boolean, certFingerprint: String): OkHttpClient {
        if (!useTls || !PinnedLanTlsFactory.isValidSha256Hex(certFingerprint)) return screenOffProbeClient
        ensurePinnedClients(certFingerprint)
        return cachedPinnedScreenOffClient ?: screenOffProbeClient
    }

    // USB is a temporary transport for the same paired certificate. Never replace the saved LAN address.
    @Volatile private var usbRoute: UsbRoute? = null

    private fun endpoint(cfg: PcConnectionConfig) =
        usbRoute?.endpointFor(cfg) ?: PcEndpoint(cfg.host, cfg.port)

    private fun routedUrl(cfg: PcConnectionConfig, path: String): HttpUrl {
        val address = endpoint(cfg)
        return buildUrl(address.host, address.port, cfg.useTls, path)
    }

    private fun probeUsb(lanPort: Int, client: OkHttpClient): Int? =
        UsbRoute.candidatePorts(lanPort).firstOrNull {
            findReachableHost(listOf(UsbRoute.LOOPBACK), it, true, client) != null
        }

    private fun checkUsb(cfg: PcConnectionConfig): Boolean {
        val verified = runCatching { UsbRoute.forPairedDevice(cfg)?.let {
            val port = probeUsb(cfg.port, fastClientFor(true, cfg.certFingerprint))
            port?.let { UsbRoute.forPairedDevice(cfg, it) }
        } }.getOrNull()
        if (cfg != repository.pcConnectionConfig.value) return false
        usbRoute = verified
        return verified != null
    }

    private fun buildUrl(
        host: String,
        port: Int,
        useTls: Boolean,
        pathSegments: String,
    ): HttpUrl {
        return HttpUrl.Builder()
            .scheme(if (useTls) "https" else "http")
            .host(host.trim())
            .port(port)
            .addPathSegments(pathSegments)
            .build()
    }

    private fun clientDeviceLabel(): String {
        val model = runCatching { Build.MODEL?.trim().orEmpty() }.getOrDefault("")
        return if (model.isNotBlank()) "Hajimi ($model)" else "Hajimi Android"
    }

    fun start(initialScreenOn: Boolean = true) {
        screenIsOn = initialScreenOn
        repository.updatePcLiveState { it.copy(isScreenOff = !initialScreenOn) }

        scope.launch(Dispatchers.IO) {
            repository.pcConnectionConfig.collectLatest { cfg ->
                if (activeWebSocket != null) disconnectInternal(ConnectionPhase.CONNECTING, null)
                usbRoute = null
                networkChangeJob?.cancel()
                clipboardBridge?.bindPeer(cfg.certFingerprint.takeIf { cfg.pinned() })
                backoffIndex = 0
                consecutiveFailures = 0
                if (!cfg.enabled || cfg.host.isBlank() || cfg.token.isBlank()) {
                    disconnectInternal(
                        targetPhase = ConnectionPhase.IDLE,
                        reason = if (cfg.host.isBlank()) "未配对电脑" else "已手动断开连接",
                    )
                } else if (!asleepForPowerSave) {
                    checkUsb(cfg)
                    refreshStatusNow(cfg)
                    connectWebSocket(cfg)
                }
            }
        }

        scope.launch {
            repository.visualConfig
                .map { it.screenOffMonitorEnabled }
                .distinctUntilChanged()
                .collect { monitorEnabled ->
                    if (monitorEnabled) {
                        screenOffSleepJob?.cancel()
                        screenOffSleepJob = null
                        if (asleepForPowerSave) {
                            asleepForPowerSave = false
                            val cfg = repository.pcConnectionConfig.value
                            if (cfg.enabled && cfg.host.isNotBlank() && cfg.token.isNotBlank()) {
                                checkUsb(cfg)
                                refreshStatusNow(cfg)
                                connectWebSocket(cfg)
                            }
                        }
                    } else if (!screenIsOn) {
                        schedulePowerSaveSleepIfDisabled()
                    }
                }
        }
    }

    fun onScreenStateChanged(screenOn: Boolean) {
        screenIsOn = screenOn
        repository.updatePcLiveState { it.copy(isScreenOff = !screenOn) }

        if (screenOn) {
            screenOffSleepJob?.cancel()
            screenOffSleepJob = null
            val wasAsleep = asleepForPowerSave
            asleepForPowerSave = false
            val cfg = repository.pcConnectionConfig.value
            if (cfg.enabled && cfg.host.isNotBlank() && cfg.token.isNotBlank()) {
                scope.launch {
                    if (wasAsleep || activeWebSocket == null) checkUsb(cfg)
                    val res = refreshStatusNow(cfg)
                    if (res.isFailure) {
                        tryAutoRediscoverLanHost(cfg)
                    }
                    val latest = repository.pcConnectionConfig.value
                    if (wasAsleep || activeWebSocket == null) {
                        backoffIndex = 0
                        connectWebSocket(latest)
                    } else {
                        startLatencyPingLoop()
                    }
                }
            }
        } else {
            pingLoopJob?.cancel()
            pingLoopJob = null
            val monitorEnabled = repository.visualConfig.value.screenOffMonitorEnabled
            if (monitorEnabled) {
                screenOffSleepJob?.cancel()
                screenOffSleepJob = null
                asleepForPowerSave = false
            } else {
                schedulePowerSaveSleepIfDisabled()
            }
        }
    }

    @Volatile private var networkChangeJob: Job? = null

    fun onNetworkAvailable() {
        networkChangeJob?.cancel()
        networkChangeJob = scope.launch(Dispatchers.IO) {
            // A Wi-Fi handover often produces multiple rapid availability callbacks.
            delay(600L)
            val cfg = repository.pcConnectionConfig.value
            if (!cfg.enabled || cfg.host.isBlank() || cfg.token.isBlank() || asleepForPowerSave) return@launch
            if (activeWebSocket != null && repository.pcLiveState.value.phase == ConnectionPhase.CONNECTED) {
                // USB survives a Wi-Fi/cellular transition. Never replace a healthy route on a broadcast alone.
                val elapsed = System.currentTimeMillis() - repository.pcLiveState.value.lastHeartbeatAtMillis
                if (usbRoute != null && elapsed in 0..12_000L) return@launch
                if (refreshStatusNow(cfg).isSuccess && elapsed in 0..12_000L) {
                    sendLatencyPing()
                    return@launch
                }
            }
            if (repository.pcConnectionConfig.value != cfg) return@launch
            backoffIndex = 0
            if (!checkUsb(cfg) && tryAutoRediscoverLanHost(cfg)) return@launch
            connectWebSocket(cfg)
        }
    }

    private fun schedulePowerSaveSleepIfDisabled() {
        screenOffSleepJob?.cancel()
        screenOffSleepJob = scope.launch {
            delay(60_000L)
            if (!screenIsOn && !repository.visualConfig.value.screenOffMonitorEnabled) {
                asleepForPowerSave = true
                disconnectInternal(
                    targetPhase = ConnectionPhase.IDLE,
                    reason = null,
                )
            }
        }
    }

    /**
     * One-step QR pairing:
     * - Protocol v2 (Hajimi Desktop Qt6): pins SHA-256 leaf cert fingerprint (`fp`), probes candidate
     *   hosts over TLS, exchanges single-use `pt` for persistent 256-bit `shared_key` via
     *   `POST /api/pair/exchange`, encrypts key in Keystore, and starts real-time WSS heartbeat.
     * - Protocol v1 (legacy pc-agent): retains full backward compatibility.
     */
    suspend fun pairFromQrPayload(rawQr: String): Result<String> = withContext(Dispatchers.IO) {
        val parsed = ParsedQrPairPayload.parse(rawQr).getOrElse { return@withContext Result.failure(it) }
        val useTls = parsed.useTls && PinnedLanTlsFactory.isValidSha256Hex(parsed.certFingerprint)
        val probeHttp = fastClientFor(useTls, parsed.certFingerprint)
        val localPort = if (useTls) probeUsb(parsed.port, probeHttp) else null
        val reachableHost = if (localPort != null) UsbRoute.LOOPBACK else
            findReachableHost(parsed.hosts, parsed.port, useTls, probeHttp) ?: parsed.hosts.first()

        var resolvedToken = parsed.token
        var resolvedName = parsed.deviceName
        var resolvedPort = parsed.port
        var resolvedFp = parsed.certFingerprint

        if (parsed.oneTimePairToken.isNotBlank()) {
            val exchangeUrl = runCatching {
                buildUrl(reachableHost, localPort ?: parsed.port, useTls, "api/pair/exchange")
            }.getOrElse { return@withContext Result.failure(it) }

            val reqBody = json.encodeToString(
                PairTokenExchangeRequest(
                    pairToken = parsed.oneTimePairToken,
                    clientName = clientDeviceLabel(),
                ),
            ).toRequestBody(jsonMediaType)
            val req = Request.Builder().url(exchangeUrl).post(reqBody).build()
            val exchangeClient = shortClientFor(useTls, parsed.certFingerprint)

            val exchangeRes = runCatching {
                exchangeClient.newCall(req).execute().use { resp ->
                    if (resp.code == 401 || resp.code == 410) {
                        error("配对二维码已过期或已被使用，请在电脑端点击刷新二维码后重新扫描")
                    }
                    if (!resp.isSuccessful) {
                        error("配对交换失败（HTTP ${resp.code}）")
                    }
                    val body = resp.body?.string().orEmpty()
                    json.decodeFromString<PairCodeResponse>(body)
                }
            }.getOrElse { err ->
                return@withContext Result.failure(
                    IllegalStateException(
                        "无法完成加密配对（尝试地址：$reachableHost:${parsed.port}）：${err.message ?: "网络不可达"}",
                    ),
                )
            }

            resolvedToken = exchangeRes.effectiveSharedKey
            if (resolvedToken.isBlank()) {
                return@withContext Result.failure(IllegalStateException("桌面端未返回有效共享密钥"))
            }
            if (exchangeRes.hostName.isNotBlank()) resolvedName = exchangeRes.hostName
            if (exchangeRes.port in 1..65535) resolvedPort = exchangeRes.port
            if (PinnedLanTlsFactory.isValidSha256Hex(exchangeRes.certFingerprint)) {
                resolvedFp = PinnedLanTlsFactory.normalizeFingerprint(exchangeRes.certFingerprint)
            }
        }

        val saved = repository.updatePcConnectionConfig {
            it.copy(
                enabled = true,
                host = if (localPort != null) parsed.hosts.firstOrNull { it != UsbRoute.LOOPBACK } ?: reachableHost else reachableHost,
                port = resolvedPort,
                token = resolvedToken,
                deviceName = resolvedName,
                useTls = useTls,
                certFingerprint = resolvedFp,
            )
        }
        if (!saved) return@withContext Result.failure(IllegalStateException("无法安全保存配对，请检查手机存储空间"))
        val nextCfg = repository.pcConnectionConfig.value
        if (nextCfg.token != resolvedToken.trim()) return@withContext Result.failure(IllegalStateException("配对已变更"))
        if (localPort != null && nextCfg.certFingerprint == resolvedFp) usbRoute = UsbRoute.forPairedDevice(nextCfg, localPort)
        val statusRes = fetchStatusInternal(nextCfg, shortClientFor(nextCfg.useTls, nextCfg.certFingerprint))
        if (statusRes.isSuccess) {
            val confirmedName = statusRes.getOrNull()?.hostName?.ifBlank { resolvedName } ?: resolvedName
            if (confirmedName.isNotBlank() && confirmedName != nextCfg.deviceName) {
                repository.updatePcConnectionConfig { if (it == nextCfg) it.copy(deviceName = confirmedName) else it }
            }
            Result.success(confirmedName)
        } else {
            Result.failure(
                IllegalStateException(
                    "已保存设备「$resolvedName」，但暂时无法连通（尝试地址：$reachableHost:$resolvedPort）。" +
                        "请确认手机与电脑在同一 Wi-Fi，或已通过 USB 执行端口转发。",
                ),
            )
        }
    }

    /**
     * One-step 6-digit PIN pairing: auto-discovers Hajimi Desktop via UDP/mDNS + saved host +
     * USB loopback, pins TLS cert if advertised, exchanges 6 digits for persistent shared key.
     */
    suspend fun pairWithSixDigitCode(
        code: String,
        discoveredDevices: List<DiscoveredPc> = emptyList(),
    ): Result<String> = withContext(Dispatchers.IO) {
        val digits = code.filter { it.isDigit() }
        if (digits.length != 6) {
            return@withContext Result.failure(IllegalArgumentException("请输入完整的 6 位数字配对码"))
        }

        val candidates = ArrayList<DiscoveredPc>()
        candidates.addAll(discoveredDevices)
        if (candidates.isEmpty()) {
            candidates.addAll(LanPcDiscovery.discoverUdpOnce(timeoutMs = 1_300L))
        }

        val currentCfg = repository.pcConnectionConfig.value
        if (currentCfg.host.isNotBlank()) {
            candidates.add(
                DiscoveredPc(
                    serviceName = "saved",
                    hostName = currentCfg.deviceName.ifBlank { currentCfg.host },
                    ipAddress = currentCfg.host.trim(),
                    port = currentCfg.port,
                    useTls = currentCfg.useTls,
                    certFingerprint = currentCfg.certFingerprint,
                ),
            )
        }
        // Never downgrade a saved TLS pairing when retrying via USB.
        candidates.add(
            DiscoveredPc(
                serviceName = "usb_loopback",
                hostName = "127.0.0.1",
                ipAddress = "127.0.0.1",
                port = UsbRoute.DEFAULT_USB_PORT,
                useTls = currentCfg.pinned(),
                certFingerprint = currentCfg.certFingerprint,
            ),
        )

        val deduped = candidates.distinctBy { "${it.ipAddress}:${it.port}:${it.useTls}" }
        var lastAuthRejected = false

        for (target in deduped) {
            val useTls = target.useTls && PinnedLanTlsFactory.isValidSha256Hex(target.certFingerprint)
            val url = runCatching {
                buildUrl(target.ipAddress, target.port, useTls, "api/pair")
            }.getOrNull() ?: continue

            val reqBody = json.encodeToString(
                PairCodeRequest(code = digits, clientName = clientDeviceLabel()),
            ).toRequestBody(jsonMediaType)
            val req = Request.Builder().url(url).post(reqBody).build()
            val probeClient = fastClientFor(useTls, target.certFingerprint)

            val response = runCatching { probeClient.newCall(req).execute() }.getOrNull() ?: continue
            response.use { resp ->
                if (resp.code == 401) {
                    lastAuthRejected = true
                    return@use
                }
                if (!resp.isSuccessful) return@use

                val body = resp.body?.string().orEmpty()
                val paired = runCatching { json.decodeFromString<PairCodeResponse>(body) }.getOrNull()
                    ?: return@use
                val sharedKey = paired.effectiveSharedKey
                if (sharedKey.isBlank()) return@use

                val resolvedName = paired.hostName.ifBlank { target.hostName }
                val finalFp = PinnedLanTlsFactory.normalizeFingerprint(
                    paired.certFingerprint.ifBlank { target.certFingerprint },
                )
                val finalTls = (paired.tls || useTls) && PinnedLanTlsFactory.isValidSha256Hex(finalFp)

                val saved = repository.updatePcConnectionConfig {
                    it.copy(
                        enabled = true,
                        host = if (target.ipAddress == UsbRoute.LOOPBACK && finalTls) {
                            paired.hosts.firstOrNull { it != UsbRoute.LOOPBACK } ?: currentCfg.host.ifBlank { target.ipAddress }
                        } else target.ipAddress,
                        port = paired.port,
                        token = sharedKey,
                        deviceName = resolvedName,
                        useTls = finalTls,
                        certFingerprint = if (finalTls) finalFp else "",
                    )
                }
                if (!saved) return@withContext Result.failure(IllegalStateException("无法安全保存配对，请检查手机存储空间"))
                val nextCfg = repository.pcConnectionConfig.value
                if (nextCfg.token != sharedKey.trim()) return@withContext Result.failure(IllegalStateException("配对已变更"))
                fetchStatusInternal(nextCfg, shortClientFor(nextCfg.useTls, nextCfg.certFingerprint))
                return@withContext Result.success(resolvedName)
            }
        }

        if (lastAuthRejected) {
            Result.failure(IllegalArgumentException("6 位配对码不正确或已过期，请核对电脑端显示的最新数字"))
        } else {
            Result.failure(
                IllegalStateException(
                    "局域网和 USB 隧道均未找到电脑服务：请先在电脑运行 Hajimi Desktop，确保同一 Wi-Fi 或直接改用「扫码配对」。",
                ),
            )
        }
    }

    private fun findReachableHost(
        hosts: List<String>,
        port: Int,
        useTls: Boolean,
        httpClient: OkHttpClient,
    ): String? {
        for (host in hosts) {
            val url = runCatching {
                buildUrl(host, port, useTls, "api/health")
            }.getOrNull() ?: continue

            val ok = runCatching {
                httpClient.newCall(Request.Builder().url(url).get().build()).execute().use { it.isSuccessful }
            }.getOrDefault(false)
            if (ok) return host.trim()
        }
        return null
    }

    /**
     * Automatically recovers when the desktop's DHCP LAN IP changes: sends a lightweight UDP probe
     * matching our pinned `certFingerprint` (or `deviceName` for v1) and updates `host`/`port`.
     */
    private suspend fun tryAutoRediscoverLanHost(cfg: PcConnectionConfig): Boolean {
        val targetFp = PinnedLanTlsFactory.normalizeFingerprint(cfg.certFingerprint)
        val discovered = LanPcDiscovery.discoverUdpOnce(
            timeoutMs = 1_400L,
            targetCertFingerprint = targetFp.ifBlank { null },
        )
        val match = if (targetFp.isNotBlank()) {
            discovered.firstOrNull {
                PinnedLanTlsFactory.normalizeFingerprint(it.certFingerprint) == targetFp
            }
        } else {
            discovered.firstOrNull {
                cfg.deviceName.isNotBlank() && it.hostName.equals(cfg.deviceName, ignoreCase = true)
            }
        } ?: return false

        if (match.ipAddress != cfg.host || match.port != cfg.port) {
            // An unauthenticated LAN beacon is only a hint. Verify the bound certificate before saving a move.
            if (!cfg.pinned() || !match.useTls || findReachableHost(
                    listOf(match.ipAddress), match.port, true, fastClientFor(true, cfg.certFingerprint),
                ) == null || repository.pcConnectionConfig.value != cfg) return false
            return repository.updatePcConnectionConfig {
                if (it != cfg) it else it.copy(
                    host = match.ipAddress,
                    port = match.port,
                    deviceName = match.hostName.ifBlank { it.deviceName },
                )
            }
        }
        return false
    }

    suspend fun performScreenOffProbe(): ScreenOffProbeResult = withContext(Dispatchers.IO) {
        val cfg = repository.pcConnectionConfig.value
        val visual = repository.visualConfig.value
        if (!cfg.enabled || cfg.host.isBlank() || cfg.token.isBlank()) {
            return@withContext ScreenOffProbeResult(
                reachable = false,
                evaluation = repository.triggerEvaluationNow(),
                recommendedNextDelayMs = null,
            )
        }

        if (activeWebSocket == null) checkUsb(cfg)
        val probeResult = fetchStatusInternal(cfg, screenOffClientFor(cfg.useTls, cfg.certFingerprint))
        val eval = repository.triggerEvaluationNow()

        if (probeResult.isSuccess) {
            if (!asleepForPowerSave && activeWebSocket == null) {
                connectWebSocket(cfg)
            }
            return@withContext ScreenOffProbeResult(
                reachable = true,
                evaluation = eval,
                recommendedNextDelayMs = null,
            )
        }

        val recommendedDelay = if (eval.status == HeartStatus.ALIVE) {
            val live = repository.pcLiveState.value
            val graceMs = visual.gracePeriodSec.coerceAtLeast(3) * 1000L
            val elapsedMs = if (live.lastHeartbeatAtMillis > 0L) {
                (System.currentTimeMillis() - live.lastHeartbeatAtMillis).coerceAtLeast(0L)
            } else {
                graceMs
            }
            val remainingMs = (graceMs - elapsedMs).coerceAtLeast(1_500L)
            (remainingMs + 1_500L).coerceAtMost(visual.screenOffProbeIntervalSec * 1000L)
        } else {
            null
        }

        ScreenOffProbeResult(
            reachable = false,
            evaluation = eval,
            recommendedNextDelayMs = recommendedDelay,
        )
    }

    suspend fun refreshStatusNow(
        config: PcConnectionConfig = repository.pcConnectionConfig.value,
    ): Result<PcStatusPayload> = withContext(Dispatchers.IO) {
        fetchStatusInternal(config, shortClientFor(config.useTls, config.certFingerprint))
    }

    private fun fetchStatusInternal(
        config: PcConnectionConfig,
        httpClient: OkHttpClient,
    ): Result<PcStatusPayload> {
        if (config.host.isBlank()) {
            return Result.failure(IllegalArgumentException("尚未配对电脑"))
        }
        val startMs = SystemClock.elapsedRealtime()
        return runCatching {
            val url = routedUrl(config, "api/status")
            val reqBuilder = Request.Builder().url(url).get()
            if (config.token.isNotBlank()) {
                reqBuilder.header("X-Auth-Token", config.token.trim())
            }
            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (resp.code == 401) {
                    repository.updatePcLiveState {
                        it.copy(
                            phase = ConnectionPhase.AUTH_ERROR,
                            latencyMs = null,
                            lastError = PcTroubleshooting.friendlyNetworkError("401"),
                        )
                    }
                    error("Token 校验失败（401）")
                }
                if (!resp.isSuccessful) {
                    error("电脑返回 HTTP ${resp.code}")
                }
                val rtt = (SystemClock.elapsedRealtime() - startMs).toInt().coerceAtLeast(1)
                val body = resp.body?.string().orEmpty()
                val payload = json.decodeFromString<PcStatusPayload>(body)
                if (repository.pcConnectionConfig.value == config) applyPayload(payload, measuredLatencyMs = rtt)
                payload
            }
        }.onFailure { err ->
            if (repository.pcConnectionConfig.value == config && repository.pcLiveState.value.phase != ConnectionPhase.AUTH_ERROR) {
                repository.updatePcLiveState {
                    it.copy(
                        phase = ConnectionPhase.DISCONNECTED,
                        latencyMs = null,
                        lastError = PcTroubleshooting.friendlyNetworkError(err.message),
                    )
                }
            }
        }
    }

    suspend fun updateWatchedProcesses(processes: List<String>): Result<Unit> = withContext(Dispatchers.IO) {
        val config = repository.pcConnectionConfig.value
        if (config.host.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("请先配对电脑"))
        }
        runCatching {
            val url = routedUrl(config, "api/config/processes")
            val payloadJson = json.encodeToString(UpdateProcessesRequest(processes))
            val req = Request.Builder()
                .url(url)
                .header("X-Auth-Token", config.token.trim())
                .put(payloadJson.toRequestBody(jsonMediaType))
                .build()
            shortClientFor(config.useTls, config.certFingerprint).newCall(req).execute().use { resp ->
                if (resp.code == 401) error("配对凭证失效（401），请重新扫码配对")
                if (!resp.isSuccessful) error("更新监控列表失败（HTTP ${resp.code}）")
            }
            refreshStatusNow(config).getOrThrow()
            Unit
        }
    }

    /**
     * 如蜜 Majula 双向增量同步：复用已绑定证书指纹固定 TLS 客户端与 `X-Auth-Token`
     * 调用 `POST /api/majula/sync`。
     *
     * [entriesJson] 既可以是完整的请求体 JSON，也可以只是条目数组；后者会自动补上 `since_ms`。
     * 成功时返回 PC 端原始响应 JSON，交由 [com.starrim.andriodhajimi.feature.rumi.MajulaSyncEngine] 合并。
     */
    suspend fun syncMajulaEntries(sinceMs: Long, entriesJson: String): Result<String> =
        postMajula(sinceMs, entriesJson, expectedPin = null)

    suspend fun syncWristMoment(expectedPin: String, requestJson: String): Result<String> =
        postMajula(0, requestJson, expectedPin)

    private suspend fun postMajula(sinceMs: Long, entriesJson: String, expectedPin: String?): Result<String> =
        withContext(Dispatchers.IO) {
            val config = repository.pcConnectionConfig.value
            if (config.host.isBlank() || config.token.isBlank()) {
                return@withContext Result.failure(IllegalStateException("请先配对电脑，再同步篝火速记"))
            }
            // The phone may have disconnected or changed pairing after the queue selected its peer.
            if (expectedPin != null && (!config.enabled || !config.pinned() ||
                    PinnedLanTlsFactory.normalizeFingerprint(config.certFingerprint) != expectedPin ||
                    repository.pcLiveState.value.phase != ConnectionPhase.CONNECTED)
            ) {
                return@withContext Result.failure(IllegalStateException("等待原配对电脑恢复加密连接"))
            }
            val trimmed = entriesJson.trim()
            val body = if (trimmed.startsWith("{")) {
                trimmed
            } else {
                val array = if (trimmed.isBlank()) "[]" else trimmed
                """{"since_ms":$sinceMs,"entries":$array}"""
            }
            runCatching {
                val url = routedUrl(config, "api/majula/sync")
                val req = Request.Builder()
                    .url(url)
                    .header("X-Auth-Token", config.token.trim())
                    .header("Accept", "application/json")
                    .post(body.toRequestBody(jsonMediaType))
                    .build()
                val http = if (expectedPin != null) PinnedLanTlsFactory.buildPinnedClient(shortHttpClient, expectedPin)
                    else shortClientFor(config.useTls, config.certFingerprint)
                http.newCall(req).execute().use { resp ->
                    if (resp.code == 401) error("配对凭证失效（401），请重新扫码配对")
                    if (resp.code == 404) error("电脑端版本不支持如蜜同步（HTTP 404），请升级 Hajimi Desktop")
                    if (resp.code == 413) error("本次速记较多，已超过电脑端单次同步上限")
                    if (!resp.isSuccessful) error("同步篝火速记失败（HTTP ${resp.code}）")
                    resp.body?.string().orEmpty().ifBlank { error("电脑端返回了空响应") }
                }
            }
        }

    /**
     * 从电脑端拉取当前正在运行的进程列表，供手机端勾选后一键同步回
     * `PUT /api/config/processes`，告别手敲 `.exe` 名称。
     *
     * 安全约束：与既有受鉴权接口一致，携带 `X-Auth-Token`；TLS 时复用证书固定客户端，
     * v1 明文 HTTP 仅允许局域网 / 回环地址（由 [LanSecurityPolicy.StrictTransportInterceptor] 兜底）。
     */
    suspend fun fetchRunningPcProcesses(): Result<List<String>> = withContext(Dispatchers.IO) {
        val config = repository.pcConnectionConfig.value
        if (config.host.isBlank() || config.token.isBlank()) {
            return@withContext Result.failure(IllegalStateException("请先完成电脑配对，再拉取运行中进程"))
        }
        runCatching {
            val url = routedUrl(config, "api/processes/running")
            val req = Request.Builder()
                .url(url)
                .header("X-Auth-Token", config.token.trim())
                .header("Accept", "application/json")
                .get()
                .build()
            shortClientFor(config.useTls, config.certFingerprint).newCall(req).execute().use { resp ->
                if (resp.code == 401) error("配对凭证失效（401），请重新扫码配对")
                if (resp.code == 404) error("电脑端版本不支持运行进程列表（HTTP 404），请升级 Hajimi Desktop")
                if (!resp.isSuccessful) error("拉取运行中进程失败（HTTP ${resp.code}）")
                val body = resp.body?.string().orEmpty()
                RunningProcessCodec.parse(body).getOrThrow()
            }
        }
    }

    /**
     * 通过当前已鉴权的 WebSocket 发送 Protocol v3 统一信封。
     * 返回 false 表示尚未连接或发送失败，调用方可自行决定重试。
     */
    fun sendV3Envelope(
        realm: ProtocolRealm,
        action: String,
        payloadJson: String = "{}",
    ): Boolean {
        val ws = activeWebSocket ?: return false
        val safeAction = action.trim()
        if (safeAction.isEmpty()) return false
        val envelope = ProtocolV3Envelope(
            realm = realm,
            action = safeAction,
            payloadJson = payloadJson,
            ts = System.currentTimeMillis(),
        )
        return runCatching { ws.send(envelope.encode()) }.getOrDefault(false)
    }

    /**
     * 发送严格白名单 Hook 干预动作。
     *
     * 优先走已鉴权的 WSS v3 信封；未连接时回退 `POST /api/hook/action`，
     * 复用固定 TLS 证书的客户端与 `X-Auth-Token`。不存在任意命令执行入口。
     */
    private suspend fun dispatchHookAction(
        payload: JsonObject,
        successMessage: String,
    ): Result<String> = withContext(Dispatchers.IO) {
        val payloadJson = payload.toString()
        if (sendV3Envelope(ProtocolRealm.WATCH, "hook_action", payloadJson)) {
            return@withContext Result.success(successMessage)
        }
        postHookAction(payloadJson, successMessage)
    }

    private fun postHookAction(payloadJson: String, successMessage: String): Result<String> {
        val config = repository.pcConnectionConfig.value
        if (config.host.isBlank() || config.token.isBlank()) {
            return Result.failure(IllegalStateException("电脑尚未连接，请先完成配对"))
        }
        return runCatching {
            val url = routedUrl(config, "api/hook/action")
            val req = Request.Builder()
                .url(url)
                .header("X-Auth-Token", config.token.trim())
                .post(payloadJson.toRequestBody(jsonMediaType))
                .build()
            shortClientFor(config.useTls, config.certFingerprint).newCall(req).execute().use { resp ->
                if (resp.code == 401) error("配对凭证失效（401），请重新扫码配对")
                if (resp.code == 404) error("电脑端版本不支持 Hook 干预（HTTP 404），请升级 Hajimi Desktop")
                if (!resp.isSuccessful) error("Hook 干预失败（HTTP ${resp.code}）")
            }
            successMessage
        }
    }

    /** A cooperative pause is a request to the task runner, never an OS process suspension. */
    suspend fun requestTaskPause(eventId: String, pause: Boolean): Result<String> {
        val current = repository.hookEvents.value.find { it.eventId == eventId }
        if (current == null || !current.allowPause || current.paused == pause ||
            !repository.pcConnectionConfig.value.pinned()) {
            return Result.failure(IllegalStateException("该任务当前不支持此操作"))
        }
        return withContext(Dispatchers.IO) {
            postHookAction(buildJsonObject {
                put("action", if (pause) "pause_task" else "resume_task")
                put("event_id", current.eventId)
            }.toString(), if (pause) "已请求暂停，等待任务响应" else "已请求继续")
        }
    }

    /** 同步确认后才更新本机已读状态。 */
    suspend fun sendAckHookEvent(eventId: String?): Result<String> {
        val payload = buildJsonObject {
            put("action", "ack_event")
            if (eventId != null) put("event_id", eventId) else put("event_id", JsonNull)
        }
        return withContext(Dispatchers.IO) { postHookAction(payload.toString(), "已确认事件") }.onSuccess {
            repository.acknowledgeHookEvent(eventId)
            onHookAck?.invoke(eventId)
        }
    }

    /** PC 隐私护盾：仅发送固定动作名，不携带任何参数。 */
    suspend fun sendPcPrivacyShield(): Result<String> =
        dispatchHookAction(buildJsonObject { put("action", "privacy_shield") }, "已开启电脑隐私护盾")

    /** PC 锁屏：仅发送固定动作名，不携带任何参数。 */
    suspend fun sendPcLockScreen(): Result<String> =
        dispatchHookAction(buildJsonObject { put("action", "lock_screen") }, "已发送电脑锁屏")

    /**
     * 中止失控任务：仅在 [pid] 大于 0 时发送，且必须由 UI 二次确认后调用。
     */
    suspend fun sendTerminateHookPid(eventId: String, pid: Int): Result<String> {
        if (pid <= 0) {
            return Result.failure(IllegalArgumentException("无效的进程号，已拒绝发送中止请求"))
        }
        if (eventId.isBlank()) {
            return Result.failure(IllegalArgumentException("缺少事件编号，已拒绝发送中止请求"))
        }
        val payload = buildJsonObject {
            put("action", "terminate_pid")
            put("event_id", eventId.trim())
            put("pid", pid)
            put("confirmed", true)
        }
        return dispatchHookAction(payload, "已发送中止请求")
    }

    /** 最近一次跨端剪贴板摘要（PC 推送或本机推送），仅保存脱敏预览，不缓存明文。 */
    fun latestClipboardPreview(): ClipboardPreview? = clipboardBridge?.latestPreview()

    /** 读取本机剪贴板文本用于预览展示；空白或超长返回 null。 */
    fun readLocalClipboardForPreview(): String? = clipboardBridge?.readLocalClipboard()

    /** 把 PC 最近推送的剪贴板内容复制到本机剪贴板。 */
    fun copyLatestPcClipboardToLocal(): Result<String> {
        val bridge = clipboardBridge
            ?: return Result.failure(IllegalStateException("剪贴板总线尚未初始化"))
        val cfg = repository.pcConnectionConfig.value
        if (!cfg.useTls || !PinnedLanTlsFactory.isValidSha256Hex(cfg.certFingerprint)) {
            return Result.failure(IllegalStateException("复制电脑内容仅在证书固定的加密连接下可用"))
        }
        return bridge.copyLatestIncomingToClipboard()
    }

    /**
     * 读取本机剪贴板并推送到 PC（首页 / PC 卡片一键调用）。
     *
     * 返回可读结果说明，失败原因直接展示给用户。
     */
    fun pushLocalClipboardToPc(): Result<String> {
        val bridge = clipboardBridge
            ?: return Result.failure(IllegalStateException("剪贴板总线尚未初始化"))
        val cfg = repository.pcConnectionConfig.value
        // 剪贴板只在证书固定且已鉴权的 TLS WSS 通道上传输
        if (!cfg.useTls || !PinnedLanTlsFactory.isValidSha256Hex(cfg.certFingerprint)) {
            return Result.failure(IllegalStateException("剪贴板快传仅在证书固定的加密连接下可用，请先扫码完成 TLS 配对"))
        }
        if (!bridge.isWriteEnabled()) {
            return Result.failure(IllegalStateException("已在设置中关闭安全剪贴板同步"))
        }
        val text = bridge.readLocalClipboard()
            ?: return Result.failure(IllegalArgumentException("本机剪贴板为空或内容过长（上限 16000 字）"))
        val ws = activeWebSocket
            ?: return Result.failure(IllegalStateException("电脑尚未连接，请先完成配对或点击立即重连"))
        val message = bridge.buildPushMessage(text, clientDeviceLabel())
        val sent = runCatching { ws.send(message) }.getOrDefault(false)
        return if (sent) {
            bridge.recordLocalPush(text, clientDeviceLabel())
            Result.success("已推送 ${text.length} 字剪贴板内容到电脑")
        } else {
            Result.failure(IllegalStateException("推送失败：WebSocket 已断开，请重新连接电脑"))
        }
    }

    /** 供设置页切换 PC 写入本机剪贴板的开关。 */
    fun setClipboardWriteEnabled(enabled: Boolean) {
        clipboardBridge?.setWriteEnabled(enabled)
    }

    fun isClipboardWriteEnabled(): Boolean = clipboardBridge?.isWriteEnabled() ?: false

    /**
     * 处理 `hajimilink://sync` 跨端配置同步：
     * - `vps` / `nodes`：加密导入 VPS 只读探针节点（绝不包含任何 SSH 凭据）
     * - `quota` / `rumi`：加密写入 Keystore 保险库，由对应模块在下次启动时读取
     *
     * 调用前提：UI 层必须先通过 [SecureImportConfirmDialog] 完成二次确认，禁止静默调用。
     */
    suspend fun applySyncImport(
        payload: HajimiLinkPayload.SyncImport,
        deviceNodesManager: DeviceNodesManager,
    ): SyncImportResult = withContext(Dispatchers.IO) {
        when (payload.module) {
            SyncModule.VPS, SyncModule.NODES -> {
                val nodes = runCatching { VpsNodeCodec.decodeList(payload.payloadJson) }
                    .getOrElse { err ->
                        return@withContext SyncImportResult(false, "同步载荷解析失败：${err.message}")
                    }
                if (nodes.isEmpty()) {
                    return@withContext SyncImportResult(false, "同步载荷中没有可导入的节点")
                }
                var imported = 0
                var rejected = 0
                for (node in nodes) {
                    val res = deviceNodesManager.saveVpsNode(node.copy(enabled = true))
                    if (res.isSuccess) imported++ else rejected++
                }
                deviceNodesManager.refreshVpsNow()
                SyncImportResult(
                    success = imported > 0,
                    message = buildString {
                        append("已从${payload.module.displayName}导入 $imported 个节点")
                        if (rejected > 0) append("，$rejected 个因安全校验被拒绝")
                    },
                )
            }

            SyncModule.QUOTA -> {
                repository.importEncryptedSyncPayload(
                    com.starrim.andriodhajimi.core.state.HajimiSecureVault.KEY_QUOTA_PAYLOAD,
                    payload.payloadJson,
                )
                SyncImportResult(true, "AI 额度配置已加密导入，请回到额度页刷新")
            }

            SyncModule.RUMI -> {
                repository.importEncryptedSyncPayload(
                    com.starrim.andriodhajimi.core.state.HajimiSecureVault.KEY_RUMI_SETTINGS,
                    payload.payloadJson,
                )
                SyncImportResult(true, "如蜜与 Notion 配置已加密导入，请重启如蜜页生效")
            }
        }
    }

    fun reconnectNow() {
        val cfg = repository.pcConnectionConfig.value
        if (cfg.host.isBlank() || cfg.token.isBlank()) return
        asleepForPowerSave = false
        backoffIndex = 0
        consecutiveFailures = 0
        scope.launch {
            if (!cfg.enabled) {
                if (!repository.updatePcConnectionConfig { if (it == cfg) it.copy(enabled = true) else it }) {
                    repository.updatePcLiveState { it.copy(lastError = "无法保存连接设置，请检查存储空间") }
                }
                return@launch
            }
            val current = repository.pcConnectionConfig.value
            checkUsb(current)
            val statusRes = refreshStatusNow(current)
            if (statusRes.isFailure) {
                tryAutoRediscoverLanHost(current)
            }
            val latest = repository.pcConnectionConfig.value
            connectWebSocket(latest)
        }
    }

    fun disconnectUserRequested() {
        scope.launch {
            if (repository.updatePcConnectionConfig { it.copy(enabled = false) }) {
                disconnectInternal(targetPhase = ConnectionPhase.IDLE, reason = "已手动断开连接")
            } else {
                disconnectInternal(targetPhase = ConnectionPhase.IDLE, reason = "已临时断开，无法保存设置")
            }
        }
    }

    fun stop() {
        networkChangeJob?.cancel()
        peer.disconnected()
        reconnectJob?.cancel()
        reconnectJob = null
        pingLoopJob?.cancel()
        pingLoopJob = null
        screenOffSleepJob?.cancel()
        screenOffSleepJob = null
        activeWebSocket?.close(1000, "Stopped")
        activeWebSocket = null
    }

    private fun startLatencyPingLoop() {
        pingLoopJob?.cancel()
        pingLoopJob = scope.launch {
            while (screenIsOn && activeWebSocket != null) {
                sendLatencyPing()
                delay(5_000L)
            }
        }
    }

    private fun sendLatencyPing() {
        val ws = activeWebSocket ?: return
        val ts = SystemClock.elapsedRealtime()
        ws.send("""{"type":"ping","client_ts":$ts}""")
    }

    @Synchronized
    private fun connectWebSocket(config: PcConnectionConfig) {
        if (!config.enabled || asleepForPowerSave || config != repository.pcConnectionConfig.value) return
        reconnectJob?.cancel()
        pingLoopJob?.cancel()
        activeWebSocket?.close(1000, "Reconnecting")
        activeWebSocket = null

        repository.updatePcLiveState { current ->
            if (current.phase == ConnectionPhase.CONNECTED) current
            else current.copy(phase = ConnectionPhase.CONNECTING, lastError = null)
        }

        val target = endpoint(config)
        val wsUrl = runCatching {
            val httpUrl = HttpUrl.Builder()
                .scheme(if (config.useTls) "https" else "http")
                .host(target.host.trim())
                .port(target.port)
                .addPathSegments("ws/heartbeat")
                .apply { if (!config.useTls) addQueryParameter("token", config.token.trim()) }
                .build()
                .toString()
            if (config.useTls) {
                httpUrl.replaceFirst("https://", "wss://")
            } else {
                httpUrl.replaceFirst("http://", "ws://")
            }
        }.getOrElse { err ->
            repository.updatePcLiveState {
                it.copy(
                    phase = ConnectionPhase.DISCONNECTED,
                    latencyMs = null,
                    lastError = "电脑地址格式不正确：${err.message}",
                )
            }
            return
        }

        val request = Request.Builder()
            .url(wsUrl)
            .apply {
                if (config.token.isNotBlank()) {
                    header("X-Auth-Token", config.token.trim())
                }
            }
            .build()

        val wsClient = wsClientFor(config.useTls, config.certFingerprint)
        val ws = wsClient.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    if (!isCurrent(webSocket, config)) {
                        webSocket.close(1000, "Superseded")
                        return
                    }
                    peer.connected(if (target.host == UsbRoute.LOOPBACK) "USB" else "局域网")
                    reportPower(force = true)
                    refreshHookHistory(config, webSocket)
                    backoffIndex = 0
                    consecutiveFailures = 0
                    repository.updatePcLiveState {
                        it.copy(
                            phase = ConnectionPhase.CONNECTED,
                            lastError = null,
                        )
                    }
                    if (screenIsOn) {
                        startLatencyPingLoop()
                    }
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (!isCurrent(webSocket, config)) return
                    // Protocol v3 优先：统一信封（含兼容解码的 v2 module_event）先进入模块事件总线，
                    // 再交给既有剪贴板总线做二次消费，保证 v2 同步路径 100% 兼容。
                    val v3Envelope = ProtocolV3Envelope.decode(text)
                    if (v3Envelope != null) {
                        _v3Envelopes.tryEmit(v3Envelope)
                        if (v3Envelope.realm == ProtocolRealm.MAJULA && v3Envelope.action == "sync_updated") {
                            onMajulaSyncUpdated?.invoke()
                        }
                        if (config.pinned()) {
                            if (v3Envelope.realm == ProtocolRealm.WATCH) receiveWatchEvent(v3Envelope)
                            if (v3Envelope.realm == ProtocolRealm.CORE) clipboardBridge?.handleIncomingText(text)
                        }
                        return
                    }
                    if (text.contains("\"pong\"")) {
                        runCatching {
                            val pong = json.decodeFromString<WsPongPayload>(text)
                            val sentTs = pong.clientTs
                            if (pong.type == "pong" && sentTs != null) {
                                val rtt = (SystemClock.elapsedRealtime() - sentTs).toInt().coerceIn(1, 9999)
                                repository.updatePcLiveState {
                                    it.copy(
                                        phase = ConnectionPhase.CONNECTED,
                                        latencyMs = rtt,
                                        lastHeartbeatAtMillis = System.currentTimeMillis(),
                                    )
                                }
                            }
                        }
                        return
                    }
                    runCatching {
                        val payload = json.decodeFromString<PcStatusPayload>(text)
                        if (payload.type == "status") {
                            applyPayload(payload, measuredLatencyMs = null)
                        }
                    }
                }
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (!detach(webSocket)) return
                    if (code == 4401) {
                        repository.updatePcLiveState {
                            it.copy(
                                phase = ConnectionPhase.AUTH_ERROR,
                                latencyMs = null,
                                lastError = PcTroubleshooting.friendlyNetworkError("401"),
                            )
                        }
                        return
                    }
                    if (!asleepForPowerSave && repository.pcConnectionConfig.value.enabled) {
                        repository.updatePcLiveState {
                            it.copy(
                                phase = ConnectionPhase.DISCONNECTED,
                                latencyMs = null,
                                lastError = "电脑端服务已关闭，重新启动 Hajimi Desktop 后将自动发现并重连。",
                            )
                        }
                        scheduleReconnect()
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (!detach(webSocket)) return
                    if (response?.code == 401) {
                        repository.updatePcLiveState {
                            it.copy(
                                phase = ConnectionPhase.AUTH_ERROR,
                                latencyMs = null,
                                lastError = PcTroubleshooting.friendlyNetworkError("401"),
                            )
                        }
                        return
                    }
                    if (!asleepForPowerSave && repository.pcConnectionConfig.value.enabled) {
                        repository.updatePcLiveState {
                            it.copy(
                                phase = ConnectionPhase.DISCONNECTED,
                                latencyMs = null,
                                lastError = PcTroubleshooting.friendlyNetworkError(t.message),
                            )
                        }
                        scheduleReconnect()
                    }
                }
            },
        )
        activeWebSocket = ws
    }

    @Synchronized
    private fun isCurrent(socket: WebSocket, cfg: PcConnectionConfig) =
        socket === activeWebSocket && repository.pcConnectionConfig.value == cfg

    @Synchronized
    private fun detach(socket: WebSocket): Boolean {
        if (socket !== activeWebSocket) return false
        activeWebSocket = null
        pingLoopJob?.cancel()
        peer.disconnected()
        return true
    }

    private fun scheduleReconnect() {
        if (asleepForPowerSave || !repository.pcConnectionConfig.value.enabled) return
        reconnectJob?.cancel()
        val baseDelay = backoffScheduleMs[backoffIndex.coerceAtMost(backoffScheduleMs.lastIndex)]
        val delayMs = effectiveBackoffMs(if (peer.reason.value == null) baseDelay else maxOf(15_000L, baseDelay))
        backoffIndex = (backoffIndex + 1).coerceAtMost(backoffScheduleMs.lastIndex)
        consecutiveFailures += 1
        val shouldProbeLan = consecutiveFailures >= 2 && (consecutiveFailures % 2 == 0)

        reconnectJob = scope.launch {
            delay(delayMs)
            val cfg = repository.pcConnectionConfig.value
            if (!asleepForPowerSave && (screenIsOn || repository.visualConfig.value.screenOffMonitorEnabled) && cfg.enabled && cfg.host.isNotBlank() && cfg.token.isNotBlank()) {
                try {
                    if (checkUsb(cfg)) {
                        connectWebSocket(cfg)
                        return@launch
                    }
                    if (shouldProbeLan && tryAutoRediscoverLanHost(cfg)) return@launch
                    connectWebSocket(cfg)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    if (activeWebSocket == null && repository.pcConnectionConfig.value == cfg) scheduleReconnect()
                }
            }
        }
    }

    @Synchronized
    private fun disconnectInternal(targetPhase: ConnectionPhase, reason: String?) {
        peer.disconnected()
        peer.reason.value = null
        peer.intentionalAt.value = 0L
        reconnectJob?.cancel()
        reconnectJob = null
        pingLoopJob?.cancel()
        pingLoopJob = null
        activeWebSocket?.close(1000, "Paused")
        activeWebSocket = null
        repository.updatePcLiveState {
            it.copy(
                phase = targetPhase,
                latencyMs = null,
                lastError = reason ?: it.lastError,
            )
        }
    }

    private fun applyPayload(payload: PcStatusPayload, measuredLatencyMs: Int?) {
        if (repository.pcConnectionConfig.value.pinned()) {
            peer.update(payload, onLowBattery)
            reportPower()
        }
        repository.updatePcLiveState { current ->
            current.copy(
                phase = ConnectionPhase.CONNECTED,
                hostName = payload.hostName,
                cpuPercent = payload.cpuPercent,
                memoryPercent = payload.memoryPercent,
                watchedProcesses = payload.watchedProcesses,
                uptimeSec = payload.uptimeSec,
                allHealthy = payload.allHealthy,
                lastHealthyReason = payload.reason,
                lastHeartbeatAtMillis = System.currentTimeMillis(),
                lastError = null,
                latencyMs = measuredLatencyMs ?: current.latencyMs,
                pulseState = payload.pulseSemantics,
            )
        }
    }

    companion object {
        private const val SCREEN_OFF_BACKOFF_MULTIPLIER = 3L
        private const val SCREEN_OFF_BACKOFF_CAP_MS = 120_000L
    }
}
