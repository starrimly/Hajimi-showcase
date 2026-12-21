package com.starrim.andriodhajimi

import com.starrim.andriodhajimi.ui.HajimiIcon
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Campaign
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.starrim.andriodhajimi.core.state.AlertSeverity
import com.starrim.andriodhajimi.core.state.HajimiAlertRecord
import com.starrim.andriodhajimi.core.state.HajimiAlertStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class AlertFilter(val label: String) {
    ALL("全部"),
    ERROR("错误"),
    WARN("警告"),
    UNREAD("未读"),
}

/**
 * 「错误与告警记录」页面：完整可滚动、支持全部 / 错误 / 警告筛选、
 * 一键标为已读、单条删除、清空全部，以及「发送测试告警」按钮。
 */
@Composable
fun AlertRecordsScreen(
    alertStore: HajimiAlertStore,
    onSendTestAlert: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val alerts by alertStore.alerts.collectAsState()
    val unread by alertStore.unreadCount.collectAsState()
    var filter by remember { mutableStateOf(AlertFilter.ALL) }

    var search by remember { mutableStateOf("") }
    val filtered = remember(alerts, filter, search) {
        when (filter) {
            AlertFilter.UNREAD -> alerts.filterNot { it.acknowledged }
            AlertFilter.ALL -> alerts
            AlertFilter.ERROR -> alerts.filter { it.severity == AlertSeverity.ERROR }
            AlertFilter.WARN -> alerts.filter { it.severity == AlertSeverity.WARN }
        }.filter { search.isBlank() || it.title.contains(search, true) || it.message.contains(search, true) || it.source.label.contains(search,true) }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .padding(bottom = 32.dp)
            .navigationBarsPadding(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
            elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.78f)),
            shape = RoundedCornerShape(20.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "错误与告警记录",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = "保留最近 200 条记录，仅保存可读文案，不含密钥或地址。未处理 $unread 条。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                androidx.compose.material3.OutlinedTextField(value = search, onValueChange = { search = it.take(80) },
                    modifier = Modifier.fillMaxWidth(), singleLine = true, label = { Text("搜索标题、内容或来源") })
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    AlertFilter.entries.forEachIndexed { idx, item ->
                        SegmentedButton(
                            shape = SegmentedButtonDefaults.itemShape(index = idx, count = AlertFilter.entries.size),
                            selected = filter == item,
                            onClick = { filter = item },
                            label = { Text(item.label, style = MaterialTheme.typography.labelMedium) },
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = onSendTestAlert,
                        modifier = Modifier.weight(1f),
                    ) {
                        HajimiIcon(Icons.Rounded.Campaign, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.size(4.dp))
                        Text("发送测试告警")
                    }
                    OutlinedButton(
                        onClick = { alertStore.markAllRead() },
                        enabled = alerts.any { !it.acknowledged },
                    ) {
                        Text("全部已读")
                    }
                    OutlinedButton(
                        onClick = { alertStore.clearAll() },
                        enabled = alerts.isNotEmpty(),
                    ) {
                        HajimiIcon(Icons.Rounded.DeleteOutline, contentDescription = "清空全部", modifier = Modifier.size(16.dp))
                    }
                }
            }
        }

        if (filtered.isEmpty()) {
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    HajimiIcon(
                        imageVector = Icons.Rounded.CheckCircle,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.size(30.dp),
                    )
                    Text(
                        text = "这里还没有告警记录",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "电脑掉线、节点失联与额度预警都会自动记录在这里。可点上方「发送测试告警」验证通知效果。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        } else {
            filtered.forEach { record ->
                AlertRecordCard(
                    record = record,
                    onDismiss = { alertStore.dismissAlert(record.id) },
                )
            }
        }

        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun AlertRecordCard(
    record: HajimiAlertRecord,
    onDismiss: () -> Unit,
) {
    val accent = if (record.severity == AlertSeverity.ERROR) {
        MaterialTheme.colorScheme.error
    } else {
        Color(0xFFC98B3F)
    }
    val container = if (record.active) {
        accent.copy(alpha = 0.10f)
    } else {
        MaterialTheme.colorScheme.surfaceContainerLow
    }
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = container,
        border = BorderStroke(1.dp, accent.copy(alpha = if (record.active) 0.55f else 0.22f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            HajimiIcon(
                imageVector = Icons.Rounded.WarningAmber,
                contentDescription = null,
                tint = accent,
                modifier = Modifier.size(18.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    text = "${record.source.label} | ${record.severity.label} | ${record.title}",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = record.message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = buildString {
                        append(formatTime(record.timestampMillis))
                        append(" | ")
                        append(if (record.active) "待处理" else "已关闭")
                        if (!record.active && record.acknowledged) append(" | 已知晓")
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (record.active) {
                IconButton(onClick = onDismiss, modifier = Modifier.size(30.dp)) {
                    HajimiIcon(
                        imageVector = Icons.Rounded.CheckCircle,
                        contentDescription = "标记已关闭",
                        tint = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
    }
}

/** 顶栏铃铛按钮：未读红点角标 + 点击进入告警记录。 */
@Composable
fun AlertBellButton(
    unreadCount: Int,
    onClick: () -> Unit,
) {
    androidx.compose.foundation.layout.Box(
        modifier = Modifier
            .size(44.dp)
            .clip(CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        HajimiIcon(
            imageVector = if (unreadCount > 0) Icons.Rounded.WarningAmber else Icons.Rounded.Campaign,
            contentDescription = "告警记录",
            tint = if (unreadCount > 0) {
                MaterialTheme.colorScheme.error
            } else {
                MaterialTheme.colorScheme.onSurface
            },
        )
        if (unreadCount > 0) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 5.dp, end = 5.dp),
            ) {
                Text(
                    text = if (unreadCount > 99) "99+" else unreadCount.toString(),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onError,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp),
                )
            }
        }
    }
}

private fun formatTime(millis: Long): String =
    SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()).format(Date(millis))
