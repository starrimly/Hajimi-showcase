package com.starrim.andriodhajimi.feature.pclink

import com.starrim.andriodhajimi.ui.HajimiIcon
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * 扫码导入的安全二次确认对话框。
 *
 * 设计红线：绝不静默覆写本地 Keystore 凭据。用户必须看到目标类型、节点名 / 域名
 * 与脱敏凭据摘要后，主动点击「确认安全导入」才会真正落盘。
 */
@Composable
fun SecureImportConfirmDialog(
    preview: SecureImportPreview,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    confirming: Boolean = false,
) {
    AlertDialog(
        onDismissRequest = { if (!confirming) onDismiss() },
        icon = {
            HajimiIcon(
                imageVector = if (preview.isSafe) Icons.Rounded.Shield else Icons.Rounded.WarningAmber,
                contentDescription = null,
                tint = if (preview.isSafe) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
            )
        },
        title = { Text("确认安全导入") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "即将把以下凭据加密写入本机 Keystore，请核对目标与脱敏摘要后再确认。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                InfoRow(label = "目标类型", value = preview.targetType)
                InfoRow(label = "节点名称", value = preview.targetName)

                if (preview.credentialLines.isNotEmpty()) {
                    Text(
                        text = "脱敏凭据",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    preview.credentialLines.forEach { line ->
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = line,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                            )
                        }
                    }
                }

                if (preview.detailLines.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        preview.detailLines.forEach { line ->
                            Text(
                                text = line,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        modifier = Modifier.size(6.dp),
                    ) {}
                    Text(
                        text = "落盘位置：Android Keystore AES-256-GCM 加密保险库",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                enabled = !confirming,
            ) {
                Text(if (confirming) "正在加密写入..." else "确认安全导入")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !confirming) {
                Text("取消")
            }
        },
    )
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.weight(1f),
        )
    }
}
