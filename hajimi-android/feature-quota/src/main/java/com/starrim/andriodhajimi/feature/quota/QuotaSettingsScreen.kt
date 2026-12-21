package com.starrim.andriodhajimi.feature.quota

import com.starrim.andriodhajimi.ui.HajimiIcon
import android.widget.Toast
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/**
 * Dedicated Settings sub-screen for AI Quota (opened via the top-right gear icon).
 * Houses board visualization style (progress bar vs GitHub heatmap snake), account management,
 * and low-power WorkManager refresh cadence.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QuotaSettingsScreen(
    quotaManager: QuotaManager,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val accounts by quotaManager.repository.accounts.collectAsState()
    val settings by quotaManager.repository.settings.collectAsState()

    var editingAccount by remember { mutableStateOf<QuotaAccountConfig?>(null) }
    var showEditorSheet by remember { mutableStateOf(false) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // 1. Dashboard visual style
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
                    text = "看板显示样式",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = "可随时切换条状进度条或 GitHub 贡献热力图（贪吃蛇）风格，修改后立即生效。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                val styles = listOf(
                    QuotaBoardStyle.PROGRESS_BARS to "条状进度条",
                    QuotaBoardStyle.HEATMAP_SNAKE to "热力图(贪吃蛇)",
                )
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    styles.forEachIndexed { idx, (style, label) ->
                        SegmentedButton(
                            shape = SegmentedButtonDefaults.itemShape(index = idx, count = styles.size),
                            selected = settings.boardStyle == style,
                            onClick = {
                                scope.launch {
                                    quotaManager.updateBoardAppearance(style, settings.snakeTrailAnimationEnabled)
                                }
                            },
                            label = { Text(label) },
                        )
                    }
                }

                if (settings.boardStyle == QuotaBoardStyle.HEATMAP_SNAKE) {
                    HorizontalDivider()
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("开启轨迹流动动效", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                text = "热力图沿蛇形路径柔光游走；离开 AI 额度页面后自动暂停不耗电",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = settings.snakeTrailAnimationEnabled,
                            onCheckedChange = { checked ->
                                scope.launch {
                                    quotaManager.updateBoardAppearance(settings.boardStyle, checked)
                                }
                            },
                        )
                    }
                }
            }
        }

        // 2. Platform account management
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
                    text = "已配置的 AI 平台",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                )

                if (accounts.isEmpty()) {
                    Text(
                        text = "尚未添加平台。支持 DeepSeek 官方实时余额、Command Code GOAT 订阅额度、OpenCode Go/Zen 以及自定义 OpenAI 兼容平台。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    accounts.forEachIndexed { idx, account ->
                        if (idx > 0) HorizontalDivider()
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .clickable {
                                    editingAccount = account
                                    showEditorSheet = true
                                }
                                .padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = account.displayName.ifBlank { account.platform.displayTitle } + if (account.enabled) "" else " · 已停用",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                )
                                Text(
                                    text = if (account.platform.supportsApiKey) {
                                        "${account.platform.displayTitle} | ${QuotaFormatting.maskApiKey(account.apiKey)}"
                                    } else {
                                        account.platform.displayTitle
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            HajimiIcon(
                                Icons.Rounded.ChevronRight,
                                contentDescription = "编辑",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                FilledTonalButton(
                    onClick = {
                        editingAccount = null
                        showEditorSheet = true
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    HajimiIcon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("添加 AI 平台")
                }
            }
        }

        // 3. Low-power background refresh schedule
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
                    text = "低频后台刷新与小组件",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("开启定时后台刷新", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            text = "使用 WorkManager 低频更新桌面 4×2 小组件与低余额预警，零常驻轮询",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = settings.backgroundRefreshEnabled,
                        onCheckedChange = { enabled ->
                            scope.launch {
                                quotaManager.updateBackgroundSchedule(enabled, settings.backgroundRefreshIntervalHours)
                                Toast.makeText(
                                    context,
                                    if (enabled) "已开启每 ${settings.backgroundRefreshIntervalHours} 小时后台刷新" else "已关闭后台刷新",
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        },
                    )
                }

                if (settings.backgroundRefreshEnabled) {
                    val options = listOf(1, 3, 6)
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        options.forEachIndexed { idx, h ->
                            SegmentedButton(
                                shape = SegmentedButtonDefaults.itemShape(index = idx, count = options.size),
                                selected = settings.backgroundRefreshIntervalHours == h,
                                onClick = {
                                    scope.launch {
                                        quotaManager.updateBackgroundSchedule(true, h)
                                    }
                                },
                                label = { Text("每 ${h} 小时") },
                            )
                        }
                    }
                }
            }
        }

        // 4. Local security notice
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier.padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                HajimiIcon(
                    imageVector = Icons.Rounded.Lock,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = "所有 API Key 仅使用本机 Android Keystore（AES-256-GCM）加密存储且排除在云备份之外；长按桌面可添加「Hajimi AI 额度」4×2 小组件。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Spacer(Modifier.height(12.dp))
    }

    if (showEditorSheet) {
        QuotaAccountEditorSheet(
            initial = editingAccount,
            onDismiss = { showEditorSheet = false },
            onSave = { draft ->
                scope.launch {
                    val snap = quotaManager.testAndSaveAccount(draft)
                    quotaManager.refreshProviderModels(null)
                    showEditorSheet = false
                    Toast.makeText(context, snap.statusMessage, Toast.LENGTH_LONG).show()
                }
            },
            onDelete = editingAccount?.let { existing ->
                {
                    scope.launch {
                        quotaManager.deleteAccount(existing.id)
                        showEditorSheet = false
                        Toast.makeText(context, "已移除 ${existing.displayName}", Toast.LENGTH_SHORT).show()
                    }
                }
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun QuotaAccountEditorSheet(
    initial: QuotaAccountConfig?,
    onDismiss: () -> Unit,
    onSave: (QuotaAccountConfig) -> Unit,
    onDelete: (() -> Unit)?,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var platform by remember { mutableStateOf(initial?.platform ?: QuotaPlatformType.DEEPSEEK_OFFICIAL) }
    var enabled by remember { mutableStateOf(initial?.enabled ?: true) }
    var displayName by remember { mutableStateOf(initial?.displayName ?: platform.displayTitle) }
    var apiKey by remember { mutableStateOf(initial?.apiKey ?: "") }
    var showKey by remember { mutableStateOf(false) }
    var currency by remember { mutableStateOf(initial?.currency ?: platform.defaultCurrency) }
    var manualBalanceInput by remember { mutableStateOf(initial?.manualBalance?.toString() ?: "") }
    var referenceBudgetInput by remember { mutableStateOf(initial?.referenceBudget?.toString() ?: "") }
    var thresholdInput by remember { mutableStateOf(initial?.lowBalanceThreshold?.toString() ?: "") }
    var highPercentInput by remember { mutableStateOf((initial?.highUsagePercentThreshold ?: 85).toString()) }
    var consoleUrlInput by remember { mutableStateOf(initial?.customConsoleUrl ?: platform.defaultConsoleUrl) }
    var modelsEndpointInput by remember { mutableStateOf(initial?.customModelsEndpoint ?: platform.defaultModelsEndpoint) }
    var apiBaseUrlInput by remember {
        mutableStateOf(
            initial?.customApiBaseUrl?.ifBlank {
                if (platform == QuotaPlatformType.COMMAND_CODE_GOAT) CommandCodeGoatQuotaProvider.DEFAULT_BASE_URL else ""
            } ?: if (platform == QuotaPlatformType.COMMAND_CODE_GOAT) CommandCodeGoatQuotaProvider.DEFAULT_BASE_URL else "",
        )
    }
    var creditsPathInput by remember {
        mutableStateOf(initial?.customCreditsPath?.ifBlank { CommandCodeGoatQuotaProvider.DEFAULT_CREDITS_PATH } ?: CommandCodeGoatQuotaProvider.DEFAULT_CREDITS_PATH)
    }
    var usageSummaryPathInput by remember {
        mutableStateOf(initial?.customUsageSummaryPath?.ifBlank { CommandCodeGoatQuotaProvider.DEFAULT_USAGE_SUMMARY_PATH } ?: CommandCodeGoatQuotaProvider.DEFAULT_USAGE_SUMMARY_PATH)
    }
    var subscriptionsPathInput by remember {
        mutableStateOf(initial?.customSubscriptionsPath?.ifBlank { CommandCodeGoatQuotaProvider.DEFAULT_SUBSCRIPTIONS_PATH } ?: CommandCodeGoatQuotaProvider.DEFAULT_SUBSCRIPTIONS_PATH)
    }
    var showAdvancedEndpoints by remember { mutableStateOf(false) }
    var notesInput by remember { mutableStateOf(initial?.notes ?: "") }
    var testing by remember { mutableStateOf(false) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = if (initial == null) "添加 AI 平台" else "编辑 AI 平台",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )

            if (initial == null) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    QuotaPlatformType.entries.forEach { candidate ->
                        FilterChip(
                            selected = platform == candidate,
                            onClick = {
                                platform = candidate
                                displayName = candidate.displayTitle
                                currency = candidate.defaultCurrency
                                consoleUrlInput = candidate.defaultConsoleUrl
                                modelsEndpointInput = candidate.defaultModelsEndpoint
                                if (candidate == QuotaPlatformType.COMMAND_CODE_GOAT) {
                                    apiBaseUrlInput = CommandCodeGoatQuotaProvider.DEFAULT_BASE_URL
                                    creditsPathInput = CommandCodeGoatQuotaProvider.DEFAULT_CREDITS_PATH
                                    usageSummaryPathInput = CommandCodeGoatQuotaProvider.DEFAULT_USAGE_SUMMARY_PATH
                                    subscriptionsPathInput = CommandCodeGoatQuotaProvider.DEFAULT_SUBSCRIPTIONS_PATH
                                }
                            },
                            label = { Text(candidate.displayTitle) },
                        )
                    }
                }
            }

            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("启用额度查询", modifier = Modifier.weight(1f))
                Switch(checked = enabled, onCheckedChange = { enabled = it })
            }
            OutlinedTextField(
                value = displayName,
                onValueChange = { displayName = it },
                label = { Text("显示名称") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            if (platform.supportsApiKey || platform == QuotaPlatformType.CUSTOM_MANUAL) {
                OutlinedTextField(
                    value = apiKey,
                    onValueChange = { apiKey = it },
                    label = {
                        Text(
                            when (platform) {
                                QuotaPlatformType.DEEPSEEK_OFFICIAL -> "DeepSeek API Key（本地 Keystore 加密）"
                                QuotaPlatformType.COMMAND_CODE_GOAT -> "Command Code API Key（Keystore 加密，自动带 UA: cli）"
                                QuotaPlatformType.OPENCODE_GO -> "OpenCode API Key（可选，留空走手动模式）"
                                else -> "API Key（可选，用于拉取 /models）"
                            },
                        )
                    },
                    singleLine = true,
                    visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { showKey = !showKey }) {
                            HajimiIcon(
                                imageVector = if (showKey) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                contentDescription = "切换可见",
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                val currencies = listOf("CNY", "USD")
                SingleChoiceSegmentedButtonRow(modifier = Modifier.weight(1f)) {
                    currencies.forEachIndexed { idx, cur ->
                        SegmentedButton(
                            shape = SegmentedButtonDefaults.itemShape(index = idx, count = currencies.size),
                            selected = currency.equals(cur, ignoreCase = true),
                            onClick = { currency = cur },
                            label = { Text(cur) },
                        )
                    }
                }

                if (platform == QuotaPlatformType.OPENCODE_GO || platform == QuotaPlatformType.COMMAND_CODE_GOAT) {
                    OutlinedTextField(
                        value = highPercentInput,
                        onValueChange = { highPercentInput = it.filter { ch -> ch.isDigit() }.take(3) },
                        label = { Text("高占用预警(%)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f),
                    )
                } else {
                    OutlinedTextField(
                        value = thresholdInput,
                        onValueChange = { thresholdInput = it.filter { ch -> ch.isDigit() || ch == '.' } },
                        label = { Text("低余额提醒") },
                        placeholder = { Text("如 10") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            if (platform == QuotaPlatformType.COMMAND_CODE_GOAT) {
                OutlinedTextField(
                    value = thresholdInput,
                    onValueChange = { thresholdInput = it.filter { ch -> ch.isDigit() || ch == '.' } },
                    label = { Text("低剩余额度提醒（USD，可选）") },
                    placeholder = { Text("如 5") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            if (platform != QuotaPlatformType.OPENCODE_GO) {
                OutlinedTextField(
                    value = referenceBudgetInput,
                    onValueChange = { referenceBudgetInput = it.filter { ch -> ch.isDigit() || ch == '.' } },
                    label = { Text("参考总额度/预算（用于进度条满格比例，可选）") },
                    placeholder = { Text("如 100") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            if (!platform.supportsApiKey || platform == QuotaPlatformType.OPENCODE_GO) {
                OutlinedTextField(
                    value = manualBalanceInput,
                    onValueChange = { manualBalanceInput = it.filter { ch -> ch.isDigit() || ch == '.' } },
                    label = {
                        Text(
                            if (platform == QuotaPlatformType.OPENCODE_GO) {
                                "降级备用余额记录（可选）"
                            } else {
                                "当前手工余额记录"
                            },
                        )
                    },
                    placeholder = { Text("例如 18.50") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            OutlinedTextField(
                value = modelsEndpointInput,
                onValueChange = { modelsEndpointInput = it },
                label = { Text("OpenAI 兼容 /models 接口地址（用于发现新模型）") },
                placeholder = { Text(platform.defaultModelsEndpoint.ifBlank { "https://api.deepseek.com/models" }) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = consoleUrlInput,
                onValueChange = { consoleUrlInput = it },
                label = { Text("控制台网址（用于一键核对）") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            if (platform == QuotaPlatformType.COMMAND_CODE_GOAT) {
                OutlinedButton(
                    onClick = { showAdvancedEndpoints = !showAdvancedEndpoints },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(if (showAdvancedEndpoints) "收起高级端点路径微调" else "高级端点路径微调（防上游接口变更）")
                }
                AnimatedVisibility(visible = showAdvancedEndpoints) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            text = "所有 Command Code 请求均强制 HTTPS 且显式附带 User-Agent: cli；若上游路径变动可在此直接调整。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        OutlinedTextField(
                            value = apiBaseUrlInput,
                            onValueChange = { apiBaseUrlInput = it },
                            label = { Text("Base URL（强制 HTTPS）") },
                            placeholder = { Text(CommandCodeGoatQuotaProvider.DEFAULT_BASE_URL) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = creditsPathInput,
                            onValueChange = { creditsPathInput = it },
                            label = { Text("额度与窗口路径") },
                            placeholder = { Text(CommandCodeGoatQuotaProvider.DEFAULT_CREDITS_PATH) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = usageSummaryPathInput,
                            onValueChange = { usageSummaryPathInput = it },
                            label = { Text("当期消耗汇总路径") },
                            placeholder = { Text(CommandCodeGoatQuotaProvider.DEFAULT_USAGE_SUMMARY_PATH) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = subscriptionsPathInput,
                            onValueChange = { subscriptionsPathInput = it },
                            label = { Text("订阅档位与重置路径") },
                            placeholder = { Text(CommandCodeGoatQuotaProvider.DEFAULT_SUBSCRIPTIONS_PATH) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }

            if (platform == QuotaPlatformType.CUSTOM_MANUAL) {
                OutlinedTextField(
                    value = notesInput,
                    onValueChange = { notesInput = it },
                    label = { Text("备注（如订阅续费日 / 套餐说明）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            HorizontalDivider()

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (onDelete != null) {
                    OutlinedButton(onClick = onDelete) {
                        HajimiIcon(Icons.Rounded.DeleteOutline, contentDescription = "删除")
                    }
                }
                Button(
                    onClick = {
                        testing = true
                        val draft = (initial ?: QuotaAccountConfig(
                            platform = platform,
                            displayName = displayName.trim().ifBlank { platform.displayTitle },
                        )).copy(
                            platform = platform,
                            displayName = displayName.trim().ifBlank { platform.displayTitle },
                            apiKey = apiKey.trim(),
                            enabled = enabled,
                            currency = currency,
                            manualBalance = manualBalanceInput.toDoubleOrNull(),
                            referenceBudget = referenceBudgetInput.toDoubleOrNull(),
                            lowBalanceThreshold = thresholdInput.toDoubleOrNull(),
                            highUsagePercentThreshold = (highPercentInput.toIntOrNull() ?: 85).coerceIn(50, 100),
                            customConsoleUrl = consoleUrlInput.trim(),
                            customModelsEndpoint = modelsEndpointInput.trim(),
                            customApiBaseUrl = if (platform == QuotaPlatformType.COMMAND_CODE_GOAT) apiBaseUrlInput.trim() else "",
                            customCreditsPath = if (platform == QuotaPlatformType.COMMAND_CODE_GOAT) creditsPathInput.trim() else "",
                            customUsageSummaryPath = if (platform == QuotaPlatformType.COMMAND_CODE_GOAT) usageSummaryPathInput.trim() else "",
                            customSubscriptionsPath = if (platform == QuotaPlatformType.COMMAND_CODE_GOAT) subscriptionsPathInput.trim() else "",
                            notes = notesInput.trim(),
                        )
                        onSave(draft)
                    },
                    enabled = !testing && (
                        (platform != QuotaPlatformType.DEEPSEEK_OFFICIAL && platform != QuotaPlatformType.COMMAND_CODE_GOAT) ||
                            apiKey.isNotBlank()
                        ),
                    modifier = Modifier.weight(1f),
                ) {
                    Text(if (testing) "校验并保存中..." else if (platform.supportsApiKey) "测试连接并保存" else "保存平台记录")
                }
            }

            Spacer(Modifier.height(20.dp))
        }
    }
}
