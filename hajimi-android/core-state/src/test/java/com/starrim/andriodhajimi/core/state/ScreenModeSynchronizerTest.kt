package com.starrim.andriodhajimi.core.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 第七轮：屏幕形态回灌（桌面解锁恢复跳动）与真实全屏判定。
 */
class ScreenModeSynchronizerTest {

    // 桌面 / 任意 App 内锁屏再解锁 ------------------------------------------------

    @Test
    fun userPresentOnLauncherRestoresUnlockedNormalEvenIfLandscapeFlagStale() {
        // 桌面解锁：屏幕亮着、未锁屏、竖屏，但此前残留了 statusBarHidden = true。
        val mode = ScreenModeSynchronizer.resolve(
            signals = ScreenModeSynchronizer.Signals(
                interactive = true,
                displayOn = true,
                dozing = false,
                keyguardLocked = false,
                landscape = false,
                statusBarHidden = true,
            ),
            forceUnlockedNormal = true,
        )
        assertEquals(ScreenMode.UNLOCKED_NORMAL, mode)
    }

    @Test
    fun userPresentInsideArbitraryAppAlsoRestoresUnlockedNormal() {
        for (hidden in listOf(false, true)) {
            val mode = ScreenModeSynchronizer.resolve(
                ScreenModeSynchronizer.Signals(
                    interactive = true,
                    displayOn = true,
                    keyguardLocked = false,
                    statusBarHidden = hidden,
                ),
                forceUnlockedNormal = true,
            )
            assertEquals("hidden=$hidden", ScreenMode.UNLOCKED_NORMAL, mode)
        }
    }

    @Test
    fun userPresentWhileStillLockedStaysLockscreen() {
        val mode = ScreenModeSynchronizer.resolve(
            ScreenModeSynchronizer.Signals(
                interactive = true,
                displayOn = true,
                keyguardLocked = true,
            ),
            forceUnlockedNormal = true,
        )
        assertEquals(ScreenMode.LOCKSCREEN, mode)
    }

    @Test
    fun forceUnlockedNormalNeverOverridesLandscape() {
        val mode = ScreenModeSynchronizer.resolve(
            ScreenModeSynchronizer.Signals(
                interactive = true,
                displayOn = true,
                keyguardLocked = false,
                landscape = true,
            ),
            forceUnlockedNormal = true,
        )
        assertEquals(ScreenMode.UNLOCKED_HIDDEN, mode)
    }

    @Test
    fun screenOffAlwaysBecomesAod() {
        for (interactive in listOf(true, false)) {
            for (displayOn in listOf(true, false)) {
                val mode = ScreenModeSynchronizer.resolve(
                    ScreenModeSynchronizer.Signals(
                        interactive = interactive,
                        displayOn = displayOn,
                        keyguardLocked = false,
                    ),
                )
                if (!interactive || !displayOn) {
                    assertEquals("interactive=$interactive on=$displayOn", ScreenMode.AOD, mode)
                }
            }
        }
    }

    @Test
    fun dozeStateBecomesAodEvenWhenInteractive() {
        val mode = ScreenModeSynchronizer.resolve(
            ScreenModeSynchronizer.Signals(
                interactive = true,
                displayOn = true,
                dozing = true,
                keyguardLocked = true,
            ),
        )
        assertEquals(ScreenMode.AOD, mode)
    }

    @Test
    fun brightLockedScreenBecomesLockscreen() {
        val mode = ScreenModeSynchronizer.resolve(
            ScreenModeSynchronizer.Signals(
                interactive = true,
                displayOn = true,
                dozing = false,
                keyguardLocked = true,
            ),
        )
        assertEquals(ScreenMode.LOCKSCREEN, mode)
    }

    @Test
    fun brightUnlockedPortraitBecomesUnlockedNormal() {
        val mode = ScreenModeSynchronizer.resolve(
            ScreenModeSynchronizer.Signals(
                interactive = true,
                displayOn = true,
                keyguardLocked = false,
                landscape = false,
                statusBarHidden = false,
            ),
        )
        assertEquals(ScreenMode.UNLOCKED_NORMAL, mode)
    }

    @Test
    fun brightUnlockedWithHiddenStatusBarBecomesUnlockedHidden() {
        val mode = ScreenModeSynchronizer.resolve(
            ScreenModeSynchronizer.Signals(
                interactive = true,
                displayOn = true,
                keyguardLocked = false,
                landscape = false,
                statusBarHidden = true,
            ),
        )
        assertEquals(ScreenMode.UNLOCKED_HIDDEN, mode)
    }

    // 真实全屏判定 ----------------------------------------------------------------

