package com.starrim.andriodhajimi.feature.rumi

import com.starrim.andriodhajimi.ui.HajimiIcon
import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.speech.RecognizerIntent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.DirectionsRun
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.automirrored.rounded.ShowChart
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.FileUpload
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MyLocation
import androidx.compose.material.icons.rounded.NightsStay
import androidx.compose.material.icons.rounded.SportsEsports
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

private enum class IdeaListFilter(val label: String) {
    ALL("全部"),
    IDEAS("想法"),
    KINDLE("Kindle 摘录"),
}

/**
 * Main "如蜜" personal ideas & daily rhythm screen (Dawn-Dusk Paper design language):
 * 1. Abstract-shimmer time + weather welcome header for starrim (one-shot coarse location OR city search)
 * 2. 10-second Emotion Thermometer (1..5 scale + optional factual one-liner)
 * 3. Today's GTD tasks with Low-Energy Behavioral Activation ("先只看 1 件最小的事")
 * 4. Daily routine check-ins + neutral Adult-ego-state factual observations + 7/14/30-day charts
 * 5. Compact exercise/steps card & optional lightweight New 3DS LL play log strip
 * 6. Bottom ideas & KPW6 Kindle reading excerpts list with 1-tap Send-to-Kindle
 * + Bottom-right floating ball expanding into a voice-to-text + local-only quick-capture bar.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun RumiScreen(
    repository: RumiRepository,
    onOpenSettings: () -> Unit,
    privacyShieldEnabled: Boolean = false,
    majulaSyncTransport: (suspend (sinceMs: Long, entriesJson: String) -> Result<String>)? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val today = remember { LocalDate.now() }
    val todayKey = remember(today) { today.toString() }

    val settings by repository.settings.collectAsState()
    val weather by repository.weather.collectAsState()
    val n3dsPlayLog by repository.n3dsPlayLog.collectAsState()
    val isSyncing by repository.isSyncing.collectAsState()
    val tasks by repository.todayTasks.collectAsState(initial = emptyList())
    val todayRoutineLogs by repository.observeRoutineLogsForDate(todayKey).collectAsState(initial = emptyList())
    val recentRoutineLogs by repository.observeRoutineLogsSince(30).collectAsState(initial = emptyList())
    val recentReviews by repository.observeRecentDailyReviews(30).collectAsState(initial = emptyList())
    val dailyReview by repository.observeDailyReview(todayKey).collectAsState(initial = null)
    val ideas by repository.recentIdeas.collectAsState(initial = emptyList())
    val pendingSyncCount by repository.pendingSyncCount.collectAsState(initial = 0)

    var showAddTaskDialog by remember { mutableStateOf(false) }
    var showEveningDialog by remember { mutableStateOf(false) }
    var showStepsDialog by remember { mutableStateOf(false) }
    var showCityPickerDialog by remember { mutableStateOf(false) }
    // 次要复盘大区块默认收起，展开状态轻量持久化（SharedPreferences，仅本地）
    val uiPrefs = remember { context.getSharedPreferences("rumi_ui_prefs", Context.MODE_PRIVATE) }
    var showChartSection by remember { mutableStateOf(uiPrefs.getBoolean("showChartSection", false)) }
    var chartRangeDays by remember { mutableIntStateOf(7) }

    // Low-energy behavioral activation mode ("先只看 1 件最小的事")
    var singleTaskFocusMode by remember { mutableStateOf(false) }
    var focusedTaskCursor by remember { mutableIntStateOf(0) }

    // 10-second Emotion Thermometer optional factual one-liner
    var factualNoteInput by remember { mutableStateOf("") }
    LaunchedEffect(dailyReview?.factualNote) {
        val persisted = dailyReview?.factualNote.orEmpty()
        if (factualNoteInput.isBlank() && persisted.isNotBlank()) {
            factualNoteInput = persisted
        }
    }

    // Ideas & Kindle excerpt filter
    var ideaFilter by remember { mutableStateOf(IdeaListFilter.ALL) }

    // Floating ball expanded idea bar state
    var ideaBarExpanded by remember { mutableStateOf(false) }
    var ideaInput by remember { mutableStateOf("") }
    var ideaLocalOnly by remember { mutableStateOf(false) }
    var ideaTag by remember { mutableStateOf<String?>(null) }

    // Keep latest dailyReview accessible inside SensorEventListener without re-registering listener
    val latestDailyReview by rememberUpdatedState(dailyReview)

    val speechLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val spoken = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
            if (!spoken.isNullOrBlank()) {
                ideaInput = if (ideaInput.isBlank()) spoken else "$ideaInput $spoken"
                Toast.makeText(context, "已把刚说的话轻轻放进输入框，可再补充或直接记录", Toast.LENGTH_SHORT).show()
            }
        }
    }

    val coarseLocOnboardingLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        scope.launch {
            if (granted) {
                val res = repository.applyOneShotCoarseLocation()
                res.onSuccess { city ->
                    Toast.makeText(context, "已按粗略位置显示 ${city.name} 天气（仅本地缓存）", Toast.LENGTH_SHORT).show()
                }.onFailure {
                    showCityPickerDialog = true
                }
            } else {
                repository.useTimeOnlyWeatherScene()
                Toast.makeText(context, "已保持纯时间段场景，随时可点城市栏手动选择", Toast.LENGTH_SHORT).show()
            }
        }
    }

    val n3dsFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val raw = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                }.getOrNull()
            }
            if (raw.isNullOrBlank()) {
                Toast.makeText(context, "无法读取所选 3DS 统计文件", Toast.LENGTH_SHORT).show()
                return@launch
            }
            repository.importN3dsPlayLog(raw, sourceLabel = "本地导出").onSuccess { sum ->
                Toast.makeText(
                    context,
                    "已导入 3DS 游玩记录：${sum.recentTopGames.size} 款近期游戏",
                    Toast.LENGTH_SHORT,
                ).show()
            }.onFailure { err ->
                Toast.makeText(context, err.message ?: "解析 3DS 文件失败", Toast.LENGTH_LONG).show()
            }
        }
    }

    val kindleClippingsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val raw = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                }.getOrNull()
            }
            if (raw.isNullOrBlank()) {
                Toast.makeText(context, "无法读取所选 Kindle 剪藏文件", Toast.LENGTH_SHORT).show()
                return@launch
            }
            repository.importKindleClippings(raw).onSuccess { count ->
                ideaFilter = IdeaListFilter.KINDLE
                Toast.makeText(context, "已导入 $count 条 Kindle 读书摘录", Toast.LENGTH_SHORT).show()
            }.onFailure { err ->
                Toast.makeText(context, err.message ?: "未解析到 Kindle 摘录", Toast.LENGTH_LONG).show()
            }
        }
    }

    LaunchedEffect(Unit) {
        repository.ensureLoaded()
        repository.refreshWeather(force = false)
        if (repository.settings.value.isNotionConfigured) {
            val stale = System.currentTimeMillis() - repository.settings.value.lastSyncAtMillis > 5 * 60_000L
            if (stale) {
                repository.syncNow(pullRemote = true)
            }
        }
    }

    // Hardware step counter (only while screen visible; encrypted baseline + up-to-date review state)
    DisposableEffect(context, todayKey) {
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val stepSensor = sm?.getDefaultSensor(Sensor.TYPE_STEP_COUNTER)
        val listener = if (stepSensor != null) {
            object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent?) {
                    val total = event?.values?.firstOrNull()?.toInt() ?: return
                    val todaySteps = repository.computeTodayStepsFromSensor(todayKey, total)
                    val curReview = latestDailyReview
                    val curSteps = curReview?.stepsCount ?: 0
                    if (todaySteps > curSteps) {
                        scope.launch {
                            repository.updateExercise(
                                dateKey = todayKey,
                                exercised = curReview?.exercised ?: false,
                                stepsCount = todaySteps,
                            )
                        }
                    }
                }
                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
            }
        } else {
            null
        }
        if (sm != null && stepSensor != null && listener != null) {
            runCatching { sm.registerListener(listener, stepSensor, SensorManager.SENSOR_DELAY_NORMAL) }
        }
        onDispose {
            if (sm != null && listener != null) {
                runCatching { sm.unregisterListener(listener) }
            }
        }
    }

    val isLowEnergyToday = EnergyThermometerLevel.isLowEnergyState(
        energyLevel = dailyReview?.energyLevel,
        moodEnergy = dailyReview?.moodEnergy,
    )
    val factualObservations = remember(today, recentRoutineLogs, recentReviews, tasks) {
        RumiFactObserver.buildObservations(
            today = today,
            recentRoutineLogs = recentRoutineLogs,
            recentReviews = recentReviews,
            todayTasks = tasks,
        )
    }

    val paperBorder = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.78f))
    val flatElevation = CardDefaults.cardElevation(defaultElevation = 0.dp)

    Box(modifier = modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // 1. Abstract-Shimmer Welcome Header
            RumiWelcomeHeader(
                weather = weather,
                isNotionConfigured = settings.isNotionConfigured,
                pendingSyncCount = pendingSyncCount,
                isSyncing = isSyncing,
                onTapSync = {
                    if (!settings.isNotionConfigured) {
                        onOpenSettings()
                    } else {
                        scope.launch {
                            val res = repository.syncNow(pullRemote = true)
                            Toast.makeText(context, res.message, Toast.LENGTH_SHORT).show()
                        }
                    }
                },
                onTapWeatherCity = { showCityPickerDialog = true },
            )

            // 1.6 篝火速记流 + 温柔 7/30 天复盘曲线（本地加密，Notion 保持可选不自动外发）
            MajulaStreamCard(
                repository = repository,
                privacyShieldEnabled = privacyShieldEnabled,
                syncTransport = majulaSyncTransport,
            )

            // 1.5 First-run subtle weather location choice (one-shot coarse location OR manual city)
            if (!settings.weatherLocationConfigured && settings.weatherCityName.isBlank()) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                    elevation = flatElevation,
                    border = paperBorder,
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "是否开启顶部实况天气？（城市仅存本地，每 2 小时缓存一次）",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            FilledTonalButton(
                                onClick = {
                                    val granted = ContextCompat.checkSelfPermission(
                                        context,
                                        Manifest.permission.ACCESS_COARSE_LOCATION,
                                    ) == PackageManager.PERMISSION_GRANTED
                                    if (granted) {
                                        scope.launch {
                                            repository.applyOneShotCoarseLocation().onFailure {
                                                showCityPickerDialog = true
                                            }
                                        }
                                    } else {
                                        coarseLocOnboardingLauncher.launch(Manifest.permission.ACCESS_COARSE_LOCATION)
                                    }
                                },
                                modifier = Modifier.weight(1f),
                            ) {
                                HajimiIcon(Icons.Rounded.MyLocation, contentDescription = null, modifier = Modifier.size(15.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("单次粗略定位", style = MaterialTheme.typography.labelMedium)
                            }
                            OutlinedButton(
                                onClick = { showCityPickerDialog = true },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("自选城市", style = MaterialTheme.typography.labelMedium)
                            }
                            TextButton(
                                onClick = {
                                    scope.launch { repository.useTimeOnlyWeatherScene() }
                                },
                            ) {
                                Text("暂不", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                }
            }

            // 2. 10-Second Emotion Thermometer (1..5 quick tap + optional factual note)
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
                                text = "10 秒情绪体温计",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = "快速点选此刻能量（1~5 档），仅记录客观事实，不评判",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        dailyReview?.energyLevel?.let { lvl ->
                            Surface(
                                shape = CircleShape,
                                color = if (lvl <= 2) {
                                    MaterialTheme.colorScheme.tertiaryContainer
                                } else {
                                    MaterialTheme.colorScheme.secondaryContainer
                                },
                            ) {
                                Text(
                                    text = "今日 $lvl/5",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (lvl <= 2) {
                                        MaterialTheme.colorScheme.onTertiaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSecondaryContainer
                                    },
                                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                                )
                            }
                        }
                    }

                    // 单行 5 等分：每个档位 weight(1f) 紧凑排列，绝不出现第 5 档掉到第二行
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        EnergyThermometerLevel.entries.forEach { level ->
                            val selected = dailyReview?.energyLevel == level.score
                            val label = level.shortLabel.removePrefix(level.score.toString()).trim()
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = if (selected) {
                                    MaterialTheme.colorScheme.primaryContainer
                                } else {
                                    MaterialTheme.colorScheme.surfaceContainerHigh
                                },
                                border = BorderStroke(
                                    1.dp,
                                    if (selected) {
                                        MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
                                    } else {
                                        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
                                    },
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(14.dp))
                                    .clickable {
                                        scope.launch {
                                            repository.saveEmotionThermometer(
                                                dateKey = todayKey,
                                                level = level,
                                                factualNote = factualNoteInput.takeIf { it.isNotBlank() },
                                            )
                                            if (!level.isLowEnergy) {
                                                singleTaskFocusMode = false
                                            }
                                        }
                                    },
                            ) {
                                Column(
                                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 7.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(1.dp),
                                ) {
                                    Text(
                                        text = level.score.toString(),
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (selected) {
                                            MaterialTheme.colorScheme.onPrimaryContainer
                                        } else {
                                            MaterialTheme.colorScheme.onSurface
                                        },
                                    )
                                    Text(
                                        text = label,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (selected) {
                                            MaterialTheme.colorScheme.onPrimaryContainer
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }

                    if (dailyReview?.energyLevel != null) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedTextField(
                                value = factualNoteInput,
                                onValueChange = { factualNoteInput = it },
                                placeholder = { Text("可选：记一句客观事实（如“上午写完接口”）", style = MaterialTheme.typography.bodySmall) },
                                singleLine = true,
                                textStyle = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(
                                onClick = {
                                    val lvl = EnergyThermometerLevel.fromScore(dailyReview?.energyLevel) ?: return@TextButton
                                    scope.launch {
                                        repository.saveEmotionThermometer(todayKey, lvl, factualNoteInput)
                                        Toast.makeText(context, "已记录本地事实观察", Toast.LENGTH_SHORT).show()
                                    }
                                },
                                enabled = factualNoteInput.isNotBlank() && factualNoteInput.trim() != dailyReview?.factualNote,
                            ) {
                                Text("存一句")
                            }
                        }
                    }
                }
            }

            // 3. Today's GTD Tasks (with Low-Energy Behavioral Activation switch)
            val incompleteTasks = remember(tasks) { tasks.filter { !it.completed } }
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
                                text = "今日待办",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = if (settings.isNotionConfigured) {
                                    "与 Notion GTD 行动库本地优先同步"
                                } else {
                                    "本地离线待办（右上角设置可接入 Notion）"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        FilledTonalIconButton(onClick = { showAddTaskDialog = true }) {
                            HajimiIcon(Icons.Rounded.Add, contentDescription = "新建待办")
                        }
                    }

                    // Behavioral Activation: Low-Energy Mode toggle appears automatically when energy is low
                    if (isLowEnergyToday && incompleteTasks.size > 1) {
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.65f),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "当前能量偏低，减少选择阻力",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                                    )
                                    Text(
                                        text = if (singleTaskFocusMode) {
                                            "已折叠其余 ${incompleteTasks.size - 1} 项未完成待办"
                                        } else {
                                            "可先折叠其余任务，只看眼前 1 件"
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.8f),
                                    )
                                }
                                FilterChip(
                                    selected = singleTaskFocusMode,
                                    onClick = { singleTaskFocusMode = !singleTaskFocusMode },
                                    label = {
                                        Text(
                                            text = if (singleTaskFocusMode) "看全部 (${tasks.size})" else "先只看 1 件最小的事",
                                            style = MaterialTheme.typography.labelSmall,
                                        )
                                    },
                                )
                            }
                        }
                    }

                    if (tasks.isEmpty()) {
                        Text(
                            text = "今天还没有待办事项。点击右上角 + 添加，或配置 Notion 同步今日任务与 MIT。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else if (singleTaskFocusMode && incompleteTasks.isNotEmpty()) {
                        val safeIdx = focusedTaskCursor % incompleteTasks.size
                        val activeTask = incompleteTasks[safeIdx]
                        GtdTaskRow(
                            task = activeTask,
                            isNotionConfigured = settings.isNotionConfigured,
                            onToggle = { scope.launch { repository.toggleGtdTaskCompleted(activeTask.localId) } },
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            TextButton(
                                onClick = { focusedTaskCursor = (safeIdx + 1) % incompleteTasks.size },
                                enabled = incompleteTasks.size > 1,
                            ) {
                                Text("换下一件 (${safeIdx + 1}/${incompleteTasks.size})")
                            }
                            TextButton(onClick = { singleTaskFocusMode = false }) {
                                Text("展开全部 ${tasks.size} 项")
                            }
                        }
                    } else {
                        tasks.take(12).forEachIndexed { idx, task ->
                            if (idx > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                            GtdTaskRow(
                                task = task,
                                isNotionConfigured = settings.isNotionConfigured,
                                onToggle = { scope.launch { repository.toggleGtdTaskCompleted(task.localId) } },
                            )
                        }
                        // 待办列表底部留白：避免最后一项被右下角悬浮球遮挡
                        Spacer(Modifier.height(8.dp))
                    }
                }
            }

            // 4. Daily Routine, Neutral Factual Observations & 7/14/30-day Charts
            val logsBySlot = remember(todayRoutineLogs) { todayRoutineLogs.associateBy { it.slot } }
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
                                text = "作息节律",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = "明细加密存放在手机本地 SQLCipher 数据库",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        TextButton(onClick = { showEveningDialog = true }) {
                            HajimiIcon(Icons.Rounded.NightsStay, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("睡前记录", style = MaterialTheme.typography.labelMedium)
                        }
                    }

                    // Adult-ego-state neutral factual observation pills
                    if (factualObservations.isNotEmpty()) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                                verticalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                Text(
                                    text = "客观观察",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    text = factualObservations.joinToString("  |  "),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                            }
                        }
                    }

                    RoutineSlot.entries.forEachIndexed { idx, slot ->
                        if (idx > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                        val sched = settings.scheduleFor(slot)
                        val log = logsBySlot[slot.name]
                        val statusEnum = log?.status?.let {
                            runCatching { RoutineActionStatus.valueOf(it) }.getOrNull()
                        } ?: RoutineActionStatus.PENDING
                        val done = statusEnum == RoutineActionStatus.COMPLETED
                        val skipped = statusEnum == RoutineActionStatus.SKIPPED

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "${slot.displayName}  ${RumiNotionConstants.formatMinuteOfDay(sched.minuteOfDay)}",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                )
                                val statusDesc = when {
                                    done && log?.onTime == true -> "按时完成"
                                    done -> "已完成"
                                    statusEnum == RoutineActionStatus.SNOOZED -> "已推迟 (${log?.snoozeCount ?: 1}/2)"
                                    statusEnum == RoutineActionStatus.SKIPPED -> "已跳过"
                                    statusEnum == RoutineActionStatus.MISSED -> "未反馈"
                                    !sched.enabled -> "提醒已关闭"
                                    else -> "待记录"
                                }
                                Text(
                                    text = statusDesc,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (done) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }

                            FilterChip(
                                selected = done,
                                onClick = {
                                    scope.launch {
                                        repository.recordRoutineFeedback(
                                            dateKey = todayKey,
                                            slot = slot,
                                            status = if (done) RoutineActionStatus.PENDING else RoutineActionStatus.COMPLETED,
                                            scheduledMinuteOfDay = sched.minuteOfDay,
                                        )
                                    }
                                },
                                label = { Text(if (done) "已完成" else "完成") },
                                leadingIcon = if (done) {
                                    { HajimiIcon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(15.dp)) }
                                } else {
                                    null
                                },
                            )
                            FilterChip(
                                selected = skipped,
                                onClick = {
                                    scope.launch {
                                        repository.recordRoutineFeedback(
                                            dateKey = todayKey,
                                            slot = slot,
                                            status = if (skipped) RoutineActionStatus.PENDING else RoutineActionStatus.SKIPPED,
                                            scheduledMinuteOfDay = sched.minuteOfDay,
                                        )
                                    }
                                },
                                label = { Text("跳过") },
                            )
                        }
                    }

                    if (!dailyReview?.moodEnergy.isNullOrBlank() || !dailyReview?.highlightGratitude.isNullOrBlank()) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .clickable { showEveningDialog = true },
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = "今日记录：${dailyReview?.moodEnergy ?: "已记录"}",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Medium,
                                )
                                val sub = dailyReview?.highlightGratitude?.ifBlank { dailyReview?.factualNote.orEmpty() }.orEmpty()
                                if (sub.isNotBlank()) {
                                    Text(
                                        text = sub,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .clickable {
                                showChartSection = !showChartSection
                                uiPrefs.edit().putBoolean("showChartSection", showChartSection).apply()
                            }
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            HajimiIcon(
                                Icons.AutoMirrored.Rounded.ShowChart,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                                tint = MaterialTheme.colorScheme.primary,
                            )
                            Text(
                                text = "周 / 月作息与情绪曲线（本地统计）",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                        HajimiIcon(
                            imageVector = if (showChartSection) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                            contentDescription = null,
                        )
                    }

                    AnimatedVisibility(visible = showChartSection) {
                        RoutineAwarenessCharts(
                            logs = recentRoutineLogs,
                            reviews = recentReviews,
                            rangeDays = chartRangeDays,
                            onRangeChange = { chartRangeDays = it },
                        )
                    }
                }
            }

            // 5. Compact Exercise & Steps Card
            val exercised = dailyReview?.exercised ?: false
            val steps = dailyReview?.stepsCount ?: 0
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                elevation = flatElevation,
                border = paperBorder,
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    HajimiIcon(
                        imageVector = Icons.AutoMirrored.Rounded.DirectionsRun,
                        contentDescription = null,
                        tint = if (exercised) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { showStepsDialog = true },
                    ) {
                        Text(
                            text = "运动与步数",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = "今日 $steps 步（点此修改）| ${if (exercised) "已打卡" else "未打卡"}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = exercised,
                        onCheckedChange = { checked ->
                            scope.launch {
                                repository.updateExercise(dateKey = todayKey, exercised = checked)
                            }
                        },
                    )
                }
            }

            // 5.5 Optional Lightweight New 3DS LL Play Log Strip (tiny footprint, zero background power)
            if (settings.showN3dsPlayCard) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                    elevation = flatElevation,
                    border = paperBorder,
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 11.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        HajimiIcon(
                            imageVector = Icons.Rounded.SportsEsports,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.size(20.dp),
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            val summary = n3dsPlayLog
                            Text(
                                text = if (summary != null) {
                                    "3DS 近期游玩 | 累计 ${N3dsPlayLogParser.formatDuration(summary.totalMinutes)}"
                                } else {
                                    "3DS 游玩留痕"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = if (summary != null && summary.recentTopGames.isNotEmpty()) {
                                    summary.recentTopGames.joinToString(" / ") { g ->
                                        "${g.title} ${N3dsPlayLogParser.formatDuration(g.minutesPlayed)}"
                                    }
                                } else {
                                    "支持导入 Cthulhu / Activity Log 导出的 JSON 或 CSV"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        IconButton(
                            onClick = {
                                runCatching {
                                    n3dsFileLauncher.launch(arrayOf("application/json", "text/*", "*/*"))
                                }.onFailure {
                                    Toast.makeText(context, "无法打开文件选择器", Toast.LENGTH_SHORT).show()
                                }
                            },
                            modifier = Modifier.size(34.dp),
                        ) {
                            HajimiIcon(
                                Icons.Rounded.FileUpload,
                                contentDescription = "导入 3DS 游玩记录",
                                modifier = Modifier.size(18.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            // 6. Bottom Ideas & KPW6 Kindle Reading Excerpts Card
            val filteredIdeas = remember(ideas, ideaFilter) {
                when (ideaFilter) {
                    IdeaListFilter.ALL -> ideas
                    IdeaListFilter.IDEAS -> ideas.filter { !it.isKindleExcerpt }
                    IdeaListFilter.KINDLE -> ideas.filter { it.isKindleExcerpt }
                }
            }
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
                                text = "想法与读书摘录",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = "支持单条推送至 KPW6，或筛选回顾 Kindle 剪藏",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        IconButton(
                            onClick = {
                                runCatching {
                                    kindleClippingsLauncher.launch(arrayOf("text/plain", "*/*"))
                                }.onFailure {
                                    Toast.makeText(context, "无法打开文件选择器", Toast.LENGTH_SHORT).show()
                                }
                            },
                        ) {
                            HajimiIcon(
                                Icons.AutoMirrored.Rounded.MenuBook,
                                contentDescription = "导入 Kindle My Clippings.txt",
                                modifier = Modifier.size(19.dp),
                                tint = MaterialTheme.colorScheme.tertiary,
                            )
                        }
                    }

                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        IdeaListFilter.entries.forEachIndexed { idx, filter ->
                            SegmentedButton(
                                shape = SegmentedButtonDefaults.itemShape(index = idx, count = IdeaListFilter.entries.size),
                                selected = ideaFilter == filter,
                                onClick = { ideaFilter = filter },
                                label = { Text(filter.label, style = MaterialTheme.typography.labelSmall) },
                            )
                        }
                    }

                    if (filteredIdeas.isEmpty()) {
                        Text(
                            text = if (ideaFilter == IdeaListFilter.KINDLE) {
                                "暂无 Kindle 读书摘录。可点右上角书本图标导入 My Clippings.txt，或在 Notion 灵感库给摘录打上「Kindle / 读书摘录」标签同步。"
                            } else {
                                "还没有记录想法。点右下角悬浮球即可语音转文字或随手记录。"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        filteredIdeas.forEachIndexed { idx, idea ->
                            if (idx > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp),
                                verticalAlignment = Alignment.Top,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Text(
                                        text = idea.content,
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                    val syncTag = when {
                                        idea.isKindleExcerpt && idea.syncedToNotion -> "Kindle 摘录 / Notion"
                                        idea.isKindleExcerpt -> "Kindle 摘录"
                                        idea.localOnly -> "🔒 仅本地"
                                        idea.syncedToNotion -> "已同步 Notion"
                                        settings.isNotionConfigured -> "待同步"
                                        else -> "本地保存"
                                    }
                                    val meta = buildList {
                                        add(formatIdeaTime(idea.createdAtMillis))
                                        add(syncTag)
                                        if (!idea.domainTag.isNullOrBlank()) add(idea.domainTag)
                                    }.joinToString(" | ")
                                    Text(
                                        text = meta,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                IconButton(
                                    onClick = {
                                        val res = KindleHelper.launchPushToKindle(
                                            context = context,
                                            title = idea.title,
                                            content = idea.content,
                                            kindleEmail = settings.kindleEmail,
                                            createdAtMillis = idea.createdAtMillis,
                                        )
                                        res.onSuccess { msg ->
                                            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                        }.onFailure { err ->
                                            Toast.makeText(context, "推送失败：${err.message}", Toast.LENGTH_SHORT).show()
                                        }
                                    },
                                    modifier = Modifier.size(30.dp),
                                ) {
                                    HajimiIcon(
                                        Icons.AutoMirrored.Rounded.MenuBook,
                                        contentDescription = "推送到 Kindle",
                                        modifier = Modifier.size(16.dp),
                                        tint = MaterialTheme.colorScheme.tertiary,
                                    )
                                }
                                IconButton(
                                    onClick = { scope.launch { repository.deleteIdea(idea.localId) } },
                                    modifier = Modifier.size(30.dp),
                                ) {
                                    HajimiIcon(
                                        Icons.Rounded.DeleteOutline,
                                        contentDescription = "删除",
                                        modifier = Modifier.size(16.dp),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(88.dp))
        }

        // Bottom-right Floating Ball -> expands smoothly into a horizontal quick-capture bar
        Box(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(horizontal = 16.dp, vertical = 14.dp),
        ) {
            AnimatedVisibility(
                visible = ideaBarExpanded,
                enter = fadeIn() + expandHorizontally(expandFrom = Alignment.End),
                exit = fadeOut() + shrinkHorizontally(shrinkTowards = Alignment.End),
            ) {
                Surface(
                    shape = RoundedCornerShape(22.dp),
                    border = paperBorder,
                    tonalElevation = 0.dp,
                    shadowElevation = 2.dp,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            FilledTonalIconButton(
                                onClick = {
                                    val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                                        putExtra(
                                            RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                                            RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
                                        )
                                        putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.CHINA.toLanguageTag())
                                        putExtra(RecognizerIntent.EXTRA_PROMPT, "说出你的想法（仅转文字，不保存录音）")
                                    }
                                    runCatching { speechLauncher.launch(intent) }.onFailure {
                                        Toast.makeText(context, "当前系统未安装语音识别引擎，请使用输入法语音或键盘输入", Toast.LENGTH_LONG).show()
                                    }
                                },
                            ) {
                                HajimiIcon(Icons.Rounded.Mic, contentDescription = "语音转文字")
                            }

                            OutlinedTextField(
                                value = ideaInput,
                                onValueChange = { ideaInput = it },
                                placeholder = { Text("记一个想法...") },
                                maxLines = 3,
                                modifier = Modifier.weight(1f),
                            )

                            FilledIconButton(
                                onClick = {
                                    val text = ideaInput.trim()
                                    if (text.isBlank()) return@FilledIconButton
                                    scope.launch {
                                        repository.addIdea(
                                            content = text,
                                            localOnly = ideaLocalOnly,
                                            domainTag = ideaTag,
                                        )
                                        ideaInput = ""
                                        ideaBarExpanded = false
                                        Toast.makeText(
                                            context,
                                            if (ideaLocalOnly) "已仅本地保存" else "想法已保存",
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                    }
                                },
                                enabled = ideaInput.isNotBlank(),
                            ) {
                                HajimiIcon(Icons.AutoMirrored.Rounded.Send, contentDescription = "保存想法")
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                                modifier = Modifier.weight(1f),
                            ) {
                                FilterChip(
                                    selected = ideaLocalOnly,
                                    onClick = { ideaLocalOnly = !ideaLocalOnly },
                                    label = { Text(if (ideaLocalOnly) "🔒 仅本地" else "同步 Notion") },
                                    leadingIcon = {
                                        HajimiIcon(
                                            imageVector = if (ideaLocalOnly) Icons.Rounded.Lock else Icons.Rounded.LockOpen,
                                            contentDescription = null,
                                            modifier = Modifier.size(14.dp),
                                        )
                                    },
                                )
                                if (!ideaLocalOnly) {
                                    RumiNotionConstants.IDEA_DOMAIN_TAGS.take(3).forEach { tag ->
                                        FilterChip(
                                            selected = ideaTag == tag,
                                            onClick = { ideaTag = if (ideaTag == tag) null else tag },
                                            label = { Text(tag, style = MaterialTheme.typography.labelSmall) },
                                        )
                                    }
                                }
                            }
                            IconButton(
                                onClick = { ideaBarExpanded = false },
                                modifier = Modifier.size(30.dp),
                            ) {
                                HajimiIcon(Icons.Rounded.Close, contentDescription = "收起输入框", modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }
            }

            if (!ideaBarExpanded) {
                FloatingActionButton(
                    onClick = { ideaBarExpanded = true },
                    shape = CircleShape,
                    elevation = FloatingActionButtonDefaults.elevation(defaultElevation = 2.dp),
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                ) {
                    HajimiIcon(Icons.Rounded.EditNote, contentDescription = "记录想法")
                }
            }
        }
    }

    if (showCityPickerDialog) {
        RumiCityPickerDialog(
            repository = repository,
            currentCityName = settings.weatherCityName,
            onDismiss = { showCityPickerDialog = false },
        )
    }

    if (showAddTaskDialog) {
        AddGtdTaskDialog(
            onDismiss = { showAddTaskDialog = false },
            onConfirm = { title, forToday ->
                scope.launch {
                    repository.addGtdTask(title, setDueDateToday = forToday)
                    showAddTaskDialog = false
                }
            },
        )
    }

    if (showEveningDialog) {
        EveningReflectionDialog(
            initialEnergyLevel = dailyReview?.energyLevel,
            initialMood = dailyReview?.moodEnergy,
            initialHighlight = dailyReview?.highlightGratitude.orEmpty(),
            initialFactualNote = dailyReview?.factualNote.orEmpty(),
            onDismiss = { showEveningDialog = false },
            onSave = { level, mood, highlight, factual ->
                scope.launch {
                    repository.saveEveningReflection(
                        dateKey = todayKey,
                        moodEnergy = mood,
                        highlightGratitude = highlight,
                        energyLevel = level,
                        factualNote = factual,
                    )
                    showEveningDialog = false
                    Toast.makeText(context, "晚间记录已保存", Toast.LENGTH_SHORT).show()
                }
            },
        )
    }

    if (showStepsDialog) {
        EditStepsDialog(
            initialSteps = dailyReview?.stepsCount ?: 0,
            onDismiss = { showStepsDialog = false },
            onConfirm = { nextSteps ->
                scope.launch {
                    repository.updateExercise(
                        dateKey = todayKey,
                        exercised = dailyReview?.exercised ?: false,
                        stepsCount = nextSteps,
                    )
                    showStepsDialog = false
                }
            },
        )
    }
}

@Composable
private fun GtdTaskRow(
    task: GtdTaskEntity,
    isNotionConfigured: Boolean,
    onToggle: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onToggle)
            .padding(top = 4.dp, bottom = 4.dp, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Checkbox(checked = task.completed, onCheckedChange = { onToggle() })
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = task.title,
                style = MaterialTheme.typography.bodyMedium,
                textDecoration = if (task.completed) TextDecoration.LineThrough else TextDecoration.None,
                color = if (task.completed) {
                    MaterialTheme.colorScheme.onSurfaceVariant
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
            )
            val metaParts = buildList {
                if (task.priority.isNotBlank()) add(task.priority)
                if (!task.dueDate.isNullOrBlank()) add(task.dueDate)
                if (task.pendingSync && isNotionConfigured) add("待同步")
            }
            if (metaParts.isNotEmpty()) {
                Text(
                    text = metaParts.joinToString(" | "),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun RoutineAwarenessCharts(
    logs: List<RoutineLogEntity>,
    reviews: List<DailyReviewEntity>,
    rangeDays: Int,
    onRangeChange: (Int) -> Unit,
) {
    val today = remember { LocalDate.now() }
    val dateKeys = remember(today, rangeDays) {
        (0 until rangeDays).map { today.minusDays((rangeDays - 1 - it).toLong()).toString() }
    }
    val dateLabels = remember(dateKeys) { dateKeys.map(RoutineChartMath::dateLabelOf) }
    val dateSet = remember(dateKeys) { dateKeys.toSet() }
    val filteredLogs = remember(logs, dateSet) { logs.filter { it.dateKey in dateSet } }
    val filteredReviews = remember(reviews, dateSet) { reviews.filter { it.dateKey in dateSet } }

    val reviewByDate = remember(filteredReviews) { filteredReviews.associateBy { it.dateKey } }
    val energyByDate = remember(filteredReviews) {
        filteredReviews.mapNotNull { review ->
            val level = review.energyLevel ?: return@mapNotNull null
            review.dateKey to level.coerceIn(1, 5)
        }.toMap()
    }
    val wakeByDate = remember(filteredLogs) { completedMinutesByDate(filteredLogs, RoutineSlot.WAKE_UP) }
    val sleepByDate = remember(filteredLogs) { completedMinutesByDate(filteredLogs, RoutineSlot.SLEEP) }

    val summary = remember(dateKeys, energyByDate, wakeByDate, sleepByDate) {
        RoutineChartMath.buildSummary(
            rangeDays = rangeDays,
            dateKeys = dateKeys,
            energyByDate = energyByDate,
            wakeMinutes = wakeByDate,
            sleepMinutes = sleepByDate,
        )
    }

    val energyPoints = remember(dateKeys, energyByDate, reviewByDate) {
        dateKeys.mapIndexedNotNull { idx, key ->
            val score = energyByDate[key] ?: return@mapIndexedNotNull null
            val review = reviewByDate[key]
            val highlight = review?.highlightGratitude?.ifBlank { review.factualNote.orEmpty() }.orEmpty()
            RoutineChartMath.EnergyPoint(
                dayIndex = idx,
                score = score,
                dateLabel = RoutineChartMath.dateLabelOf(key),
                highlight = highlight,
            )
        }
    }
    val wakePoints = remember(dateKeys, wakeByDate) {
        dateKeys.mapIndexedNotNull { idx, key ->
            val minute = wakeByDate[key] ?: return@mapIndexedNotNull null
            RoutineChartMath.MinutePoint(idx, minute, RoutineChartMath.dateLabelOf(key))
        }
    }
    val sleepPoints = remember(dateKeys, sleepByDate) {
        dateKeys.mapIndexedNotNull { idx, key ->
            val minute = sleepByDate[key] ?: return@mapIndexedNotNull null
            RoutineChartMath.MinutePoint(idx, minute, RoutineChartMath.dateLabelOf(key))
        }
    }

    Column(
        modifier = Modifier.padding(top = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            val ranges = listOf(7 to "近 7 天", 14 to "近 14 天", 30 to "近 30 天")
            ranges.forEachIndexed { idx, (days, label) ->
                SegmentedButton(
                    shape = SegmentedButtonDefaults.itemShape(index = idx, count = ranges.size),
                    selected = rangeDays == days,
                    onClick = { onRangeChange(days) },
                    label = { Text(label, style = MaterialTheme.typography.labelSmall) },
                )
            }
        }

        // 顶部 3 枚核心指标摘要胶囊
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            InsightCapsule(
                title = "平均能量",
                value = summary.averageEnergyText,
                accent = MaterialTheme.colorScheme.tertiary,
                modifier = Modifier.weight(1f),
            )
            InsightCapsule(
                title = "作息达成率",
                value = summary.achievementText,
                accent = MaterialTheme.colorScheme.secondary,
                modifier = Modifier.weight(1f),
            )
            InsightCapsule(
                title = "有效记录天数",
                value = summary.recordDaysText,
                accent = MaterialTheme.colorScheme.primary,
                modifier = Modifier.weight(1f),
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = "各项作息记录率（中性呈现，不打分）",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            RoutineSlot.entries.forEach { slot ->
                val slotLogs = filteredLogs.filter { it.slot == slot.name }
                val completedCount = slotLogs.count { it.status == RoutineActionStatus.COMPLETED.name }
                val onTimeCount = slotLogs.count { it.status == RoutineActionStatus.COMPLETED.name && it.onTime }
                val ratio = (completedCount.toFloat() / rangeDays.toFloat()).coerceIn(0f, 1f)
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(slot.displayName, style = MaterialTheme.typography.labelSmall)
                        Text(
                            text = "完成 $completedCount/$rangeDays 天（按时 $onTimeCount 天）",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    LinearProgressIndicator(
                        progress = { ratio },
                        color = MaterialTheme.colorScheme.secondary,
                        trackColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(5.dp)
                            .clip(CircleShape),
                    )
                }
            }
        }

        EnergyThermometerChart(
            points = energyPoints,
            dateKeys = dateKeys,
            rangeDays = rangeDays,
        )

        RoutineRhythmChart(
            wakePoints = wakePoints,
            sleepPoints = sleepPoints,
            dateKeys = dateKeys,
        )
    }
}

/** 顶部摘要胶囊：小标题 + 主数值，强调色左边栏。 */
@Composable
private fun InsightCapsule(
    title: String,
    value: String,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = accent.copy(alpha = 0.10f),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.32f)),
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 7.dp),
            verticalArrangement = Arrangement.spacedBy(1.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = value,
                style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                fontWeight = FontWeight.SemiBold,
                color = accent,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

/**
 * 情绪体温计曲线：148dp 高，左侧 5/3/1 语义刻度，平滑三次贝塞尔 +
 * 竖向渐变填充 + 空心描边数据点，点击任意位置显示顶部详情条。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EnergyThermometerChart(
    points: List<RoutineChartMath.EnergyPoint>,
    dateKeys: List<String>,
    rangeDays: Int,
) {
    var selectedIndex by remember(dateKeys, rangeDays) { mutableStateOf<Int?>(null) }
    val selected = points.firstOrNull { it.dayIndex == selectedIndex } ?: points.lastOrNull()
    val tertiary = MaterialTheme.colorScheme.tertiary
    val gridColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
    val dense = dateKeys.size > 10

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "情绪体温计趋势（1 到 5 档本地记录）",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = "点击曲线查看当天详情",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
            )
        }

        Surface(
            shape = RoundedCornerShape(12.dp),
            color = tertiary.copy(alpha = 0.08f),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = if (selected == null) {
                    "还没有情绪记录，点下方「睡前记录」用 10 秒选一档即可生成曲线"
                } else {
                    buildString {
                        append(selected.dateLabel)
                        append(" | 能量 ")
                        append(selected.score)
                        append(" ")
                        append(RoutineChartMath.energyLabel(selected.score))
                        if (selected.highlight.isNotBlank()) {
                            append(" | ")
                            append(selected.highlight.take(28))
                        }
                    }
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            )
        }

        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(148.dp)
                .pointerInput(points, dateKeys.size) {
                    detectTapGestures { offset ->
                        if (points.isEmpty() || dateKeys.size <= 1) return@detectTapGestures
                        val leftPad = 46.dp.toPx()
                        val rightPad = 10.dp.toPx()
                        val usable = (size.width - leftPad - rightPad).coerceAtLeast(1f)
                        val fraction = ((offset.x - leftPad) / usable).coerceIn(0f, 1f)
                        val targetIndex = (fraction * (dateKeys.size - 1)).roundToInt()
                        selectedIndex = points.minByOrNull { kotlin.math.abs(it.dayIndex - targetIndex) }?.dayIndex
                    }
                },
        ) {
            val leftPad = 46.dp.toPx()
            val rightPad = 10.dp.toPx()
            val topPad = 10.dp.toPx()
            val bottomPad = 22.dp.toPx()
            val usableW = (size.width - leftPad - rightPad).coerceAtLeast(1f)
            val usableH = (size.height - topPad - bottomPad).coerceAtLeast(1f)

            fun xOf(dayIndex: Int): Float =
                leftPad + if (dateKeys.size > 1) {
                    usableW * (dayIndex.toFloat() / (dateKeys.size - 1).toFloat())
                } else {
                    usableW * 0.5f
                }

            fun yOf(score: Int): Float = topPad + usableH * (1f - RoutineChartMath.energyFraction(score))

            // 柔和虚线网格 + 左侧 5 / 3 / 1 语义刻度
            listOf(5, 3, 1).forEach { level ->
                val y = yOf(level)
                drawLine(
                    color = gridColor,
                    start = Offset(leftPad, y),
                    end = Offset(size.width - rightPad, y),
                    strokeWidth = 1f,
                    pathEffect = androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(7f, 7f)),
                )
                drawContext.canvas.nativeCanvas.drawText(
                    when (level) {
                        5 -> RoutineChartMath.ENERGY_AXIS_LABELS[0]
                        3 -> RoutineChartMath.ENERGY_AXIS_LABELS[1]
                        else -> RoutineChartMath.ENERGY_AXIS_LABELS[2]
                    },
                    leftPad - 6.dp.toPx() - 30.dp.toPx(),
                    y + 4.dp.toPx(),
                    android.graphics.Paint().apply {
                        color = gridColor.value.toLong().let { 0xFF6E7A80.toInt() }
                        textSize = 9.5.dp.toPx() * density
                        isAntiAlias = true
                    },
                )
            }

            if (points.size >= 1) {
                val coords = points.map { Offset(xOf(it.dayIndex), yOf(it.score)) }
                val path = Path().apply {
                    moveTo(coords.first().x, coords.first().y)
                    val offsets = RoutineChartMath.bezierControlOffsets(coords.map { it.y })
                    for (i in 0 until coords.size - 1) {
                        val p0 = coords[i]
                        val p1 = coords[i + 1]
                        val third = (p1.x - p0.x) / 3f
                        cubicTo(
                            p0.x + third,
                            p0.y + offsets[i].first,
                            p1.x - third,
                            p1.y + offsets[i].second,
                            p1.x,
                            p1.y,
                        )
                    }
                }

                // 曲线下方柔和竖向渐变填充
                if (coords.size >= 2) {
                    val fillPath = Path().apply {
                        addPath(path)
                        lineTo(coords.last().x, topPad + usableH)
                        lineTo(coords.first().x, topPad + usableH)
                        close()
                    }
                    drawPath(
                        path = fillPath,
                        brush = androidx.compose.ui.graphics.Brush.verticalGradient(
                            colors = listOf(
                                tertiary.copy(alpha = 0.34f),
                                tertiary.copy(alpha = 0.03f),
                            ),
                            startY = topPad,
                            endY = topPad + usableH,
                        ),
                    )
                }

                drawPath(
                    path = path,
                    color = tertiary,
                    style = Stroke(width = 2.4.dp.toPx(), cap = StrokeCap.Round),
                )

                // 空心描边数据点
                coords.forEach { point ->
                    drawCircle(color = Color.White.copy(alpha = 0.92f), radius = 4.6.dp.toPx(), center = point)
                    drawCircle(
                        color = tertiary,
                        radius = 4.6.dp.toPx(),
                        center = point,
                        style = Stroke(width = 1.8.dp.toPx()),
                    )
                }

                // 点击高亮：竖向引导虚线 + 实心强调点
                if (selected != null) {
                    val focusX = xOf(selected.dayIndex)
                    drawLine(
                        color = tertiary.copy(alpha = 0.72f),
                        start = Offset(focusX, topPad),
                        end = Offset(focusX, topPad + usableH),
                        strokeWidth = 1.2.dp.toPx(),
                        pathEffect = androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(6f, 6f)),
                    )
                    drawCircle(color = tertiary, radius = 5.6.dp.toPx(), center = Offset(focusX, yOf(selected.score)))
                }
            } else {
                drawContext.canvas.nativeCanvas.drawText(
                    "暂无情绪记录",
                    leftPad + usableW * 0.5f - 34.dp.toPx(),
                    topPad + usableH * 0.5f,
                    android.graphics.Paint().apply {
                        color = 0xFF95A0A6.toInt()
                        textSize = 11.dp.toPx() * density
                        isAntiAlias = true
                    },
                )
            }

            // 自适应 X 轴日期刻度
            val ticks = RoutineChartMath.axisTickIndexes(dateKeys.size, if (dense) 4 else 5)
            ticks.forEach { idx ->
                val x = xOf(idx)
                drawContext.canvas.nativeCanvas.drawText(
                    dateLabelsSafe(dateKeys, idx),
                    x - 14.dp.toPx(),
                    size.height - 6.dp.toPx(),
                    android.graphics.Paint().apply {
                        color = 0xFF7D878D.toInt()
                        textSize = 9.dp.toPx() * density
                        isAntiAlias = true
                    },
                )
            }
        }
    }
}

/** 起床 / 入睡节律图：148dp 高，06:00 / 12:00 / 18:00 / 24:00 时间刻度 + 图例 + 点击详情。 */
@Composable
private fun RoutineRhythmChart(
    wakePoints: List<RoutineChartMath.MinutePoint>,
    sleepPoints: List<RoutineChartMath.MinutePoint>,
    dateKeys: List<String>,
) {
    var selectedIndex by remember(dateKeys) { mutableStateOf<Int?>(null) }
    val wakeColor = MaterialTheme.colorScheme.secondary
    val sleepColor = MaterialTheme.colorScheme.primary
    val gridColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
    val dense = dateKeys.size > 10
    val hasData = wakePoints.isNotEmpty() || sleepPoints.isNotEmpty()

    val wake = wakePoints.firstOrNull { it.dayIndex == selectedIndex }
        ?: wakePoints.lastOrNull()
    val sleep = sleepPoints.firstOrNull { it.dayIndex == selectedIndex }
        ?: sleepPoints.lastOrNull()
    val focusDay = selectedIndex
        ?: maxOf(wake?.dayIndex ?: -1, sleep?.dayIndex ?: -1).takeIf { it >= 0 }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "起床 / 入睡作息节律",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                RhythmLegendDot(color = wakeColor, label = "起床")
                RhythmLegendDot(color = sleepColor, label = "入睡")
            }
        }

        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.7f),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = if (focusDay == null) {
                    "还没有作息打卡：每天点一次「起床 / 睡觉」就能生成节律曲线"
                } else {
                    buildString {
                        append(dateLabelsSafe(dateKeys, focusDay))
                        append(" | 起床 ")
                        append(wake?.let { RoutineChartMath.formatMinuteOfDay(it.minuteOfDay) } ?: "--:--")
                        append(" | 入睡 ")
                        append(sleep?.let { RoutineChartMath.formatMinuteOfDay(it.minuteOfDay) } ?: "--:--")
                    }
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            )
        }

        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(148.dp)
                .pointerInput(wakePoints, sleepPoints, dateKeys.size) {
                    detectTapGestures { offset ->
                        if (dateKeys.size <= 1) return@detectTapGestures
                        val leftPad = 40.dp.toPx()
                        val rightPad = 10.dp.toPx()
                        val usable = (size.width - leftPad - rightPad).coerceAtLeast(1f)
                        val fraction = ((offset.x - leftPad) / usable).coerceIn(0f, 1f)
                        selectedIndex = (fraction * (dateKeys.size - 1)).roundToInt()
                    }
                },
        ) {
            val leftPad = 40.dp.toPx()
            val rightPad = 10.dp.toPx()
            val topPad = 10.dp.toPx()
            val bottomPad = 22.dp.toPx()
            val usableW = (size.width - leftPad - rightPad).coerceAtLeast(1f)
            val usableH = (size.height - topPad - bottomPad).coerceAtLeast(1f)

            fun xOf(dayIndex: Int): Float =
                leftPad + if (dateKeys.size > 1) {
                    usableW * (dayIndex.toFloat() / (dateKeys.size - 1).toFloat())
                } else {
                    usableW * 0.5f
                }

            fun yOf(minute: Int): Float =
                topPad + usableH * (minute.coerceIn(0, RoutineChartMath.MINUTES_PER_DAY - 1) /
                    RoutineChartMath.MINUTES_PER_DAY.toFloat())

            // 柔和虚线网格 + 左侧时间刻度
            RoutineChartMath.ROUTINE_AXIS_MINUTES.forEach { minute ->
                val y = if (minute == RoutineChartMath.MINUTES_PER_DAY) topPad + usableH else yOf(minute)
                drawLine(
                    color = gridColor,
                    start = Offset(leftPad, y),
                    end = Offset(size.width - rightPad, y),
                    strokeWidth = 1f,
                    pathEffect = androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(7f, 7f)),
                )
                val label = if (minute == RoutineChartMath.MINUTES_PER_DAY) "24:00" else RoutineChartMath.formatMinuteOfDay(minute)
                drawContext.canvas.nativeCanvas.drawText(
                    label,
                    2.dp.toPx(),
                    y + 3.5.dp.toPx(),
                    android.graphics.Paint().apply {
                        color = 0xFF7D878D.toInt()
                        textSize = 9.dp.toPx() * density
                        isAntiAlias = true
                    },
                )
            }

            if (hasData) {
                drawSmoothMinuteSeries(wakePoints, wakeColor, ::xOf, ::yOf)
                drawSmoothMinuteSeries(sleepPoints, sleepColor, ::xOf, ::yOf)
                if (focusDay != null) {
                    val focusX = xOf(focusDay)
                    drawLine(
                        color = gridColor,
                        start = Offset(focusX, topPad),
                        end = Offset(focusX, topPad + usableH),
                        strokeWidth = 1.2.dp.toPx(),
                        pathEffect = androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(5f, 5f)),
                    )
                }
            } else {
                drawContext.canvas.nativeCanvas.drawText(
                    "暂无作息打卡记录",
                    leftPad + usableW * 0.5f - 40.dp.toPx(),
                    topPad + usableH * 0.5f,
                    android.graphics.Paint().apply {
                        color = 0xFF95A0A6.toInt()
                        textSize = 11.dp.toPx() * density
                        isAntiAlias = true
                    },
                )
                drawContext.canvas.nativeCanvas.drawText(
                    "每天点一次「起床」与「睡觉」，这里就会长出节律曲线",
                    leftPad,
                    topPad + usableH * 0.5f + 18.dp.toPx(),
                    android.graphics.Paint().apply {
                        color = 0xFF95A0A6.toInt()
                        textSize = 9.5.dp.toPx() * density
                        isAntiAlias = true
                    },
                )
            }

            val ticks = RoutineChartMath.axisTickIndexes(dateKeys.size, if (dense) 4 else 5)
            ticks.forEach { idx ->
                val x = xOf(idx)
                drawContext.canvas.nativeCanvas.drawText(
                    dateLabelsSafe(dateKeys, idx),
                    x - 14.dp.toPx(),
                    size.height - 6.dp.toPx(),
                    android.graphics.Paint().apply {
                        color = 0xFF7D878D.toInt()
                        textSize = 9.dp.toPx() * density
                        isAntiAlias = true
                    },
                )
            }
        }
    }
}

