package com.starrim.andriodhajimi

import android.Manifest
import android.app.NotificationManager
import android.content.Intent
import android.os.Build
import android.provider.Settings
import com.starrim.andriodhajimi.ui.HajimiIcon
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BarChart
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Spa
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.starrim.andriodhajimi.core.state.HajimiStateRepository
import kotlinx.coroutines.launch

/**
 * 中枢「连接与守护设置页」。
 *
 * 只保留核心能力：
 * - 系统通知可用状态、引导开启与测试告警；
 * - 全局隐私护盾开关（设置页 FLAG_SECURE 与如蜜页保护）；
 * - 常驻保活说明入口；
 * - AI 额度设置与如蜜设置快捷跳转。
 *
 * 明确不包含任何红心跳动、锁屏覆盖、AOD、动态壁纸相关设置项。
 */
@Composable
fun HubSettingsScreen(
    repository: HajimiStateRepository,
    onSendTestAlert: () -> Unit,
    onOpenQuotaSettings: () -> Unit,
    onOpenRumiSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val visualConfig by repository.visualConfig.collectAsState()

    var showKeepAliveDetail by remember { mutableStateOf(false) }
    val manager = remember(context) { context.getSystemService(NotificationManager::class.java) }
    fun channelEnabled(id: String) = manager?.areNotificationsEnabled() == true &&
        (manager.getNotificationChannel(id)?.importance ?: NotificationManager.IMPORTANCE_NONE) >
            NotificationManager.IMPORTANCE_NONE

    var pcEnabled by remember { mutableStateOf(channelEnabled(AlertNotificationController.PC_CHANNEL_ID)) }
    var otherEnabled by remember { mutableStateOf(channelEnabled(AlertNotificationController.CHANNEL_ID)) }
    var permissionDenied by remember { mutableStateOf(false) }
    fun updateNotificationState() {
        pcEnabled = channelEnabled(AlertNotificationController.PC_CHANNEL_ID)
        otherEnabled = channelEnabled(AlertNotificationController.CHANNEL_ID)
    }

    fun openAppNotificationSettings() {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName),
            )
        }
    }

    fun openChannelSettings(channelId: String) {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                    .putExtra(Settings.EXTRA_CHANNEL_ID, channelId),
            )
        }
    }

    // Android 13+ 缺通知权限时先走运行时请求；拒绝后引导到系统应用通知设置。
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        permissionDenied = !granted
        updateNotificationState()
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                updateNotificationState()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        HubSettingsCard(title = "系统通知") {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                HajimiIcon(Icons.Rounded.NotificationsActive, null, Modifier.size(22.dp))
                Text("电脑断开时可在通知里重连，恢复后自动收起。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            fun configure(channel: String) {
                when {
                    Build.VERSION.SDK_INT >= 33 && !permissionDenied && context.checkSelfPermission(
                        Manifest.permission.POST_NOTIFICATIONS,
                    ) != android.content.pm.PackageManager.PERMISSION_GRANTED ->
                        permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    manager?.areNotificationsEnabled() != true -> openAppNotificationSettings()
                    else -> openChannelSettings(channel)
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { configure(AlertNotificationController.PC_CHANNEL_ID) },
                    modifier = Modifier.weight(1f)) {
                    Text(if (pcEnabled) "电脑连接" else "开启连接提醒")
                }
                OutlinedButton(onClick = { configure(AlertNotificationController.CHANNEL_ID) },
                    modifier = Modifier.weight(1f)) {
                    Text(if (otherEnabled) "其他告警" else "开启其他告警")
                }
            }
            Row(Modifier.fillMaxWidth()) {
                TextButton(onClick = { configure(AlertNotificationController.TASK_CHANNEL) }) { Text("任务完成") }
                TextButton(onClick = { configure(AlertNotificationController.WAIT_CHANNEL) }) { Text("等待与失败") }
            }
            Button(onClick = onSendTestAlert, enabled = otherEnabled, modifier = Modifier.fillMaxWidth()) {
                Text("发送测试通知")
            }
        }

        HubSettingsCard(title = "X3 Mini 腕伴") {
            com.starrim.andriodhajimi.wrist.WristSettings()
        }
        HubSettingsCard(title = "提醒规则") { NotificationRules() }
        HubSettingsCard(title = "外观") { AppearanceSettings() }
        HubSettingsCard(title = "随行 X8") {
            Text("查看本机状态，设置作息提醒、耳机和手表联动，或使用本地问答。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedButton(
                onClick = { context.startActivity(Intent(context, com.starrim.andriodhajimi.companion.CompanionActivity::class.java)) },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("打开随行 X8") }
        }
        HubSettingsCard(title = "订阅与节点同步") { ProfileSyncSettings() }
        HubSettingsCard(title = "异地提醒") { RelaySettings() }

        HubSettingsCard(title = "隐私护盾") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                HajimiIcon(
                    imageVector = Icons.Rounded.Shield,
                    contentDescription = null,
                    tint = if (visualConfig.privacyScreenProtectionEnabled) {
                        MaterialTheme.colorScheme.secondary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.size(20.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "全局隐私护盾",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                    )
                    Text(
                        text = "开启后进入设置页时启用 FLAG_SECURE，遮挡多任务预览",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Switch(
                    checked = visualConfig.privacyScreenProtectionEnabled,
                    onCheckedChange = { checked ->
                        scope.launch {
                            repository.updateVisualConfig { it.copy(privacyScreenProtectionEnabled = checked) }
                        }
                    },
                )
            }
            if (visualConfig.privacyScreenProtectionEnabled) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "如蜜页同屏保护",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                        )
                        Text(
                            text = "开启后如蜜页也禁止截屏与录屏",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Switch(
                        checked = visualConfig.privacySecureRumiTabEnabled,
                        onCheckedChange = { checked ->
                            scope.launch {
                                repository.updateVisualConfig { it.copy(privacySecureRumiTabEnabled = checked) }
                            }
                        },
                    )
                }
            }
        }

        HubSettingsCard(title = "后台守护说明") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .clickable { showKeepAliveDetail = !showKeepAliveDetail },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "息屏后如何继续守护电脑",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                HajimiIcon(
                    imageVector = if (showKeepAliveDetail) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    contentDescription = if (showKeepAliveDetail) "折叠保活说明" else "展开保活说明",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (showKeepAliveDetail) {
                Text(
                    text = "后台连接开启时，锁屏后也能收到设备提醒。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        HubSettingsCard(title = "快捷跳转") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                HubShortcutTile(
                    icon = Icons.Rounded.BarChart,
                    label = "AI 额度设置",
                    onClick = onOpenQuotaSettings,
                    modifier = Modifier.weight(1f),
                )
                HubShortcutTile(
                    icon = Icons.Rounded.Spa,
                    label = "如蜜设置",
                    onClick = onOpenRumiSettings,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

/** 设置页统一卡片：晨昏纸感，Surface + 0dp elevation + 1dp outlineVariant 描边。 */
@Composable
private fun HubSettingsCard(
    title: String,
    content: @Composable () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 0.dp,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.78f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            content()
        }
    }
}

@Composable
private fun HubShortcutTile(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            HajimiIcon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
