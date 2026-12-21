package com.starrim.andriodhajimi.core.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 首页红心卡片文案真值表：离线静态灰心绝不输出动画与 BPM。
 */
class HeartDisplayStateMachineTest {

    // 7 种真值表场景 -------------------------------------------------------------

    @Test
    fun aodOnlineShowsStaticLockHeartAndForcesStatusBarHidden() {
        val state = HeartDisplayStateMachine.decide(ScreenMode.AOD, GuardHealth.ONLINE)

        assertTrue(state.lockVisible)
        assertFalse(state.statusBarVisible)
        assertFalse(state.lockAnimating)
        assertFalse(state.statusBarAnimating)
        assertEquals(LockHeartRenderMode.STATIC_ALIVE_DIMMED, state.lockLayer)
        assertEquals(StatusBarHeartRenderMode.HIDDEN, state.statusBarLayer)
        assertEquals(HeartDisplayStateMachine.AOD_LOCK_ALPHA, state.lockAlpha, 0.0001f)
        assertEquals(0f, state.statusBarAlpha, 0.0001f)
        assertFalse(state.anyAnimating)
    }

    @Test
    fun aodOfflineShowsStaticGreyHeartWithoutAnimation() {
        val state = HeartDisplayStateMachine.decide(ScreenMode.AOD, GuardHealth.OFFLINE)

        assertTrue(state.lockVisible)
        assertFalse(state.statusBarVisible)
        assertFalse(state.lockAnimating)
        assertFalse(state.statusBarAnimating)
        assertEquals(LockHeartRenderMode.STATIC_BROKEN_DIMMED, state.lockLayer)
        assertEquals(StatusBarHeartRenderMode.HIDDEN, state.statusBarLayer)
        assertFalse(state.anyAnimating)
    }

    @Test
    fun lockscreenOnlineShowsDynamicLockHeartOnly() {
        val state = HeartDisplayStateMachine.decide(ScreenMode.LOCKSCREEN, GuardHealth.ONLINE)

        assertTrue(state.lockVisible)
        assertFalse(state.statusBarVisible)
        assertTrue(state.lockAnimating)
        assertFalse(state.statusBarAnimating)
        assertEquals(LockHeartRenderMode.DYNAMIC_ALIVE, state.lockLayer)
        assertEquals(StatusBarHeartRenderMode.HIDDEN, state.statusBarLayer)
        assertEquals(1f, state.lockAlpha, 0.0001f)
    }

    @Test
    fun lockscreenOfflineShowsStaticGreyHeartWithoutFlicker() {
        val state = HeartDisplayStateMachine.decide(ScreenMode.LOCKSCREEN, GuardHealth.OFFLINE)

        assertTrue(state.lockVisible)
        assertFalse(state.statusBarVisible)
        assertEquals(LockHeartRenderMode.STATIC_BROKEN, state.lockLayer)
        assertEquals(StatusBarHeartRenderMode.HIDDEN, state.statusBarLayer)
        assertFalse(state.lockAnimating)
        assertFalse(state.statusBarAnimating)
        assertEquals(1f, state.lockAlpha, 0.0001f)
        assertFalse(state.anyAnimating)
    }

    @Test
    fun unlockedNormalOnlineHidesLockLayerAndAnimatesStatusBar() {
        val state = HeartDisplayStateMachine.decide(ScreenMode.UNLOCKED_NORMAL, GuardHealth.ONLINE)

        assertFalse(state.lockVisible)
        assertTrue(state.statusBarVisible)
        assertFalse(state.lockAnimating)
        assertTrue(state.statusBarAnimating)
        assertEquals(LockHeartRenderMode.HIDDEN, state.lockLayer)
        assertEquals(StatusBarHeartRenderMode.DYNAMIC_ALIVE, state.statusBarLayer)
        assertEquals(0f, state.lockAlpha, 0.0001f)
        assertEquals(1f, state.statusBarAlpha, 0.0001f)
    }

    @Test
    fun unlockedNormalOfflineShowsStaticGreyStatusBarHeart() {
        val state = HeartDisplayStateMachine.decide(ScreenMode.UNLOCKED_NORMAL, GuardHealth.OFFLINE)

        assertFalse(state.lockVisible)
        assertTrue(state.statusBarVisible)
        assertEquals(StatusBarHeartRenderMode.STATIC_BROKEN, state.statusBarLayer)
        assertFalse(state.statusBarAnimating)
        assertFalse(state.lockAnimating)
        assertEquals(1f, state.statusBarAlpha, 0.0001f)
        assertFalse(state.anyAnimating)
    }

