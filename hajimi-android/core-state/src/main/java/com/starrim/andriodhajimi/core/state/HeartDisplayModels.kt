package com.starrim.andriodhajimi.core.state

/**
 * 手机当前所处的屏幕形态，是红心显示决策的唯一场景输入。
 *
 * - [AOD]              息屏 AOD（屏幕进入 DOZE / 全景息屏）
 * - [LOCKSCREEN]       亮屏锁屏（屏幕点亮但仍处于钥匙锁屏）
 * - [UNLOCKED_NORMAL]  已解锁，竖屏且状态栏可见
 * - [UNLOCKED_HIDDEN]  已解锁，但处于横屏 / 全屏 / 沉浸态 / 状态栏被隐藏
 */
enum class ScreenMode {
    AOD,
    LOCKSCREEN,
    UNLOCKED_NORMAL,
    UNLOCKED_HIDDEN,
}

object ScreenModeResolver {

    /**
     * 纯函数形式的场景判定，方便 JVM 单测覆盖全部组合。
     *
     * @param keyguardLocked 系统 KeyguardManager.isKeyguardLocked 实时值
     * @param aodVisible     屏幕处于 AOD / DOZE 状态
     * @param landscape      当前为横屏
     * @param statusBarHidden 状态栏不可见（沉浸式全屏 / 状态栏被隐藏）
     */
    fun resolve(
        keyguardLocked: Boolean,
        aodVisible: Boolean,
        landscape: Boolean,
        statusBarHidden: Boolean,
    ): ScreenMode {
        if (aodVisible) return ScreenMode.AOD
        if (keyguardLocked) return ScreenMode.LOCKSCREEN
        return if (landscape || statusBarHidden) ScreenMode.UNLOCKED_HIDDEN else ScreenMode.UNLOCKED_NORMAL
    }
}

/** 守护健康度：由 [HeartGuardSourceMode] 与各守护节点综合判定后得出。 */
enum class GuardHealth {
    ONLINE,
    OFFLINE,
}

/** 红心守护源模式。 */
enum class HeartGuardSourceMode {
    /** 仅本机 PC */
    PC_ONLY,

    /** 仅 VPS 服务任务 */
    VPS_ONLY,

    /** 联合守护：PC + 指定 VPS 任务 */
    COMBINED;

    companion object {
        val DEFAULT: HeartGuardSourceMode = PC_ONLY

        fun fromName(raw: String?): HeartGuardSourceMode {
            return runCatching { valueOf(raw.orEmpty()) }.getOrDefault(DEFAULT)
        }
    }
}

/**
 * 锁屏浮层（无障碍浮层 / 静态锁屏壁纸）的显示决策。
 * [staticOnly] 为 true 时表示必须使用静态描画且严禁任何动画。
 */
enum class LockHeartRenderMode {
    HIDDEN,
    STATIC_ALIVE,
    STATIC_BROKEN,
    DYNAMIC_ALIVE,
    STATIC_BROKEN_DIMMED,
    STATIC_ALIVE_DIMMED,
}

/** 状态栏悬浮红心的显示决策。 */
enum class StatusBarHeartRenderMode {
    HIDDEN,
    DYNAMIC_ALIVE,
    STATIC_BROKEN,
}

/**
 * 红心显示的单一决策出口。锁屏浮层、状态栏悬浮红心、静态锁屏壁纸三处渲染都必须只读这一份结果。
 */
data class HeartDisplayState(
    val screenMode: ScreenMode,
    val health: GuardHealth,
    val lockLayer: LockHeartRenderMode,
    val statusBarLayer: StatusBarHeartRenderMode,
    val lockVisible: Boolean,
    val statusBarVisible: Boolean,
    val lockAnimating: Boolean,
    val statusBarAnimating: Boolean,
    val lockAlpha: Float,
    val statusBarAlpha: Float,
    val reason: String,
    // 五态语义脉搏默认 CALM，保证所有既有具名构造与单测零改动兼容
    val pulseSemantics: PulseSemantics = PulseSemantics.CALM,
) {
    /** 任意一层处于动画态时需要保持帧循环，否则必须完全静止。 */
    val anyAnimating: Boolean get() = lockAnimating || statusBarAnimating

    /** 完全隐藏（锁屏层与状态栏层均不可见），此时必须 cancel 全部动画并暂停帧循环。 */
    val fullyHidden: Boolean get() = !lockVisible && !statusBarVisible

    val isOnline: Boolean get() = health == GuardHealth.ONLINE
}