@Composable
private fun RhythmLegendDot(color: Color, label: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Canvas(modifier = Modifier.size(7.dp)) {
            drawCircle(color = color)
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** 平滑连线 + 空心点，用于起床 / 入睡两条节律曲线。 */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawSmoothMinuteSeries(
    points: List<RoutineChartMath.MinutePoint>,
    color: Color,
    xOf: (Int) -> Float,
    yOf: (Int) -> Float,
) {
    if (points.isEmpty()) return
    val coords = points.map { Offset(xOf(it.dayIndex), yOf(it.minuteOfDay)) }
    val path = Path().apply {
        moveTo(coords.first().x, coords.first().y)
        val offsets = RoutineChartMath.bezierControlOffsets(coords.map { it.y })
        for (i in 0 until coords.size - 1) {
            val p0 = coords[i]
            val p1 = coords[i + 1]
            val third = (p1.x - p0.x) / 3f
            cubicTo(
                p0.x + third,
                p0.y + offsets[i].first,
                p1.x - third,
                p1.y + offsets[i].second,
                p1.x,
                p1.y,
            )
        }
    }
    if (coords.size >= 2) {
        drawPath(path = path, color = color.copy(alpha = 0.82f), style = Stroke(width = 2.2.dp.toPx(), cap = StrokeCap.Round))
    }
    coords.forEach { point ->
        drawCircle(color = Color.White.copy(alpha = 0.9f), radius = 4.2.dp.toPx(), center = point)
        drawCircle(color = color, radius = 4.2.dp.toPx(), center = point, style = Stroke(width = 1.6.dp.toPx()))
    }
}

private fun dateLabelsSafe(dateKeys: List<String>, index: Int): String {
    val key = dateKeys.getOrNull(index) ?: return ""
    return RoutineChartMath.dateLabelOf(key)
}

/** 某槽位「已完成」的日期 -> 实际分钟数（优先真实反馈时间，缺失时回落计划时间）。 */
private fun completedMinutesByDate(
    logs: List<RoutineLogEntity>,
    slot: RoutineSlot,
): Map<String, Int> {
    return logs.filter { it.slot == slot.name && it.status == RoutineActionStatus.COMPLETED.name }
        .associate { log ->
            val minute = log.respondedAtMillis?.let { ts ->
                val lt = Instant.ofEpochMilli(ts).atZone(ZoneId.systemDefault()).toLocalTime()
                lt.hour * 60 + lt.minute
            } ?: log.scheduledMinuteOfDay
            log.dateKey to minute.coerceIn(0, RoutineChartMath.MINUTES_PER_DAY - 1)
        }
}

@Composable
private fun AddGtdTaskDialog(
    onDismiss: () -> Unit,
    onConfirm: (String, Boolean) -> Unit,
) {
    var title by remember { mutableStateOf("") }
    var dueToday by remember { mutableStateOf(true) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("新建待办") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("任务名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("将执行日期设为今天", style = MaterialTheme.typography.bodySmall)
                    Switch(checked = dueToday, onCheckedChange = { dueToday = it })
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(title.trim(), dueToday) },
                enabled = title.isNotBlank(),
            ) { Text("添加") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EveningReflectionDialog(
    initialEnergyLevel: Int?,
    initialMood: String?,
    initialHighlight: String,
    initialFactualNote: String,
    onDismiss: () -> Unit,
    onSave: (Int?, String?, String, String) -> Unit,
) {
    var selectedLevel by remember { mutableStateOf(initialEnergyLevel) }
    var selectedMood by remember { mutableStateOf(initialMood) }
    var factual by remember { mutableStateOf(initialFactualNote) }
    var highlight by remember { mutableStateOf(initialHighlight) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("睡前记录（10 秒快选）") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "此刻能量与情绪（1~5 档）",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    EnergyThermometerLevel.entries.forEach { lvl ->
                        FilterChip(
                            selected = selectedLevel == lvl.score,
                            onClick = {
                                selectedLevel = lvl.score
                                selectedMood = lvl.notionMoodOption
                            },
                            label = { Text(lvl.shortLabel) },
                        )
                    }
                }
                OutlinedTextField(
                    value = factual,
                    onValueChange = { factual = it },
                    label = { Text("客观事实一句话（选填，仅留本地）") },
                    maxLines = 2,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = highlight,
                    onValueChange = { highlight = it },
                    label = { Text("今日亮点（选填，将同步至 Notion 每日检视）") },
                    maxLines = 2,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onSave(selectedLevel, selectedMood, highlight, factual) },
                enabled = selectedLevel != null || selectedMood != null || highlight.isNotBlank() || factual.isNotBlank(),
            ) {
                Text("保存")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

@Composable
private fun EditStepsDialog(
    initialSteps: Int,
    onDismiss: () -> Unit,
    onConfirm: (Int) -> Unit,
) {
    var text by remember { mutableStateOf(initialSteps.toString()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("今日步数（仅保存在本地）") },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it.filter { ch -> ch.isDigit() }.take(6) },
                label = { Text("步数") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(text.toIntOrNull() ?: 0) },
                enabled = text.toIntOrNull() != null,
            ) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

private fun formatIdeaTime(millis: Long): String {
    return SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(millis))
}
