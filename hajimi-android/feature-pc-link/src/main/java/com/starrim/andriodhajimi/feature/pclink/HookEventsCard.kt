package com.starrim.andriodhajimi.feature.pclink

import com.starrim.andriodhajimi.ui.HajimiIcon
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.StopCircle
import androidx.compose.material.icons.rounded.TaskAlt
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.FilterChip
import com.starrim.andriodhajimi.core.state.HookUsageSummary
import java.time.LocalDate
import java.time.ZoneId
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.starrim.andriodhajimi.core.state.HajimiStateRepository
import com.starrim.andriodhajimi.core.state.HookEventRecord
import com.starrim.andriodhajimi.core.state.HookEventState
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 哨塔首页「无人值守任务事件」卡片。
 *
 * 只展示 Hook 事件元数据与精简日志尾部；所有干预动作均为固定白名单，
 * 中止任务必须经过二次确认，且只有事件明确允许时才展示按钮。
 */
@Composable
fun HookEventsCard(
    repository: HajimiStateRepository,
    pcLinkManager: PcLinkManager,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val events by repository.hookEvents.collectAsState()
    var expandedId by remember { mutableStateOf<String?>(null) }
    var showAllEvents by remember { mutableStateOf(false) }
    var onlyCurrent by remember { mutableStateOf(true) }
    var days by remember { mutableStateOf(1) }
    var pendingTerminate by remember { mutableStateOf<HookEventRecord?>(null) }
    var sending by remember { mutableStateOf(false) }
    val statusColors = hajimiStatusColors()

    val paperBorder = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.78f))

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        border = paperBorder,
        shape = HajimiCardCorners.MainCard,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    modifier = Modifier.size(36.dp),
                ) {
                    HajimiIcon(
                        imageVector = Icons.Rounded.Shield,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.padding(8.dp),
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "电脑任务",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = if (events.isEmpty()) {
                            "暂无任务"
                        } else {
                            "${events.size} 条事件，未确认 ${events.count { !it.acknowledged }} 条"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (events.isNotEmpty()) TextButton(
                    enabled = events.any { !it.acknowledged } && !sending,
                    onClick = {
                        scope.launch {
                            sending = true
                            pcLinkManager.sendAckHookEvent(null)
                                .onSuccess { Toast.makeText(context, "已全部确认", Toast.LENGTH_SHORT).show() }
                                .onFailure { Toast.makeText(context, it.message ?: "确认失败", Toast.LENGTH_SHORT).show() }
                            sending = false
                        }
                    },
                ) {
                    Text("全部已读")
                }
            }

            if (events.isNotEmpty()) {
                val since = LocalDate.now().minusDays(days.toLong() - 1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
                val totals = remember(events, since) { HookUsageSummary.from(events, since) }
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    listOf(1, 7).forEach { count ->
                        FilterChip(selected = days == count, onClick = { days = count; showAllEvents = false },
                            label = { Text(if (count == 1) "今天" else "近 7 天") })
                    }
                    FilterChip(selected = onlyCurrent, onClick = { onlyCurrent = !onlyCurrent; showAllEvents = false },
                        label = { Text("仅最新进度") })
                }
                val metrics = if (totals.totalTokens > 0 || totals.costUsd > 0) {
                    " · ${totals.totalTokens} tokens · " + String.format(Locale.US, "$%.4f", totals.costUsd)
                } else ""
                Text("${totals.taskCount} 个任务$metrics", style = MaterialTheme.typography.labelLarge)
                if (metrics.isNotEmpty()) {
                    Text(
                        "输入 ${totals.inputTokens} · 输出 ${totals.outputTokens} · 缓存读取 ${totals.cacheReadTokens}",
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text("按最近 50 条电脑事件统计", style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                val filtered = if (onlyCurrent) HookUsageSummary.latest(events, since) else events.filter { it.tsMillis >= since }
                val visibleEvents = if (showAllEvents) filtered else filtered.take(4)
                visibleEvents.forEach { record ->
                    HookEventRow(
                        record = record,
                        expanded = expandedId == record.eventId,
                        sending = sending,
                        onToggleExpand = {
                            expandedId = if (expandedId == record.eventId) null else record.eventId
                        },
                        onAcknowledge = {
                            scope.launch {
                                sending = true
                                pcLinkManager.sendAckHookEvent(record.eventId)
                                    .onSuccess { Toast.makeText(context, "已确认该事件", Toast.LENGTH_SHORT).show() }
                                    .onFailure { Toast.makeText(context, it.message ?: "确认失败", Toast.LENGTH_SHORT).show() }
                                sending = false
                            }
                        },
                        onTerminate = { pendingTerminate = record },
                        onPause = {
                            scope.launch {
                                sending = true
                                val result = pcLinkManager.requestTaskPause(record.eventId, !record.paused)
                                sending = false
                                Toast.makeText(context, result.getOrElse { it.message ?: "操作未完成" }, Toast.LENGTH_SHORT).show()
                            }
                        },
                    )
                }
                if (filtered.size > 4) {
                    TextButton(
                        onClick = { showAllEvents = !showAllEvents },
                        modifier = Modifier.align(Alignment.End),
                    ) {
                        Text(if (showAllEvents) "收起" else "展开全部 (${filtered.size})")
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    enabled = !sending,
                    onClick = {
                        scope.launch {
                            sending = true
                            val result = pcLinkManager.sendPcPrivacyShield()
                            Toast.makeText(
                                context,
                                result.getOrElse { it.message ?: "隐私护盾发送失败" },
                                Toast.LENGTH_SHORT,
                            ).show()
                            sending = false
                        }
                    },
                    modifier = Modifier.weight(1f),
                ) {
                    HajimiIcon(Icons.Rounded.Shield, contentDescription = null, modifier = Modifier.size(16.dp))
                    Text("电脑隐私", modifier = Modifier.padding(start = 4.dp))
                }
                OutlinedButton(
                    enabled = !sending,
                    onClick = {
                        scope.launch {
                            sending = true
                            val result = pcLinkManager.sendPcLockScreen()
                            Toast.makeText(
                                context,
                                result.getOrElse { it.message ?: "锁屏指令发送失败" },
                                Toast.LENGTH_SHORT,
                            ).show()
                            sending = false
                        }
                    },
                    modifier = Modifier.weight(1f),
                ) {
                    HajimiIcon(Icons.Rounded.Lock, contentDescription = null, modifier = Modifier.size(16.dp))
                    Text("电脑锁屏", modifier = Modifier.padding(start = 4.dp))
                }
            }
        }
    }

    pendingTerminate?.let { record ->
        AlertDialog(
            onDismissRequest = { pendingTerminate = null },
            title = { Text("确认中止失控任务？") },
            text = {
                Text(
                    "将向电脑端发送一次性进程终止请求：${record.title}（PID ${record.pid}）。" +
                        "该动作不会执行任何自定义命令，且无法撤销。",
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !sending,
                    onClick = {
                        val pid = record.pid ?: 0
                        pendingTerminate = null
                        if (pid <= 0) return@TextButton
                        scope.launch {
                            sending = true
                            pcLinkManager.sendTerminateHookPid(record.eventId, pid)
                                .onSuccess { Toast.makeText(context, "已发送中止请求", Toast.LENGTH_SHORT).show() }
                                .onFailure { Toast.makeText(context, it.message ?: "中止失败", Toast.LENGTH_SHORT).show() }
                            sending = false
                        }
                    },
                ) {
                    Text("确认中止", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingTerminate = null }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun HookEventRow(
    record: HookEventRecord,
    expanded: Boolean,
    sending: Boolean,
    onToggleExpand: () -> Unit,
    onAcknowledge: () -> Unit,
    onTerminate: () -> Unit,
    onPause: () -> Unit,
) {
    val statusColors = hajimiStatusColors()
    val badgeColor = when (record.state) {
        HookEventState.RUNNING -> MaterialTheme.colorScheme.secondary
        HookEventState.COMPLETED -> statusColors.online
        HookEventState.WAITING_INPUT -> statusColors.warning
        HookEventState.FAILED -> MaterialTheme.colorScheme.error
    }
    val canTerminate = record.allowStop &&
        (record.pid ?: 0) > 0 &&
        record.state == HookEventState.RUNNING

    Surface(
        shape = HajimiCardCorners.SubCard,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
        modifier = Modifier
            .fillMaxWidth()
            .clip(HajimiCardCorners.SubCard)
            .clickable(onClick = onToggleExpand),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Surface(shape = CircleShape, color = badgeColor.copy(alpha = 0.16f)) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        HajimiIcon(
                            imageVector = if (record.state == HookEventState.FAILED) {
                                Icons.Rounded.StopCircle
                            } else if (record.state == HookEventState.COMPLETED) {
                                Icons.Rounded.TaskAlt
                            } else {
                                Icons.Rounded.CheckCircle
                            },
                            contentDescription = null,
                            tint = badgeColor,
                            modifier = Modifier.size(12.dp),
                        )
                        Text(
                            text = record.state.label,
                            style = MaterialTheme.typography.labelSmall,
                            color = badgeColor,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
                Text(
                    text = record.source,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (record.acknowledged) {
                    Text(
                        text = "已确认",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                HajimiIcon(
                    imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    contentDescription = if (expanded) "收起日志" else "展开日志",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }

            Text(
                text = record.title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (record.summary.isNotBlank()) {
                Text(
                    text = record.displaySummary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = if (expanded) 4 else 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = buildString {
                        append(formatEventTime(record.tsMillis))
                        record.durationSec?.let { append(" 耗时 ${formatDuration(it)}") }
                        record.pid?.let { append(" PID $it") }
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (!record.acknowledged) {
                    TextButton(onClick = onAcknowledge, enabled = !sending) {
                        Text("确认")
                    }
                }
                if (canTerminate) {
                    TextButton(onClick = onTerminate, enabled = !sending) {
                        Text("中止失控任务", color = MaterialTheme.colorScheme.error)
                    }
                }
            }

            if (record.allowPause && record.state == HookEventState.RUNNING) {
                TextButton(enabled = !sending, onClick = onPause) {
                    Text(if (record.paused) "请求继续" else "请求暂停")
                }
            }
            if (expanded) {
                val info = listOfNotNull(
                    record.model.takeIf { it.isNotBlank() },
                    record.sessionId.takeIf { it.isNotBlank() }?.let { "会话 " + it.take(12) },
                    record.taskId.takeIf { it.isNotBlank() }?.let { "任务 " + it.take(12) },
                )
                if (info.isNotEmpty()) Text(info.joinToString(" · "), style = MaterialTheme.typography.labelMedium)
                if (record.inputTokens + record.outputTokens + record.cacheReadTokens > 0 || record.costUsd > 0) {
                    Text(
                        "输入 ${record.inputTokens} · 输出 ${record.outputTokens} · 缓存 ${record.cacheReadTokens} · " +
                            String.format(Locale.US, "$%.4f", record.costUsd),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (record.tailLines.isEmpty()) {
                    Text(
                        text = "该事件没有附带日志尾部",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Surface(
                        shape = HajimiCardCorners.Capsule,
                        color = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.72f),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = record.tailLines.joinToString("\n"),
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            softWrap = false,
                            modifier = Modifier
                                .horizontalScroll(rememberScrollState())
                                .padding(10.dp),
                        )
                    }
                }
            }
        }
    }
}

private fun formatEventTime(tsMillis: Long): String {
    if (tsMillis <= 0L) return "--"
    return runCatching {
        SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(tsMillis))
    }.getOrDefault("--")
}

private fun formatDuration(seconds: Int): String {
    if (seconds < 60) return "${seconds}s"
    val minutes = seconds / 60
    val remain = seconds % 60
    return if (remain == 0) "${minutes}min" else "${minutes}min ${remain}s"
}