    @Test
    fun unlockedHiddenForcesBothLayersHiddenAndPausesAnimationsForAnyHealth() {
        for (health in GuardHealth.entries) {
            val state = HeartDisplayStateMachine.decide(ScreenMode.UNLOCKED_HIDDEN, health)

            assertFalse("health=$health 必须隐藏锁屏层", state.lockVisible)
            assertFalse("health=$health 必须隐藏状态栏红心", state.statusBarVisible)
            assertFalse(state.lockAnimating)
            assertFalse(state.statusBarAnimating)
            assertTrue(state.fullyHidden)
            assertEquals(LockHeartRenderMode.HIDDEN, state.lockLayer)
            assertEquals(StatusBarHeartRenderMode.HIDDEN, state.statusBarLayer)
            assertEquals(0f, state.lockAlpha, 0.0001f)
            assertEquals(0f, state.statusBarAlpha, 0.0001f)
        }
    }

    // 首页卡片文案：离线态静态灰心 ------------------------------------------------

    @Test
    fun offlineCaptionNeverMentionsAnimationOrBpm() {
        val caption = HeartHomeSummary.caption(
            health = GuardHealth.OFFLINE,
            previewPaused = false,
            statusBarSummary = "状态栏悬浮跳动",
            bpm = 91,
        )

        assertEquals(HeartHomeSummary.OFFLINE_CAPTION, caption)
        assertEquals("离线静态灰心 | 动画已停止省电", caption)
        assertFalse("离线态不得出现跳动文案", caption.contains("跳动"))
        assertFalse("离线态不得出现 BPM", caption.contains("BPM"))
        assertFalse("离线态不得泄漏具体心率", caption.contains("91"))
    }

    @Test
    fun offlineCaptionIgnoresPreviewPauseState() {
        for (paused in listOf(false, true)) {
            val caption = HeartHomeSummary.caption(
                health = GuardHealth.OFFLINE,
                previewPaused = paused,
                statusBarSummary = "状态栏悬浮跳动",
                bpm = 72,
            )
            assertEquals(HeartHomeSummary.OFFLINE_CAPTION, caption)
        }
    }

    @Test
    fun onlineCaptionContainsModeStatusBarAndBpm() {
        val caption = HeartHomeSummary.caption(
            health = GuardHealth.ONLINE,
            previewPaused = false,
            statusBarSummary = "状态栏悬浮跳动",
            bpm = 91,
        )
        assertEquals("亮屏跳动预览 | 状态栏悬浮跳动 | 91 BPM", caption)

        val paused = HeartHomeSummary.caption(
            health = GuardHealth.ONLINE,
            previewPaused = true,
            statusBarSummary = "",
            bpm = 72,
        )
        assertEquals("息屏静息预览 | 状态栏悬浮跳动 | 72 BPM", paused)
    }

    @Test
    fun offlineStateMachineProducesNoAnimationForAnyScreenMode() {
        for (mode in ScreenMode.entries) {
            val state = HeartDisplayStateMachine.decide(mode, GuardHealth.OFFLINE)
            assertFalse("mode=$mode 离线态不得动画", state.anyAnimating)
        }
    }

    @Test
    fun bpmHelperRefusesToEmitHeartRateWhenOffline() {
        assertNull(HeartHomeSummary.bpmFor(GuardHealth.OFFLINE, 91))
        assertFalse(HeartHomeSummary.animates(GuardHealth.OFFLINE))
        assertEquals(91, HeartHomeSummary.bpmFor(GuardHealth.ONLINE, 91))
        assertTrue(HeartHomeSummary.animates(GuardHealth.ONLINE))
        // 越界值被夹紧，防止异常配置渲染出非物理心率
        assertEquals(130, HeartHomeSummary.bpmFor(GuardHealth.ONLINE, 999))
    }

    @Test
    fun chipTextReflectsRealHealthOnly() {
        assertEquals("红心已灰裂", HeartHomeSummary.chipText(GuardHealth.OFFLINE))
        assertEquals("心跳守护中", HeartHomeSummary.chipText(GuardHealth.ONLINE))
    }

    @Test
    fun briefLineShowsPcOfflineHintInsteadOfLongParagraph() {
        val detail = HeartGuardDetail(
            health = GuardHealth.OFFLINE,
            nodes = listOf(
                HeartGuardNodeState(id = "pc", label = "书房电脑", kind = "PC", online = false),
            ),
        )
        val line = HeartHomeSummary.briefLine(detail, GuardHealth.OFFLINE)
        assertEquals("电脑离线，点此展开守护明细", line)
        assertTrue(line.length <= 20)
    }

