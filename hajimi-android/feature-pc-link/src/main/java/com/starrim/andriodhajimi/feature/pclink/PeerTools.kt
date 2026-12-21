package com.starrim.andriodhajimi.feature.pclink

import android.widget.Toast
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BatterySaver
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarBorder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.starrim.andriodhajimi.ui.HajimiIcon

@Composable
internal fun PowerButton(manager: PcLinkManager) {
    val battery by manager.desktopBattery.collectAsState()
    val charging by manager.desktopCharging.collectAsState()
    val threshold by manager.batteryThreshold.collectAsState()
    val sharing by manager.sharePhonePower.collectAsState()
    var open by remember { mutableStateOf(false) }
    TextButton(onClick = { open = true }) {
        HajimiIcon(Icons.Rounded.BatterySaver, null, Modifier.size(17.dp))
        Text(
            battery?.let { "$it%" + if (charging == true) " 充电中" else "" } ?: "电量提醒",
            modifier = Modifier.padding(start = 4.dp),
            style = MaterialTheme.typography.labelMedium,
        )
    }
    if (open) AlertDialog(
        onDismissRequest = { open = false },
        title = { Text("设备电量") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(battery?.let { "电脑剩余 $it%" } ?: "电脑暂未上报电量")
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("向已配对的电脑共享手机电量", Modifier.weight(1f))
                    Switch(checked = sharing, onCheckedChange = { manager.configurePower(threshold, it) })
                }
                Text("电量低于或达到以下值时提醒，充电时不打扰。", style = MaterialTheme.typography.bodySmall)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(0, 10, 15, 20, 30).forEach { limit ->
                        FilterChip(
                            selected = limit == threshold,
                            onClick = { manager.configurePower(limit, sharing) },
                            label = { Text(if (limit == 0) "关闭" else "$limit%") },
                        )
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { open = false }) { Text("完成") } },
    )
}

@Composable
internal fun ClipboardHistoryButton(manager: PcLinkManager) {
    val shelf = manager.clipboardShelf ?: return
    var show by remember { mutableStateOf(false) }
    IconButton(onClick = { show = true }) {
        HajimiIcon(Icons.Rounded.History, "跨端剪贴板历史", Modifier.size(20.dp))
    }
    if (show) ClipboardHistoryDialog(shelf, manager) { show = false }
}

@Composable
private fun ClipboardHistoryDialog(shelf: ClipboardShelf, manager: PcLinkManager, dismiss: () -> Unit) {
    val context = LocalContext.current
    val clips by shelf.entries.collectAsState()
    val hours by shelf.hours.collectAsState()
    var sync by remember { mutableStateOf(manager.isClipboardWriteEnabled()) }
    var query by remember { mutableStateOf("") }
    var revealed by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { shelf.prune() }
    AlertDialog(
        onDismissRequest = dismiss,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text("剪贴板历史") },
        text = {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().heightIn(max = 480.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("跨端同步", Modifier.weight(1f))
                        Switch(checked = sync, onCheckedChange = {
                            sync = it
                            manager.setClipboardWriteEnabled(it)
                        })
                    }
                    Text("普通记录只留在内存，到期移除。收藏后在本机加密保留，最多 10 条。", style = MaterialTheme.typography.bodySmall)
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(0, 1, 24).forEach { ttl ->
                            FilterChip(
                                selected = hours == ttl,
                                onClick = { shelf.configure(ttl) },
                                label = { Text(if (ttl == 0) "不记录" else "$ttl 小时") },
                            )
                        }
                    }
                }
                if (clips.isNotEmpty()) {
                    item {
                        OutlinedTextField(
                            value = query, onValueChange = { query = it.take(120) },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text("搜索记录") }, singleLine = true,
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            TextButton(onClick = { revealed = !revealed }) { Text(if (revealed) "隐藏正文" else "显示正文") }
                            TextButton(onClick = shelf::clearRecent) { Text("清空未收藏") }
                        }
                    }
                }
                val shown = clips.filter { it.text.contains(query.trim(), ignoreCase = true) }
                if (shown.isEmpty()) item {
                    Text(if (query.isBlank()) "还没有记录" else "没有匹配的记录", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                items(shown) { clip ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                (if (clip.fromPc) "电脑" else "手机") + " · ${clip.text.length} 字",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                if (revealed) clip.text.take(140) else "••••••",
                                maxLines = 3, overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        IconButton(onClick = {
                            if (!shelf.toggle(clip)) Toast.makeText(context, "收藏已满或记录已过期", Toast.LENGTH_SHORT).show()
                        }) {
                            HajimiIcon(
                                if (clip.starred) Icons.Rounded.Star else Icons.Rounded.StarBorder,
                                if (clip.starred) "取消收藏" else "收藏",
                                Modifier.size(20.dp),
                            )
                        }
                        IconButton(onClick = {
                            val message = if (shelf.copy(clip)) "已复制" else "该记录已过期或无法复制"
                            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                        }) { HajimiIcon(Icons.Rounded.ContentPaste, "复制", Modifier.size(20.dp)) }
                        IconButton(onClick = { shelf.delete(clip) }) { HajimiIcon(Icons.Rounded.Delete, "删除", Modifier.size(20.dp)) }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = dismiss) { Text("完成") } },
    )
}