/**
 * 首页红心卡片的真实文案出口：在线态才允许出现「跳动 / BPM」，
 * 离线态（灰裂、动画停止省电）绝不显示跳动或心率数字。
 *
 * 纯 Kotlin 实现，JVM 单测可直接断言离线态不输出动画与 BPM。
 */
object HeartHomeSummary {

    const val OFFLINE_CAPTION = "离线静态灰心 | 动画已停止省电"

    val DEFAULT_STATUS_BAR_SUMMARY = "状态栏悬浮跳动"

    fun animates(health: GuardHealth): Boolean = health == GuardHealth.ONLINE

    fun bpmFor(health: GuardHealth, bpm: Int): Int? =
        if (animates(health)) bpm.coerceIn(45, 130) else null

    /** 状态胶囊文案。 */
    fun chipText(health: GuardHealth): String =
        if (health == GuardHealth.ONLINE) "心跳守护中" else "红心已灰裂"

    /**
     * 卡片副标题：
     * - 在线：`亮屏跳动预览 | 状态栏悬浮跳动 | 92 BPM`
     * - 在线且预览切到息屏：`息屏静息预览 | ... | BPM`
     * - 离线：固定 `离线静态灰心 | 动画已停止省电`，不出现任何跳动与心率
     */
    fun caption(
        health: GuardHealth,
        previewPaused: Boolean,
        statusBarSummary: String,
        bpm: Int,
    ): String {
        if (!animates(health)) return OFFLINE_CAPTION
        val modeLabel = if (previewPaused) "息屏静息预览" else "亮屏跳动预览"
        val statusBar = statusBarSummary.ifBlank { DEFAULT_STATUS_BAR_SUMMARY }
        val safeBpm = bpm.coerceIn(45, 130)
        return "$modeLabel | $statusBar | $safeBpm BPM"
    }

    /** 红心卡片右侧一行摘要，避免窄栏折行并与下方 PC 卡片重复。 */
    fun briefLine(detail: HeartGuardDetail, health: GuardHealth): String {
        val pcNode = detail.nodes.firstOrNull { it.kind == "PC" }
        val vpsNodes = detail.nodes.filter { it.kind == "VPS" }
        val vpsOnline = vpsNodes.count { it.online }
        val pcOnline = pcNode?.online == true

        if (health != GuardHealth.ONLINE) {
            return when {
                vpsNodes.isNotEmpty() && pcNode != null && !pcOnline && vpsOnline > 0 ->
                    "电脑离线，点此展开守护明细"
                vpsNodes.isNotEmpty() && vpsOnline == 0 -> "VPS 服务离线，点此展开守护明细"
                else -> "电脑离线，点此展开守护明细"
            }
        }
        return when {
            pcOnline && vpsNodes.isNotEmpty() -> "联合守护：PC 在线 / VPS $vpsOnline 项正常"
            pcOnline -> "电脑在线，点此展开守护明细"
            vpsNodes.isNotEmpty() -> "VPS 守护：$vpsOnline 项正常"
            else -> "尚未配置守护节点，点此展开明细"
        }
    }
}

/** 解锁过渡时序，与 [HeartOverlayCoordinator] 的 65ms / 170ms / 120ms 时序保持一致。 */
object HeartTransitionTiming {
    const val LOCK_EXIT_MS = 170L
    const val STATUS_BAR_ENTER_DELAY_MS = 65L
    const val STATUS_BAR_ENTER_DURATION_MS = 120L

    /** 解锁全链路耗时上限必须 ≤ 200ms。 */
    const val UNLOCK_TOTAL_MS = LOCK_EXIT_MS

    /** 在线 ↔ 离线切换防抖窗口，避免重连探测抖动导致红心/灰心反复闪烁。 */
    const val HEALTH_DEBOUNCE_MS = 1_800L
}

/**
 * 屏幕形态 + 守护健康度 -> 红心显示状态的真值表实现。
 *
 * 该对象不依赖任何 Android API，可在 JVM 单元测试中完整覆盖 7 种场景。
 */
object HeartDisplayStateMachine {