    @Test
    fun briefLineSummarisesCombinedGuardWithVpsCount() {
        val detail = HeartGuardDetail(
            health = GuardHealth.ONLINE,
            nodes = listOf(
                HeartGuardNodeState(id = "pc", label = "书房电脑", kind = "PC", online = true),
                HeartGuardNodeState(id = "vps:1", label = "代理", kind = "VPS", online = true),
                HeartGuardNodeState(id = "vps:2", label = "机器人", kind = "VPS", online = true),
            ),
        )
        val line = HeartHomeSummary.briefLine(detail, GuardHealth.ONLINE)
        assertEquals("联合守护：PC 在线 / VPS 2 项正常", line)
        assertFalse(line.contains("|"))
    }

    // 场景判定 -------------------------------------------------------------------

    @Test
    fun resolvesScreenModeFromKeyguardAodLandscapeAndInsetSignals() {
        assertEquals(
            ScreenMode.AOD,
            ScreenModeResolver.resolve(keyguardLocked = true, aodVisible = true, landscape = false, statusBarHidden = false),
        )
        assertEquals(
            ScreenMode.LOCKSCREEN,
            ScreenModeResolver.resolve(keyguardLocked = true, aodVisible = false, landscape = false, statusBarHidden = false),
        )
        assertEquals(
            ScreenMode.UNLOCKED_NORMAL,
            ScreenModeResolver.resolve(keyguardLocked = false, aodVisible = false, landscape = false, statusBarHidden = false),
        )
        assertEquals(
            ScreenMode.UNLOCKED_HIDDEN,
            ScreenModeResolver.resolve(keyguardLocked = false, aodVisible = false, landscape = true, statusBarHidden = false),
        )
        assertEquals(
            ScreenMode.UNLOCKED_HIDDEN,
            ScreenModeResolver.resolve(keyguardLocked = false, aodVisible = false, landscape = false, statusBarHidden = true),
        )
        // AOD 优先于横屏判定
        assertEquals(
            ScreenMode.AOD,
            ScreenModeResolver.resolve(keyguardLocked = true, aodVisible = true, landscape = true, statusBarHidden = true),
        )
    }

    @Test
    fun unlockTimingSpecStaysWithinTwoHundredMilliseconds() {
        assertTrue(HeartTransitionTiming.UNLOCK_TOTAL_MS <= 200L)
        assertTrue(HeartTransitionTiming.STATUS_BAR_ENTER_DELAY_MS < HeartTransitionTiming.LOCK_EXIT_MS)
        assertEquals(1_800L, HeartTransitionTiming.HEALTH_DEBOUNCE_MS)
    }

    // 1800ms 防抖 ----------------------------------------------------------------

    @Test
    fun debouncerSettlesFirstObservationImmediately() {
        val debouncer = GuardHealthDebouncer(1_800L)
        assertFalse(debouncer.initialized)
        assertEquals(GuardHealth.ONLINE, debouncer.submit(GuardHealth.ONLINE, nowMillis = 0L))
        assertTrue(debouncer.initialized)
        assertNull(debouncer.remainingDebounceMillis(0L))
    }

    @Test
    fun debouncerSuppressesOfflineFlickerWithinWindow() {
        val debouncer = GuardHealthDebouncer(1_800L)
        debouncer.submit(GuardHealth.ONLINE, nowMillis = 1_000L)

        // 探测抖动：立刻观测到离线，但不落盘
        assertEquals(GuardHealth.ONLINE, debouncer.submit(GuardHealth.OFFLINE, nowMillis = 1_100L))
        assertTrue(debouncer.hasPendingCandidate)
        assertEquals(1_800L, debouncer.remainingDebounceMillis(1_100L)!!)
        assertEquals(1_700L, debouncer.remainingDebounceMillis(1_200L)!!)
        assertEquals(GuardHealth.ONLINE, debouncer.tick(nowMillis = 2_000L))

        // 抖动恢复在线：候选被丢弃，不产生任何灰心闪烁
        assertEquals(GuardHealth.ONLINE, debouncer.submit(GuardHealth.ONLINE, nowMillis = 2_100L))
        assertFalse(debouncer.hasPendingCandidate)
        assertEquals(GuardHealth.ONLINE, debouncer.tick(nowMillis = 9_999L))
    }

