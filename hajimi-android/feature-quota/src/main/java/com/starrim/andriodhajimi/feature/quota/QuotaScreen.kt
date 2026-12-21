package com.starrim.andriodhajimi.feature.quota

import com.starrim.andriodhajimi.ui.HajimiIcon
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.BarChart
import androidx.compose.material.icons.rounded.DoneAll
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.time.LocalDate
import java.util.Date
import java.util.Locale

/**
 * Clean AI Quota dashboard:
 * - Configuration is tucked behind the top-bar Settings gear (QuotaSettingsScreen).
 * - Top dashboard supports switching between Progress Bars and GitHub-style Contribution Heatmap
 *   ("Snake") with optional flowing trail animation.
 * - Bottom collapsible vendor accordion displays live `/models` listings with "新" badges.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun QuotaScreen(
    quotaManager: QuotaManager,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val accounts by quotaManager.repository.accounts.collectAsState()
    val settings by quotaManager.repository.settings.collectAsState()
    val isRefreshing by quotaManager.isRefreshing.collectAsState()
    val isRefreshingModels by quotaManager.isRefreshingModels.collectAsState()

    var quickBalanceAccount by remember { mutableStateOf<QuotaAccountConfig?>(null) }
    val expandedProviders = remember { mutableStateMapOf<String, Boolean>() }

    LaunchedEffect(Unit) {
        quotaManager.refreshOnTabOpenedIfStale()
    }

    val alertCount = accounts.count { QuotaFormatting.isAlertTriggered(it) }
    val healthyCount = accounts.size - alertCount

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // 1. New Top Dashboard Card (Progress Bars OR GitHub Heatmap Snake)
        Card(
            colors = CardDefaults.cardColors(
                containerColor = if (alertCount > 0) {
                    MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.52f)
                } else {
                    MaterialTheme.colorScheme.surfaceContainerLow
                },
            ),
            elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.78f)),
            shape = RoundedCornerShape(22.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (accounts.isEmpty()) "额度总览" else "$healthyCount 正常  /  $alertCount 预警",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = "${formatRelativeSyncTime(settings.lastFullRefreshAtMillis)}  |  ${
                                if (settings.boardStyle == QuotaBoardStyle.HEATMAP_SNAKE) "热力图看板" else "条状进度看板"
                            }",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (isRefreshing) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    }
                }

                if (accounts.isEmpty()) {
                    EmptyBoardState(onOpenSettings = onOpenSettings)
                } else {
                    when (settings.boardStyle) {
                        QuotaBoardStyle.PROGRESS_BARS -> {
                            ProgressBarsDashboard(
                                accounts = accounts,
                                onQuickUpdateBalance = { quickBalanceAccount = it },
                                onOpenConsole = { url ->
                                    runCatching {
                                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                                    }.onFailure {
                                        Toast.makeText(context, "无法打开链接：$url", Toast.LENGTH_SHORT).show()
                                    }
                                },
                            )
                        }
                        QuotaBoardStyle.HEATMAP_SNAKE -> {
                            HeatmapSnakeDashboard(
                                accounts = accounts,
                                dailyActivityLevels = settings.dailyActivityLevels,
                                snakeTrailEnabled = settings.snakeTrailAnimationEnabled,
                                onQuickUpdateBalance = { quickBalanceAccount = it },
                                onOpenConsole = { url ->
                                    runCatching {
                                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                                    }.onFailure {
                                        Toast.makeText(context, "无法打开链接：$url", Toast.LENGTH_SHORT).show()
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }

        // 2. Vendor Models Accordion Section
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "厂商可用模型",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "按厂商折叠展开，比对本地缓存自动标记新上线模型",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(
                onClick = {
                    scope.launch {
                        val msg = quotaManager.refreshProviderModels(null)
                        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                    }
                },
                enabled = !isRefreshingModels,
            ) {
                if (isRefreshingModels) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                } else {
                    HajimiIcon(Icons.Rounded.Refresh, contentDescription = "刷新全部模型列表")
                }
            }
        }

        val catalogs = settings.providerCatalogs
        if (catalogs.isEmpty()) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.78f)),
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "点击右上角刷新以从厂商 /models 接口拉取最新模型列表",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        onClick = {
                            scope.launch {
                                val msg = quotaManager.refreshProviderModels(null)
                                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                            }
                        },
                        enabled = !isRefreshingModels,
                    ) {
                        Text("立即拉取")
                    }
                }
            }
        } else {
            catalogs.forEach { catalog ->
                val expanded = expandedProviders[catalog.providerKey] ?: false
                ProviderModelAccordionCard(
                    catalog = catalog,
                    expanded = expanded,
                    busy = isRefreshingModels,
                    onToggleExpand = { expandedProviders[catalog.providerKey] = !expanded },
                    onRefreshSingle = {
                        scope.launch {
                            val msg = quotaManager.refreshProviderModels(catalog.providerKey)
                            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                        }
                    },
                    onMarkSeen = {
                        scope.launch {
                            quotaManager.markProviderModelsSeen(catalog.providerKey)
                        }
                    },
                )
            }
        }

        Spacer(Modifier.height(12.dp))
    }

    quickBalanceAccount?.let { target ->
        QuickManualBalanceDialog(
            account = target,
            onDismiss = { quickBalanceAccount = null },
            onConfirm = { newVal ->
                scope.launch {
                    quotaManager.updateManualBalance(target.id, newVal)
                    quickBalanceAccount = null
                    Toast.makeText(context, "余额记录已更新", Toast.LENGTH_SHORT).show()
                }
            },
        )
    }
}

@Composable
private fun EmptyBoardState(onOpenSettings: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            HajimiIcon(Icons.Rounded.BarChart, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
            Text(
                text = "尚未添加 AI 平台",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
        }
        Text(
            text = "点击右上角设置图标添加 DeepSeek、Command Code GOAT、OpenCode 或自定义平台，并可切换条状进度条或 GitHub 贪吃蛇热力图看板。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        // 同步引导：与首页扫码直连，无需手抄任何 Key
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.7f),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                HajimiIcon(
                    imageVector = Icons.Rounded.Sync,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = "已配置 Command Code GOAT？在首页扫描电脑端生成的 hajimilink://sync 二维码，即可把 5 小时与每周窗口直接同步到本机。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
            }
        }
        OutlinedButton(onClick = onOpenSettings) {
            HajimiIcon(Icons.Rounded.Settings, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text("前往配置平台与看板")
        }
    }
}

@Composable
private fun ProgressBarsDashboard(
    accounts: List<QuotaAccountConfig>,
    onQuickUpdateBalance: (QuotaAccountConfig) -> Unit,
    onOpenConsole: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        accounts.forEachIndexed { idx, account ->
            if (idx > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            val snap = account.snapshot
            val isAlert = QuotaFormatting.isAlertTriggered(account)
            val consoleUrl = snap.consoleUrl?.takeIf { it.isNotBlank() }
                ?: account.customConsoleUrl.takeIf { it.isNotBlank() }
                ?: account.platform.defaultConsoleUrl.takeIf { it.isNotBlank() }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Surface(
                        shape = CircleShape,
                        color = if (isAlert) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(30.dp),
                    ) {
                        Column(
                            verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text(
                                text = account.platform.shortBadge,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = if (isAlert) MaterialTheme.colorScheme.onError else MaterialTheme.colorScheme.onPrimary,
                            )
                        }
                    }

                    Column(modifier = Modifier.weight(1f)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = account.displayName.ifBlank { account.platform.displayTitle },
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val tier = snap.subscriptionTier?.takeIf { it.isNotBlank() }
                            if (tier != null) {
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = MaterialTheme.colorScheme.secondaryContainer,
                                ) {
                                    Text(
                                        text = tier,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                                    )
                                }
                            }
                        }
                        Text(
                            text = snap.statusMessage,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    val rightValue = when {
                        snap.totalBalance != null -> QuotaFormatting.formatMoney(
                            snap.totalBalance,
                            snap.currency.ifBlank { account.currency },
                        )
                        snap.windows.isNotEmpty() -> "${snap.windows.first().percent}%"
                        else -> QuotaFormatting.formatMoney(
                            account.manualBalance,
                            snap.currency.ifBlank { account.currency },
                        )
                    }
                    Text(
                        text = rightValue,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = if (isAlert) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    )
                }

                if (snap.windows.isNotEmpty()) {
                    val isGoat = account.platform == QuotaPlatformType.COMMAND_CODE_GOAT
                    snap.windows.forEach { win ->
                        val countdown = formatResetCountdown(win.resetsAtIso)
                        // Command Code GOAT：5 小时 / 周窗口以胶囊呈现，重置倒计时紧跟其后
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = if (win.percent >= account.highUsagePercentThreshold) {
                                MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.42f)
                            } else {
                                MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.6f)
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = if (isGoat) "${win.label}窗口" else "${win.label}窗口",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Medium,
                                    )
                                    Text(
                                        text = if (countdown != null) "${win.percent}%  ($countdown)" else "${win.percent}%",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (win.percent >= account.highUsagePercentThreshold) {
                                            MaterialTheme.colorScheme.error
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                    )
                                }
                                LinearProgressIndicator(
                                    progress = { win.percent.coerceIn(0, 100) / 100f },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(7.dp)
                                        .clip(CircleShape),
                                    color = if (win.percent >= account.highUsagePercentThreshold) {
                                        MaterialTheme.colorScheme.error
                                    } else {
                                        MaterialTheme.colorScheme.primary
                                    },
                                )
                            }
                        }
                    }
                    val periodLine = snap.periodSummary?.takeIf { it.isNotBlank() }
                    if (periodLine != null) {
                        Text(
                            text = periodLine,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else {
                    val progress = QuotaFormatting.computeProgressFraction(account)
                    LinearProgressIndicator(
                        progress = { progress },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(7.dp)
                            .clip(CircleShape),
                        color = if (isAlert) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    )
                    if (snap.toppedUpBalance != null || snap.grantedBalance != null) {
                        Text(
                            text = "充值 ${QuotaFormatting.formatMoney(snap.toppedUpBalance, snap.currency)}   赠送 ${QuotaFormatting.formatMoney(snap.grantedBalance, snap.currency)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    val periodLine = snap.periodSummary?.takeIf { it.isNotBlank() }
                    if (periodLine != null) {
                        Text(
                            text = periodLine,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                // Inline compact utility row
                if (!account.platform.supportsApiKey || snap.fetchStatus == QuotaFetchStatus.DEGRADED_MANUAL || consoleUrl != null) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (!account.platform.supportsApiKey || snap.fetchStatus == QuotaFetchStatus.DEGRADED_MANUAL) {
                            TextButton(onClick = { onQuickUpdateBalance(account) }) {
                                HajimiIcon(Icons.Rounded.Edit, contentDescription = null, modifier = Modifier.size(14.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("改余额", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                        if (consoleUrl != null) {
                            TextButton(onClick = { onOpenConsole(consoleUrl) }) {
                                HajimiIcon(Icons.AutoMirrored.Rounded.OpenInNew, contentDescription = null, modifier = Modifier.size(14.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("控制台", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HeatmapSnakeDashboard(
    accounts: List<QuotaAccountConfig>,
    dailyActivityLevels: Map<String, Int>,
    snakeTrailEnabled: Boolean,
    onQuickUpdateBalance: (QuotaAccountConfig) -> Unit,
    onOpenConsole: (String) -> Unit,
) {
    val rows = 7
    val cols = 20
    val totalCells = rows * cols
    var snakeHeadIndex by remember { mutableIntStateOf(0) }

    // Runs ONLY while this Composable is visible on screen; stops automatically when leaving tab
    LaunchedEffect(snakeTrailEnabled) {
        if (!snakeTrailEnabled) {
            snakeHeadIndex = -1
            return@LaunchedEffect
        }
        while (true) {
            snakeHeadIndex = (snakeHeadIndex + 1) % totalCells
            delay(130L)
        }
    }

    // Build 140-cell contribution grid combining real daily history + current account balances
    val today = remember { LocalDate.now() }
    val cellLevels = remember(accounts, dailyActivityLevels, today) {
        val avgFraction = accounts.map { QuotaFormatting.computeProgressFraction(it) }.average().toFloat().coerceIn(0f, 1f)
        IntArray(totalCells) { cellIndex ->
            val col = cellIndex / rows
            val row = cellIndex % rows
            val daysAgo = (cols - 1 - col) * rows + (rows - 1 - row)
            val dateKey = today.minusDays(daysAgo.toLong()).toString()
            val stored = dailyActivityLevels[dateKey]
            if (stored != null) {
                stored.coerceIn(0, 4)
            } else if (col >= cols - 4 && accounts.isNotEmpty()) {
                // Recent column reflects live quota progress level of configured accounts
                val acc = accounts[(row + col) % accounts.size]
                val frac = QuotaFormatting.computeProgressFraction(acc)
                ((frac * 4f).toInt()).coerceIn(1, 4)
            } else {
                // Subtle baseline rhythm based on average utilization so grid looks informative even on day 1
                val hash = ((col * 31 + row * 17 + accounts.size * 13) % 10)
                if (hash < (avgFraction * 6f).toInt()) ((hash % 3) + 1) else 0
            }
        }
    }

    // Precompute serpentine S-path coordinates for the flowing "snake" trail
    val snakePathCoords = remember(rows, cols) {
        Array(totalCells) { step ->
            val r = step / cols
            val c = if (r % 2 == 0) step % cols else (cols - 1 - (step % cols))
            c to r
        }
    }

    val emptyCellColor = MaterialTheme.colorScheme.surfaceContainerHigh
    val hasAlert = accounts.any { QuotaFormatting.isAlertTriggered(it) }
    val palette = if (hasAlert) {
        listOf(
            emptyCellColor,
            Color(0xFF8AA896).copy(alpha = 0.55f),
            Color(0xFF5E8A71),
            Color(0xFFC89B5B),
            Color(0xFFB85662),
        )
    } else {
        listOf(
            emptyCellColor,
            Color(0xFF8AA896).copy(alpha = 0.42f),
            Color(0xFF6B947C),
            Color(0xFF4D7B61),
            Color(0xFF3A654D),
        )
    }
    val snakeHeadColor = MaterialTheme.colorScheme.secondary

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(126.dp),
        ) {
            val gap = 3.5.dp.toPx()
            val cellW = (size.width - gap * (cols - 1)) / cols
            val cellH = (size.height - gap * (rows - 1)) / rows
            val cellSide = minOf(cellW, cellH).coerceAtLeast(4f)
            val totalGridW = cellSide * cols + gap * (cols - 1)
            val totalGridH = cellSide * rows + gap * (rows - 1)
            val offsetX = (size.width - totalGridW) * 0.5f
            val offsetY = (size.height - totalGridH) * 0.5f
            val radius = CornerRadius(cellSide * 0.24f, cellSide * 0.24f)

            // Draw base contribution cells
            for (c in 0 until cols) {
                for (r in 0 until rows) {
                    val lvl = cellLevels[c * rows + r].coerceIn(0, 4)
                    val x = offsetX + c * (cellSide + gap)
                    val y = offsetY + r * (cellSide + gap)
                    drawRoundRect(
                        color = palette[lvl],
                        topLeft = Offset(x, y),
                        size = Size(cellSide, cellSide),
                        cornerRadius = radius,
                    )
                }
            }

            // Draw flowing snake trail (7-segment luminous head + fading tail)
            if (snakeTrailEnabled && snakeHeadIndex >= 0) {
                val tailLen = 7
                for (seg in 0 until tailLen) {
                    val idx = (snakeHeadIndex - seg + totalCells) % totalCells
                    val (sc, sr) = snakePathCoords[idx]
                    val alpha = (1f - seg / tailLen.toFloat()).coerceIn(0.12f, 0.95f)
                    val x = offsetX + sc * (cellSide + gap)
                    val y = offsetY + sr * (cellSide + gap)
                    drawRoundRect(
                        color = snakeHeadColor.copy(alpha = alpha),
                        topLeft = Offset(x, y),
                        size = Size(cellSide, cellSide),
                        cornerRadius = radius,
                    )
                }
            }
        }

        // Compact legend + live account summary pills right under the heatmap
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            accounts.forEach { account ->
                val snap = account.snapshot
                val isAlert = QuotaFormatting.isAlertTriggered(account)
                val valueStr = when {
                    snap.totalBalance != null && snap.windows.isNotEmpty() -> {
                        val bal = QuotaFormatting.formatMoney(snap.totalBalance, snap.currency.ifBlank { account.currency })
                        "$bal | ${snap.windows.first().label} ${snap.windows.first().percent}%"
                    }
                    snap.windows.isNotEmpty() -> "${snap.windows.first().label} ${snap.windows.first().percent}%"
                    else -> QuotaFormatting.formatMoney(
                        snap.totalBalance ?: account.manualBalance,
                        snap.currency.ifBlank { account.currency },
                    )
                }
                val consoleUrl = snap.consoleUrl?.takeIf { it.isNotBlank() }
                    ?: account.customConsoleUrl.takeIf { it.isNotBlank() }
                    ?: account.platform.defaultConsoleUrl.takeIf { it.isNotBlank() }

                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = if (isAlert) {
                        MaterialTheme.colorScheme.errorContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHigh
                    },
                    modifier = Modifier
                        .clip(RoundedCornerShape(14.dp))
                        .clickable {
                            if (!account.platform.supportsApiKey || snap.fetchStatus == QuotaFetchStatus.DEGRADED_MANUAL) {
                                onQuickUpdateBalance(account)
                            } else if (consoleUrl != null) {
                                onOpenConsole(consoleUrl)
                            }
                        },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = account.platform.shortBadge,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = if (isAlert) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            text = account.displayName.ifBlank { account.platform.displayTitle },
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                        )
                        Text(
                            text = valueStr,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = if (isAlert) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ProviderModelAccordionCard(
    catalog: ProviderModelCatalog,
    expanded: Boolean,
    busy: Boolean,
    onToggleExpand: () -> Unit,
    onRefreshSingle: () -> Unit,
    onMarkSeen: () -> Unit,
) {
    val newCount = catalog.models.count { it.isNew }

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.78f)),
        shape = RoundedCornerShape(20.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .clickable(onClick = onToggleExpand)
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier.size(34.dp),
                ) {
                    Column(
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            text = catalog.badge,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                        )
                    }
                }

                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = catalog.providerName,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        if (newCount > 0) {
                            Surface(
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.error,
                            ) {
                                Text(
                                    text = "$newCount 新",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onError,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                )
                            }
                        }
                    }
                    Text(
                        text = catalog.statusMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                IconButton(onClick = onRefreshSingle, enabled = !busy) {
                    HajimiIcon(Icons.Rounded.Refresh, contentDescription = "刷新 ${catalog.providerName} 模型", modifier = Modifier.size(18.dp))
                }
                HajimiIcon(
                    imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    contentDescription = if (expanded) "收起" else "展开",
                )
            }

            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier.padding(top = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    HorizontalDivider()
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = catalog.sourceDescription,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        if (newCount > 0) {
                            TextButton(onClick = onMarkSeen) {
                                HajimiIcon(Icons.Rounded.DoneAll, contentDescription = null, modifier = Modifier.size(15.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("标为已知", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }

                    if (catalog.models.isEmpty()) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            HajimiIcon(
                                Icons.Rounded.WarningAmber,
                                contentDescription = null,
                                modifier = Modifier.size(15.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = "暂无缓存模型，请检查网络或在该厂商添加有效 API Key 后点击刷新。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    } else {
                        catalog.models.forEach { model ->
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = if (model.isNew) {
                                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                                } else {
                                    MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.6f)
                                },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = model.id,
                                            style = MaterialTheme.typography.bodySmall,
                                            fontFamily = FontFamily.Monospace,
                                            fontWeight = FontWeight.Medium,
                                        )
                                        if (model.ownedBy.isNotBlank()) {
                                            Text(
                                                text = model.ownedBy,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                    if (model.isNew) {
                                        Surface(
                                            shape = CircleShape,
                                            color = MaterialTheme.colorScheme.primary,
                                        ) {
                                            Text(
                                                text = "新",
                                                style = MaterialTheme.typography.labelSmall,
                                                fontWeight = FontWeight.Bold,
                                                color = MaterialTheme.colorScheme.onPrimary,
                                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun QuickManualBalanceDialog(
    account: QuotaAccountConfig,
    onDismiss: () -> Unit,
    onConfirm: (Double) -> Unit,
) {
    var input by remember { mutableStateOf(account.manualBalance?.toString() ?: "") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("更新 ${account.displayName} 余额") },
        text = {
            OutlinedTextField(
                value = input,
                onValueChange = { input = it.filter { ch -> ch.isDigit() || ch == '.' } },
                label = { Text("当前余额（${account.currency}）") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            Button(
                onClick = { input.toDoubleOrNull()?.let(onConfirm) },
                enabled = input.toDoubleOrNull() != null,
            ) {
                Text("保存")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

internal fun formatRelativeSyncTime(updatedAtMillis: Long): String {
    if (updatedAtMillis <= 0L) return "尚未同步"
    val diffSec = ((System.currentTimeMillis() - updatedAtMillis) / 1000L).coerceAtLeast(0L)
    return when {
        diffSec < 60L -> "刚刚更新"
        diffSec < 3600L -> "${diffSec / 60L} 分钟前更新"
        else -> SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(updatedAtMillis))
    }
}
