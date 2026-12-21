package com.starrim.andriodhajimi.core.state

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * FLAG_SECURE 作用域：默认关闭，仅在用户手动开启隐私开关后保护敏感页。
 * 保证「外观 / 状态栏设置页默认不被整页变黑」。
 */
class PrivacyWindowPolicyTest {

    @Test
    fun privacyProtectionDefaultsToDisabled() {
        assertFalse(HeartVisualConfig().privacyScreenProtectionEnabled)
        assertFalse(HeartVisualConfig().privacySecureRumiTabEnabled)
    }

    @Test
    fun defaultConfigNeverAppliesFlagSecureToAnySettingsPage() {
        val config = HeartVisualConfig()
        for (inSettings in listOf(true, false)) {
            for (onRumi in listOf(true, false)) {
                assertFalse(
                    "默认配置下不得对整个设置页开启 FLAG_SECURE（inSettings=$inSettings, onRumi=$onRumi）",
                    PrivacyWindowPolicy.shouldSecure(
                        privacyScreenProtectionEnabled = config.privacyScreenProtectionEnabled,
                        inSettings = inSettings,
                        onRumiTab = onRumi,
                        secureRumiTabEnabled = config.privacySecureRumiTabEnabled,
                        sensitiveDialogOpen = false,
                    ),
                )
            }
        }
    }

    @Test
    fun manualOptInSecuresSettingsAndOptionallyRumiTab() {
        assertTrue(
            PrivacyWindowPolicy.shouldSecure(
                privacyScreenProtectionEnabled = true,
                inSettings = true,
                onRumiTab = false,
                secureRumiTabEnabled = false,
                sensitiveDialogOpen = false,
            ),
        )
        assertFalse(
            "未勾选如蜜防截屏时，如蜜页必须可正常截屏",
            PrivacyWindowPolicy.shouldSecure(
                privacyScreenProtectionEnabled = true,
                inSettings = false,
                onRumiTab = true,
                secureRumiTabEnabled = false,
                sensitiveDialogOpen = false,
            ),
        )
        assertTrue(
            PrivacyWindowPolicy.shouldSecure(
                privacyScreenProtectionEnabled = true,
                inSettings = false,
                onRumiTab = true,
                secureRumiTabEnabled = true,
                sensitiveDialogOpen = false,
            ),
        )
    }

    @Test
    fun sensitiveKeyDialogIsAlwaysSecuredEvenWhenToggleOff() {
        assertTrue(
            PrivacyWindowPolicy.shouldSecure(
                privacyScreenProtectionEnabled = false,
                inSettings = false,
                onRumiTab = false,
                secureRumiTabEnabled = false,
                sensitiveDialogOpen = true,
            ),
        )
    }

    @Test
    fun recentsVeilFollowsManualToggleAndFocusOnly() {
        assertFalse(
            PrivacyWindowPolicy.shouldShowRecentsVeil(
                privacyScreenProtectionEnabled = false,
                windowFocused = false,
                inSettings = true,
                onRumiTab = true,
            ),
        )
        assertFalse(
            PrivacyWindowPolicy.shouldShowRecentsVeil(
                privacyScreenProtectionEnabled = true,
                windowFocused = true,
                inSettings = true,
                onRumiTab = false,
            ),
        )
        assertTrue(
            PrivacyWindowPolicy.shouldShowRecentsVeil(
                privacyScreenProtectionEnabled = true,
                windowFocused = false,
                inSettings = true,
                onRumiTab = false,
            ),
        )
    }
}
