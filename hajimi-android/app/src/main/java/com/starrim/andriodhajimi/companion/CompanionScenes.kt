package com.starrim.andriodhajimi.companion

import android.Manifest
import android.app.TimePickerDialog
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlin.math.roundToInt
import java.util.Locale

@Composable
private fun observeCompanionSettings(c: Context): Int {
    var generation by remember { mutableIntStateOf(0) }
    val preferences = Scenes.prefs(c)
    DisposableEffect(preferences) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> generation++ }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        onDispose { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    LifecycleResumeEffect(Unit) { generation++; onPauseOrDispose { } }
    return generation
}

@Composable
internal fun ScenePage(openGear: () -> Unit) {
    val c = LocalContext.current
    val prefs = Scenes.prefs(c)
    val revision = observeCompanionSettings(c)
    var editing by remember { mutableIntStateOf(-1) }
    var running by remember { mutableIntStateOf(-1) }
    var permitted by remember(revision) { mutableStateOf(Scenes.canNotify(c)) }
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        permitted = Scenes.canNotify(c)
        if (!permitted) c.hint("通知暂未开启，可从系统设置调整")
    }
    Detail("按本地时间每日触发，省电时可能延后。出门与回家按作息时间提醒，无需定位。所有场景默认关闭。")
    if (!permitted) {
        Button(onClick = {
            if (Build.VERSION.SDK_INT >= 33 && !Scenes.allowed(c, "POST_NOTIFICATIONS"))
                notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
            else c.openPage(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, c.packageName))
        }, modifier = Modifier.fillMaxWidth()) { Text("允许场景通知") }
    }
    Scenes.TITLES.forEachIndexed { id, title ->
        val enabled = Scenes.on(c, id)
        val volume = prefs.getInt("vol$id", -1)
        val bound = id < 3 || (Scenes.allowed(c,"BLUETOOTH_CONNECT") && prefs.contains("device$id"))
        val trigger = if (id < 3) "每天 " + Scenes.time(c,id) else prefs.getString("alias$id", "选择已配对设备")
        val level = if (volume < 0) "保持音量" else "媒体音量 $volume%"
        Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainerLow) {
            Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Detail("$trigger   ·   $level")
                    }
                    Switch(checked = enabled, onCheckedChange = { yes ->
                        when {
                            yes && !bound -> openGear()
                            yes && !permitted && volume < 0 -> c.hint("请先开启通知或设置音量动作")
                            else -> {
                                prefs.edit().putBoolean("on$id", yes).apply()
                                Scenes.schedule(c,id)
                            }
                        }
                    })
                }
                Detail(prefs.getString("msg$id", Scenes.MSG[id]).orEmpty())
                if (!bound) TextButton(onClick = openGear) { Text("前往绑定配件") }
                PairActions("编辑", { editing = id }, "立即运行", { running = id })
            }
        }
    }
    Detail("最近记录  " + prefs.getString("last","暂无"))
    if (prefs.getLong("undoUntil", 0) > System.currentTimeMillis()) {
        OutlinedButton(onClick = { c.hint(Scenes.undo(c)) }, modifier = Modifier.fillMaxWidth()) {
            Text("恢复上次音量（5 分钟内）")
        }
    }
    if (editing >= 0) EditScene(editing) { editing = -1 }
    if (running >= 0) {
        val id = running
        val target = prefs.getInt("vol$id", -1)
        val effect = if (target < 0) "保持音量" else "当前输出设备的媒体音量将调至 $target%"
        AlertDialog(onDismissRequest = { running = -1 },
            title = { Text("运行「" + Scenes.TITLES[id] + "」？") },
            text = { Text(effect + "。本次操作不改变自动开关。") },
            confirmButton = { TextButton(onClick = { running = -1; c.hint(Scenes.execute(c,id)) }) { Text("运行一次") } },
            dismissButton = { TextButton(onClick = { running = -1 }) { Text("取消") } })
    }
}

