package com.starrim.andriodhajimi.feature.pclink

import com.starrim.andriodhajimi.ui.HajimiIcon
import android.widget.Toast
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Dialpad
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.starrim.andriodhajimi.core.state.ConnectionPhase
import com.starrim.andriodhajimi.core.state.HajimiStateRepository
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * Compact PC connection card embedded on the Home screen.
 * Preserves live connection telemetry, QR / 6-digit pairing, and opens a bottom sheet
 * containing full watched-process management and advanced/screen-off monitor controls.
 *
 * 第七轮性能要点：高频变动的延迟 / CPU / 内存全部下沉到 [PcLatencyBadge] 与 [PcTelemetryBars]
 * 两个叶子 Composable 内按需 collect，卡片主体只在连接形态变化时重组，杜绝整块闪烁。
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun PcConnectionHomeCard(
    repository: HajimiStateRepository,
    pcLinkManager: PcLinkManager,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val connConfig by repository.pcConnectionConfig.collectAsState()
    val privacy by repository.visualConfig.collectAsState()
    // 只取连接形态相关的稳定字段，避免毫秒级心跳整卡重组。
    val phase by remember {
        repository.pcLiveState.map { it.phase }.distinctUntilChanged()
    }.collectAsState(initial = ConnectionPhase.IDLE)
    val deviceHostName by remember {
        repository.pcLiveState.map { it.hostName }.distinctUntilChanged()
    }.collectAsState(initial = "")

    val discovery = remember { LanPcDiscovery(context) }
    val discoveredDevices by discovery.devices.collectAsState()

    var showQrScanner by remember { mutableStateOf(false) }
    var showPinDialog by remember { mutableStateOf(false) }
    var showFullDetailsSheet by remember { mutableStateOf(false) }
    var pairingBusy by remember { mutableStateOf(false) }

    DisposableEffect(Unit) {
        onDispose { discovery.stopScan() }
    }

    LaunchedEffect(showPinDialog) {
        if (showPinDialog) discovery.startScan() else discovery.stopScan()
    }

    val isPaired = connConfig.host.isNotBlank() && connConfig.token.isNotBlank()
    val displayDeviceName = deviceHostName.ifBlank {
        connConfig.deviceName.ifBlank {
            if (isPaired) "我的电脑" else "尚未配对电脑"
        }
    }
    val planned by pcLinkManager.plannedOffline.collectAsState()
    val route by pcLinkManager.routeLabel.collectAsState()
    val idleLabel = plannedOfflineLabel(planned)
    val statusBadgeText = when {
        !isPaired -> "未配对"
        !connConfig.enabled -> "已断开"
        phase == ConnectionPhase.CONNECTED -> "在线"
        idleLabel != null -> idleLabel
        phase == ConnectionPhase.CONNECTING -> "连接中"
        else -> "已断开"
    }
    val isAlertState = isPaired && connConfig.enabled && idleLabel == null && (
        phase == ConnectionPhase.DISCONNECTED ||
            phase == ConnectionPhase.AUTH_ERROR
        )
    // 背景 / 边框色做 420ms 平滑过渡：单次短暂探测抖动绝不红白闪烁。
    val cardContainer = animateColorAsState(
        targetValue = if (isAlertState) {
            MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.72f)
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        },
        animationSpec = tween(durationMillis = 420),
        label = "pc_card_container",
    )
    val cardBorder = animateColorAsState(
        targetValue = if (isAlertState) {
            MaterialTheme.colorScheme.error.copy(alpha = 0.62f)
        } else {
            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.78f)
        },
        animationSpec = tween(durationMillis = 420),
        label = "pc_card_border",
    )
    val badgeContainer by animateColorAsState(
        targetValue = if (isAlertState) {
            MaterialTheme.colorScheme.errorContainer
        } else if (phase == ConnectionPhase.CONNECTED) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerHighest
        },
        animationSpec = tween(durationMillis = 420),
        label = "pc_badge_container",
    )

    val troubleshootingAdvice by remember(connConfig) {
        repository.pcLiveState.map { PcTroubleshooting.buildAdvice(connConfig, it) }.distinctUntilChanged()
    }.collectAsState(initial = null)

    Card(
        colors = CardDefaults.cardColors(containerColor = cardContainer.value),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        border = BorderStroke(width = 1.dp, color = cardBorder.value),
        shape = HajimiCardCorners.MainCard,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // 固定两行无跳动头部：
            // 第 1 行 = 设备名（单行省略）+ 等宽数字延迟徽标（固定最小宽度 56dp）+ 状态胶囊；
            // 第 2 行 = 单行 host:port 地址。数字位数变化也绝不换行、绝不推挤状态胶囊。
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.78f),
                    modifier = Modifier.size(36.dp),
                ) {
                    HajimiIcon(
                        imageVector = if (isAlertState) Icons.Rounded.LinkOff else Icons.Rounded.Computer,
                        contentDescription = null,
                        tint = if (isAlertState) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(8.dp),
                    )
                }
                Text(
                    text = displayDeviceName,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (phase == ConnectionPhase.CONNECTED) PcLatencyBadge(repository = repository)
                StatusCapsule(
                    text = if (connConfig.useTls && phase == ConnectionPhase.CONNECTED) {
                        "TLS 在线"
                    } else {
                        statusBadgeText
                    },
                    containerColor = badgeContainer,
                    emphasized = phase == ConnectionPhase.CONNECTED || isAlertState,
                )
                IconButton(onClick = { showFullDetailsSheet = true }, modifier = Modifier.size(32.dp)) {
                    HajimiIcon(
                        imageVector = Icons.Rounded.Tune,
                        contentDescription = "进程监控与高级连接",
                        modifier = Modifier.size(19.dp),
                    )
                }
            }

            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                val address = when {
                    !isPaired -> "使用电脑端二维码配对"
                    privacy.privacyScreenProtectionEnabled -> "电脑地址已隐藏"
                    else -> "${connConfig.host}:${connConfig.port}"
                }
                Text(
                    text = if (route.isBlank()) address else "$route · $address",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (isPaired && connConfig.useTls) PowerButton(pcLinkManager)
            }

            if (phase == ConnectionPhase.CONNECTED) {
                PcTelemetryBars(repository = repository)
                PcWatchedProcessChips(
                    repository = repository,
                    onClick = { showFullDetailsSheet = true },
                )
            }

            if (troubleshootingAdvice != null && idleLabel == null) {
                Surface(
                    shape = HajimiCardCorners.SubCard,
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.68f),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(10.dp),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        HajimiIcon(
                            imageVector = Icons.Rounded.WarningAmber,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                            tint = if (isAlertState) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                        )
                        Text(text = troubleshootingAdvice.orEmpty(), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }

            // Primary action + fast QR / 6-digit pairing actions
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val primaryLabel = when {
                    pairingBusy -> "配对中..."
                    !isPaired -> "扫码配对"
                    !connConfig.enabled || phase == ConnectionPhase.DISCONNECTED || phase == ConnectionPhase.AUTH_ERROR ->
                        "立即重连"
                    else -> "断开连接"
                }

                Button(
                    onClick = {
                        when {
                            !isPaired -> showQrScanner = true
                            !connConfig.enabled ||
                                phase == ConnectionPhase.DISCONNECTED ||
                                phase == ConnectionPhase.AUTH_ERROR -> pcLinkManager.reconnectNow()
                            else -> pcLinkManager.disconnectUserRequested()
                        }
                    },
                    enabled = !pairingBusy,
                    colors = if (phase == ConnectionPhase.CONNECTED) {
                        ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.surface,
                            contentColor = MaterialTheme.colorScheme.onSurface,
                        )
                    } else {
                        ButtonDefaults.buttonColors()
                    },
                    modifier = Modifier.weight(1f),
                ) {
                    if (pairingBusy) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(6.dp))
                    } else if (!isPaired) {
                        HajimiIcon(Icons.Rounded.QrCodeScanner, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                    }
                    Text(primaryLabel)
                }

                if (isPaired) {
                    FilledTonalButton(
                        onClick = { showQrScanner = true },
                        enabled = !pairingBusy,
                    ) {
                        HajimiIcon(Icons.Rounded.QrCodeScanner, contentDescription = "扫码配对", modifier = Modifier.size(17.dp))
                    }
                }

                OutlinedButton(
                    onClick = { showPinDialog = true },
                    enabled = !pairingBusy,
                ) {
                    HajimiIcon(Icons.Rounded.Dialpad, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("6位码")
                }
            }

            if (isPaired && connConfig.useTls) {
                ClipboardQuickBar(
                    pcLinkManager = pcLinkManager,
                    enabled = phase == ConnectionPhase.CONNECTED && connConfig.useTls &&
                        PinnedLanTlsFactory.isValidSha256Hex(connConfig.certFingerprint),
                )
            }
        }
    }

    if (showQrScanner) {
        QrScannerDialog(
            onScanned = { rawText ->
                showQrScanner = false
                pairingBusy = true
                scope.launch {
                    val res = pcLinkManager.pairFromQrPayload(rawText)
                    pairingBusy = false
                    res.onSuccess { name ->
                        Toast.makeText(context, "已成功配对并连接：$name", Toast.LENGTH_SHORT).show()
                    }.onFailure { err ->
                        Toast.makeText(context, err.message ?: "扫码配对失败", Toast.LENGTH_LONG).show()
                    }
                }
            },
            onDismiss = { showQrScanner = false },
        )
    }

    if (showPinDialog) {
        SixDigitPairDialog(
            discoveredCount = discoveredDevices.size,
            busy = pairingBusy,
            onDismiss = { showPinDialog = false },
            onSubmit = { pin ->
                pairingBusy = true
                scope.launch {
                    val res = pcLinkManager.pairWithSixDigitCode(pin, discoveredDevices)
                    pairingBusy = false
                    res.onSuccess { name ->
                        showPinDialog = false
                        Toast.makeText(context, "已配对并记住设备：$name", Toast.LENGTH_SHORT).show()
                    }.onFailure { err ->
                        Toast.makeText(context, err.message ?: "配对码校验失败", Toast.LENGTH_LONG).show()
                    }
                }
            },
        )
    }

    if (showFullDetailsSheet) {
        ModalBottomSheet(
            onDismissRequest = { showFullDetailsSheet = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            dragHandle = { BottomSheetDefaults.DragHandle() },
        ) {
            PcLinkScreen(
                repository = repository,
                pcLinkManager = pcLinkManager,
                // 自适应高度：小屏或大字体下不再被固定 580dp 裁切，最多占屏高 88%。
                modifier = Modifier.fillMaxHeight(0.88f),
            )
        }
    }
}

