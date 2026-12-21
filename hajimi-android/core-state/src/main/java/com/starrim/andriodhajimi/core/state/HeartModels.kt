package com.starrim.andriodhajimi.core.state

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

enum class HeartStatus {
    ALIVE,
    BROKEN,
}

enum class ManualOverride {
    NONE,
    FORCE_ALIVE,
    FORCE_BROKEN,
}

enum class StatusBarHeartMode {
    FLOATING_OVERLAY,
    NOTIFICATION_ICON,
    OFF,
}

enum class ConnectionPhase {
    IDLE,
    CONNECTING,
    CONNECTED,
    DISCONNECTED,
    AUTH_ERROR,
}

@Serializable
data class WatchedProcessInfo(
    val name: String,
    val alive: Boolean,
    @SerialName("pid_count")
    val pidCount: Int = 0,
)

data class HeartVisualConfig(
    val verticalOffsetPercent: Float = 0.84f,
    val heartScale: Float = 1.0f,
    val bpm: Int = 72,
    val vibrateOnBreak: Boolean = true,
    val staticFallbackEnabled: Boolean = false,
    val backgroundImagePath: String? = null,
    val backgroundDimAlpha: Float = 0.38f,
    val gracePeriodSec: Int = 15,
    val manualOverride: ManualOverride = ManualOverride.NONE,
    val screenOffMonitorEnabled: Boolean = true,
    val screenOffProbeIntervalSec: Int = 30,
    val wakeBriefOnAodChange: Boolean = false,
    val statusBarHeartMode: StatusBarHeartMode = StatusBarHeartMode.FLOATING_OVERLAY,
    val statusBarOffsetXdp: Int = 0,
    val statusBarOffsetYdp: Int = 0,
    // 横屏/全屏自动隐藏默认开启，避免沉浸式场景残留悬浮红心
    val statusBarHideInLandscape: Boolean = true,
    // 防截屏默认关闭：外观与状态栏设置页必须正常可见，由用户在安全设置中主动开启
    val privacyScreenProtectionEnabled: Boolean = false,
    val privacySecureRumiTabEnabled: Boolean = false,
    // 红心守护源：PC / VPS / 联合守护
    val guardSourceMode: HeartGuardSourceMode = HeartGuardSourceMode.DEFAULT,
    // 联合守护或仅 VPS 时，绑定的 VPS 节点 ID（对应 VpsNodeConfig.id）
    val guardVpsNodeIds: List<String> = emptyList(),
    // 全屏 / 沉浸态也自动隐藏红心（默认开启）
    val hideHeartInFullscreen: Boolean = true,
)

/** 守护明细中的单个节点状态。 */
@Serializable
data class HeartGuardNodeState(
    val id: String,
    val label: String,
    val kind: String, // PC / VPS / PROCESS
    val online: Boolean,
    val detail: String = "",
    val latencyMs: Int? = null,
    val uptimeSec: Long = 0L,
)

/** 首页状态条展开后展示的守护明细。 */
data class HeartGuardDetail(
    val health: GuardHealth = GuardHealth.ONLINE,
    val summary: String = "尚未配置守护节点",
    val offlineItems: List<String> = emptyList(),
    val nodes: List<HeartGuardNodeState> = emptyList(),
    val debouncing: Boolean = false,
)

data class PcConnectionConfig(
    val enabled: Boolean = false,
    val host: String = "",
    val port: Int = 8765,
    val token: String = "",
    val deviceName: String = "",
    val useTls: Boolean = false,
    val certFingerprint: String = "",
)

data class PcLiveState(
    val phase: ConnectionPhase = ConnectionPhase.IDLE,
    val hostName: String = "",
    val cpuPercent: Float = 0f,
    val memoryPercent: Float = 0f,
    val watchedProcesses: List<WatchedProcessInfo> = emptyList(),
    val uptimeSec: Long = 0L,
    val allHealthy: Boolean = true,
    val lastHealthyReason: String = "未配对电脑，点击下方扫码即可完成连接",
    val lastHeartbeatAtMillis: Long = 0L,
    val lastError: String? = null,
    val isScreenOff: Boolean = false,
    val latencyMs: Int? = null,
    // 服务端下发的五态语义脉搏，null 表示沿用本机判定，旧调用方零破坏
    val pulseState: PulseSemantics? = null,
)

