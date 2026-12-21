package com.starrim.andriodhajimi.feature.pclink

import com.starrim.andriodhajimi.ui.HajimiIcon
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.BatterySaver
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.Dialpad
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Radar
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.InputChip
import androidx.compose.material3.InputChipDefaults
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.starrim.andriodhajimi.core.state.ConnectionPhase
import com.starrim.andriodhajimi.core.state.HajimiStateRepository
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
fun PcLinkScreen(
    repository: HajimiStateRepository,
    pcLinkManager: PcLinkManager,
    deviceNodesManager: DeviceNodesManager? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val connConfig by repository.pcConnectionConfig.collectAsState()
    val visualConfig by repository.visualConfig.collectAsState()
    val liveState by repository.pcLiveState.collectAsState()
    val fgRunning by repository.foregroundMonitorRunning.collectAsState()

    val discovery = remember { LanPcDiscovery(context) }
    val scanning by discovery.scanning.collectAsState()
    val discoveredDevices by discovery.devices.collectAsState()

    var showQrScanner by remember { mutableStateOf(false) }
    var showPinDialog by remember { mutableStateOf(false) }
    var pairingBusy by remember { mutableStateOf(false) }
    var showAdvanced by remember { mutableStateOf(false) }
    var showProcessPicker by remember { mutableStateOf(false) }
    var processPickerLoading by remember { mutableStateOf(false) }
    var processPickerSubmitting by remember { mutableStateOf(false) }
    var processPickerError by remember { mutableStateOf<String?>(null) }
    var runningProcesses by remember { mutableStateOf<List<String>>(emptyList()) }
    var pendingSecureImport by remember { mutableStateOf<HajimiLinkPayload?>(null) }
    var secureImportBusy by remember { mutableStateOf(false) }

    fun checkIgnoringBatteryOpt(): Boolean {
        val pm = context.getSystemService(PowerManager::class.java)
        return pm?.isIgnoringBatteryOptimizations(context.packageName) == true
    }

    fun checkNotificationGranted(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    var ignoringBatteryOpt by remember { mutableStateOf(checkIgnoringBatteryOpt()) }
    var notificationGranted by remember { mutableStateOf(checkNotificationGranted()) }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        notificationGranted = granted
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                ignoringBatteryOpt = checkIgnoringBatteryOpt()
                notificationGranted = checkNotificationGranted()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            discovery.stopScan()
        }
    }

    var hostInput by remember { mutableStateOf(connConfig.host) }
    var portInput by remember { mutableStateOf(connConfig.port.toString()) }
    var tokenInput by remember { mutableStateOf(connConfig.token) }
    var graceInput by remember { mutableStateOf(visualConfig.gracePeriodSec.toString()) }
    var newProcessInput by remember { mutableStateOf("") }

    LaunchedEffect(connConfig) {
        hostInput = connConfig.host
        portInput = connConfig.port.toString()
        tokenInput = connConfig.token
    }
    LaunchedEffect(visualConfig.gracePeriodSec) {
        graceInput = visualConfig.gracePeriodSec.toString()
    }

    // Start background LAN discovery automatically whenever 6-digit PIN dialog opens
    LaunchedEffect(showPinDialog) {
        if (showPinDialog) {
            discovery.startScan()
        } else {
            discovery.stopScan()
        }
    }

    val isPaired = connConfig.host.isNotBlank() && connConfig.token.isNotBlank()
    val displayDeviceName = liveState.hostName.ifBlank {
        connConfig.deviceName.ifBlank {
            if (isPaired) "我的电脑" else "尚未配对电脑"
        }
    }
    val plan by pcLinkManager.plannedOffline.collectAsState()
    val idleLabel = plannedOfflineLabel(plan)
    val statusBadgeText = when {
        !isPaired -> "未配对"
        !connConfig.enabled -> "已断开"
        liveState.phase == ConnectionPhase.CONNECTED && liveState.allHealthy -> "已连接"
        liveState.phase == ConnectionPhase.CONNECTED -> "进程异常"
        idleLabel != null -> idleLabel
        liveState.phase == ConnectionPhase.CONNECTING -> "连接中"
        else -> "已断开"
    }
    val isHealthyConnected = isPaired && connConfig.enabled && liveState.phase == ConnectionPhase.CONNECTED && liveState.allHealthy
    val isAlertState = isPaired && connConfig.enabled && idleLabel == null && (
        liveState.phase == ConnectionPhase.DISCONNECTED ||
            liveState.phase == ConnectionPhase.AUTH_ERROR ||
            (liveState.phase == ConnectionPhase.CONNECTED && !liveState.allHealthy)
        )
    val troubleshootingAdvice = if (idleLabel == null) PcTroubleshooting.buildAdvice(connConfig, liveState) else null

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Unified single hero connection card (status + device name + latency + advice + 1 primary button)
        Card(
            colors = CardDefaults.cardColors(
                containerColor = when {
                    isAlertState -> MaterialTheme.colorScheme.errorContainer
                    isHealthyConnected -> MaterialTheme.colorScheme.primaryContainer
                    else -> MaterialTheme.colorScheme.surfaceContainerLow
                },
            ),
            shape = RoundedCornerShape(24.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f),
                        modifier = Modifier.size(44.dp),
                    ) {
                        HajimiIcon(
                            imageVector = if (isAlertState) Icons.Rounded.LinkOff else Icons.Rounded.Computer,
                            contentDescription = null,
                            modifier = Modifier.padding(10.dp),
                        )
                    }

                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = displayDeviceName,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = statusBadgeText,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            val latency = liveState.latencyMs
                            if (liveState.phase == ConnectionPhase.CONNECTED && latency != null) {
                                HajimiIcon(
                                    imageVector = Icons.Rounded.Speed,
                                    contentDescription = null,
                                    modifier = Modifier.size(14.dp),
                                )
                                Text(
                                    text = "${latency} ms",
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                            if (isPaired && !visualConfig.privacyScreenProtectionEnabled) {
                                Text(
                                    text = "${connConfig.host}:${connConfig.port}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }

                if (liveState.phase == ConnectionPhase.CONNECTED) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        MetricBar(label = "CPU 占用", percent = liveState.cpuPercent)
                        MetricBar(label = "内存占用", percent = liveState.memoryPercent)
                    }
                }

                if (troubleshootingAdvice != null) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.65f),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            verticalAlignment = Alignment.Top,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            HajimiIcon(
                                imageVector = Icons.Rounded.WarningAmber,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                                tint = if (isAlertState) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                            )
                            Text(
                                text = troubleshootingAdvice,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }

                // Single clear primary action button
                val primaryLabel = when {
                    pairingBusy -> "正在配对连接..."
                    !isPaired -> "扫码配对电脑"
                    !connConfig.enabled || liveState.phase == ConnectionPhase.DISCONNECTED || liveState.phase == ConnectionPhase.AUTH_ERROR ->
                        "立即重连"
                    else -> "断开连接"
                }

                Button(
                    onClick = {
                        when {
                            !isPaired -> showQrScanner = true
                            !connConfig.enabled ||
                                liveState.phase == ConnectionPhase.DISCONNECTED ||
                                liveState.phase == ConnectionPhase.AUTH_ERROR -> pcLinkManager.reconnectNow()
                            else -> pcLinkManager.disconnectUserRequested()
                        }
                    },
                    enabled = !pairingBusy,
                    colors = if (isHealthyConnected) {
                        ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.surface,
                            contentColor = MaterialTheme.colorScheme.onSurface,
                        )
                    } else {
                        ButtonDefaults.buttonColors()
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (pairingBusy) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                    } else if (!isPaired) {
                        HajimiIcon(Icons.Rounded.QrCodeScanner, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(primaryLabel)
                }
            }
        }

        // Fast pairing row: QR scan & 6-digit PIN code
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
                    text = "快速配对（自动记住设备并自动重连）",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    FilledTonalButton(
                        onClick = { showQrScanner = true },
                        enabled = !pairingBusy,
                        modifier = Modifier.weight(1f),
                    ) {
                        HajimiIcon(Icons.Rounded.QrCodeScanner, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("扫码配对")
                    }
                    OutlinedButton(
                        onClick = { showPinDialog = true },
                        enabled = !pairingBusy,
                        modifier = Modifier.weight(1f),
                    ) {
                        HajimiIcon(Icons.Rounded.Dialpad, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("6 位配对码")
                    }
                }
            }
        }

        // Watched processes management card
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
                Text("受监控电脑进程", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text(
                    text = "添加要关注的进程，进程退出后哨塔会提醒。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                OutlinedButton(
                    onClick = {
                        showProcessPicker = true
                        processPickerLoading = true
                        processPickerError = null
                        runningProcesses = emptyList()
                        scope.launch {
                            pcLinkManager.fetchRunningPcProcesses()
                                .onSuccess { list ->
                                    runningProcesses = list
                                    processPickerError = if (list.isEmpty()) "电脑未返回任何运行中进程" else null
                                }
                                .onFailure { err ->
                                    processPickerError = err.message ?: "拉取运行中进程失败"
                                }
                            processPickerLoading = false
                        }
                    },
                    enabled = isPaired,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    HajimiIcon(Icons.Rounded.Computer, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("从电脑勾选运行中进程")
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = newProcessInput,
                        onValueChange = { newProcessInput = it },
                        label = { Text("进程名（如 notepad.exe）") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    FilledTonalButton(
                        onClick = {
                            val candidate = newProcessInput.trim()
                            if (candidate.isBlank()) return@FilledTonalButton
                            val next = (liveState.watchedProcesses.map { it.name } + candidate).distinctBy { it.lowercase() }
                            scope.launch {
                                val res = pcLinkManager.updateWatchedProcesses(next)
                                res.onSuccess {
                                    newProcessInput = ""
                                    Toast.makeText(context, "已添加监控：$candidate", Toast.LENGTH_SHORT).show()
                                }.onFailure { err ->
                                    Toast.makeText(context, "同步失败：${err.message}", Toast.LENGTH_LONG).show()
                                }
                            }
                        },
                    ) {
                        HajimiIcon(Icons.Rounded.Add, contentDescription = "添加")
                    }
                }

                if (liveState.watchedProcesses.isEmpty()) {
                    Text(
                        text = "当前只检查电脑是否在线。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        liveState.watchedProcesses.forEach { proc ->
                            InputChip(
                                selected = !proc.alive,
                                onClick = {
                                    val next = liveState.watchedProcesses
                                        .map { it.name }
                                        .filterNot { it.equals(proc.name, ignoreCase = true) }
                                    scope.launch {
                                        pcLinkManager.updateWatchedProcesses(next).onFailure { err ->
                                            Toast.makeText(context, "移除失败：${err.message}", Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                },
                                label = {
                                    val badge = if (proc.alive) "运行中(${proc.pidCount})" else "已退出"
                                    Text("${proc.name} - $badge")
                                },
                                trailingIcon = {
                                    HajimiIcon(Icons.Rounded.Close, contentDescription = "移除")
                                },
                                colors = if (!proc.alive) {
                                    InputChipDefaults.inputChipColors(
                                        selectedContainerColor = MaterialTheme.colorScheme.errorContainer,
                                        selectedLabelColor = MaterialTheme.colorScheme.onErrorContainer,
                                    )
                                } else {
                                    InputChipDefaults.inputChipColors()
                                },
                            )
                        }
                    }
                }
            }
        }

        // Collapsible advanced & screen-off monitor settings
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
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .clickable { showAdvanced = !showAdvanced }
                        .padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("高级设置与息屏守护", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        Text(
                            text = if (fgRunning) "息屏守护运行中（间隔 ${visualConfig.screenOffProbeIntervalSec} 秒）" else "手动地址、断连宽限与后台保活",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    HajimiIcon(
                        imageVector = if (showAdvanced) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        contentDescription = null,
                    )
                }

                AnimatedVisibility(visible = showAdvanced) {
                    Column(
                        modifier = Modifier.padding(top = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        HorizontalDivider()

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("息屏低功耗后台守护", style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    text = "息屏时降低检查频率，保留断线提醒",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = visualConfig.screenOffMonitorEnabled,
                                onCheckedChange = { enabled ->
                                    scope.launch {
                                        repository.updateVisualConfig { it.copy(screenOffMonitorEnabled = enabled) }
                                    }
                                },
                            )
                        }

                        if (visualConfig.screenOffMonitorEnabled) {
                            val intervals = listOf(15, 30, 60)
                            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                                intervals.forEachIndexed { idx, sec ->
                                    SegmentedButton(
                                        shape = SegmentedButtonDefaults.itemShape(index = idx, count = intervals.size),
                                        selected = visualConfig.screenOffProbeIntervalSec == sec,
                                        onClick = {
                                            scope.launch {
                                                repository.updateVisualConfig { it.copy(screenOffProbeIntervalSec = sec) }
                                            }
                                        },
                                        label = { Text("${sec}秒") },
                                    )
                                }
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                OutlinedButton(
                                    onClick = {
                                        val appDetailIntent = Intent(
                                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                            Uri.fromParts("package", context.packageName, null),
                                        )
                                        runCatching { context.startActivity(appDetailIntent) }
                                    },
                                    modifier = Modifier.weight(1f),
                                ) {
                                    HajimiIcon(Icons.Rounded.BatterySaver, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text(if (ignoringBatteryOpt) "后台耗电：已允许" else "允许后台运行")
                                }
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !notificationGranted) {
                                    FilledTonalButton(
                                        onClick = {
                                            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                        },
                                    ) {
                                        HajimiIcon(Icons.Rounded.NotificationsActive, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text("通知权限")
                                    }
                                }
                            }
                        }

                        HorizontalDivider()

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedButton(
                                onClick = { if (scanning) discovery.stopScan() else discovery.startScan() },
                                modifier = Modifier.weight(1f),
                            ) {
                                HajimiIcon(Icons.Rounded.Radar, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(if (scanning) "停止扫描" else "扫局域网")
                            }
                            OutlinedButton(
                                onClick = {
                                    if (isPaired) pcLinkManager.reconnectNow()
                                    Toast.makeText(context, if (isPaired) "正在检查 USB 转发和局域网" else "请先扫码配对", Toast.LENGTH_SHORT).show()
                                },
                                modifier = Modifier.weight(1f),
                            ) {
                                HajimiIcon(Icons.Rounded.Usb, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("检查 USB")
                            }
                        }

                        if (discoveredDevices.isNotEmpty()) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                discoveredDevices.forEach { pc ->
                                    AssistChip(
                                        onClick = {
                                            hostInput = pc.ipAddress
                                            portInput = pc.port.toString()
                                            discovery.stopScan()
                                        },
                                        label = { Text(if (visualConfig.privacyScreenProtectionEnabled) pc.hostName else "${pc.hostName} (${pc.ipAddress}:${pc.port})") },
                                    )
                                }
                            }
                        }

                        OutlinedTextField(
                            value = hostInput,
                            onValueChange = { hostInput = it },
                            label = { Text("电脑局域网地址") },
                            visualTransformation = if (visualConfig.privacyScreenProtectionEnabled) androidx.compose.ui.text.input.PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            OutlinedTextField(
                                value = portInput,
                                onValueChange = { portInput = it.filter { ch -> ch.isDigit() } },
                                label = { Text("端口") },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedTextField(
                                value = graceInput,
                                onValueChange = { graceInput = it.filter { ch -> ch.isDigit() } },
                                label = { Text("断连宽限(秒)") },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.weight(1f),
                            )
                        }
                        OutlinedTextField(
                            value = tokenInput,
                            onValueChange = { tokenInput = it },
                            label = { Text("配对凭证") },
                            visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        FilledTonalButton(
                            onClick = {
                                val parsedPort = portInput.toIntOrNull()?.coerceIn(1, 65535) ?: 8765
                                val parsedGrace = graceInput.toIntOrNull()?.coerceIn(3, 120) ?: 15
                                scope.launch {
                                    repository.updateVisualConfig { it.copy(gracePeriodSec = parsedGrace) }
                                    val saved = repository.updatePcConnectionConfig {
                                        it.copy(
                                            enabled = true,
                                            host = hostInput.trim(),
                                            port = parsedPort,
                                            token = tokenInput.trim(),
                                        )
                                    }
                                    if (saved) pcLinkManager.reconnectNow()
                                    Toast.makeText(context, if (saved) "配置已保存，正在连接" else "未能安全保存，请检查存储空间", Toast.LENGTH_SHORT).show()
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("保存手动配置")
                        }
                    }
                }
            }
        }

        // 后台保活 3 步引导（始终可见，一键直达系统设置）
        KeepAliveGuideCard()

        Spacer(Modifier.height(12.dp))
    }

    if (showQrScanner) {
        QrScannerDialog(
            onScanned = { rawText ->
                showQrScanner = false
                pairingBusy = true
                scope.launch {
                    val parsed = HajimiLinkUriParser.parse(rawText)
                    val payload = parsed.getOrElse { err ->
                        pairingBusy = false
                        Toast.makeText(context, err.message ?: "扫码内容无效", Toast.LENGTH_LONG).show()
                        return@launch
                    }
                    when (payload) {
                        is HajimiLinkPayload.PcPair -> {
                            val res = pcLinkManager.pairFromQrPayload(payload.raw)
                            pairingBusy = false
                            res.onSuccess { name ->
                                Toast.makeText(context, "已成功配对并连接：$name", Toast.LENGTH_SHORT).show()
                            }.onFailure { err ->
                                Toast.makeText(context, err.message ?: "扫码配对失败", Toast.LENGTH_LONG).show()
                            }
                        }
                        // VPS 与跨端同步凭据一律先弹二次确认，绝不静默覆写 Keystore
                        is HajimiLinkPayload.VpsImport, is HajimiLinkPayload.SyncImport -> {
                            pairingBusy = false
                            pendingSecureImport = payload
                        }
                        is HajimiLinkPayload.Invalid -> {
                            pairingBusy = false
                            Toast.makeText(context, payload.message, Toast.LENGTH_LONG).show()
                        }
                    }
                }
            },
            onDismiss = { showQrScanner = false },
        )
    }

    pendingSecureImport?.let { payload ->
        val preview = SecureImportPreviewBuilder.forPayload(payload)
        if (preview == null) {
            pendingSecureImport = null
        } else {
            SecureImportConfirmDialog(
                preview = preview,
                confirming = secureImportBusy,
                onConfirm = {
                    secureImportBusy = true
                    scope.launch {
                        when (payload) {
                            is HajimiLinkPayload.VpsImport -> {
                                val node = VpsNodeConfig(
                                    id = "vps-${payload.name.hashCode().toUInt()}",
                                    enabled = true,
                                    displayName = payload.name,
                                    probeUrl = payload.url,
                                    bearerToken = payload.token,
                                    hmacSecret = payload.hmac,
                                    certFingerprint = payload.certFingerprint,
                                )
                                val manager = deviceNodesManager
                                if (manager == null) {
                                    Toast.makeText(context, "设备节点服务未初始化，请回到首页重试", Toast.LENGTH_LONG).show()
                                } else {
                                    manager.saveVpsNode(node).onSuccess {
                                        manager.refreshVpsNow(setOf(node.id))
                                        Toast.makeText(context, "已安全导入 VPS 节点：${node.displayName}", Toast.LENGTH_SHORT).show()
                                    }.onFailure { err ->
                                        Toast.makeText(context, err.message ?: "导入失败", Toast.LENGTH_LONG).show()
                                    }
                                }
                            }
                            is HajimiLinkPayload.SyncImport -> {
                                val manager = deviceNodesManager
                                val result = if (manager != null) {
                                    pcLinkManager.applySyncImport(payload, manager)
                                } else {
                                    SyncImportResult(false, "同步导入需要设备节点服务，请回到首页重试")
                                }
                                Toast.makeText(context, result.message, Toast.LENGTH_LONG).show()
                            }
                            else -> Unit
                        }
                        secureImportBusy = false
                        pendingSecureImport = null
                    }
                },
                onDismiss = { if (!secureImportBusy) pendingSecureImport = null },
            )
        }
    }

    if (showProcessPicker) {
        RunningProcessPickerDialog(
            runningProcesses = runningProcesses,
            watchedProcesses = liveState.watchedProcesses.map { it.name },
            loading = processPickerLoading,
            submitting = processPickerSubmitting,
            errorMessage = processPickerError,
            onDismiss = { if (!processPickerSubmitting) showProcessPicker = false },
            onRetry = {
                processPickerLoading = true
                processPickerError = null
                scope.launch {
                    pcLinkManager.fetchRunningPcProcesses()
                        .onSuccess { list ->
                            runningProcesses = list
                            processPickerError = if (list.isEmpty()) "电脑未返回任何运行中进程" else null
                        }
                        .onFailure { err ->
                            processPickerError = err.message ?: "拉取运行中进程失败"
                        }
                    processPickerLoading = false
                }
            },
            onConfirm = { picked ->
                processPickerSubmitting = true
                scope.launch {
                    pcLinkManager.updateWatchedProcesses(picked)
                        .onSuccess {
                            showProcessPicker = false
                            Toast.makeText(context, "已同步 ${picked.size} 项监控进程到电脑", Toast.LENGTH_SHORT).show()
                        }
                        .onFailure { err ->
                            Toast.makeText(context, "同步失败：${err.message}", Toast.LENGTH_LONG).show()
                        }
                    processPickerSubmitting = false
                }
            },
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
}

@Composable
internal fun SixDigitPairDialog(
    discoveredCount: Int,
    busy: Boolean,
    onDismiss: () -> Unit,
    onSubmit: (String) -> Unit,
) {
    var code by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("输入 6 位配对码") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "请输入电脑端 Hajimi Desktop 主界面显示的 6 位数字，手机将自动通过局域网或 USB 隧道发现并加密绑定电脑。",
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedTextField(
                    value = code,
                    onValueChange = { input ->
                        code = input.filter { it.isDigit() }.take(6)
                    },
                    label = { Text("6 位配对码") },
                    placeholder = { Text("例如 482916") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = if (discoveredCount > 0) "已发现 $discoveredCount 台局域网电脑（同时支持 USB 隧道）" else "正在扫描局域网电脑（同时支持 USB 隧道）...",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onSubmit(code) },
                enabled = !busy && code.length == 6,
            ) {
                Text(if (busy) "配对中..." else "配对并连接")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) {
                Text("取消")
            }
        },
    )
}

@Composable
private fun MetricBar(label: String, percent: Float) {
    val clamped = percent.coerceIn(0f, 100f)
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(label, style = MaterialTheme.typography.labelMedium)
            Text("${"%.1f".format(clamped)}%", style = MaterialTheme.typography.labelMedium)
        }
        LinearProgressIndicator(
            progress = { clamped / 100f },
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