/**
 * 首页 PC 卡片内嵌的「安全剪贴板快传」快捷条。
 *
 * 仅在加密且已鉴权的 WebSocket 连接下展示；所有传输都走
 * 证书固定（`PinnedLanTlsFactory`）+ `X-Auth-Token` 的 WSS `module_event`，
 * 预览支持「隐私遮蔽」切换，界面不打印任何剪贴板正文到日志。
 */
@Composable
private fun ClipboardQuickBar(
    pcLinkManager: PcLinkManager,
    enabled: Boolean,
) {
    val context = LocalContext.current
    var masked by remember { mutableStateOf(true) }
    val preview by pcLinkManager.clipboardPreviews.collectAsState()

    Surface(
        shape = HajimiCardCorners.SubCard,
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.72f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                HajimiIcon(
                    imageVector = Icons.Rounded.ContentPaste,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = "剪贴板",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                HajimiIcon(
                    imageVector = if (enabled) Icons.Rounded.Lock else Icons.Rounded.LockOpen,
                    contentDescription = if (enabled) "加密通道" else "电脑未连接",
                    modifier = Modifier.size(13.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                ClipboardHistoryButton(pcLinkManager)
                IconButton(onClick = { masked = !masked }, modifier = Modifier.size(28.dp)) {
                    HajimiIcon(
                        imageVector = if (masked) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                        contentDescription = if (masked) "显示剪贴板预览" else "隐私遮蔽",
                        modifier = Modifier.size(16.dp),
                    )
                }
            }

            val displayText = preview?.let {
                val origin = if (it.fromPc) "电脑" else "手机"
                if (masked) "$origin · ${it.totalChars} 字" else "$origin · ${it.text}"
            } ?: if (enabled) "只在点击发送时读取手机剪贴板" else "连接电脑后可发送"
            Text(
                text = displayText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    enabled = enabled,
                    onClick = {
                        val res = pcLinkManager.pushLocalClipboardToPc()
                        Toast.makeText(
                            context,
                            res.getOrElse { it.message ?: "推送剪贴板失败" },
                            Toast.LENGTH_SHORT,
                        ).show()
                    },
                    modifier = Modifier.weight(1f),
                ) {
                    Text("推送本机", style = MaterialTheme.typography.labelMedium)
                }
                OutlinedButton(
                    onClick = {
                        val res = pcLinkManager.copyLatestPcClipboardToLocal()
                        Toast.makeText(
                            context,
                            res.getOrElse { it.message ?: "复制电脑内容失败" },
                            Toast.LENGTH_SHORT,
                        ).show()
                    },
                    modifier = Modifier.weight(1f),
                ) {
                    Text("复制电脑", style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}

/** 隐私遮蔽：仅保留首尾极短片段，中间统一用圆点覆盖。 */
internal fun maskClipboardPreview(text: String): String {
    if (text.length <= 6) return "•".repeat(text.length.coerceAtLeast(1))
    val keep = 2.coerceAtMost(text.length / 3)
    return text.take(keep) + "•".repeat(6) + text.takeLast(keep)
}

/**
 * 延迟徽标叶子节点。
 *
 * 只订阅 `latencyMs`，`.map { }.distinctUntilChanged()` 之后再 collect，
 * 因此每秒心跳即使刷新整个 PcLiveState，只要毫秒数没变就不会触发任何重组。
 * 固定最小宽度 56dp + `tnum` 等宽数字，保证 9ms → 128ms 位数变化时头部不跳动。
 */
@Composable
private fun PcLatencyBadge(repository: HajimiStateRepository) {
    val connected by remember {
        repository.pcLiveState.map { it.phase == ConnectionPhase.CONNECTED }.distinctUntilChanged()
    }.collectAsState(initial = false)
    val latencyMs by remember {
        repository.pcLiveState
            .map { if (it.phase == ConnectionPhase.CONNECTED) it.latencyMs else null }
            .distinctUntilChanged()
    }.collectAsState(initial = null)

    val label = when {
        !connected -> "-- ms"
        latencyMs == null -> "-- ms"
        else -> "${latencyMs} ms"
    }
    Surface(
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.9f),
        modifier = Modifier.widthIn(min = 56.dp),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            HajimiIcon(
                imageVector = Icons.Rounded.Speed,
                contentDescription = null,
                modifier = Modifier.size(12.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

/**
 * CPU / 内存遥测条叶子节点：只订阅这两个百分比，且做了 distinctUntilChanged。
 *
 * 卡片主体不 collect 整个 PcLiveState，因此下方 DeviceHubHomeSection 中的 VPS / 3DS 卡片
 * 不会因为每次心跳的毫秒级更新而一起重组。
 */
@Composable
private fun PcTelemetryBars(repository: HajimiStateRepository) {
    val telemetry by remember {
        repository.pcLiveState
            .map { it.cpuPercent.roundToInt() to it.memoryPercent.roundToInt() }
            .distinctUntilChanged()
    }.collectAsState(initial = 0 to 0)

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        CompactTelemetryBar("CPU", telemetry.first.toFloat(), Modifier.weight(1f))
        CompactTelemetryBar("内存", telemetry.second.toFloat(), Modifier.weight(1f))
    }
}

/** 受监控进程胶囊叶子节点，只在进程名 / 存活状态变化时重组。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PcWatchedProcessChips(
    repository: HajimiStateRepository,
    onClick: () -> Unit,
) {
    val processes by remember {
        repository.pcLiveState
            .map { state ->
                state.watchedProcesses.take(4).map { it.name to it.alive }
            }
            .distinctUntilChanged()
    }.collectAsState(initial = emptyList())

    if (processes.isEmpty()) return
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        processes.forEach { (name, alive) ->
            AssistChip(
                onClick = onClick,
                label = {
                    Text(
                        text = if (alive) "$name 运行中" else "$name 已退出",
                        style = MaterialTheme.typography.labelSmall,
                    )
                },
            )
        }
    }
}

/** 状态胶囊：固定高度与内边距，文案变化不改变头部总高度。 */
@Composable
private fun StatusCapsule(
    text: String,
    containerColor: Color,
    emphasized: Boolean,
) {
    Surface(shape = CircleShape, color = containerColor) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = if (emphasized) FontWeight.SemiBold else FontWeight.Normal,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
        )
    }
}

@Composable
private fun CompactTelemetryBar(
    label: String,
    percent: Float,
    modifier: Modifier = Modifier,
) {
    val clamped = percent.coerceIn(0f, 100f)
    // 260ms tween 平滑过渡：CPU / 内存的短暂抖动不会让进度条来回瞬移。
    val animatedProgress by animateFloatAsState(
        targetValue = clamped / 100f,
        animationSpec = tween(durationMillis = 260),
        label = "telemetry_${label}_progress",
    )
    val animatedPercent by animateFloatAsState(
        targetValue = clamped,
        animationSpec = tween(durationMillis = 260),
        label = "telemetry_${label}_text",
    )
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(label, style = MaterialTheme.typography.labelSmall)
            Text(
                text = "${animatedPercent.roundToInt()}%",
                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
            )
        }
        LinearProgressIndicator(
            progress = { animatedProgress },
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
