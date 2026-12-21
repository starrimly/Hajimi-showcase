package com.starrim.andriodhajimi.feature.pclink

import com.starrim.andriodhajimi.ui.HajimiIcon
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Radar
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SportsEsports
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.starrim.andriodhajimi.core.state.HajimiStateRepository
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * 首页「设备与节点」区块：
 * 1. 本机电脑实时联动（扫码 / 6 位码配对）
 * 2. VPS 只读探针 v2 趣味卡片
 * 3. New 3DS LL 局域网像素灯
 */
@Composable
fun DeviceHubHomeSection(
    repository: HajimiStateRepository,
    pcLinkManager: PcLinkManager,
    deviceNodesManager: DeviceNodesManager,
    modifier: Modifier = Modifier,
) {
    LaunchedEffect(Unit) {
        deviceNodesManager.refreshVpsOnHomeOpenIfStale()
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        PcConnectionHomeCard(
            repository = repository,
            pcLinkManager = pcLinkManager,
        )

        HookEventsCard(
            repository = repository,
            pcLinkManager = pcLinkManager,
        )

        VpsHeartbeatCard(
            repository = repository,
            deviceNodesManager = deviceNodesManager,
        )

        N3dsPixelNodeCard(deviceNodesManager = deviceNodesManager)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VpsHeartbeatCard(
    repository: HajimiStateRepository,
    deviceNodesManager: DeviceNodesManager,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val nodes by deviceNodesManager.vpsNodes.collectAsState()
    val liveById by deviceNodesManager.vpsLiveById.collectAsState()
    val busy by deviceNodesManager.vpsBusy.collectAsState()
    val autoRefresh by deviceNodesManager.autoRefreshState.collectAsState()
    var showConfigSheet by remember { mutableStateOf(false) }
    var editingNode by remember { mutableStateOf<VpsNodeConfig?>(null) }
    var showQrImport by remember { mutableStateOf(false) }
    var pendingVpsImport by remember { mutableStateOf<HajimiLinkPayload.VpsImport?>(null) }
    var importingVps by remember { mutableStateOf(false) }

    val paperBorder = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.78f))
    val alive = MaterialTheme.colorScheme.secondary
    val offline = MaterialTheme.colorScheme.outline

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        border = paperBorder,
        shape = HajimiCardCorners.MainCard,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // 上下分层轻盈头部：第 1 行标题永不折行，第 2 行整行展示状态摘要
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
                        imageVector = Icons.Rounded.Dns,
                        contentDescription = null,
                        tint = if (nodes.any { liveById[it.id]?.reachable == true }) alive else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(8.dp),
                    )
                }
                Text(
                    text = "VPS 只读探针",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                VpsHeaderAction(
                    icon = Icons.Rounded.Refresh,
                    contentDescription = "刷新全部 VPS 节点",
                    enabled = !busy && nodes.any { it.isConfigured },
                    busy = busy,
                    onClick = {
                        scope.launch {
                            val res = deviceNodesManager.refreshVpsNow()
                            val okCount = res.values.count { it.reachable }
                            Toast.makeText(
                                context,
                                if (res.isEmpty()) "没有已启用的节点" else "已刷新 ${res.size} 个节点，在线 $okCount 个",
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                    },
                )
                VpsHeaderAction(
                    icon = Icons.Rounded.QrCodeScanner,
                    contentDescription = "扫码导入 VPS 探针",
                    onClick = { showQrImport = true },
                )
                VpsHeaderAction(
                    icon = Icons.Rounded.Add,
                    contentDescription = "新增 VPS 节点",
                    onClick = {
                        editingNode = null
                        showConfigSheet = true
                    },
                )
            }

            Text(
                text = when {
                    nodes.isEmpty() -> "共 0 个只读节点，扫码 3 秒导入或手动添加"
                    nodes.none { it.isConfigured } -> "共 ${nodes.size} 个节点，均未启用，点击右侧添加或扫码导入"
                    else -> "共 ${nodes.size} 个只读节点，支持扫码 3 秒导入"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth(),
            )

            // 自动低耗同步开关 + 当前节奏说明（手动刷新按钮仍然保留为即时强制刷新）
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    HajimiIcon(
                        imageVector = Icons.Rounded.Sync,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                        tint = if (autoRefresh.enabled) {
                            MaterialTheme.colorScheme.secondary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (autoRefresh.enabled) "自动低耗同步中（每 20s）" else "自动低耗同步已暂停",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = autoRefresh.summaryText,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Switch(
                        checked = autoRefresh.enabled,
                        onCheckedChange = { checked ->
                            deviceNodesManager.setAutoRefreshEnabled(checked)
                        },
                    )
                }
            }

            if (nodes.isEmpty()) {
                Text(
                    text = "还没有 VPS 节点。可直接扫描电脑端生成的 hajimilink://vps 二维码，手动新增时也只需要探针 URL 与只读 Token。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            nodes.forEach { node ->
                VpsNodeSummaryCard(
                    node = node,
                    live = liveById[node.id] ?: VpsLiveSnapshot(),
                    onlineAccent = alive,
                    offlineColor = offline,
                    busy = busy,
                    onRefresh = {
                        scope.launch {
                            val snap = deviceNodesManager.refreshVpsNode(node.id)
                            Toast.makeText(context, snap?.statusMessage ?: "节点未启用", Toast.LENGTH_SHORT).show()
                        }
                    },
                    onEdit = {
                        editingNode = node
                        showConfigSheet = true
                    },
                )
            }
        }
    }

    if (showConfigSheet) {
        VpsNodeConfigSheet(
            deviceNodesManager = deviceNodesManager,
            repository = repository,
            initial = editingNode,
            onDismiss = { showConfigSheet = false },
        )
    }

    if (showQrImport) {
        QrScannerDialog(
            onScanned = { raw ->
                showQrImport = false
                scope.launch {
                    val parsed = HajimiLinkUriParser.parseVps(raw)
                    parsed.onSuccess { vps ->
                        // 严禁静默覆写：先展示脱敏预览，用户确认后才写 Keystore
                        pendingVpsImport = vps
                    }.onFailure { err ->
                        Toast.makeText(context, err.message ?: "二维码内容无效", Toast.LENGTH_LONG).show()
                    }
                }
            },
            onDismiss = { showQrImport = false },
        )
    }

    pendingVpsImport?.let { vps ->
        SecureImportConfirmDialog(
            preview = SecureImportPreviewBuilder.forVps(vps),
            confirming = importingVps,
            onConfirm = {
                importingVps = true
                scope.launch {
                    val node = VpsNodeConfig(
                        id = "vps-${vps.name.hashCode().toUInt()}",
                        enabled = true,
                        displayName = vps.name,
                        probeUrl = vps.url,
                        bearerToken = vps.token,
                        hmacSecret = vps.hmac,
                        certFingerprint = vps.certFingerprint,
                    )
                    deviceNodesManager.saveVpsNode(node)
                        .onSuccess {
                            // 保存后立即静默刷新，并把结果同步回守护快照（不闪加载圈）。
                            deviceNodesManager.refreshAfterNodeSaved(repository, node.id)
                            Toast.makeText(context, "已安全导入 VPS 节点：${node.displayName}", Toast.LENGTH_SHORT).show()
                            pendingVpsImport = null
                        }
                        .onFailure { err ->
                            Toast.makeText(context, err.message ?: "导入失败", Toast.LENGTH_LONG).show()
                        }
                    importingVps = false
                }
            },
            onDismiss = { if (!importingVps) pendingVpsImport = null },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VpsNodeSummaryCard(
    node: VpsNodeConfig,
    live: VpsLiveSnapshot,
    onlineAccent: Color,
    offlineColor: Color,
    busy: Boolean,
    onRefresh: () -> Unit,
    onEdit: () -> Unit,
) {
    val online = node.isConfigured && live.reachable
    val services = if (live.services.isNotEmpty()) live.services else live.processes

    Surface(
        shape = HajimiCardCorners.SubCard,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // 顶行：状态徽章 + 节点名 + 延迟 + 连续运行天数 + 刷新/设置
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                StatusPill(
                    online = online,
                    onlineText = "在线",
                    offlineText = if (node.isConfigured) "离线" else "未启用",
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = live.host.ifBlank { node.displayName },
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val metaParts = buildList {
                        live.latencyMs?.let { add("${it}ms") }
                        if (online && live.uptimeSec > 0L) add(DeviceNodesManager.formatRunningDays(live.uptimeSec))
                    }
                    if (metaParts.isNotEmpty()) {
                        Text(
                            text = metaParts.joinToString(" | "),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                IconButton(onClick = onRefresh, enabled = !busy, modifier = Modifier.size(30.dp)) {
                    HajimiIcon(Icons.Rounded.Refresh, contentDescription = "刷新该节点", modifier = Modifier.size(16.dp))
                }
                IconButton(onClick = onEdit, modifier = Modifier.size(30.dp)) {
                    HajimiIcon(Icons.Rounded.Tune, contentDescription = "编辑该节点", modifier = Modifier.size(16.dp))
                }
            }

            if (online) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MetricCapsule("CPU", live.cpuPct, Modifier.weight(1f))
                    MetricCapsule("内存", live.memPct, Modifier.weight(1f))
                    MetricCapsule("磁盘", live.diskPct, Modifier.weight(1f))
                }
                NodeTrendRow(live.trend)
            } else {
                Text(
                    text = live.statusMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // 趣味服务任务区：图标 + 昵称 + 存活状态点 + 连续运行时长
            if (node.isConfigured && services.isNotEmpty()) {                Text(
                    text = "服务任务",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                services.forEach { svc ->
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(text = svc.displayIcon, style = MaterialTheme.typography.labelSmall)
                            StatusDot(active = svc.alive, activeColor = onlineAccent, idleColor = offlineColor)
                            Text(
                                text = svc.displayLabel,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = if (svc.alive) {
                                    if (svc.uptimeSec > 0L) DeviceNodesManager.formatUptime(svc.uptimeSec) else "存活"
                                } else {
                                    "已退出"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = if (svc.alive) {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                } else {
                                    MaterialTheme.colorScheme.error
                                },
                                maxLines = 1,
                            )
                        }
                    }
                }
            }

            // 可拓展指标区：两列轻盈卡片网格，按 ok/warn/error/info 匹配柔和色调
            if (node.isConfigured && live.customCards.isNotEmpty()) {
                Text(
                    text = "自定义指标",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                live.customCards.chunked(2).forEach { rowCards ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        rowCards.forEach { card ->
                            CustomMetricCard(
                                title = card.title,
                                value = card.value,
                                status = card.normalizedStatus,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        if (rowCards.size == 1) {
                            Spacer(modifier = Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }
}

/** 头部 36dp 紧凑圆形浅底图标按钮，保证标题永不因按钮挤压而折行。 */
@Composable
private fun VpsHeaderAction(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    busy: Boolean = false,
) {
    Surface(
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier
            .size(36.dp)
            .clip(CircleShape)
            .clickable(enabled = enabled, onClick = onClick),
    ) {
        Box(contentAlignment = Alignment.Center) {
            if (busy) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
            } else {
                HajimiIcon(
                    imageVector = icon,
                    contentDescription = contentDescription,
                    modifier = Modifier.size(18.dp),
                    tint = if (enabled) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f)
                    },
                )
            }
        }
    }
}

@Composable
private fun StatusPill(online: Boolean, onlineText: String, offlineText: String) {
    Surface(
        shape = CircleShape,
        color = if (online) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerHighest
        },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            StatusDot(
                active = online,
                activeColor = MaterialTheme.colorScheme.secondary,
                idleColor = MaterialTheme.colorScheme.outline,
            )
            Text(
                text = if (online) onlineText else offlineText,
                style = MaterialTheme.typography.labelSmall,
                color = if (online) {
                    MaterialTheme.colorScheme.onSecondaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun StatusDot(active: Boolean, activeColor: Color, idleColor: Color) {
    Canvas(modifier = Modifier.size(8.dp)) {
        val c = Offset(size.width / 2f, size.height / 2f)
        drawCircle(
            color = if (active) activeColor else idleColor,
            radius = size.minDimension * (if (active) 0.42f else 0.32f),
            center = c,
        )
    }
}

@Composable
private fun MetricCapsule(label: String, percent: Float, modifier: Modifier = Modifier) {
    val clamped = percent.coerceIn(0f, 100f)
    val accent = metricAccentColor(clamped)
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(
                    text = "${clamped.roundToInt()}%",
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontFeatureSettings = "tnum",
                    ),
                    fontWeight = FontWeight.Medium,
                    color = if (clamped >= 80f) accent else MaterialTheme.colorScheme.onSurface,
                )
            }
            LinearProgressIndicator(
                progress = { clamped / 100f },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp),
                color = accent,
                trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                strokeCap = androidx.compose.ui.graphics.StrokeCap.Round,
            )
        }
    }
}

/** 超 80% 暖琥珀警告，超 92% 危急红，其余走主题主色，深浅主题均高对比可读。 */
@Composable
private fun metricAccentColor(percent: Float): Color {
    val statusColors = hajimiStatusColors()
    return when {
        percent >= 92f -> statusColors.critical
        percent >= 80f -> statusColors.warning
        else -> MaterialTheme.colorScheme.primary
    }
}

@Composable
private fun CustomMetricCard(
    title: String,
    value: String,
    status: String,
    modifier: Modifier = Modifier,
) {
    val statusColors = hajimiStatusColors()
    val (container, content, accent) = when (status) {
        "ok" -> Triple(
            MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.72f),
            MaterialTheme.colorScheme.onSecondaryContainer,
            MaterialTheme.colorScheme.secondary,
        )
        "warn" -> Triple(
            statusColors.warningContainer,
            statusColors.onWarningContainer,
            statusColors.warning,
        )
        "error" -> Triple(
            MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.82f),
            MaterialTheme.colorScheme.onErrorContainer,
            MaterialTheme.colorScheme.error,
        )
        else -> Triple(
            MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.72f),
            MaterialTheme.colorScheme.onSurfaceVariant,
            MaterialTheme.colorScheme.primary,
        )
    }
    Surface(shape = RoundedCornerShape(12.dp), color = container, modifier = modifier) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Surface(shape = CircleShape, color = accent, modifier = Modifier.size(6.dp)) {}
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelSmall,
                    color = content.copy(alpha = 0.82f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = value,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = content,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun N3dsPixelNodeCard(
    deviceNodesManager: DeviceNodesManager,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val config by deviceNodesManager.n3dsConfig.collectAsState()
    val live by deviceNodesManager.n3dsLive.collectAsState()
    val busy by deviceNodesManager.n3dsBusy.collectAsState()
    var showConfigSheet by remember { mutableStateOf(false) }

    val paperBorder = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.78f))
    val statusColors = hajimiStatusColors()
    val pixelGreen = statusColors.online
    val pixelOff = MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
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
            // Crisp 4x4 pixel-style LAN status lamp (green glow when online, quiet slate when offline)
            Canvas(modifier = Modifier.size(18.dp)) {
                val cell = size.minDimension / 4f
                val activeColor = if (config.isConfigured && live.online) pixelGreen else pixelOff
                if (config.isConfigured && live.online) {
                    drawCircle(
                        color = pixelGreen.copy(alpha = 0.24f),
                        radius = size.minDimension * 0.52f,
                        center = Offset(size.width / 2f, size.height / 2f),
                    )
                }
                val coords = listOf(1 to 0, 2 to 0, 0 to 1, 1 to 1, 2 to 1, 3 to 1, 0 to 2, 1 to 2, 2 to 2, 3 to 2, 1 to 3, 2 to 3)
                coords.forEach { (cx, cy) ->
                    val highlight = (cx == 1 && cy == 1) && config.isConfigured && live.online
                    drawRoundRect(
                        color = if (highlight) statusColors.onlineHighlight else activeColor,
                        topLeft = Offset(cx * cell + 0.5f, cy * cell + 0.5f),
                        size = Size(cell - 1f, cell - 1f),
                        cornerRadius = CornerRadius(1f, 1f),
                    )
                }
            }

            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    HajimiIcon(
                        imageVector = Icons.Rounded.SportsEsports,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = config.label,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    if (config.isConfigured) {
                        Text(
                            text = if (live.online) "开机在线" else "离线",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (live.online) pixelGreen else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Text(
                    text = if (config.isConfigured) {
                        "${config.lanIp}:${config.port} | ${live.statusMessage}"
                    } else {
                        "可选局域网像素小灯（点右侧配置 IP 与 FTPD 端口）"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (config.isConfigured) {
                IconButton(
                    onClick = {
                        scope.launch {
                            val res = deviceNodesManager.probeN3dsOnce()
                            Toast.makeText(context, res.statusMessage, Toast.LENGTH_SHORT).show()
                        }
                    },
                    enabled = !busy,
                    modifier = Modifier.size(34.dp),
                ) {
                    if (busy) {
                        CircularProgressIndicator(modifier = Modifier.size(15.dp), strokeWidth = 2.dp)
                    } else {
                        HajimiIcon(Icons.Rounded.Radar, contentDescription = "单次探测 3DS", modifier = Modifier.size(18.dp))
                    }
                }
            }
            IconButton(
                onClick = { showConfigSheet = true },
                modifier = Modifier.size(34.dp),
            ) {
                HajimiIcon(Icons.Rounded.Tune, contentDescription = "配置 3DS 局域网节点", modifier = Modifier.size(18.dp))
            }
        }
    }

    if (showConfigSheet) {
        N3dsNodeConfigSheet(
            deviceNodesManager = deviceNodesManager,
            initial = config,
            onDismiss = { showConfigSheet = false },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VpsNodeConfigSheet(
    deviceNodesManager: DeviceNodesManager,
    repository: HajimiStateRepository? = null,
    initial: VpsNodeConfig?,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val isEditing = initial != null

    var enabled by remember { mutableStateOf(initial?.enabled ?: true) }
    var displayName by remember { mutableStateOf(initial?.displayName.orEmpty()) }
    var probeUrl by remember { mutableStateOf(initial?.probeUrl.orEmpty()) }
    var bearerToken by remember { mutableStateOf(initial?.bearerToken.orEmpty()) }
    var showToken by remember { mutableStateOf(false) }
    var hmacSecret by remember { mutableStateOf(initial?.hmacSecret.orEmpty()) }
    var certFp by remember { mutableStateOf(initial?.certFingerprint.orEmpty()) }
    var trackedProcs by remember { mutableStateOf(initial?.trackedProcesses?.joinToString(", ").orEmpty()) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        dragHandle = { BottomSheetDefaults.DragHandle() },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = if (isEditing) "编辑 VPS 只读探针" else "新增 VPS 只读探针",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = "探针地址、Bearer Token 与 HMAC 密钥均由 Keystore AES-256-GCM 加密保存。Hajimi 不再提供 SSH 密码或私钥输入，只支持只读 HTTPS 探针。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("启用该节点", style = MaterialTheme.typography.bodyMedium)
                Switch(checked = enabled, onCheckedChange = { enabled = it })
            }

            OutlinedTextField(
                value = displayName,
                onValueChange = { displayName = it },
                label = { Text("节点名称") },
                placeholder = { Text("例如：东京探针") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = probeUrl,
                onValueChange = { probeUrl = it },
                label = { Text("探针接口 URL（公网强制 HTTPS）") },
                placeholder = { Text("https://probe.example.com/status") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = bearerToken,
                onValueChange = { bearerToken = it },
                label = { Text("只读 Bearer Token（加密保存）") },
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
                value = hmacSecret,
                onValueChange = { hmacSecret = it },
                label = { Text("HMAC-SHA256 签名密钥（可选）") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = certFp,
                onValueChange = { certFp = it },
                label = { Text("证书指纹 SHA-256（可选，TLS 固定用）") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = trackedProcs,
                onValueChange = { trackedProcs = it },
                label = { Text("重点关注的服务名（英文逗号分隔）") },
                placeholder = { Text("dsh-agent, fun-bot") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            HorizontalDivider()

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(onClick = onDismiss, modifier = Modifier.weight(1f)) { Text("取消") }
                if (isEditing) {
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                deviceNodesManager.removeVpsNode(initial!!.id)
                                onDismiss()
                            }
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        HajimiIcon(Icons.Rounded.DeleteOutline, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("删除")
                    }
                }
                Button(
                    onClick = {
                        val procs = trackedProcs.split(',', '，').map { it.trim() }.filter { it.isNotBlank() }
                        val next = VpsNodeConfig(
                            id = initial?.id ?: "vps-${(displayName.ifBlank { probeUrl }).hashCode().toUInt()}",
                            enabled = enabled,
                            displayName = displayName,
                            probeUrl = probeUrl,
                            bearerToken = bearerToken,
                            hmacSecret = hmacSecret,
                            certFingerprint = certFp,
                            trackedProcesses = procs,
                        )
                        scope.launch {
                            deviceNodesManager.saveVpsNode(next)
                                .onSuccess {
                                    if (next.isConfigured) {
                                        if (repository != null) {
                                            // 保存后立即静默刷新并回灌守护快照（不闪加载圈）。
                                            deviceNodesManager.refreshAfterNodeSaved(repository, next.id)
                                        } else {
                                            deviceNodesManager.refreshVpsSilently(setOf(next.id))
                                        }
                                    }
                                    Toast.makeText(context, "VPS 配置已加密保存", Toast.LENGTH_SHORT).show()
                                    onDismiss()
                                }
                                .onFailure { err ->
                                    Toast.makeText(context, err.message ?: "保存失败", Toast.LENGTH_LONG).show()
                                }
                        }
                    },
                    modifier = Modifier.weight(1.2f),
                ) {
                    Text("加密保存")
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun N3dsNodeConfigSheet(
    deviceNodesManager: DeviceNodesManager,
    initial: N3dsNodeConfig,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    var enabled by remember { mutableStateOf(initial.enabled) }
    var label by remember { mutableStateOf(initial.label) }
    var lanIp by remember { mutableStateOf(initial.lanIp) }
    var port by remember { mutableStateOf(initial.port.toString()) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        dragHandle = { BottomSheetDefaults.DragHandle() },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("New 3DS LL 局域网像素小灯", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text(
                text = "仅在手动点探测时发起单次 ≤800ms 局域网 TCP 探测（如 Luma3DS 内置 FTPD 5000 端口），连通亮绿灯，失败静默离线。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("启用 3DS 像素小灯", style = MaterialTheme.typography.bodyMedium)
                Switch(checked = enabled, onCheckedChange = { enabled = it })
            }

            OutlinedTextField(
                value = label,
                onValueChange = { label = it },
                label = { Text("显示名称") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = lanIp,
                    onValueChange = { lanIp = it },
                    label = { Text("局域网 IP") },
                    placeholder = { Text("192.168.1.33") },
                    singleLine = true,
                    modifier = Modifier.weight(2f),
                )
                OutlinedTextField(
                    value = port,
                    onValueChange = { port = it.filter { ch -> ch.isDigit() }.take(5) },
                    label = { Text("FTPD 端口") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f),
                )
            }

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(onClick = onDismiss, modifier = Modifier.weight(1f)) { Text("取消") }
                Button(
                    onClick = {
                        val next = N3dsNodeConfig(
                            enabled = enabled,
                            label = label,
                            lanIp = lanIp,
                            port = port.toIntOrNull() ?: 5000,
                        )
                        scope.launch {
                            deviceNodesManager.saveN3dsConfig(next).onSuccess {
                                if (next.isConfigured) {
                                    deviceNodesManager.probeN3dsOnce()
                                }
                                Toast.makeText(context, "3DS 节点已加密保存", Toast.LENGTH_SHORT).show()
                                onDismiss()
                            }.onFailure { err ->
                                Toast.makeText(context, err.message ?: "保存失败", Toast.LENGTH_LONG).show()
                            }
                        }
                    },
                    modifier = Modifier.weight(1f),
                ) {
                    Text("保存并探测")
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}
