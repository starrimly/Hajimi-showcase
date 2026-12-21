package com.starrim.andriodhajimi.feature.pclink

import com.starrim.andriodhajimi.ui.HajimiIcon
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import java.io.File
import android.util.AtomicFile
import kotlinx.coroutines.launch
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Read only the public status page. Node credentials and PC pairing stay separate. */
@Composable
fun StatusPageCard() {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val file = remember(context) { AtomicFile(File(context.noBackupFilesDir, "status-page.txt")) }
    var address by remember { mutableStateOf<String?>(null) }
    var editing by remember { mutableStateOf(false) }
    LaunchedEffect(file) {
        address = withContext(Dispatchers.IO) {
            runCatching { file.openRead().bufferedReader().use { it.readLine()?.trim() } }.getOrNull().orEmpty()
        }
    }
    if (editing) {
        StatusPageEditor(file, !address.isNullOrBlank(), onDismiss = { editing = false }) {
            context.getSharedPreferences("service_counts", 0).edit().clear().apply()
            address = it
            editing = false
        }
    }
    if (address == null) return
    if (address.isNullOrBlank()) {
        OutlinedButton(onClick = { editing = true }, modifier = Modifier.fillMaxWidth()) {
            HajimiIcon(Icons.Rounded.Dns, null)
            Spacer(Modifier.width(10.dp))
            Text("连接服务器状态页")
        }
        return
    }
    key(address) { Readings(requireNotNull(address), lifecycle) { editing = true } }
}

@Composable
private fun StatusPageEditor(file: AtomicFile, configured: Boolean, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var input by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun save(value: String) {
        if (saving) return
        if (value.isNotEmpty() && runCatching { StatusPage.endpoints(value) }.isFailure) {
            message = "请使用 HTTPS 地址，路径为 /status/页面名"
            return
        }
        saving = true
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    val stream = file.startWrite()
                    try {
                        stream.write(value.toByteArray())
                        file.finishWrite(stream)
                    } catch (e: Exception) {
                        file.failWrite(stream)
                        throw e
                    }
                }.isSuccess
            }
            saving = false
            if (ok) onSave(value) else message = "未能保存，请重试"
        }
    }
    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text(if (configured) "更换状态页" else "连接服务器") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("填写 Uptime Kuma 公开状态页的完整地址，无需账号或密钥。")
                OutlinedTextField(value = input, onValueChange = { input = it.take(512); message = "" },
                    singleLine = true, label = { Text("状态页地址") }, isError = message.isNotEmpty(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                if (message.isNotEmpty()) Text(message, color = MaterialTheme.colorScheme.error)
                if (configured) TextButton(enabled = !saving, onClick = { save("") }) { Text("停止读取并移除地址") }
            }
        },
        confirmButton = { TextButton(enabled = input.isNotBlank() && !saving, onClick = { save(input.trim()) }) { Text("保存") } },
        dismissButton = { TextButton(enabled = !saving, onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
private fun Readings(address: String, lifecycle: Lifecycle, onEdit: () -> Unit) {
    val context = LocalContext.current.applicationContext
    var services by remember { mutableStateOf(emptyList<ServiceReading>()) }
    var checked by remember { mutableStateOf("") }
    var error by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf(false) }
    val retry = remember { Channel<Unit>(Channel.RENDEZVOUS) }

    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            try {
                while (true) {
                    busy = true
                    try {
                        services = withContext(Dispatchers.IO) { StatusPage.fetch(address) }
                        context.getSharedPreferences("service_counts", 0).edit()
                            .putInt("online", services.count { it.state == ServiceState.Up })
                            .putInt("total", services.size)
                            .putLong("updatedAt", System.currentTimeMillis())
                            .apply()
                        checked = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm"))
                        error = false
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        error = true
                    } finally {
                        busy = false
                    }
                    withTimeoutOrNull(60_000) { retry.receive() }
                }
            } finally {
                expanded = false
            }
        }
    }

    val up = services.count { it.state == ServiceState.Up }
    val colors = MaterialTheme.colorScheme
    val summary = when {
        error && services.isEmpty() -> "暂时无法更新"
        error -> "更新失败，见上次结果"
        services.isEmpty() -> "正在检查"
        else -> "$up / ${services.size} 在线"
    }
    Surface(shape = RoundedCornerShape(22.dp), color = colors.surfaceContainerLow) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Row(
                    Modifier.weight(1f).clickable(enabled = services.isNotEmpty()) { expanded = !expanded }
                        .padding(vertical = 10.dp, horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Surface(shape = RoundedCornerShape(14.dp), color = colors.tertiaryContainer) {
                        HajimiIcon(Icons.Rounded.Dns, null, Modifier.padding(10.dp).size(22.dp), tint = colors.onTertiaryContainer)
                    }
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("服务器", style = MaterialTheme.typography.titleMedium)
                            if (checked.isNotBlank()) Text(checked, Modifier.padding(start = 8.dp),
                                style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                        }
                        Text(summary, style = MaterialTheme.typography.bodyMedium,
                            color = if (error || services.any { it.state == ServiceState.Down }) colors.error else colors.onSurfaceVariant)
                    }
                    if (services.isNotEmpty()) {
                        HajimiIcon(if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                            if (expanded) "收起服务" else "查看服务", tint = colors.onSurfaceVariant)
                    }
                }
                IconButton(onClick = onEdit) {
                    HajimiIcon(Icons.Rounded.Tune, "更换状态页", tint = colors.onSurfaceVariant)
                }
                IconButton(enabled = !busy, onClick = { retry.trySend(Unit) }) {
                    if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    else HajimiIcon(Icons.Rounded.Refresh, "刷新服务器状态", tint = colors.primary)
                }
            }
            AnimatedVisibility(expanded) {
                Column {
                    HorizontalDivider(color = colors.outlineVariant)
                    if (error) Text("以下是上次结果", style = MaterialTheme.typography.labelMedium,
                        color = colors.error, modifier = Modifier.padding(6.dp))
                    services.forEach { service ->
                        Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f).padding(end = 8.dp)) {
                                Text(service.name, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.bodyMedium)
                                val samples = service.samples
                                if (samples.size >= 2) {
                                    val lastDown = samples.lastOrNull { !it.second }?.first
                                    val upCount = samples.count { it.second }
                                    val suffix = lastDown?.let {
                                        val time = java.time.Instant.ofEpochSecond(it).atZone(java.time.ZoneId.systemDefault())
                                        " · 最近离线 " + time.format(DateTimeFormatter.ofPattern("HH:mm"))
                                    }.orEmpty()
                                    Text("近期在线 $upCount/${samples.size} 次$suffix",
                                        style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                                    androidx.compose.foundation.Canvas(Modifier.padding(top = 4.dp).fillMaxWidth().height(4.dp)) {
                                        val w = size.width / samples.size
                                        samples.forEachIndexed { i, sample ->
                                            drawRect(if (sample.second) colors.primary.copy(alpha = .48f) else colors.error,
                                                topLeft = androidx.compose.ui.geometry.Offset(i * w, 0f),
                                                size = androidx.compose.ui.geometry.Size((w - 1f).coerceAtLeast(1f), size.height))
                                        }
                                    }
                                }
                            }
                            Text(service.ping?.let { "$it ms   " }.orEmpty() + service.state.label,
                                style = MaterialTheme.typography.labelLarge,
                                color = when (service.state) {
                                    ServiceState.Down -> colors.error
                                    ServiceState.Up -> colors.onSurfaceVariant
                                    else -> colors.tertiary
                                })
                        }
                    }
                }
            }
        }
    }
}
