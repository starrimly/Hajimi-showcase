package com.starrim.andriodhajimi

import com.starrim.andriodhajimi.ui.HajimiIcon
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.starrim.andriodhajimi.feature.pclink.StatusPageCard
import com.starrim.andriodhajimi.ui.hajimiNavColors
import com.starrim.andriodhajimi.ui.theme.hajimiStatusColors
import com.starrim.andriodhajimi.ui.theme.HajimiCorners
import com.starrim.andriodhajimi.core.state.HajimiStateRepository
import com.starrim.andriodhajimi.core.state.HeartStatus
import com.starrim.andriodhajimi.core.state.PulseSemantics
import kotlinx.coroutines.launch

@Composable
fun WatchHomeScreen(
    repository: HajimiStateRepository,
    onOpenSettings: () -> Unit,
    pcConnectionCard: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    footerContent: @Composable () -> Unit = {},
) {
    val visualConfig by repository.visualConfig.collectAsState()
    val evaluation by repository.heartEvaluation.collectAsState()
    val pulse by repository.pulseEvaluation.collectAsState()

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        SentinelSituationCard(
            repository = repository,
            semantics = pulse.semantics,
            reason = pulse.reason,
            broken = evaluation.status == HeartStatus.BROKEN,
            privacyShieldEnabled = visualConfig.privacyScreenProtectionEnabled,
            protectRumi = visualConfig.privacySecureRumiTabEnabled,
            onOpenSettings = onOpenSettings,
        )

        StatusPageCard()

        // PC / VPS 设备中枢卡片，由外壳注入，保持首页与额度域解耦。
        pcConnectionCard()

        // AI 额度摘要与常驻告警入口，由外壳注入。
        footerContent()
    }
}

@Composable
private fun SentinelSituationCard(
    repository: HajimiStateRepository,
    semantics: PulseSemantics,
    reason: String,
    broken: Boolean,
    privacyShieldEnabled: Boolean,
    protectRumi: Boolean,
    onOpenSettings: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val status = hajimiStatusColors()
    val accent = when (semantics) {
        PulseSemantics.CALM -> status.online
        PulseSemantics.ACTIVE -> hajimiNavColors().shieldBlue
        PulseSemantics.READY -> hajimiNavColors().hubPurple
        PulseSemantics.WARNING -> status.warning
        PulseSemantics.CRITICAL -> status.critical
    }
    Surface(
        shape = HajimiCorners.MainCard,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(horizontal = 18.dp, vertical = 12.dp)) {
            Column(Modifier.fillMaxWidth().clickable(onClickLabel = "打开哨塔设置", onClick = onOpenSettings)) {
                Text(semantics.label, color = accent, fontWeight = FontWeight.SemiBold,
                    style = MaterialTheme.typography.titleLarge)
                Text(reason.ifBlank { if (broken) "请检查设备连接" else "暂无待处理事项" },
                    color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(top = 4.dp, bottom = 12.dp))
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                HajimiIcon(Icons.Rounded.Shield, null, Modifier.size(22.dp), tint = hajimiNavColors().shieldBlue)
                Column(Modifier.weight(1f)) {
                    Text("隐私护盾", style = MaterialTheme.typography.titleSmall)
                    Text(when {
                        !privacyShieldEnabled -> "允许截屏"
                        protectRumi -> "设置和如蜜已禁止截屏"
                        else -> "设置已禁止截屏"
                    }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(checked = privacyShieldEnabled, onCheckedChange = { checked ->
                    scope.launch {
                        repository.updateVisualConfig { it.copy(privacyScreenProtectionEnabled = checked) }
                    }
                })
            }
        }
    }
}
