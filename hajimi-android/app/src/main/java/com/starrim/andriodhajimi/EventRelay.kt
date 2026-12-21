package com.starrim.andriodhajimi

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.*
import androidx.compose.ui.unit.dp
import com.starrim.andriodhajimi.core.state.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import org.json.JSONObject
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import java.time.LocalTime
import java.time.format.DateTimeFormatter

class EventRelay(private val app: HajimiApplication) {
    private class Settings(val endpoint: String, val credential: String, val fingerprint: String)
    private val vault = HajimiSecureVault.getInstance(app)
    private val state = MutableStateFlow("已关闭")
    val status = state.asStateFlow()
    private var job: Job? = null
    private var requestInFlight: HttpsURLConnection? = null
    private val progressKey = "remote_progress_v2"
    private val storageKey = "remote_events_v1"
    @Volatile private var settings: Settings? = null
    @Volatile private var generation = 0
    val address get() = settings?.endpoint.orEmpty()

    fun start() {
        settings = runCatching {
            val obj = JSONObject(vault.getString(storageKey) ?: return@runCatching null)
            Settings(obj.getString("endpoint"), obj.getString("credential"), obj.getString("fingerprint"))
        }.getOrNull()
        // Also stop an already running request when the phone is unpaired or disconnected.
        app.appScope.launch(Dispatchers.IO) {
            app.stateRepository.pcConnectionConfig.collect { refresh() }
        }
    }

    @Synchronized
    fun save(endpoint: String, credential: String): Boolean {
        val cfg = app.stateRepository.pcConnectionConfig.value
        val token = credential.trim().ifEmpty {
            settings?.takeIf { it.endpoint == endpoint && it.fingerprint == cfg.certFingerprint }?.credential.orEmpty()
        }
        if (!cfg.enabled || !cfg.useTls || cfg.certFingerprint.isBlank() || cfg.token.length < 32) {
            state.value = "请先完成电脑配对"
            return false
        }
        if (runCatching { RelayCodec.topic(endpoint) }.isFailure ||
            endpoint.length > 512 || !token.matches(Regex("[A-Za-z0-9_~.+/=-]{8,512}"))) {
            state.value = "请检查 HTTPS 主题地址和接收专用令牌"
            return false
        }
        val data = JSONObject().put("endpoint", endpoint).put("credential", token)
            .put("fingerprint", cfg.certFingerprint).toString()
        if (!vault.commitString(storageKey, data)) {
            state.value = "无法安全保存"
            return false
        }
        settings = Settings(endpoint, token, cfg.certFingerprint)
        refresh()
        return true
    }

    @Synchronized
    fun disable() {
        stopRequest()
        settings = null
        vault.commitString(progressKey, null)
        state.value = if (vault.commitString(storageKey, null)) "已关闭" else "本次已关闭，未能清除配置"
    }

    private fun stopRequest() {
        generation++
        job?.cancel()
        job = null
        val pending = requestInFlight ?: return
        requestInFlight = null
        app.appScope.launch(Dispatchers.IO) { runCatching { pending.disconnect() } }
    }

    private fun current(profile: Settings, cfg: PcConnectionConfig, epoch: Int): Boolean =
        epoch == generation && settings === profile && cfg == app.stateRepository.pcConnectionConfig.value &&
            cfg.enabled && cfg.useTls && cfg.certFingerprint.isNotBlank() &&
            cfg.certFingerprint == profile.fingerprint && cfg.token.length >= 32

    @Synchronized
    fun refresh() {
        val profile = settings ?: return
        stopRequest()
        val epoch = generation
        val cfg = app.stateRepository.pcConnectionConfig.value
        if (!current(profile, cfg, epoch)) {
            state.value = "等待原配对电脑，已暂停接收"
            return
        }
        state.value = "检查收件箱…"
        job = app.appScope.launch(Dispatchers.IO) {
            var backoff = 15L
            while (isActive && current(profile, cfg, epoch)) {
                val result = try {
                    poll(profile, cfg, epoch)
                } catch (cancel: CancellationException) { throw cancel }
                  catch (_: Exception) { "未能收取，稍后重试" }
                synchronized(this@EventRelay) {
                    if (!isActive || !current(profile, cfg, epoch)) return@launch
                    state.value = result
                }
                if (result.startsWith("无读取权限")) break
                val connected = app.stateRepository.pcLiveState.value.phase == ConnectionPhase.CONNECTED
                if (result.startsWith("正在补收")) {
                    backoff = 15L
                    delay(750L)
                } else if (result.startsWith("已检查")) {
                    backoff = 15L
                    delay(if (connected) 120_000 else 30_000)
                } else {
                    delay(backoff * 1000)
                    backoff = minOf(900L, backoff * 2)
                }
            }
        }
    }

