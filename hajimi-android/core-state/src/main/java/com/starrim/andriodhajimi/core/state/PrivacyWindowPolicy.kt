package com.starrim.andriodhajimi.core.state

/**
 * FLAG_SECURE 与多任务隐私遮罩的作用域判定。
 *
 * 设计红线：默认绝不对整个 Activity 或整个设置页开启防截屏，
 * 否则用户正常查看外观 / 状态栏设置时录屏与投屏会整块变黑。
 *
 * 只有两种情况允许开启：
 * 1. 用户在隐私设置中主动打开「敏感页防截屏与多任务遮盖」；
 * 2. 当前正展示需要查看 / 输入密钥的敏感弹窗。
 *
 * 该对象不依赖任何 Android API，JVM 单测可直接覆盖默认关闭与手动开启两类场景。
 */
object PrivacyWindowPolicy {

    fun shouldSecure(
        privacyScreenProtectionEnabled: Boolean,
        inSettings: Boolean,
        onRumiTab: Boolean,
        secureRumiTabEnabled: Boolean,
        sensitiveDialogOpen: Boolean,
    ): Boolean {
        if (sensitiveDialogOpen) return true
        if (!privacyScreenProtectionEnabled) return false
        if (inSettings) return true
        return secureRumiTabEnabled && onRumiTab
    }

    /** 多任务切换时的隐私遮罩：仅在用户开启隐私保护后才生效，与 FLAG_SECURE 解耦。 */
    fun shouldShowRecentsVeil(
        privacyScreenProtectionEnabled: Boolean,
        windowFocused: Boolean,
        inSettings: Boolean,
        onRumiTab: Boolean,
    ): Boolean {
        if (!privacyScreenProtectionEnabled) return false
        if (windowFocused) return false
        return inSettings || onRumiTab
    }
}
