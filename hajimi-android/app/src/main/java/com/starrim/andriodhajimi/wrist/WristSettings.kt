package com.starrim.andriodhajimi.wrist

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.starrim.andriodhajimi.HajimiApplication
import com.starrim.andriodhajimi.feature.pclink.QrScannerDialog
import com.starrim.wristlink.WristLink
import com.starrim.wristlink.WristProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@SuppressLint("MissingPermission")
@Composable
internal fun WristSettings() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val service = PhoneRelayService::class.java
    val state by WristLink.state.collectAsState()
    val connected by WristLink.connected.collectAsState()
    val diagnostic by PhoneRelayService.diagnostic.collectAsState()
    val sync = (context.applicationContext as HajimiApplication).wristSync
    val progress by remember(sync) { sync.progress() }.collectAsState(initial = null)
    val retrying by sync.retrying.collectAsState()
    var address by remember { mutableStateOf(WristLink.address(context)) }
    var watches by remember { mutableStateOf<List<BluetoothDevice>>(emptyList()) }
    var scan by remember { mutableStateOf<BluetoothDevice?>(null) }
    var message by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }

    fun choose() {
        if (address.isNotEmpty()) {
            WristLink.start(context, service)
            message = ""
            return
        }
        watches = runCatching {
            context.getSystemService(BluetoothManager::class.java)?.adapter?.bondedDevices
                .orEmpty().filter { it.type != BluetoothDevice.DEVICE_TYPE_LE }
        }.getOrDefault(emptyList())
        message = if (watches.isEmpty()) "未找到已配对的经典蓝牙设备。请打开蓝牙并先在系统中配对。" else "请选择你的手表，再扫描表上的二维码。"
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) choose() else message = "联动需要附近设备权限，可在系统设置中开启。"
    }
    val active = WristLink.enabled(context)
    Text(if (address.isBlank()) "将 DSH、Codex 的审批与提醒送到手表。开启如蜜同步后，手机接收手表标记并转交已配对电脑。"
        else "设备尾号 ${address.takeLast(5)} · $state",
        color = if (connected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodyMedium)
    if (address.isBlank()) Text("手表打开「审批与提醒 → 手机联动」生成配对码。", style = MaterialTheme.typography.bodySmall)
    progress?.let { p ->
        if (address.isNotBlank() || p.waiting > 0) {
            Text(p.computer, style = MaterialTheme.typography.bodySmall)
            if (p.waiting > 0) {
                Text("如蜜一刻 · ${p.waiting} 条待传电脑" +
                    if (p.other > 0) "，其中 ${p.other} 条等原配对电脑" else "",
                    style = MaterialTheme.typography.bodySmall)
                if (p.ready > 0 && retrying) {
                    Text("未收到电脑回执，稍后会自动重试。", style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = sync::retryNow) { Text("立即重试") }
                }
            }
        }
    }
    if (connected) diagnostic?.let { check ->
        val status by check.status.collectAsState()
        val rejected by check.feedRejected.collectAsState()
        if (rejected) Text("表端未接受提醒列表，请核对两端时间及手表存储空间。",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        Text(status.hint, style = MaterialTheme.typography.bodySmall,
            color = if (status == WristCheck.Status.Posted) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant)
        if (status != WristCheck.Status.Legacy && status != WristCheck.Status.Connecting) {
            Button(onClick = check::start, enabled = status != WristCheck.Status.Waiting) {
                Text(if (status == WristCheck.Status.Waiting) "正在测试…" else "发送测试提醒")
            }
        }
    }
    if (message.isNotEmpty()) Text(message, style = MaterialTheme.typography.bodySmall)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(enabled = !busy, onClick = {
            if (active) WristLink.stop(context, service)
            else if (Build.VERSION.SDK_INT >= 31 && !WristLink.allowed(context)) permission.launch(Manifest.permission.BLUETOOTH_CONNECT)
            else choose()
        }) { Text(if (active) "暂停联动" else if (address.isNotEmpty()) "继续联动" else "选择手表") }
        if (address.isNotBlank()) {
            TextButton(onClick = { confirm = true }) { Text("解除配对") }
        }
    }
    watches.forEach { device ->
        TextButton(onClick = { scan = device }, enabled = !busy) {
            Text(runCatching { "${device.name ?: "蓝牙设备"} · ${device.address.takeLast(5)}" }.getOrDefault("设备不可用"))
        }
    }
    scan?.let { device ->
        QrScannerDialog(onScanned = { text ->
            scan = null
            busy = true
            scope.launch {
                try {
                    val bytes = WristProtocol.decode(text)
                    withContext(Dispatchers.IO) { WristLink.provision(bytes) }
                    address = device.address
                    WristLink.prefs(context).edit().putString("peer", address).apply()
                    watches = emptyList()
                    message = ""
                    WristLink.start(context, service)
                } catch (_: Exception) {
                    message = "无法完成配对，请重新生成并扫描腕伴二维码。"
                } finally { busy = false }
            }
        }, onDismiss = { scan = null }, hint = "请对准手表上的腕伴配对码")
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("解除手表配对？") },
        text = { Text("停止收发并移除配对密钥。已保存的记录及手机待传电脑的标记会保留。") },
        confirmButton = { TextButton(onClick = {
            WristLink.stop(context, service, true)
            address = ""
            message = ""
            confirm = false
        }) { Text("解除") } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("取消") } },
    )
}
