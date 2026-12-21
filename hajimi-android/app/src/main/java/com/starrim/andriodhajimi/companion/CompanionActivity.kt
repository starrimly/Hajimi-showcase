package com.starrim.andriodhajimi.companion

import android.app.ActivityManager
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.starrim.andriodhajimi.HajimiAppearanceStore
import com.starrim.andriodhajimi.HajimiApplication
import com.starrim.andriodhajimi.core.state.ConnectionPhase
import com.starrim.andriodhajimi.ui.HajimiIcon
import com.starrim.andriodhajimi.ui.theme.HajimiTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

/** External callers can navigate to tabs. No edit, model or automation actions are accepted. */
class CompanionActivity : ComponentActivity() {
    private var tab by mutableIntStateOf(0)

    private fun route(source: Intent?) = when (source?.action) {
        "com.starrim.andriodhajimi.companion.scene" -> 1
        "com.starrim.andriodhajimi.companion.gear" -> 2
        "com.starrim.andriodhajimi.companion.ask" -> 3
        else -> source?.getIntExtra("tab", 0)?.takeIf { it in 0..3 } ?: 0
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        tab = route(intent)
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putInt("companion_tab", tab)
    }

    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        tab = savedInstanceState?.getInt("companion_tab") ?: route(intent)
        HajimiAppearanceStore.init(this)
        val app = application as HajimiApplication
        setContent {
            val appearance by HajimiAppearanceStore.configFlow.collectAsState()
            val visual by app.stateRepository.visualConfig.collectAsState()
            HajimiTheme(appearance = appearance) {
                val color = MaterialTheme.colorScheme
                val light = color.background.luminance() > .5f
                SideEffect {
                    val flags = WindowManager.LayoutParams.FLAG_SECURE
                    if (visual.privacyScreenProtectionEnabled) window.addFlags(flags) else window.clearFlags(flags)
                    WindowCompat.getInsetsController(window, window.decorView).apply {
                        isAppearanceLightStatusBars = light
                        isAppearanceLightNavigationBars = light
                    }
                }
                val pages = listOf("概览", "场景", "配件", "问答")
                val symbols = listOf(Icons.Rounded.PhoneAndroid, Icons.Rounded.Schedule, Icons.Rounded.Bluetooth, Icons.Rounded.ChatBubbleOutline)
                Scaffold(
                    modifier = Modifier.imePadding(),
                    topBar = {
                        TopAppBar(
                            title = { Text("随行 X8", fontWeight = FontWeight.Medium) },
                            navigationIcon = {
                                IconButton(onClick = { finish() }) {
                                    HajimiIcon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回")
                                }
                            },
                            colors = TopAppBarDefaults.topAppBarColors(containerColor = color.background)
                        )
                    },
                    bottomBar = {
                        NavigationBar(containerColor = color.surfaceContainerLow, tonalElevation = 0.dp) {
                            pages.forEachIndexed { index, name ->
                                NavigationBarItem(
                                    selected = tab == index,
                                    onClick = { tab = index },
                                    icon = { HajimiIcon(symbols[index], contentDescription = null) },
                                    label = { Text(name) }
                                )
                            }
                        }
                    },
                ) { inset ->
                    Box(Modifier.fillMaxSize().padding(inset), contentAlignment = Alignment.TopCenter) {
                        key(tab) {
                            Column(
                                modifier = Modifier.widthIn(max = 650.dp).fillMaxSize()
                                    .verticalScroll(rememberScrollState()).padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(14.dp)
                            ) {
                                when (tab) {
                                    0 -> Overview { tab = it }
                                    1 -> ScenePage { tab = 2 }
                                    2 -> Accessories { tab = 1 }
                                    3 -> Questions()
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

internal fun Context.hint(message: String) {
    Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
}

internal fun Context.openPage(target: Intent?) {
    if (target == null) hint("未找到对应应用")
    else runCatching { startActivity(target) }.onFailure { hint("当前设备未提供此入口") }
}

@Composable
internal fun Panel(title: String, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        shape = RoundedCornerShape(22.dp), color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            content()
        }
    }
}

@Composable
internal fun Detail(text: String) {
    Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
}

@Composable
internal fun PairActions(first: String, runFirst: () -> Unit, second: String, runSecond: () -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Button(onClick = runFirst, modifier = Modifier.weight(1f)) { Text(first) }
        OutlinedButton(onClick = runSecond, modifier = Modifier.weight(1f)) { Text(second) }
    }
}

@Composable
private fun Overview(navigate: (Int) -> Unit) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    var snapshot by remember { mutableStateOf(Tile.State(c)) }
    // No background polling. The widget has its own platform update cadence.
    androidx.lifecycle.compose.LifecycleResumeEffect(Unit) {
        val job = scope.launch {
            while (true) {
                snapshot = Tile.State(c)
                delay(20_000)
            }
        }
        onPauseOrDispose { job.cancel() }
    }
    val s = snapshot
    val color = MaterialTheme.colorScheme
    Surface(shape = RoundedCornerShape(26.dp), color = color.primaryContainer, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(22.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(s.power + "   ·   " + s.clock, style = MaterialTheme.typography.labelLarge)
                    Text(s.percent, style = MaterialTheme.typography.displayMedium, fontWeight = FontWeight.SemiBold)
                }
                Box(contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(progress = { s.level.coerceIn(0, 100) / 100f },
                        modifier = Modifier.size(76.dp), strokeWidth = 7.dp, color = color.primary,
                        trackColor = color.primary.copy(alpha = .15f))
                    HajimiIcon(Icons.Rounded.BatteryChargingFull, null, Modifier.size(32.dp), tint = color.primary)
                }
            }
            HorizontalDivider(color = color.onPrimaryContainer.copy(alpha = .18f))
            Text("电池 " + s.temp + "   ·   可用 " + s.free, style = MaterialTheme.typography.titleSmall)
        }
    }
    PairActions("刷新状态", { snapshot = Tile.State(c); Tile.update(c) },
        "电池设置", { c.openPage(Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS)) })
    Panel("本机体检") {
        val info = remember(s) { deviceInfo(c) }
        info.forEach { (title, value) ->
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(title, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                Detail(value)
            }
        }
        if (s.cycles > 0) {
            Row {
                Text("系统报告的电池循环", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                Detail(s.cycles.toString() + " 次")
            }
        }
        Detail("概览页打开时每 20 秒更新一次。")
        PairActions("存储管理", { c.openPage(Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS)) },
            "显示设置", { c.openPage(Intent(Settings.ACTION_DISPLAY_SETTINGS)) })
    }
    ComputerLink()
    Panel("最近的场景") {
        Detail(Scenes.prefs(c).getString("last", null) ?: "还没有运行场景。可以从睡前提醒开始。")
        PairActions("管理场景", { navigate(1) }, "我的配件", { navigate(2) })
    }
    Panel("随行小组件") {
        Detail("把电池、温度和可用空间放在桌面。也可长按 Hajimi 图标进入场景、配件与问答。")
        OutlinedButton(onClick = {
            val w = AppWidgetManager.getInstance(c)
            val requested = runCatching { w.isRequestPinAppWidgetSupported &&
                w.requestPinAppWidget(ComponentName(c, Tile::class.java), null, null) }.getOrDefault(false)
            if (!requested) c.hint("请长按桌面空白处，在 Hajimi 小组件中选择「随行 X8」")
        }, modifier = Modifier.fillMaxWidth()) { Text("添加小组件") }
    }
}

@Composable
private fun ComputerLink() {
    val app = LocalContext.current.applicationContext as HajimiApplication
    val link by app.stateRepository.pcLiveState.collectAsStateWithLifecycle()
    val battery by app.pcLinkManager.desktopBattery.collectAsStateWithLifecycle()
    val charging by app.pcLinkManager.desktopCharging.collectAsStateWithLifecycle()
    Panel("电脑联动") {
        val status = when (link.phase) {
            ConnectionPhase.CONNECTED -> "已连接"
            ConnectionPhase.CONNECTING -> "正在连接"
            else -> "未连接"
        }
        Text("Hajimi 哨塔  ·  " + status, style = MaterialTheme.typography.titleSmall)
        if (link.phase == ConnectionPhase.CONNECTED) {
            battery?.takeIf { it in 0..100 }?.let {
                Detail("电脑电量 $it%" + if (charging == true) "  ·  正在充电" else "")
            }
        }
        Detail("连接手机后，在电脑 Hajimi 的「手机维护 → 设备互联」中查看连接状态。应用耗电、文件扫描和系统调整需要单独授权 ADB。")
    }
}

private fun deviceInfo(c: Context): List<Pair<String, String>> {
    val ram = ActivityManager.MemoryInfo()
    c.getSystemService(ActivityManager::class.java)?.getMemoryInfo(ram)
    val power = c.getSystemService(PowerManager::class.java)
    val cm = c.getSystemService(ConnectivityManager::class.java)
    val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
    val network = when {
        caps == null -> "未连接"
        caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "移动网络"
        else -> "其他网络"
    }
    val timeout = Settings.System.getInt(c.contentResolver, Settings.System.SCREEN_OFF_TIMEOUT, -1) / 1000
    val thermal = if (Build.VERSION.SDK_INT >= 29) when (power?.currentThermalStatus) {
        0 -> "正常"
        1 -> "轻微"
        2 -> "中等"
        null -> "未知"
        else -> "温控限制中"
    } else "当前系统未提供"
    return listOf(
        "内存可用 / 总量" to String.format(Locale.CHINA, "%.1f / %.1f GiB",ram.availMem/1073741824.0,ram.totalMem/1073741824.0),
        "温控状态" to thermal,
        "省电模式" to if (power?.isPowerSaveMode == true) "开启" else "关闭",
        "自动息屏" to when { timeout <= 0 -> "未知"; timeout % 60 == 0 -> (timeout / 60).toString() + " 分钟"; else -> "$timeout 秒" },
        "当前网络" to network,
    )
}
