package com.starrim.andriodhajimi.core.state

/**
 * 在线 / 离线状态防抖器（纯 Kotlin，可在 JVM 单测中注入时间）。
 *
 * 规则：
 * 1. 首次连接（[initialized] 为 false 的第一次 [submit]）立即落盘，不做等待。
 * 2. 状态与当前稳定值一致时立即返回当前值（不重置计时）。
 * 3. 状态与当前稳定值不一致时，需要持续保持 [debounceMs] 才落盘；
 *    期间若状态抖动回原值则直接丢弃候选。
 * 4. 已稳定状态下，同值提交视为「状态稳定」，不会重新计时。
 */
class GuardHealthDebouncer(
    private val debounceMs: Long = HeartTransitionTiming.HEALTH_DEBOUNCE_MS,
) {
    private var stable: GuardHealth? = null
    private var candidate: GuardHealth? = null
    private var candidateSince: Long = 0L

    /** 当前已落盘的稳定健康度，尚未首次提交时为 null。 */
    val stableHealth: GuardHealth? get() = stable

    /** 是否已经完成首次落盘。 */
    val initialized: Boolean get() = stable != null

    /** 是否存在等待确认的候选状态。 */
    val hasPendingCandidate: Boolean get() = candidate != null

    /**
     * 提交一次原始观测，返回当前应当对外暴露的健康度。
     */
    fun submit(observed: GuardHealth, nowMillis: Long): GuardHealth {
        val current = stable
        if (current == null) {
            stable = observed
            candidate = null
            return observed
        }
        if (observed == current) {
            candidate = null
            return current
        }
        if (candidate != observed) {
            candidate = observed
            candidateSince = nowMillis
            return current
        }
        if (nowMillis - candidateSince >= debounceMs) {
            stable = observed
            candidate = null
            return observed
        }
        return current
    }

    /**
     * 在没有新观测的情况下推进时间：若候选状态已满防抖窗口则落盘。
     */
    fun tick(nowMillis: Long): GuardHealth? {
        val current = stable
        val pending = candidate
        if (current != null && pending != null && nowMillis - candidateSince >= debounceMs) {
            stable = pending
            candidate = null
            return pending
        }
        return current
    }

    /** 距离候选状态落盘还需等待的毫秒数；没有候选或已落盘时返回 null。 */
    fun remainingDebounceMillis(nowMillis: Long): Long? {
        val pending = candidate ?: return null
        if (stable == pending) return null
        return (debounceMs - (nowMillis - candidateSince)).coerceAtLeast(0L)
    }

    /** 强制立即落盘（用户手动刷新、首次连接等场景）。 */
    fun force(health: GuardHealth) {
        stable = health
        candidate = null
    }

    fun reset() {
        stable = null
        candidate = null
        candidateSince = 0L
    }
}
