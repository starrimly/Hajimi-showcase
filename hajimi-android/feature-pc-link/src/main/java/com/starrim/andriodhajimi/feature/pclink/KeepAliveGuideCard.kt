package com.starrim.andriodhajimi.feature.pclink

import com.starrim.andriodhajimi.ui.HajimiIcon
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BatterySaver
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.SettingsApplications
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * 后台保活 3 步引导：
 * 1. 电池无限制（ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS，失败回落系统设置）
 * 2. 允许后台运行（通用应用详情 / ColorOS 自启动管理，逐级 try-catch 降级）
 * 3. 锁定最近任务（图文说明如何在多任务里下拉卡片并点锁定）
 *
 * 每一步都提供一键直达系统设置的按钮，任何跳转失败都不会导致崩溃。
 */
@Composable
fun KeepAliveGuideCard(
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val batteryUnrestricted = remember { isBatteryUnrestricted(context) }
    // 步骤 2/3 的完成状态由用户手动勾选，并用本机 SharedPreferences 持久化，
    // 不再写死 done = false 的假状态；仍可随时取消勾选或直达系统设置复查。
    val keepAlivePrefs = remember { context.getSharedPreferences("hajimi_keep_alive", Context.MODE_PRIVATE) }
    var step2Done by remember { mutableStateOf(keepAlivePrefs.getBoolean("step_background_allowed", false)) }
    var step3Done by remember { mutableStateOf(keepAlivePrefs.getBoolean("step_recents_locked", false)) }

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.78f)),
        shape = HajimiCardCorners.MainCard,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                HajimiIcon(
                    imageVector = Icons.Rounded.Lock,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = "后台保活 3 步引导",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            Text(
                text = "完成以下 3 步后，息屏期间也能持续守护红心。任何一步无法跳转都会自动回落到通用系统设置。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            GuideStep(
                index = 1,
                title = "电池无限制",
                description = "允许 Hajimi 在后台持续运行，不被系统省电策略冻结。",
                icon = Icons.Rounded.BatterySaver,
                done = batteryUnrestricted,
                actionLabel = if (batteryUnrestricted) "已完成" else "去设置",
                onAction = {
                    if (!KeepAliveIntents.openBatteryUnrestricted(context)) {
                        toast(context, "请在系统设置中搜索「电池优化」并将 Hajimi 设为不限制")
                    }
                },
            )

            GuideStep(
                index = 2,
                title = "允许后台运行",
                description = "在应用详情里允许自启动与后台活动（ColorOS 还需在「自启动管理」中允许）。",
                icon = Icons.Rounded.SettingsApplications,
                done = step2Done,
                actionLabel = if (step2Done) "再次检查设置" else "打开应用详情",
                onAction = {
                    if (!KeepAliveIntents.openAppDetails(context)) {
                        toast(context, "请在系统设置中搜索「应用管理」找到 Hajimi")
                    }
                },
                onToggleDone = {
                    step2Done = !step2Done
                    keepAlivePrefs.edit().putBoolean("step_background_allowed", step2Done).apply()
                },
            )

            GuideStep(
                index = 3,
                title = "锁定最近任务",
                description = "多任务界面下拉 Hajimi 卡片，或点击卡片右上角菜单选择「锁定」，避免一键清理时被结束。",
                icon = Icons.Rounded.CheckCircle,
                done = step3Done,
                actionLabel = if (step3Done) "再次打开最近任务" else "打开最近任务",
                onAction = {
                    if (!KeepAliveIntents.openRecents(context)) {
                        toast(context, "请从屏幕底部上滑打开多任务，下拉 Hajimi 卡片即可锁定")
                    }
                },
                onToggleDone = {
                    step3Done = !step3Done
                    keepAlivePrefs.edit().putBoolean("step_recents_locked", step3Done).apply()
                },
            )
        }
    }
}

@Composable
private fun GuideStep(
    index: Int,
    title: String,
    description: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    done: Boolean,
    actionLabel: String,
    onAction: () -> Unit,
    onToggleDone: (() -> Unit)? = null,
) {
    Surface(
        shape = HajimiCardCorners.SubCard,
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Surface(
                    shape = CircleShape,
                    color = if (done) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHighest,
                ) {
                    Text(
                        text = "$index",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = if (done) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
                HajimiIcon(
                    imageVector = if (done) Icons.Rounded.CheckCircle else icon,
                    contentDescription = null,
                    tint = if (done) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f),
                )
            }
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilledTonalButton(onClick = onAction, modifier = Modifier.weight(1f)) {
                    if (!done) {
                        HajimiIcon(Icons.Rounded.WarningAmber, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(actionLabel)
                }
                if (onToggleDone != null) {
                    OutlinedButton(onClick = onToggleDone, modifier = Modifier.weight(1f)) {
                        HajimiIcon(
                            Icons.Rounded.CheckCircle,
                            contentDescription = null,
                            tint = if (done) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(15.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(if (done) "已完成，点击撤销" else "我已完成设置")
                    }
                }
            }
        }
    }
}

private fun toast(context: Context, message: String) {
    Toast.makeText(context, message, Toast.LENGTH_LONG).show()
}

private fun isBatteryUnrestricted(context: Context): Boolean {
    return runCatching {
        val pm = context.getSystemService(PowerManager::class.java)
        pm?.isIgnoringBatteryOptimizations(context.packageName) == true
    }.getOrDefault(false)
}

/** 系统设置跳转集合，全部逐级 try-catch 降级，保证任何 ROM 下都不会崩溃。 */
object KeepAliveIntents {

    /** 电池无限制：优先精确请求豁免，失败回落电池优化列表，再失败回落应用详情。 */
    fun openBatteryUnrestricted(context: Context): Boolean {
        val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (startQuietly(context, direct)) return true

        val settingsList = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (startQuietly(context, settingsList)) return true

        return openAppDetails(context)
    }

    /**
     * 应用详情：先尝试 ColorOS 专属入口，再回落标准应用详情，最后回落应用列表。
     */
    fun openAppDetails(context: Context): Boolean {
        val colorOsCandidates = listOf(
            "com.coloros.safecenter",
            "com.oplus.safecenter",
            "com.oppo.safe",
        )
        for (pkg in colorOsCandidates) {
            val intent = Intent().apply {
                component = android.content.ComponentName(
                    pkg,
                    "$pkg.permission.startup.StartupAppListActivity",
                )
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (startQuietly(context, intent)) return true
        }

        val details = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", context.packageName, null)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (startQuietly(context, details)) return true

        val batteryDetails = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (startQuietly(context, batteryDetails)) return true

        val appList = Intent(Settings.ACTION_APPLICATION_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return startQuietly(context, appList)
    }

    /** 最近任务：尝试系统多任务快捷键，失败时静默返回 false，由调用方提示手动操作。 */
    fun openRecents(context: Context): Boolean {
        val candidates = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                add(Intent("com.android.systemui.recents.SHOW_RECENTS").apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
            }
            add(Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        }
        for (intent in candidates) {
            if (startQuietly(context, intent)) return true
        }
        return false
    }

    private fun startQuietly(context: Context, intent: Intent): Boolean {
        return runCatching {
            if (context !is android.app.Activity) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }
}