@Composable
private fun EditScene(id: Int, dismiss: () -> Unit) {
    val c = LocalContext.current
    val p = Scenes.prefs(c)
    var message by remember { mutableStateOf(p.getString("msg$id", Scenes.MSG[id]).orEmpty()) }
    var stamp by remember { mutableStateOf(if (id < 3) Scenes.time(c,id) else "") }
    val savedVolume = p.getInt("vol$id",-1)
    var changeVolume by remember { mutableStateOf(savedVolume >= 0) }
    var target by remember { mutableIntStateOf(if (savedVolume < 0) 20 else savedVolume) }
    AlertDialog(onDismissRequest = dismiss, title = { Text(Scenes.TITLES[id]) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (id < 3) {
                    OutlinedButton(onClick = {
                        val parts = stamp.split(":")
                        TimePickerDialog(c, { _, h, m -> stamp = String.format(Locale.ROOT,"%02d:%02d",h,m) },
                            parts[0].toInt(), parts[1].toInt(), true).show()
                    }, modifier = Modifier.fillMaxWidth()) { Text("每天  $stamp") }
                }
                OutlinedTextField(value = message, onValueChange = { if (it.length <= 80) message = it },
                    label = { Text("提醒文字") }, singleLine = true)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("调整媒体音量", Modifier.weight(1f))
                    Switch(checked = changeVolume, onCheckedChange = { changeVolume = it })
                }
                if (changeVolume) {
                    Text("目标音量 $target%")
                    Slider(value = target.toFloat(), onValueChange = { target = it.roundToInt() }, valueRange = 0f..100f)
                    Detail("音量影响当时正在使用的输出设备。蓝牙连接时，音频可能还没切换到耳机。")
                }
            }
        },
        confirmButton = { TextButton(onClick = {
            val e = p.edit().putString("msg$id",message.trim().ifBlank { Scenes.MSG[id] })
                .putInt("vol$id",if (changeVolume) target else -1)
            if (id < 3) e.putString("time$id",stamp)
            e.apply()
            Scenes.schedule(c,id)
            dismiss()
        }) { Text("保存") } },
        dismissButton = { TextButton(onClick = dismiss) { Text("取消") } })
}

private data class Gear(val alias: String, val address: String)

@Composable
internal fun Accessories(scenes: () -> Unit) {
    val c = LocalContext.current
    val prefs = Scenes.prefs(c)
    val revision = observeCompanionSettings(c)
    var id by remember { mutableIntStateOf(-1) }
    var choices by remember { mutableStateOf<List<Gear>>(emptyList()) }
    fun listPaired() {
        val devices = runCatching {
            c.getSystemService(BluetoothManager::class.java)?.adapter?.bondedDevices.orEmpty().map {
                Gear((it.name ?: "蓝牙设备") + " · " + it.address.takeLast(5), it.address)
            }.sortedBy { it.alias }
        }.getOrDefault(emptyList())
        if (devices.isEmpty()) c.hint("请先打开蓝牙并完成配对")
        choices = devices
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted && id in 3..4) listPaired() else c.hint("请允许读取已配对设备")
    }
    Detail("先在系统中完成配对。绑定后请到场景页开启对应开关。配件标识只保存在手机中。")
    for (key in 3..4) {
        Panel(if (key == 3) "耳机  ·  Enco" else "手表  ·  Watch") {
            val status = remember(revision) {
                prefs.getString("alias$key", "尚未绑定") + if (Scenes.on(c,key)) "  ·  场景已开" else "  ·  场景已关"
            }
            Detail(status)
            PairActions("选择配件", {
                id = key
                if (Build.VERSION.SDK_INT >= 31 && !Scenes.allowed(c,"BLUETOOTH_CONNECT"))
                    permission.launch(Manifest.permission.BLUETOOTH_CONNECT)
                else listPaired()
            }, "取消绑定", {
                prefs.edit().remove("device$key").remove("alias$key").remove("last$key").putBoolean("on$key",false).apply()
            })
        }
    }
    Panel("配套服务") {
        PairActions("蓝牙设置", { c.openPage(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) },
            "运动健康", { c.openPage(c.packageManager.getLaunchIntentForPackage("com.heytap.health")) })
        PairActions("耳机管理", {
            c.openPage(c.packageManager.getLaunchIntentForPackage("com.heytap.headset")
                ?: c.packageManager.getLaunchIntentForPackage("com.oplus.melody") ?: Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
        }, "设置场景", scenes)
        Detail("连接依赖系统蓝牙事件。运动数据、耳机降噪和固件由配套应用管理。")
    }
    if (choices.isNotEmpty() && id in 3..4) {
        AlertDialog(onDismissRequest = { choices = emptyList() }, title = { Text("选择已配对设备") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    choices.forEach { d ->
                        TextButton(onClick = {
                            if (prefs.getString("device" + (7-id), null) == d.address) c.hint("该配件已用于另一个场景")
                            else {
                                prefs.edit().putString("device$id",d.address).putString("alias$id",d.alias)
                                    .remove("last$id").putBoolean("on$id",false).apply()
                                choices = emptyList()
                            }
                        }) { Text(d.alias) }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { choices = emptyList() }) { Text("取消") } })
    }
}