    @Test
    fun launcherPackageIsNeverTreatedAsFullscreen() {
        assertTrue(FullscreenStatusBarDetector.isLauncherOrSystemUi("com.miui.home"))
        assertTrue(FullscreenStatusBarDetector.isLauncherOrSystemUi("com.android.launcher3"))
        assertTrue(FullscreenStatusBarDetector.isLauncherOrSystemUi("com.android.systemui"))
        assertTrue(FullscreenStatusBarDetector.isLauncherOrSystemUi("com.oplus.keyguard"))
        assertTrue(FullscreenStatusBarDetector.isLauncherOrSystemUi("com.oplus.aod"))
        assertTrue(FullscreenStatusBarDetector.isLauncherOrSystemUi(""))
        assertFalse(FullscreenStatusBarDetector.isLauncherOrSystemUi("com.tencent.mm"))
    }

    @Test
    fun statusBarVisibleWindowListNeverHidesHeart() {
        val hidden = FullscreenStatusBarDetector.shouldTreatStatusBarHidden(
            keyguardLocked = false,
            foregroundPackage = "com.tencent.mm",
            hasTypeSystemWindow = true,
            foregroundTop = 0,
            foregroundHeight = 2400,
            screenHeight = 2400,
            landscape = false,
            autoHideInLandscape = true,
        )
        assertFalse("存在 TYPE_SYSTEM 状态栏窗口时必须保持可见", hidden)
    }

    @Test
    fun launcherForegroundInPortraitNeverHidesHeart() {
        val hidden = FullscreenStatusBarDetector.shouldTreatStatusBarHidden(
            keyguardLocked = false,
            foregroundPackage = "com.miui.home",
            hasTypeSystemWindow = false,
            foregroundTop = 0,
            foregroundHeight = 2400,
            screenHeight = 2400,
            landscape = false,
            autoHideInLandscape = true,
        )
        assertFalse("回到桌面必须立即恢复状态栏红心", hidden)
    }

    @Test
    fun genuineImmersiveAppIsDetectedAsFullscreen() {
        val hidden = FullscreenStatusBarDetector.shouldTreatStatusBarHidden(
            keyguardLocked = false,
            foregroundPackage = "com.example.videoplayer",
            hasTypeSystemWindow = false,
            foregroundTop = 0,
            foregroundHeight = 2400,
            screenHeight = 2400,
            landscape = false,
            autoHideInLandscape = true,
        )
        assertTrue(hidden)
    }

    @Test
    fun appWindowStartingBelowZeroTopIsNotFullscreen() {
        val hidden = FullscreenStatusBarDetector.shouldTreatStatusBarHidden(
            keyguardLocked = false,
            foregroundPackage = "com.example.normalapp",
            hasTypeSystemWindow = false,
            foregroundTop = 120,
            foregroundHeight = 2280,
            screenHeight = 2400,
            landscape = false,
            autoHideInLandscape = true,
        )
        assertFalse(hidden)
    }

    @Test
    fun partialHeightWindowIsNotFullscreen() {
        val hidden = FullscreenStatusBarDetector.shouldTreatStatusBarHidden(
            keyguardLocked = false,
            foregroundPackage = "com.example.splitscreen",
            hasTypeSystemWindow = false,
            foregroundTop = 0,
            foregroundHeight = 1000,
            screenHeight = 2400,
            landscape = false,
            autoHideInLandscape = true,
        )
        assertFalse(hidden)
    }

    @Test
    fun landscapeAutoHideIsHonoured() {
        val hidden = FullscreenStatusBarDetector.shouldTreatStatusBarHidden(
            keyguardLocked = false,
            foregroundPackage = "com.example.game",
            hasTypeSystemWindow = true,
            foregroundTop = 0,
            foregroundHeight = 1080,
            screenHeight = 1080,
            landscape = true,
            autoHideInLandscape = true,
        )
        assertTrue("横屏开启自动隐藏时直接隐藏", hidden)

        val notHidden = FullscreenStatusBarDetector.shouldTreatStatusBarHidden(
            keyguardLocked = false,
            foregroundPackage = "com.example.game",
            hasTypeSystemWindow = true,
            foregroundTop = 0,
            foregroundHeight = 1080,
            screenHeight = 1080,
            landscape = true,
            autoHideInLandscape = false,
        )
        assertFalse("关闭自动隐藏后横屏不得隐藏", notHidden)
    }

    @Test
    fun keyguardLockedNeverReportsFullscreen() {
        val hidden = FullscreenStatusBarDetector.shouldTreatStatusBarHidden(
            keyguardLocked = true,
            foregroundPackage = null,
            hasTypeSystemWindow = false,
            foregroundTop = 0,
            foregroundHeight = 2400,
            screenHeight = 2400,
            landscape = false,
            autoHideInLandscape = true,
        )
        assertFalse(hidden)
    }
}
