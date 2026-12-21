package com.starrim.andriodhajimi

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.starrim.andriodhajimi.core.state.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import org.json.JSONObject
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.security.MessageDigest

internal class ProfileSync(private val app: HajimiApplication) {
    private val prefs = app.getSharedPreferences("profile_sync", 0)
    private val vault = HajimiSecureVault.getInstance(app)
    private val lock = Mutex()
    private val automatic = MutableStateFlow(prefs.getString("automatic", "").orEmpty())
    val status = MutableStateFlow("等待同步")
    val busy = MutableStateFlow(false)
    val conflict = MutableStateFlow<String?>(null)
    private fun peer(cfg: PcConnectionConfig): String {
        if (cfg.token.isBlank() || cfg.certFingerprint.isBlank() || !cfg.useTls) return ""
        val bytes = MessageDigest.getInstance("SHA-256").digest((cfg.certFingerprint + cfg.token).toByteArray())
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }
    val enabled = combine(automatic, app.stateRepository.pcConnectionConfig) { key, cfg ->
        key.isNotEmpty() && key == peer(cfg)
    }.stateIn(app.appScope, SharingStarted.Eagerly, false)

    fun setEnabled(value: Boolean) {
        val key = if (value) peer(app.stateRepository.pcConnectionConfig.value) else ""
        if (value && key.isBlank()) { status.value = "请先配对电脑"; return }
        prefs.edit().putString("automatic", key).apply()
        automatic.value = key
        if (!value) status.value = "已关闭自动同步"
    }

    fun start() {
        app.appScope.launch {
            combine(enabled, app.stateRepository.pcLiveState.map { it.phase }.distinctUntilChanged(),
                app.stateRepository.pcConnectionConfig) { auto, phase, cfg ->
                if (auto && phase == ConnectionPhase.CONNECTED && cfg.enabled) cfg else null
            }.collectLatest { cfg ->
                if (cfg == null) return@collectLatest
                delay(1500)
                while (currentCoroutineContext().isActive) {
                    if (conflict.value == null) sync(null, false)
                    delay(120_000)
                }
            }
        }
        app.appScope.launch {
            app.stateRepository.pcConnectionConfig.map { peer(it) }.distinctUntilChanged().collect {
                conflict.value = null
                status.value = "等待同步"
            }
        }
    }

    fun now(ticket: String? = null, phone: Boolean = false) {
        app.appScope.launch { sync(ticket, phone) }
    }

    private suspend fun sync(ticket: String?, phone: Boolean) {
        if (!lock.tryLock()) return
        busy.value = true
        try {
            val cfg = app.stateRepository.pcConnectionConfig.value
            val key = peer(cfg)
            if (!cfg.enabled || key.isBlank() || app.stateRepository.pcLiveState.value.phase != ConnectionPhase.CONNECTED) {
                status.value = "请先连接已配对的电脑"
                return
            }
            status.value = "正在核对两端配置…"
            suspend fun request(body: JSONObject): JSONObject? {
                currentCoroutineContext().ensureActive()
                val (code, text) = app.pcLinkManager.exchangeProfiles(cfg, body.put("version",1).toString())
                currentCoroutineContext().ensureActive()
                if (code == 200) return JSONObject(text).also { require(it.getInt("version") == 1) }
                status.value = when (code) {
                    403 -> "请在电脑「已配对设备」中为本机开启同步配置"
                    409 -> "电脑配置刚刚变更，请重新同步"
                    404 -> "请更新电脑端 Hajimi"
                    422 -> "电脑拒绝保存，请检查地址、密钥和证书设置"
                    else -> "同步失败，请检查连接后重试"
                }
                return null
            }
            app.quotaRepository.ensureLoaded()
            val expected = ProfileData.snapshot(app)
            val incoming = request(JSONObject().put("op","read")) ?: return
            val baseKey = "profiles_" + key
            val plan = ProfileMerge.plan(expected.toString(), incoming.getJSONObject("data").toString(),
                vault.getString(baseKey) ?: "{}", ticket, phone)
            if (plan.conflicts > 0) {
                status.value = "${plan.conflicts} 条配置有冲突，请选择保留哪一端的版本"
                conflict.value = plan.ticket
                return
            }
            conflict.value = null
            val result = JSONObject(plan.result)
            if (plan.phoneChanged && !ProfileData.validate(app, result)) {
                status.value = "手机无法接收这些配置，请检查平台地址、证书和密钥"
                return
            }
            if (plan.pcChanged) {
                if (ProfileData.snapshot(app).toString() != expected.toString()) {
                    status.value = "手机配置已变更，请重新同步"
                    return
                }
                request(JSONObject().put("op","apply").put("revision",incoming.getString("revision"))
                    .put("data",result)) ?: return
            }
            if (cfg != app.stateRepository.pcConnectionConfig.value) return
            if (plan.phoneChanged && !ProfileData.apply(app, result, expected)) {
                status.value = "手机未保存，请检查配置后重试"
                return
            }
            if (vault.getString(baseKey) != plan.baseline && !vault.commitString(baseKey, plan.baseline)) {
                status.value = "配置已同步，但未保存此次同步记录"
                return
            }
            val time = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm"))
            val saved = ProfileData.snapshot(app)
            status.value = "$time 已同步 · ${saved.getJSONArray("quotas").length()} 个订阅 · ${saved.getJSONArray("nodes").length()} 个节点"
        } catch (e: CancellationException) {
            status.value = "同步已暂停"
            throw e
        } catch (_: Exception) {
            status.value = "同步未完成，请检查连接和两端配置"
        } finally {
            busy.value = false
            lock.unlock()
        }
    }
}

@Composable
internal fun ProfileSyncSettings() {
    val sync = (LocalContext.current.applicationContext as HajimiApplication).profiles
    val auto by sync.enabled.collectAsState()
    val message by sync.status.collectAsState()
    val busy by sync.busy.collectAsState()
    val ticket by sync.conflict.collectAsState()
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("连接时自动同步", Modifier.weight(1f))
        Switch(checked = auto, onCheckedChange = sync::setEnabled)
    }
    Text("通过已配对的加密连接同步 API 订阅、设备节点和对应密钥。请先在电脑的「已配对设备」中授权。删除仅在本机生效，另一端仍保留的项目会在同步时补回。",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Text(message, style = MaterialTheme.typography.bodyMedium)
    if (ticket != null) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(enabled = !busy, onClick = { sync.now(ticket, true) }) { Text("保留手机版本") }
            TextButton(enabled = !busy, onClick = { sync.now(ticket, false) }) { Text("保留电脑版本") }
        }
    }
    FilledTonalButton(enabled = !busy, onClick = { sync.now() }) { Text("立即同步") }
}