    fun decide(screenMode: ScreenMode, health: GuardHealth): HeartDisplayState {
        val online = health == GuardHealth.ONLINE
        return when (screenMode) {
            ScreenMode.AOD -> if (online) {
                HeartDisplayState(
                    screenMode = screenMode,
                    health = health,
                    lockLayer = LockHeartRenderMode.STATIC_ALIVE_DIMMED,
                    statusBarLayer = StatusBarHeartRenderMode.HIDDEN,
                    lockVisible = true,
                    statusBarVisible = false,
                    lockAnimating = false,
                    statusBarAnimating = false,
                    lockAlpha = AOD_LOCK_ALPHA,
                    statusBarAlpha = 0f,
                    reason = "息屏 AOD 在线：锁屏静态大红心（低功耗），状态栏红心强制隐藏",
                )
            } else {
                HeartDisplayState(
                    screenMode = screenMode,
                    health = health,
                    lockLayer = LockHeartRenderMode.STATIC_BROKEN_DIMMED,
                    statusBarLayer = StatusBarHeartRenderMode.HIDDEN,
                    lockVisible = true,
                    statusBarVisible = false,
                    lockAnimating = false,
                    statusBarAnimating = false,
                    lockAlpha = AOD_LOCK_ALPHA,
                    statusBarAlpha = 0f,
                    reason = "息屏 AOD 离线：锁屏静态灰心（无动画），状态栏红心强制隐藏",
                )
            }

            ScreenMode.LOCKSCREEN -> if (online) {
                HeartDisplayState(
                    screenMode = screenMode,
                    health = health,
                    lockLayer = LockHeartRenderMode.DYNAMIC_ALIVE,
                    statusBarLayer = StatusBarHeartRenderMode.HIDDEN,
                    lockVisible = true,
                    statusBarVisible = false,
                    lockAnimating = true,
                    statusBarAnimating = false,
                    lockAlpha = 1f,
                    statusBarAlpha = 0f,
                    reason = "亮屏锁屏在线：锁屏大红心跳动，状态栏红心强制隐藏",
                )
            } else {
                HeartDisplayState(
                    screenMode = screenMode,
                    health = health,
                    lockLayer = LockHeartRenderMode.STATIC_BROKEN,
                    statusBarLayer = StatusBarHeartRenderMode.HIDDEN,
                    lockVisible = true,
                    statusBarVisible = false,
                    lockAnimating = false,
                    statusBarAnimating = false,
                    lockAlpha = 1f,
                    statusBarAlpha = 0f,
                    reason = "亮屏锁屏离线：锁屏灰心彻底静止（不闪烁），状态栏红心强制隐藏",
                )
            }

            ScreenMode.UNLOCKED_NORMAL -> if (online) {
                HeartDisplayState(
                    screenMode = screenMode,
                    health = health,
                    lockLayer = LockHeartRenderMode.HIDDEN,
                    statusBarLayer = StatusBarHeartRenderMode.DYNAMIC_ALIVE,
                    lockVisible = false,
                    statusBarVisible = true,
                    lockAnimating = false,
                    statusBarAnimating = true,
                    lockAlpha = 0f,
                    statusBarAlpha = 1f,
                    reason = "已解锁竖屏在线：锁屏层强制隐藏，状态栏红心轻微跳动",
                )
            } else {
                HeartDisplayState(
                    screenMode = screenMode,
                    health = health,
                    lockLayer = LockHeartRenderMode.HIDDEN,
                    statusBarLayer = StatusBarHeartRenderMode.STATIC_BROKEN,
                    lockVisible = false,
                    statusBarVisible = true,
                    lockAnimating = false,
                    statusBarAnimating = false,
                    lockAlpha = 0f,
                    statusBarAlpha = 1f,
                    reason = "已解锁竖屏离线：状态栏灰心彻底静止（不闪烁）",
                )
            }

            ScreenMode.UNLOCKED_HIDDEN -> HeartDisplayState(
                screenMode = screenMode,
                health = health,
                lockLayer = LockHeartRenderMode.HIDDEN,
                statusBarLayer = StatusBarHeartRenderMode.HIDDEN,
                lockVisible = false,
                statusBarVisible = false,
                lockAnimating = false,
                statusBarAnimating = false,
                lockAlpha = 0f,
                statusBarAlpha = 0f,
                reason = "横屏或全屏沉浸态：锁屏层与状态栏红心全部强制隐藏并暂停动画",
            )
        }
    }

    const val AOD_LOCK_ALPHA = 0.78f
}