/**
 * 守护源聚合快照：由 PC 实时状态与 VPS 探针结果共同喂给 [HeartStateEvaluator]。
 *
 * @param vpsReachable VPS 探针是否可达（null 表示该 VPS 未配置）
 * @param vpsServices 已绑定 VPS 的服务存活明细（id/label/alive）
 */
data class VpsGuardSnapshot(
    val nodeId: String = "",
    val nodeLabel: String = "",
    val reachable: Boolean = false,
    val latencyMs: Int? = null,
    val uptimeSec: Long = 0L,
    val services: List<HeartGuardNodeState> = emptyList(),
    val checkedAtMillis: Long = 0L,
)

data class HeartEvaluation(
    val status: HeartStatus,
    val reason: String,
    val isManualOverride: Boolean = false,
)

/**
 * 红心垂直位置与贴底策略的唯一常量出口。
 *
 * 第七轮起放宽到 `0.10f..0.99f`：允许红心一路下移到屏幕最底端，彻底避开屏下指纹圆环。
 * `< 96%` 区间保持精确线性映射（`screenHeight * percent`），且结果不超过 `maxSafeCy`；
 * `96%..99%` 区间平滑过渡到 `screenH - bottomMargin`，只保留像素心形自身半高
 * （约 `baseWidth * 0.52f`）的底边裁切余量，保证 97%~99% 能真正贴底而不被钳回旧范围。
 */
object HeartLayoutLimits {
    const val MIN_VERTICAL_OFFSET = 0.10f
    const val MAX_VERTICAL_OFFSET = 0.99f

    /** 进入贴底下探区间的起点（96%）。 */
    const val BOTTOM_TIGHT_START = 0.96f

    /** 像素心形自身半高相对 baseWidth 的比例。 */
    const val HEART_BOTTOM_HALF_RATIO = 0.52f

    fun clampVerticalOffset(percent: Float): Float =
        percent.coerceIn(MIN_VERTICAL_OFFSET, MAX_VERTICAL_OFFSET)

    fun isBottomTight(percent: Float): Boolean = clampVerticalOffset(percent) >= BOTTOM_TIGHT_START

    /**
     * 计算红心中心点所在的 Y 像素。
     *
     * 常规区间（< 96%）：直接 `screenHeight * percent`，完整保留用户选择，
     * 但以 `maxSafeCy`（屏幕底边 - 心形自身半高）作为安全上界。
     * 贴底区间（96%~99%）：从「96% 原始位置（受 maxSafeCy 约束）」平滑过渡到
     * `maxSafeCy`，因此 96% / 97% / 98% / 99% 严格单调下探，99% 真正贴到屏幕最底端，
     * 完整避开屏下指纹圆环，且绝不会被旧范围钳回或裁切底边。
     */
    fun resolveCenterY(screenHeight: Int, percent: Float, baseWidth: Float): Float {
        val safeH = screenHeight.coerceAtLeast(1)
        val clamped = clampVerticalOffset(percent)
        val rawCy = safeH * clamped
        val bottomMargin = (baseWidth * HEART_BOTTOM_HALF_RATIO).coerceAtLeast(1f)
        val maxSafeCy = (safeH - bottomMargin).coerceAtLeast(safeH * MIN_VERTICAL_OFFSET)
        if (!isBottomTight(clamped)) return rawCy.coerceAtMost(maxSafeCy)

        val startCy = minOf(safeH * BOTTOM_TIGHT_START, maxSafeCy)
        val progress = ((clamped - BOTTOM_TIGHT_START) / (MAX_VERTICAL_OFFSET - BOTTOM_TIGHT_START))
            .coerceIn(0f, 1f)
        return startCy + (maxSafeCy - startCy) * progress
    }
}
