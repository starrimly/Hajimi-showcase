package com.starrim.andriodhajimi.core.state

/**
 * 屏幕形态回灌策略（纯 Kotlin，方便 JVM 单测）。
 *
 * 状态栏红心控制器与无障碍浮层服务共用同一套判定，避免两处各自推断导致
 * 「桌面解锁后状态栏红心不跳动」或「小悬浮窗 Insets 误判全屏隐藏」。
 */
object ScreenModeSynchronizer {

    data class Signals(
        val interactive: Boolean = true,
        val displayOn: Boolean = true,
        /** 屏幕进入 DOZE / DOZE_SUSPEND（AOD / 全景息屏）。 */
        val dozing: Boolean = false,
        val keyguardLocked: Boolean = false,
        val landscape: Boolean = false,
        val statusBarHidden: Boolean = false,
    )

    /**
     * @param forceUnlockedNormal 收到 ACTION_USER_PRESENT 时置为 true：只要屏幕亮着、未锁屏且竖屏，
     *        立刻回灌 [ScreenMode.UNLOCKED_NORMAL]，清除陈旧的锁屏 / 全屏隐藏残留。
     */
    fun resolve(signals: Signals, forceUnlockedNormal: Boolean = false): ScreenMode {
        val bright = signals.interactive && signals.displayOn
        if (signals.dozing || !bright) return ScreenMode.AOD
        if (signals.keyguardLocked) return ScreenMode.LOCKSCREEN
        if (forceUnlockedNormal && !signals.landscape) return ScreenMode.UNLOCKED_NORMAL
        return if (signals.landscape || signals.statusBarHidden) {
            ScreenMode.UNLOCKED_HIDDEN
        } else {
            ScreenMode.UNLOCKED_NORMAL
        }
    }
}

/**
 * 真实全屏（状态栏被隐藏）判定。
 *
 * 不使用任何局部悬浮窗的 Insets（`fitInsetsTypes = 0` 的窗口永远读不到全局状态栏真实可见性），
 * 只依据无障碍窗口列表 + 前台包名 + 窗口几何信息。
 */
object FullscreenStatusBarDetector {

    private val LAUNCHER_KEYWORDS = listOf("launcher", "systemui", "keyguard", "aod")

    /** 常见桌面 / 系统 UI 包名后缀（如 `com.miui.home`、`com.coloros.home`）。 */
    private val HOME_SUFFIXES = listOf(".home", ".homescreen", ".launcher")

    fun isLauncherOrSystemUi(packageName: String?): Boolean {
        val pkg = packageName?.trim()?.lowercase().orEmpty()
        if (pkg.isBlank()) return true
        if (LAUNCHER_KEYWORDS.any { pkg.contains(it) }) return true
        return HOME_SUFFIXES.any { pkg.endsWith(it) }
    }

    /**
     * @param hasTypeSystemWindow 窗口列表中存在顶部状态栏 TYPE_SYSTEM 窗口
     * @param foregroundTop 前台应用窗口顶边（像素）
     * @param foregroundHeight 前台应用窗口高度（像素），未知可传 0
     * @param screenHeight 屏幕高度（像素）
     */
    fun shouldTreatStatusBarHidden(
        keyguardLocked: Boolean,
        foregroundPackage: String?,
        hasTypeSystemWindow: Boolean,
        foregroundTop: Int,
        foregroundHeight: Int,
        screenHeight: Int,
        landscape: Boolean,
        autoHideInLandscape: Boolean,
    ): Boolean {
        if (keyguardLocked) return false
        if (landscape && autoHideInLandscape) return true
        if (foregroundPackage.isNullOrBlank()) return false
        if (isLauncherOrSystemUi(foregroundPackage)) return false
        if (hasTypeSystemWindow) return false
        if (foregroundTop > 0) return false
        if (screenHeight > 0 && foregroundHeight > 0 && foregroundHeight < screenHeight * 0.9f) return false
        return true
    }
}
