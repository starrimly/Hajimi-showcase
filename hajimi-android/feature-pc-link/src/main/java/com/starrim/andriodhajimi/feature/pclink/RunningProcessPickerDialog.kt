package com.starrim.andriodhajimi.feature.pclink

import com.starrim.andriodhajimi.ui.HajimiIcon
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * 「从电脑勾选运行中进程」多选弹窗。
 *
 * 交互要点：
 * - 顶部搜索框按名称即时过滤（忽略大小写）。
 * - 默认勾选当前已在监控列表中的进程，用户可直接增删。
 * - 底部实时展示已选数量，确认后由调用方 `PUT /api/config/processes` 一键同步。
 */
@Composable
fun RunningProcessPickerDialog(
    runningProcesses: List<String>,
    watchedProcesses: List<String>,
    loading: Boolean,
    submitting: Boolean,
    errorMessage: String?,
    onDismiss: () -> Unit,
    onConfirm: (List<String>) -> Unit,
    onRetry: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val watchedLower = remember(watchedProcesses) { watchedProcesses.map { it.lowercase() }.toSet() }
    val selected = remember(runningProcesses, watchedProcesses) {
        mutableStateMapOf<String, Boolean>().apply {
            runningProcesses.forEach { name -> put(name, name.lowercase() in watchedLower) }
        }
    }

    val filtered = remember(runningProcesses, query) {
        val q = query.trim().lowercase()
        if (q.isEmpty()) runningProcesses else runningProcesses.filter { it.lowercase().contains(q) }
    }
    val selectedCount = selected.count { it.value }

    AlertDialog(
        onDismissRequest = { if (!submitting) onDismiss() },
        title = { Text("从电脑勾选运行中进程") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "列表由电脑端 GET /api/processes/running 实时返回，勾选后会自动同步回电脑，无需手敲进程名。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it.take(64) },
                    label = { Text("搜索进程名") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                when {
                    loading -> Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 20.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                        Text(
                            text = "  正在向电脑拉取运行中进程...",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }

                    !errorMessage.isNullOrBlank() -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = errorMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                        TextButton(onClick = onRetry) { Text("重新拉取") }
                    }

                    filtered.isEmpty() -> Text(
                        text = if (runningProcesses.isEmpty()) {
                            "电脑返回的运行进程列表为空，请确认监控服务已启动。"
                        } else {
                            "没有匹配「$query」的进程。"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    else -> LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 280.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        items(filtered, key = { it }) { name ->
                            val checked = selected[name] == true
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable(enabled = !submitting) { selected[name] = !checked }
                                    .padding(vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Checkbox(
                                    checked = checked,
                                    onCheckedChange = { selected[name] = it },
                                    enabled = !submitting,
                                )
                                Text(
                                    text = name,
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                if (watchedLower.contains(name.lowercase())) {
                                    Surface(
                                        shape = RoundedCornerShape(8.dp),
                                        color = MaterialTheme.colorScheme.secondaryContainer,
                                    ) {
                                        Text(
                                            text = "已监控",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                if (!loading && errorMessage.isNullOrBlank()) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            HajimiIcon(
                                imageVector = Icons.Rounded.Check,
                                contentDescription = null,
                                modifier = Modifier.size(14.dp),
                                tint = MaterialTheme.colorScheme.primary,
                            )
                            Text(
                                text = "已选 $selectedCount 项，可选 ${runningProcesses.size} 项",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val picked = selected.filterValues { it }.keys.toList()
                    onConfirm(picked)
                },
                enabled = !loading && !submitting && errorMessage.isNullOrBlank(),
            ) {
                Text(if (submitting) "正在同步..." else "同步选中项（$selectedCount）")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !submitting) { Text("取消") }
        },
    )
}