    private fun poll(profile: Settings, cfg: PcConnectionConfig, epoch: Int): String {
        val topic = RelayCodec.topic(profile.endpoint)
        val progress = vault.getString(progressKey)?.let { runCatching { JSONObject(it) }.getOrNull() }
            ?.takeIf { it.optString("endpoint") == profile.endpoint && it.optString("fingerprint") == profile.fingerprint }
            ?: JSONObject().put("endpoint", profile.endpoint).put("fingerprint", profile.fingerprint)
        val since = RelayCodec.since(progress.optString("cursor"), progress.optLong("savedAt"), System.currentTimeMillis())
        val request = URL(profile.endpoint + "/json?poll=1&since=" + since).openConnection() as HttpsURLConnection
        request.instanceFollowRedirects = false
        request.connectTimeout = 8000
        request.readTimeout = 12000
        request.useCaches = false
        request.setRequestProperty("Authorization","Bearer " + profile.credential)
        request.setRequestProperty("Accept-Encoding", "identity")
        try {
            synchronized(this) {
                if (!current(profile, cfg, epoch)) return "已暂停"
                requestInFlight = request
            }
            when (request.responseCode) {
                401,403 -> return "无读取权限，请检查接收令牌"
                400,404 -> {
                    if (since != "1h") synchronized(this) {
                        if (current(profile, cfg, epoch)) {
                            progress.remove("cursor")
                            vault.commitString(progressKey, progress.toString())
                        }
                    }
                    return "主题或收件位置无效，稍后重试"
                }
                200 -> Unit
                else -> return "服务未就绪，稍后重试"
            }
            val now = System.currentTimeMillis()
            val truncated = request.getHeaderField("X-Messages-Truncated") == "1"
            val messages = mutableListOf<RelayCodec.Event>()
            var mismatched = false
            val page = request.inputStream.use { stream ->
                RelayCodec.readPage(stream, topic, since) { packet ->
                    if (!current(profile, cfg, epoch)) throw CancellationException("Relay profile changed")
                    val event = RelayCodec.open(packet, cfg.token, topic, now)
                    if (event != null) messages.add(event) else mismatched = true
                }
            }
            val seen = progress.optString("seen").split(',').filter { it.isNotEmpty() }.toMutableSet()
            for (event in messages.sortedBy { it.time }) {
                if (event.id in seen) continue
                synchronized(this) {
                    if (!current(profile, cfg, epoch)) return "已暂停"
                    val store = app.alertStore
                    val candidate = if (event.key == "remote:test") event.copy(key = "remote:test:${event.id}") else event
                    synchronized(store) {
                        if (RelayCodec.shouldNotify(candidate, store.alerts.value, app.stateRepository.hookEvents.value)) {
                            store.postAlert(candidate.severity, candidate.source, candidate.title, candidate.message,
                                candidate.key, candidate.time)
                        }
                    }
                    seen.add(event.id)
                }
            }
            synchronized(this) {
                if (!current(profile, cfg, epoch)) return "已暂停"
                if (page.cursor != null || messages.isNotEmpty()) {
                    if (page.cursor != null) progress.put("cursor", page.cursor).put("savedAt", now)
                    progress.put("seen", seen.toList().takeLast(512).joinToString(","))
                    if (!vault.commitString(progressKey, progress.toString())) return "未能保存收件位置，稍后重试"
                }
            }
            if (page.more) return "正在补收历史消息…"
            if (truncated) return "已检查 · 服务端只保留了部分消息"
            if (mismatched && messages.isEmpty()) return "消息过期、设备时间不一致或配对不符"
            return "已检查 · " + LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm"))
        } finally {
            synchronized(this) { if (requestInFlight === request) requestInFlight = null }
            request.disconnect()
        }
    }
}

@Composable
fun RelaySettings() {
    val relay = (LocalContext.current.applicationContext as HajimiApplication).relay
    val status by relay.status.collectAsState()
    var address by remember { mutableStateOf(relay.address) }
    var token by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf(false) }
    Text(status, style = MaterialTheme.typography.bodyMedium)
    if (!editing) {
        Row {
            TextButton(onClick = { editing = true }) { Text(if (relay.address.isEmpty()) "连接 ntfy" else "更改接收设置") }
            if (relay.address.isNotEmpty()) TextButton(onClick = { relay.refresh() }) { Text("立即收取") }
        }
    } else {
        fun close() {
            token = ""
            address = relay.address
            editing = false
        }
        AlertDialog(
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            onDismissRequest = { close() },
            title = { Text("异地提醒") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("与电脑使用同一个私有主题。手机只接收最近一小时的任务和告警，后台送达可能延迟。")
                    OutlinedTextField(address, { address = it.take(512) }, singleLine = true,
                        label = { Text("HTTPS 主题地址") }, modifier = Modifier.fillMaxWidth(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                    OutlinedTextField(token, { token = it.take(512) }, singleLine = true,
                        label = { Text("只读令牌") }, modifier = Modifier.fillMaxWidth(),
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                    if (relay.address.isNotBlank() && relay.address == address.trim()) {
                        Text("沿用现有令牌时可以留空。", style = MaterialTheme.typography.bodySmall)
                    }
                    Text(status, style = MaterialTheme.typography.bodySmall)
                    if (relay.address.isNotBlank()) TextButton(onClick = {
                        relay.disable()
                        close()
                    }) { Text("停用并清除令牌", color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = {
                TextButton(onClick = { if (relay.save(address.trim(), token)) close() }) { Text("保存并接收") }
            },
            dismissButton = { TextButton(onClick = { close() }) { Text("取消") } },
        )
    }
}