    @Test
    fun debouncerCommitsOfflineOnlyAfterFullWindow() {
        val debouncer = GuardHealthDebouncer(1_800L)
        debouncer.submit(GuardHealth.ONLINE, nowMillis = 1_000L)

        assertEquals(GuardHealth.ONLINE, debouncer.submit(GuardHealth.OFFLINE, nowMillis = 2_000L))
        // 1799ms 仍在防抖窗口内
        assertEquals(GuardHealth.ONLINE, debouncer.tick(nowMillis = 3_799L))
        // 满 1800ms 落盘
        assertEquals(GuardHealth.OFFLINE, debouncer.tick(nowMillis = 3_800L))
        assertFalse(debouncer.hasPendingCandidate)
        assertEquals(GuardHealth.OFFLINE, debouncer.stableHealth)
    }

    @Test
    fun debouncerCommitsOnRepeatedObservationPastWindow() {
        val debouncer = GuardHealthDebouncer(1_800L)
        debouncer.submit(GuardHealth.ONLINE, nowMillis = 0L)
        assertEquals(GuardHealth.ONLINE, debouncer.submit(GuardHealth.OFFLINE, nowMillis = 0L))
        assertEquals(GuardHealth.OFFLINE, debouncer.submit(GuardHealth.OFFLINE, nowMillis = 1_800L))
        assertEquals(GuardHealth.OFFLINE, debouncer.stableHealth)
    }

    @Test
    fun displayControllerDebouncesHealthWhileKeepingScreenModeDrivenVisibility() {
        val controller = HeartDisplayController(1_800L)
        val onlineGuard = guard(GuardHealth.ONLINE)
        val offlineGuard = guard(GuardHealth.OFFLINE)

        val first = controller.update(ScreenMode.LOCKSCREEN, onlineGuard, nowMillis = 0L)
        assertEquals(HeartStatus.ALIVE, first.evaluation.status)
        assertEquals(LockHeartRenderMode.DYNAMIC_ALIVE, first.display.lockLayer)
        assertFalse(first.debouncing)

        // 立即观测到离线：显示仍维持跳动，但标记为防抖中
        val pending = controller.update(ScreenMode.LOCKSCREEN, offlineGuard, nowMillis = 200L)
        assertTrue(pending.debouncing)
        assertEquals(HeartStatus.ALIVE, pending.evaluation.status)
        assertEquals(LockHeartRenderMode.DYNAMIC_ALIVE, pending.display.lockLayer)
        assertNotNull(pending.remainingDebounceMs)
        assertTrue(pending.remainingDebounceMs!! > 0L)

        // 未满窗口：仍然是跳动
        val stillAlive = controller.advance(nowMillis = 1_500L)
        assertEquals(HeartStatus.ALIVE, stillAlive!!.evaluation.status)

        // 满窗口：变灰心且彻底停止动画
        val broken = controller.advance(nowMillis = 2_000L)
        assertEquals(HeartStatus.BROKEN, broken!!.evaluation.status)
        assertEquals(LockHeartRenderMode.STATIC_BROKEN, broken.display.lockLayer)
        assertFalse(broken.display.lockAnimating)
        assertFalse(broken.debouncing)
    }

    @Test
    fun displayControllerHidesEverythingInLandscapeEvenWhenOnline() {
        val controller = HeartDisplayController(1_800L)
        val render = controller.update(
            screenMode = ScreenMode.UNLOCKED_HIDDEN,
            guard = guard(GuardHealth.ONLINE),
            nowMillis = 0L,
            forceImmediate = true,
        )
        assertTrue(render.display.fullyHidden)
        assertFalse(render.display.anyAnimating)
    }

    @Test
    fun forceImmediateBypassesDebounceForManualRefresh() {
        val controller = HeartDisplayController(1_800L)
        controller.update(ScreenMode.LOCKSCREEN, guard(GuardHealth.ONLINE), nowMillis = 0L)
        val forced = controller.update(
            screenMode = ScreenMode.LOCKSCREEN,
            guard = guard(GuardHealth.OFFLINE),
            nowMillis = 100L,
            forceImmediate = true,
        )
        assertFalse(forced.debouncing)
        assertEquals(HeartStatus.BROKEN, forced.evaluation.status)
        assertEquals(LockHeartRenderMode.STATIC_BROKEN, forced.display.lockLayer)
    }

    private fun guard(health: GuardHealth): HeartStateEvaluator.GuardEvaluation {
        val status = if (health == GuardHealth.ONLINE) HeartStatus.ALIVE else HeartStatus.BROKEN
        return HeartStateEvaluator.GuardEvaluation(
            evaluation = HeartEvaluation(status = status, reason = "test"),
            health = health,
            detail = HeartGuardDetail(health = health, summary = "test"),
        )
    }
}
