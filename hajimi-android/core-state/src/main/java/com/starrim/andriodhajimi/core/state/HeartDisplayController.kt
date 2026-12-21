package com.starrim.andriodhajimi.core.state

/**
 * 红心显示的统一控制器：把「守护源判定结果」与「屏幕形态」合成唯一显示状态，
 * 并在其中完成在线/离线切换的 1800ms 防抖。
 *
 * 该类不依赖 Android API，JVM 单测可直接推进时间验证防抖窗口。
 */
class HeartDisplayController(
    private val debounceMs: Long = HeartTransitionTiming.HEALTH_DEBOUNCE_MS,
) {
    private val debouncer = GuardHealthDebouncer(debounceMs)

    private var lastScreenMode: ScreenMode = ScreenMode.UNLOCKED_NORMAL
    private var lastGuard: HeartStateEvaluator.GuardEvaluation? = null
    private var lastRender: HeartDisplayRender? = null

    /** 当前已落盘的稳定健康度。 */
    val stableHealth: GuardHealth? get() = debouncer.stableHealth

    /**
     * 提交一次新的屏幕形态与守护判定结果。
     *
     * @param forceImmediate true 时跳过防抖（首次连接、用户手动刷新）
     */
    fun update(
        screenMode: ScreenMode,
        guard: HeartStateEvaluator.GuardEvaluation,
        nowMillis: Long,
        forceImmediate: Boolean = false,
    ): HeartDisplayRender {
        lastScreenMode = screenMode
        lastGuard = guard
        val stable = if (forceImmediate) {
            debouncer.force(guard.health)
            guard.health
        } else {
            debouncer.submit(guard.health, nowMillis)
        }
        return compose(stable, guard, nowMillis)
    }

    /** 没有新观测时推进时间，使满窗口的候选状态落盘。 */
    fun advance(nowMillis: Long): HeartDisplayRender? {
        val guard = lastGuard ?: return null
        val before = debouncer.stableHealth
        val stable = debouncer.tick(nowMillis) ?: return null
        if (before == stable && lastRender != null && !debouncer.hasPendingCandidate) {
            return lastRender
        }
        return compose(stable, guard, nowMillis)
    }

    fun forceHealth(health: GuardHealth, nowMillis: Long): HeartDisplayRender? {
        val guard = lastGuard ?: return null
        debouncer.force(health)
        return compose(health, guard, nowMillis)
    }

    fun reset() {
        debouncer.reset()
        lastGuard = null
        lastRender = null
        lastScreenMode = ScreenMode.UNLOCKED_NORMAL
    }

    private fun compose(
        stable: GuardHealth,
        guard: HeartStateEvaluator.GuardEvaluation,
        nowMillis: Long,
    ): HeartDisplayRender {
        val display = HeartDisplayStateMachine.decide(lastScreenMode, stable)
        val debouncing = stable != guard.health
        val reason = if (debouncing) {
            val target = if (guard.health == GuardHealth.OFFLINE) "离线" else "在线"
            "${guard.evaluation.reason}（正在确认$target，防抖 ${debounceMs}ms）"
        } else {
            guard.evaluation.reason
        }
        val evaluation = guard.evaluation.copy(
            status = if (stable == GuardHealth.ONLINE) HeartStatus.ALIVE else HeartStatus.BROKEN,
            reason = reason,
        )
        val detail = guard.detail.copy(
            health = stable,
            summary = reason,
            debouncing = debouncing,
        )
        val render = HeartDisplayRender(
            display = display.copy(reason = reason),
            evaluation = evaluation,
            detail = detail,
            debouncing = debouncing,
            remainingDebounceMs = debouncer.remainingDebounceMillis(nowMillis),
        )
        lastRender = render
        return render
    }
}

/** 控制器输出：显示状态 + 文案评估 + 首页明细。 */
data class HeartDisplayRender(
    val display: HeartDisplayState,
    val evaluation: HeartEvaluation,
    val detail: HeartGuardDetail,
    val debouncing: Boolean,
    val remainingDebounceMs: Long?,
)
