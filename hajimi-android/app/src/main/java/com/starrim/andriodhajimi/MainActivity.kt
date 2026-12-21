package com.starrim.andriodhajimi

import com.starrim.andriodhajimi.ui.HajimiIcon
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.BarChart
import androidx.compose.material.icons.rounded.Campaign
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Spa
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.starrim.andriodhajimi.core.state.PrivacyWindowPolicy
import com.starrim.andriodhajimi.feature.pclink.DeviceHubHomeSection
import com.starrim.andriodhajimi.feature.quota.QuotaAccountConfig
import com.starrim.andriodhajimi.feature.quota.QuotaFormatting
import com.starrim.andriodhajimi.feature.quota.QuotaManager
import com.starrim.andriodhajimi.feature.quota.QuotaScreen
import com.starrim.andriodhajimi.feature.quota.QuotaSettingsScreen
import com.starrim.andriodhajimi.feature.rumi.RumiScreen
import com.starrim.andriodhajimi.feature.rumi.RumiSettingsScreen
import com.starrim.andriodhajimi.ui.hajimiNavColors
import com.starrim.andriodhajimi.ui.theme.HajimiTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlin.math.abs

class MainActivity : ComponentActivity() {

    private val requestedTabFlow = MutableStateFlow<Int?>(null)
    private val windowFocusedFlow = MutableStateFlow(true)
    private val requestedAlertsFlow = MutableStateFlow(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // On rotation or process recreation the saved route takes precedence over the launcher.
        if (savedInstanceState == null) consumeIntentTab(intent)
        val app = application as HajimiApplication
        HajimiAppearanceStore.init(this)
        setContent {
            val appearance by HajimiAppearanceStore.configFlow.collectAsState()
            HajimiTheme(appearance = appearance) {
                HajimiMainShell(
                    app = app,
                    requestedTabFlow = requestedTabFlow,
                    windowFocusedFlow = windowFocusedFlow,
                    requestedAlertsFlow = requestedAlertsFlow,
                    onSecureFlagChanged = ::applyWindowSecureFlag,
                )
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        windowFocusedFlow.value = hasFocus
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        consumeIntentTab(intent)
    }

    private fun applyWindowSecureFlag(secure: Boolean) {
        if (secure) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    private fun consumeIntentTab(intent: Intent?) {
        intent ?: return
        val tab = intent.getIntExtra(EXTRA_INITIAL_TAB, -1)
        val openAlerts = intent.getBooleanExtra(EXTRA_OPEN_ALERTS, false)
        intent.removeExtra(EXTRA_INITIAL_TAB)
        intent.removeExtra(EXTRA_OPEN_ALERTS)
        if (openAlerts || tab in 0..2) {
            requestedTabFlow.value = tab.takeIf { !openAlerts }
            requestedAlertsFlow.value = openAlerts
        }
    }

    companion object {
        const val EXTRA_INITIAL_TAB = "extra_initial_tab"
        const val EXTRA_OPEN_ALERTS = "extra_open_alerts"
    }
}

private data class NavTab(
    val title: String,
    val label: String,
    val icon: ImageVector,
    val tint: Color,
)

private enum class SettingsPage {
    NONE,
    HUB,
    RUMI,
    QUOTA,
    ALERTS,
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HajimiMainShell(
    app: HajimiApplication,
    requestedTabFlow: MutableStateFlow<Int?>,
    windowFocusedFlow: MutableStateFlow<Boolean>,
    requestedAlertsFlow: MutableStateFlow<Boolean>,
    onSecureFlagChanged: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val navColors = hajimiNavColors()

    val tabs = remember(navColors) {
        listOf(
            NavTab(title = "哨塔", label = "哨塔", icon = Icons.Rounded.Shield, tint = navColors.shieldBlue),
            NavTab(title = "如蜜", label = "如蜜", icon = Icons.Rounded.Spa, tint = navColors.rumiGreen),
            NavTab(title = "中枢", label = "中枢", icon = Icons.Rounded.Hub, tint = navColors.hubPurple),
        )
    }
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    var activeSettings by rememberSaveable { mutableStateOf(SettingsPage.NONE) }

    val visualConfig by app.stateRepository.visualConfig.collectAsState()
    val quotaRefreshing by app.quotaManager.isRefreshing.collectAsState()
    val quotaAccounts by app.quotaManager.repository.accounts.collectAsState()
    val windowFocused by windowFocusedFlow.collectAsState()
    val unreadAlerts by app.alertStore.unreadCount.collectAsState()

    val requestedTab by requestedTabFlow.collectAsState()
    LaunchedEffect(requestedTab) {
        val target = requestedTab
        if (target != null && target in tabs.indices) {
            selectedTab = target
            activeSettings = SettingsPage.NONE
            requestedTabFlow.value = null
        }
    }

    val openAlertsRequested by requestedAlertsFlow.collectAsState()
    LaunchedEffect(openAlertsRequested) {
        if (openAlertsRequested) {
            activeSettings = SettingsPage.ALERTS
            requestedAlertsFlow.value = false
        }
    }

    // 关键槽位参数与回调保持稳定：使用 rememberSaveable 的 setter 引用 + 稳定 lambda，
    // 这样首页重组不会连带重建下方 DeviceHubHomeSection
    // （PC 卡 + VPS 卡 + 3DS 卡）。
    val openPage: (SettingsPage) -> Unit = remember {
        { page: SettingsPage -> activeSettings = page }
    }
    val onOpenHubSettings: () -> Unit = remember(openPage) {
        { openPage(SettingsPage.HUB) }
    }
    val onOpenAlertCenter: () -> Unit = remember(openPage) {
        { openPage(SettingsPage.ALERTS) }
    }
    val deviceHubSlot: @Composable () -> Unit = remember(app) {
        {
            DeviceHubHomeSection(
                repository = app.stateRepository,
                pcLinkManager = app.pcLinkManager,
                deviceNodesManager = app.deviceNodesManager,
            )
        }
    }

    // 动态 FLAG_SECURE：默认不在任何页面开启，唯用户手动开启隐私开关后才保护设置页 / 如蜜页。
    // 外观设置、状态栏调整等普通页面在默认配置下必须可正常截屏与录屏。
    val shouldApplyFlagSecure = PrivacyWindowPolicy.shouldSecure(
        privacyScreenProtectionEnabled = visualConfig.privacyScreenProtectionEnabled,
        inSettings = activeSettings != SettingsPage.NONE && activeSettings != SettingsPage.ALERTS,
        onRumiTab = selectedTab == 1,
        secureRumiTabEnabled = visualConfig.privacySecureRumiTabEnabled,
        sensitiveDialogOpen = false,
    )
    LaunchedEffect(shouldApplyFlagSecure) {
        onSecureFlagChanged(shouldApplyFlagSecure)
    }

    // Recents / app-switcher privacy veil when leaving focus on sensitive screens ("如蜜" or Settings)
    val showRecentsPrivacyVeil = PrivacyWindowPolicy.shouldShowRecentsVeil(
        privacyScreenProtectionEnabled = visualConfig.privacyScreenProtectionEnabled,
        windowFocused = windowFocused,
        inSettings = activeSettings != SettingsPage.NONE,
        onRumiTab = selectedTab == 1,
    )

    BackHandler(enabled = activeSettings != SettingsPage.NONE) {
        activeSettings = SettingsPage.NONE
    }

    // 宽屏（≥600dp）用 NavigationRail 侧栏，窄屏沿用底部 NavigationBar。
    val isWide = LocalConfiguration.current.screenWidthDp >= 600
    val haptics = LocalHapticFeedback.current
    val onEdgeSwitchTab: (Int) -> Unit = remember(selectedTab, tabs.size) {
        { direction: Int ->
            val target = selectedTab + direction
            if (target in tabs.indices) {
                selectedTab = target
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            }
        }
    }
    val onLabelLongPressHandler = remember { { index: Int ->
        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        activeSettings = when (index) {
            0 -> SettingsPage.HUB
            1 -> SettingsPage.RUMI
            else -> SettingsPage.QUOTA
        }
    } }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .hajimiEdgeTabSwipe(
                enabled = activeSettings == SettingsPage.NONE,
                onSwitch = onEdgeSwitchTab,
            ),
    ) {
        Row(modifier = Modifier.fillMaxSize()) {
            if (isWide && activeSettings == SettingsPage.NONE) {
                NavigationRail(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                ) {
                    tabs.forEachIndexed { index, tab ->
                        NavigationRailItem(
                            selected = selectedTab == index,
                            onClick = { selectedTab = index },
                            icon = {
                                HajimiIcon(
                                    tab.icon,
                                    contentDescription = null,
                                    tint = tab.tint,
                                )
                            },
                            label = {
                                Text(
                                    tab.label,
                                    modifier = Modifier.hajimiLabelLongPress {
                                        onLabelLongPressHandler(index)
                                    },
                                )
                            },
                            colors = NavigationRailItemDefaults.colors(
                                selectedIconColor = tab.tint,
                                selectedTextColor = tab.tint,
                                indicatorColor = tab.tint.copy(alpha = 0.16f),
                            ),
                        )
                    }
                }
            }
            Box(modifier = Modifier.weight(1f)) {
                Scaffold(
                    modifier = Modifier.fillMaxSize(),
                    containerColor = MaterialTheme.colorScheme.background,
                    topBar = {
                        Column {
                            val barColors = TopAppBarDefaults.topAppBarColors(
                                containerColor = MaterialTheme.colorScheme.background,
                                scrolledContainerColor = MaterialTheme.colorScheme.background,
                            )
                            if (activeSettings != SettingsPage.NONE) {
                                val settingsTitle = when (activeSettings) {
                                    SettingsPage.HUB -> "设备设置"
                                    SettingsPage.RUMI -> "如蜜与 Notion 设置"
                                    SettingsPage.QUOTA -> "AI 额度与看板设置"
                                    SettingsPage.ALERTS -> "错误与告警记录"
                                    SettingsPage.NONE -> ""
                                }
                                TopAppBar(
                                    title = { Text(settingsTitle, fontWeight = FontWeight.Medium) },
                                    colors = barColors,
                                    navigationIcon = {
                                        IconButton(onClick = { activeSettings = SettingsPage.NONE }) {
                                            HajimiIcon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回")
                                        }
                                    },
                                )
                            } else {
                                TopAppBar(
                                    title = { Text(tabs[selectedTab].title, fontWeight = FontWeight.Medium) },
                                    colors = barColors,
                                    actions = {
                                        if (selectedTab == 0) {
                                            IconButton(onClick = {
                                                context.startActivity(Intent(context, com.starrim.andriodhajimi.companion.CompanionActivity::class.java))
                                            }) {
                                                HajimiIcon(Icons.Rounded.PhoneAndroid, contentDescription = "随行 X8")
                                            }
                                        }
                                        if (selectedTab == 2) {
                                            IconButton(
                                                onClick = {
                                                    scope.launch {
                                                        val res = app.quotaManager.refreshManual()
                                                        Toast.makeText(context, res.message, Toast.LENGTH_SHORT).show()
                                                    }
                                                },
                                                enabled = !quotaRefreshing,
                                            ) {
                                                if (quotaRefreshing) {
                                                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                                                } else {
                                                    HajimiIcon(Icons.Rounded.Refresh, contentDescription = "刷新额度与模型")
                                                }
                                            }
                                        }
                                        // 顶栏铃铛：未读红点角标，点击进入「错误与告警记录」
                                        AlertBellButton(
                                            unreadCount = unreadAlerts,
                                            onClick = onOpenAlertCenter,
                                        )
                                        IconButton(
                                            onClick = {
                                                activeSettings = when (selectedTab) {
                                                    0 -> SettingsPage.HUB
                                                    1 -> SettingsPage.RUMI
                                                    else -> SettingsPage.QUOTA
                                                }
                                            },
                                        ) {
                                            HajimiIcon(Icons.Rounded.Settings, contentDescription = "设置", tint = tabs[selectedTab].tint)
                                        }
                                    },
                                )
                            }
                            HorizontalDivider(
                                thickness = 1.dp,
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f),
                            )
                        }
                    },
                    bottomBar = {
                        if (!isWide && activeSettings == SettingsPage.NONE) {
                            Column {
                                HorizontalDivider(
                                    thickness = 1.dp,
                                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f),
                                )
                                NavigationBar(
                                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                                    tonalElevation = 0.dp,
                                ) {
                                    tabs.forEachIndexed { index, tab ->
                                        NavigationBarItem(
                                            selected = selectedTab == index,
                                            onClick = { selectedTab = index },
                                            icon = {
                                                HajimiIcon(
                                                    tab.icon,
                                                    contentDescription = null,
                                                    tint = tab.tint,
                                                )
                                            },
                                            label = {
                                                Text(
                                                    tab.label,
                                                    modifier = Modifier.hajimiLabelLongPress {
                                                        onLabelLongPressHandler(index)
                                                    },
                                                )
                                            },
                                            colors = NavigationBarItemDefaults.colors(
                                                selectedIconColor = tab.tint,
                                                selectedTextColor = tab.tint,
                                                indicatorColor = tab.tint.copy(alpha = 0.16f),
                                            ),
                                        )
                                    }
                                }
                            }
                        }
                    },
                ) { innerPadding ->
                    val contentModifier = Modifier.padding(innerPadding)
                    when (activeSettings) {
                        SettingsPage.HUB -> HubSettingsScreen(
                            repository = app.stateRepository,
                            onSendTestAlert = {
                                app.alertNotifications.postTestAlert()
                                Toast.makeText(context, "测试记录已生成", Toast.LENGTH_SHORT).show()
                            },
                            onOpenQuotaSettings = { openPage(SettingsPage.QUOTA) },
                            onOpenRumiSettings = { openPage(SettingsPage.RUMI) },
                            modifier = contentModifier,
                        )
                        SettingsPage.RUMI -> RumiSettingsScreen(
                            repository = app.rumiRepository,
                            modifier = contentModifier,
                        )
                        SettingsPage.QUOTA -> QuotaSettingsScreen(
                            quotaManager = app.quotaManager,
                            modifier = contentModifier,
                        )
                        SettingsPage.ALERTS -> AlertRecordsScreen(
                            alertStore = app.alertStore,
                            onSendTestAlert = {
                                app.alertNotifications.postTestAlert()
                                Toast.makeText(context, "测试记录已生成", Toast.LENGTH_SHORT).show()
                            },
                            modifier = contentModifier,
                        )
                        SettingsPage.NONE -> {
                            when (selectedTab) {
                                0 -> WatchHomeScreen(
                                    repository = app.stateRepository,
                                    onOpenSettings = onOpenHubSettings,
                                    pcConnectionCard = deviceHubSlot,
                                    modifier = contentModifier,
                                    footerContent = {
                                        SentinelFooterCard(
                                            accounts = quotaAccounts,
                                            unreadAlerts = unreadAlerts,
                                            onOpenQuota = { openPage(SettingsPage.QUOTA) },
                                            onOpenAlerts = onOpenAlertCenter,
                                        )
                                    },
                                )
                                1 -> RumiScreen(
                                    repository = app.rumiRepository,
                                    onOpenSettings = { activeSettings = SettingsPage.RUMI },
                                    privacyShieldEnabled = visualConfig.privacyScreenProtectionEnabled,
                                    majulaSyncTransport = { sinceMs, entriesJson ->
                                        app.pcLinkManager.syncMajulaEntries(sinceMs, entriesJson)
                                    },
                                    modifier = contentModifier,
                                )
                                else -> CentralHubScreen(
                                    quotaManager = app.quotaManager,
                                    unreadAlerts = unreadAlerts,
                                    privacyProtectionEnabled = visualConfig.privacyScreenProtectionEnabled,
                                    secureRumiTabEnabled = visualConfig.privacySecureRumiTabEnabled,
                                    onOpenPage = openPage,
                                    modifier = contentModifier,
                                )
                            }
                        }
                    }
                }

                if (showRecentsPrivacyVeil) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.background),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            HajimiIcon(
                                imageVector = Icons.Rounded.Lock,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(32.dp),
                            )
                            Text(
                                text = "Hajimi 隐私保护中",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onBackground,
                            )
                            Text(
                                text = "多任务切换视图已自动遮盖敏感内容",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

/** 哨塔页底部轻量摘要：AI 额度健康度与告警记录未读数，均可一键直达。 */
@Composable
private fun SentinelFooterCard(
    accounts: List<QuotaAccountConfig>,
    unreadAlerts: Int,
    onOpenQuota: () -> Unit,
    onOpenAlerts: () -> Unit,
) {
    val quotaAlertCount = accounts.count { QuotaFormatting.isAlertTriggered(it) }
    val quotaSummary = when {
        accounts.isEmpty() -> "尚未配置账号"
        quotaAlertCount > 0 -> "${accounts.size} 个账号  ${quotaAlertCount} 个预警"
        else -> "${accounts.size} 个账号正常"
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        HomeSummaryTile(
            modifier = Modifier.weight(1f),
            icon = Icons.Rounded.BarChart,
            tint = hajimiNavColors().hubPurple,
            title = "AI 额度",
            detail = quotaSummary,
            highlight = quotaAlertCount > 0,
            onClick = onOpenQuota,
        )
        HomeSummaryTile(
            modifier = Modifier.weight(1f),
            icon = Icons.Rounded.Campaign,
            tint = hajimiNavColors().alertApricot,
            title = "告警记录",
            detail = if (unreadAlerts > 0) "$unreadAlerts 条待处理" else "暂无未读告警",
            highlight = unreadAlerts > 0,
            onClick = onOpenAlerts,
        )
    }
}

@Composable
private fun HomeSummaryTile(
    modifier: Modifier,
    icon: ImageVector,
    tint: Color,
    title: String,
    detail: String,
    highlight: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = if (highlight) {
            MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f)
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        },
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            HajimiIcon(
                imageVector = icon,
                contentDescription = null,
                tint = if (highlight) MaterialTheme.colorScheme.error else tint,
                modifier = Modifier.size(18.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
                Text(
                    text = detail,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** 中枢页：底座设置入口常驻顶部，AI 额度看板占据下方剩余空间。 */
@Composable
private fun CentralHubScreen(
    quotaManager: QuotaManager,
    unreadAlerts: Int,
    privacyProtectionEnabled: Boolean,
    secureRumiTabEnabled: Boolean,
    onOpenPage: (SettingsPage) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxSize()) {
        BaseSettingsCard(
            unreadAlerts = unreadAlerts,
            privacyProtectionEnabled = privacyProtectionEnabled,
            secureRumiTabEnabled = secureRumiTabEnabled,
            onOpenPage = onOpenPage,
        )
        Box(modifier = Modifier.weight(1f)) {
            QuotaScreen(
                quotaManager = quotaManager,
                onOpenSettings = { onOpenPage(SettingsPage.QUOTA) },
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

@Composable
private fun BaseSettingsCard(
    unreadAlerts: Int,
    privacyProtectionEnabled: Boolean,
    secureRumiTabEnabled: Boolean,
    onOpenPage: (SettingsPage) -> Unit,
) {
    val privacyLabel = when {
        privacyProtectionEnabled && secureRumiTabEnabled -> "隐私护盾：设置页与如蜜已保护"
        privacyProtectionEnabled -> "隐私护盾：仅设置页保护"
        else -> "隐私护盾：未开启"
    }
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(18.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        val navColors = hajimiNavColors()
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "常用设置",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = privacyLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (privacyProtectionEnabled) {
                        MaterialTheme.colorScheme.secondary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                HubEntry(
                    icon = Icons.Rounded.Shield,
                    tint = navColors.shieldBlue,
                    label = "设备设置",
                    onClick = { onOpenPage(SettingsPage.HUB) },
                )
                HubEntry(
                    icon = Icons.Rounded.Spa,
                    tint = navColors.rumiGreen,
                    label = "如蜜设置",
                    onClick = { onOpenPage(SettingsPage.RUMI) },
                )
                HubEntry(
                    icon = Icons.Rounded.BarChart,
                    tint = navColors.hubPurple,
                    label = "AI 额度",
                    onClick = { onOpenPage(SettingsPage.QUOTA) },
                )
                HubEntry(
                    icon = Icons.Rounded.Campaign,
                    tint = navColors.alertApricot,
                    label = "告警记录",
                    badge = unreadAlerts,
                    onClick = { onOpenPage(SettingsPage.ALERTS) },
                )
            }
        }
    }
}

@Composable
private fun HubEntry(
    icon: ImageVector,
    tint: Color,
    label: String,
    badge: Int = 0,
    onClick: () -> Unit,
) {
    // 依赖外层 BaseSettingsCard 的底色，仅以图标本体色彩区分用途，避免嵌套实心底块。
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = Color.Transparent,
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            HajimiIcon(
                imageVector = icon,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
            )
            if (badge > 0) {
                Text(
                    text = if (badge > 99) "99+" else badge.toString(),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                )
            }
        }
    }
}

/**
 * 屏幕左右边缘横向滑动切换标签：
 * 仅在按下点位于左右 24dp 边缘带且横向位移明显大于纵向时触发；
 * 通过 Main pass 观察、触发后才消费事件，不干扰列表滚动与系统返回手势。
 */
private fun Modifier.hajimiEdgeTabSwipe(enabled: Boolean, onSwitch: (Int) -> Unit): Modifier =
    pointerInput(enabled, onSwitch) {
        if (!enabled) return@pointerInput
        val zonePx = 24.dp.toPx()
        val thresholdPx = 56.dp.toPx()
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            if (down.isConsumed) return@awaitEachGesture
            if (down.position.x > zonePx && down.position.x < size.width - zonePx) {
                return@awaitEachGesture
            }
            var fired = false
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Main)
                if (event.changes.none { it.pressed }) break
                if (fired) {
                    event.changes.forEach { it.consume() }
                    continue
                }
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                if (change.isConsumed) break
                val dx = change.position.x - down.position.x
                val dy = change.position.y - down.position.y
                if (abs(dx) >= thresholdPx && abs(dx) > abs(dy) * 1.5f) {
                    fired = true
                    // 向右滑 → 上一个，向左滑 → 下一个
                    onSwitch(if (dx > 0) -1 else 1)
                }
            }
        }
    }

/**
 * 长按导航标签直达对应设置：
 * 在 Initial pass 观察、不消费按下，保证标签本身的点击不受影响；
 * 触发长按后消费后续事件，避免松手时又触发标签切换。
 */
private fun Modifier.hajimiLabelLongPress(onLongPress: () -> Unit): Modifier =
    pointerInput(onLongPress) {
        awaitEachGesture {
            val down = awaitFirstDown(pass = PointerEventPass.Initial, requireUnconsumed = false)
            val held = awaitLongPressOrCancellation(down.id) ?: return@awaitEachGesture
            held.consume()
            onLongPress()
            do {
                val next = awaitPointerEvent(PointerEventPass.Initial)
                next.changes.forEach { it.consume() }
            } while (next.changes.any { it.pressed })
        }
    }
