package com.starrim.andriodhajimi.feature.rumi

import com.starrim.andriodhajimi.ui.HajimiIcon
import android.Manifest
import android.app.TimePickerDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.rounded.Alarm
import androidx.compose.material.icons.rounded.BatterySaver
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CloudSync
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.Place
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.launch
import java.time.LocalDate

/**
 * Settings sub-screen for "如蜜" (Dawn-Dusk Paper style):
 * - Notion Token (Keystore + EncryptedSharedPreferences) & 3 prefilled DB IDs
 * - Daily routine reminder schedules & delivery permissions
 * - Privacy-first weather source (one-shot coarse location OR global city search)
 * - KPW6 Send-to-Kindle email (encrypted) & New 3DS LL play log card toggle
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun RumiSettingsScreen(
    repository: RumiRepository,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val settings by repository.settings.collectAsState()

    var tokenInput by remember { mutableStateOf(settings.notionToken) }
    var showToken by remember { mutableStateOf(false) }
    var gtdIdInput by remember { mutableStateOf(settings.gtdDatabaseId) }
    var dailyIdInput by remember { mutableStateOf(settings.dailyReviewDatabaseId) }
    var ideasIdInput by remember { mutableStateOf(settings.ideasDatabaseId) }
    var kindleEmailInput by remember { mutableStateOf(settings.kindleEmail) }
    var testingNotion by remember { mutableStateOf(false) }
    var testResultText by remember { mutableStateOf<String?>(null) }
    var showCityPicker by remember { mutableStateOf(false) }

    var exactAlarmGranted by remember { mutableStateOf(RoutineAlarmScheduler.canScheduleExactAlarms(context)) }
    var batteryIgnored by remember {
        mutableStateOf(
            context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) == true,
        )
    }
    var notifGranted by remember {
        mutableStateOf(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                    PackageManager.PERMISSION_GRANTED
            } else {
                true
            },
        )
    }

    val notifLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted -> notifGranted = granted }

    LaunchedEffect(
        settings.notionToken,
        settings.gtdDatabaseId,
        settings.dailyReviewDatabaseId,
        settings.ideasDatabaseId,
        settings.kindleEmail,
    ) {
        if (tokenInput.isBlank() && settings.notionToken.isNotBlank()) tokenInput = settings.notionToken
        gtdIdInput = settings.gtdDatabaseId
        dailyIdInput = settings.dailyReviewDatabaseId
        ideasIdInput = settings.ideasDatabaseId
        if (kindleEmailInput.isBlank() && settings.kindleEmail.isNotBlank()) kindleEmailInput = settings.kindleEmail
    }

    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                exactAlarmGranted = RoutineAlarmScheduler.canScheduleExactAlarms(context)
                batteryIgnored = context.getSystemService(PowerManager::class.java)
                    ?.isIgnoringBatteryOptimizations(context.packageName) == true
                notifGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                        PackageManager.PERMISSION_GRANTED
                } else {
                    true
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    val paperBorder = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.78f))
    val flatElevation = CardDefaults.cardElevation(defaultElevation = 0.dp)

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        RumiArchiveCard(repository)

        // 1. Notion integration & database IDs
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
            elevation = flatElevation,
            border = paperBorder,
            shape = RoundedCornerShape(20.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "Notion 联动（本地优先 + 发件队列）",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = "Token 经 Android Keystore + EncryptedSharedPreferences 加密保存；本地数据库经 SQLCipher 全库加密，绝不输出日志或云备份。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                OutlinedTextField(
                    value = tokenInput,
                    onValueChange = { tokenInput = it },
                    label = { Text("Notion Internal Integration Token") },
                    placeholder = { Text("ntn_... 或 secret_...") },
                    singleLine = true,
                    visualTransformation = if (showToken) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { showToken = !showToken }) {
                            HajimiIcon(
                                imageVector = if (showToken) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                contentDescription = "切换可见",
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )

                OutlinedTextField(
                    value = gtdIdInput,
                    onValueChange = { gtdIdInput = it },
                    label = { Text("GTD 行动与任务库 ID") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = dailyIdInput,
                    onValueChange = { dailyIdInput = it },
                    label = { Text("生活日志与每日检视 ID") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = ideasIdInput,
                    onValueChange = { ideasIdInput = it },
                    label = { Text("灵感与知识卡片库 ID") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = {
                            testingNotion = true
                            testResultText = null
                            scope.launch {
                                val res = repository.testNotionConnection(
                                    token = tokenInput.trim(),
                                    gtdDbId = gtdIdInput.trim(),
                                    dailyDbId = dailyIdInput.trim(),
                                    ideasDbId = ideasIdInput.trim(),
                                )
                                testingNotion = false
                                testResultText = res.summary
                                Toast.makeText(
                                    context,
                                    if (res.ok) "Notion 连接验证通过" else "部分连接检查未通过，请查看下方提示",
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        },
                        enabled = !testingNotion && tokenInput.isNotBlank(),
                        modifier = Modifier.weight(1f),
                    ) {
                        if (testingNotion) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(6.dp))
                        } else {
                            HajimiIcon(Icons.Rounded.CloudSync, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                        }
                        Text("测试连接")
                    }

                    Button(
                        onClick = {
                            scope.launch {
                                repository.updateSettings {
                                    it.copy(
                                        notionToken = tokenInput.trim(),
                                        gtdDatabaseId = gtdIdInput.trim().ifBlank { RumiNotionConstants.DEFAULT_GTD_DB_ID },
                                        dailyReviewDatabaseId = dailyIdInput.trim().ifBlank { RumiNotionConstants.DEFAULT_DAILY_REVIEW_DB_ID },
                                        ideasDatabaseId = ideasIdInput.trim().ifBlank { RumiNotionConstants.DEFAULT_IDEAS_DB_ID },
                                    )
                                }
                                if (tokenInput.isNotBlank()) {
                                    val outcome = repository.syncNow(pullRemote = true)
                                    Toast.makeText(context, "配置已加密保存：${outcome.message}", Toast.LENGTH_LONG).show()
                                } else {
                                    Toast.makeText(context, "已切换为纯本地模式", Toast.LENGTH_SHORT).show()
                                }
                            }
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("加密保存")
                    }
                }

                if (!testResultText.isNullOrBlank()) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = testResultText.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(10.dp),
                        )
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))

                Text(
                    text = "后台自动同步间隔（WorkManager 联网触发，零常驻轮询）",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val intervals = listOf(30, 45, 60)
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    intervals.forEachIndexed { idx, mins ->
                        SegmentedButton(
                            shape = SegmentedButtonDefaults.itemShape(index = idx, count = intervals.size),
                            selected = settings.syncIntervalMinutes == mins,
                            onClick = {
                                scope.launch {
                                    repository.updateSettings { it.copy(syncIntervalMinutes = mins) }
                                }
                            },
                            label = { Text("${mins} 分钟") },
                        )
                    }
                }
            }
        }

        // 2. KPW6 (Kindle) & New 3DS LL Ecosystem Linkages
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
            elevation = flatElevation,
            border = paperBorder,
            shape = RoundedCornerShape(20.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    HajimiIcon(
                        Icons.AutoMirrored.Rounded.MenuBook,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.tertiary,
                    )
                    Text(
                        text = "KPW6 读书推送与 3DS 留痕",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                Text(
                    text = "配置 Send-to-Kindle 邮箱（加密保存在本机）后，点击想法卡片的书本按钮即可排版为阅读文档并一键发送至 KPW6。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = kindleEmailInput,
                    onValueChange = { kindleEmailInput = it },
                    label = { Text("Send-to-Kindle 邮箱（可选）") },
                    placeholder = { Text("your_name@kindle.com") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                FilledTonalButton(
                    onClick = {
                        scope.launch {
                            repository.updateSettings { it.copy(kindleEmail = kindleEmailInput.trim()) }
                            Toast.makeText(context, "Kindle 邮箱已加密保存", Toast.LENGTH_SHORT).show()
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("保存 Kindle 邮箱")
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("在「如蜜」显示 3DS 游玩留痕卡", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            text = "单行紧凑卡片展示近期在玩 Top 3 游戏与时长，零后台耗电",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = settings.showN3dsPlayCard,
                        onCheckedChange = { checked ->
                            scope.launch { repository.updateSettings { it.copy(showN3dsPlayCard = checked) } }
                        },
                    )
                }
            }
        }

        // 3. Routine reminder times & delivery permissions
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
            elevation = flatElevation,
            border = paperBorder,
            shape = RoundedCornerShape(20.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "作息轻柔提醒时间",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = "通过系统 AlarmManager 精确调度；通知可直接点击「已完成 / 推迟 15 分钟 / 跳过」，最多推迟 2 次。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                RoutineSlot.entries.forEachIndexed { idx, slot ->
                    if (idx > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                    val sched = settings.scheduleFor(slot)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(8.dp))
                                .clickable {
                                    TimePickerDialog(
                                        context,
                                        { _, h, m ->
                                            scope.launch {
                                                repository.updateSettings { cur ->
                                                    val updatedList = RoutineSlot.entries.map { s ->
                                                        val prev = cur.scheduleFor(s)
                                                        if (s == slot) prev.copy(hour = h, minute = m) else prev
                                                    }
                                                    cur.copy(routineSchedules = updatedList)
                                                }
                                            }
                                        },
                                        sched.hour,
                                        sched.minute,
                                        true,
                                    ).show()
                                }
                                .padding(vertical = 4.dp),
                        ) {
                            Text(
                                text = "${slot.displayName}  ${RumiNotionConstants.formatMinuteOfDay(sched.minuteOfDay)}",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = "点击修改提醒时间",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = sched.enabled,
                            onCheckedChange = { checked ->
                                scope.launch {
                                    repository.updateSettings { cur ->
                                        val updatedList = RoutineSlot.entries.map { s ->
                                            val prev = cur.scheduleFor(s)
                                            if (s == slot) prev.copy(enabled = checked) else prev
                                        }
                                        cur.copy(routineSchedules = updatedList)
                                    }
                                }
                            },
                        )
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        OutlinedButton(onClick = { RoutineAlarmScheduler.openExactAlarmSettings(context) }) {
                            HajimiIcon(
                                if (exactAlarmGranted) Icons.Rounded.CheckCircle else Icons.Rounded.Alarm,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(if (exactAlarmGranted) "精确闹钟已允许" else "允许精确闹钟")
                        }
                    }

                    OutlinedButton(
                        onClick = {
                            val intent = Intent(
                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.fromParts("package", context.packageName, null),
                            )
                            runCatching { context.startActivity(intent) }
                        },
                    ) {
                        HajimiIcon(Icons.Rounded.BatterySaver, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(if (batteryIgnored) "后台省电白名单：已加入" else "加入电池优化白名单")
                    }

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !notifGranted) {
                        FilledTonalButton(onClick = { notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }) {
                            HajimiIcon(Icons.Rounded.NotificationsActive, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("授予通知权限")
                        }
                    }

                    OutlinedButton(
                        onClick = {
                            RoutineAlarmScheduler.showRoutineNotification(
                                context = context,
                                slot = RoutineSlot.LUNCH,
                                dateKey = LocalDate.now().toString(),
                                snoozeCount = 0,
                                scheduledMinute = settings.scheduleFor(RoutineSlot.LUNCH).minuteOfDay,
                            )
                            Toast.makeText(context, "已发送测试提醒通知，可在通知栏直接点按钮反馈", Toast.LENGTH_SHORT).show()
                        },
                    ) {
                        Text("发送测试提醒")
                    }
                }
            }
        }

        // 4. Weather location & city search
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
            elevation = flatElevation,
            border = paperBorder,
            shape = RoundedCornerShape(20.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "顶部欢迎区天气来源",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        val modeDesc = when (settings.resolvedWeatherMode) {
                            WeatherLocationMode.COARSE_LOCATION -> "当前：单次粗略定位 (${settings.weatherCityName.ifBlank { "当前城市" }})"
                            WeatherLocationMode.MANUAL_CITY -> "当前：手动选择 (${settings.weatherCityName.ifBlank { "未选" }})"
                            WeatherLocationMode.TIME_ONLY -> "当前：纯时间段场景（不请求天气）"
                            WeatherLocationMode.UNSET -> "尚未设置，点击下方单次定位或搜索任意城市"
                        }
                        Text(
                            text = modeDesc,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    IconButton(
                        onClick = {
                            scope.launch {
                                val w = repository.refreshWeather(force = true)
                                Toast.makeText(
                                    context,
                                    if (w != null) "天气已更新：${w.cityName} ${w.conditionLabel}" else "当前离线或仅按时段显示",
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        },
                    ) {
                        HajimiIcon(Icons.Rounded.Refresh, contentDescription = "刷新天气")
                    }
                }

                FilledTonalButton(
                    onClick = { showCityPicker = true },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    HajimiIcon(Icons.Rounded.Place, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("单次粗略定位或搜索任意城市")
                }
            }
        }

        // 5. Privacy boundaries
        Surface(
            shape = RoundedCornerShape(16.dp),
            border = paperBorder,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier.padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                HajimiIcon(Icons.Rounded.Lock, contentDescription = null, modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                Text(
                    text = "隐私约定：作息明细、步数、情绪曲线与私密想法全部存于本地 SQLCipher 加密数据库；每日检视只同步达标汇总复选框；位置与 Kindle 邮箱仅存 Keystore 加密库。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Spacer(Modifier.height(12.dp))
    }

    if (showCityPicker) {
        RumiCityPickerDialog(
            repository = repository,
            currentCityName = settings.weatherCityName,
            onDismiss = { showCityPicker = false },
        )
    }
}
