package com.starrim.andriodhajimi.core.state

/**
 * 红心五态语义脉搏。
 *
 * 五态按 [severity] 严格升序排列，与枚举声明顺序无关：
 * CALM < ACTIVE < READY < WARNING < CRITICAL。
 *
 * @param wireName 协议线上名称，必须与协议文档完全一致
 * @param label 简明中文展示名
 * @param bpmMultiplier 相对基础心率的倍率，供动画层直接使用
 * @param severity 语义严重度，数值越大优先级越高
 */
enum class PulseSemantics(
    val wireName: String,
    val label: String,
    val bpmMultiplier: Float,
    val severity: Int,
) {
    /** 静息：无任务、无告警，系统空闲。 */
    CALM("calm", "静息", 1.0f, 0),

    /** 运转中：存在正在执行的任务或中低负载。 */
    ACTIVE("active", "运转中", 1.1f, 1),

    /** 待验收：有已完成待确认的任务或 Hook 结果。 */
    READY("ready", "待验收", 1.2f, 2),

    /** 预警：容量、额度或负载进入告警区间。 */
    WARNING("warning", "预警", 1.35f, 3),

    /** 危急：守护离线或存在必须立即处理的危急告警。 */
    CRITICAL("critical", "危急", 1.6f, 4),
    ;

    companion object {
        /**
         * 容错解析线上名称：忽略首尾空白与大小写，同时兼容枚举名。
         * 无法识别或为空时返回 null，绝不做静默降级。
         */
        fun fromWireName(raw: String?): PulseSemantics? {
            val normalized = raw?.trim()?.lowercase().orEmpty()
            if (normalized.isEmpty()) return null
            return entries.firstOrNull {
                it.wireName == normalized || it.name.lowercase() == normalized
            }
        }

        /** 服务端下发字段的可空解析，缺失或非法时回退到 [CALM]。 */
        fun fromWireNameOrDefault(raw: String?): PulseSemantics =
            fromWireName(raw) ?: CALM
    }
}

/** 一次语义脉搏判定的完整结果：最终状态与简明中文原因。 */
data class PulseEvaluation(
    val semantics: PulseSemantics,
    val reason: String,
) {
    /** 兼容别名：部分调用方以 pulseSemantics 命名读取最终状态。 */
    val pulseSemantics: PulseSemantics get() = semantics

    /** 兼容别名：与 PcLiveState.pulseState 字段保持一致。 */
    val pulseState: PulseSemantics get() = semantics
}

/**
 * 五态语义脉搏纯函数判定器。
 *
 * 输入覆盖守护健康度、PC 实时负载、受控任务与 Hook 状态、告警与额度预警，
 * 以及服务端下发的 [PulseSemantics]。判定优先级固定为：
 * CRITICAL > WARNING > READY > ACTIVE > CALM。
 *
 * 安全约束：只要 [GuardHealth.OFFLINE]，无论远端或手动覆盖为何值，一律落到 CRITICAL。
 */
object PulseSemanticsEvaluator {

    /** 进入预警的 CPU 使用率阈值。 */
    const val WARNING_CPU_PERCENT = 90f

    /** 进入预警的内存使用率阈值。 */
    const val WARNING_MEMORY_PERCENT = 90f

    /** 视为运转中的 CPU 使用率阈值。 */
    const val ACTIVE_CPU_PERCENT = 50f

    /** 视为运转中的内存使用率阈值。 */
    const val ACTIVE_MEMORY_PERCENT = 70f

    fun evaluate(
        health: GuardHealth = GuardHealth.ONLINE,
        cpuPercent: Float = 0f,
        memoryPercent: Float = 0f,
        hasActiveWork: Boolean = false,
        hasReadyWork: Boolean = false,
        hasWarning: Boolean = false,
        hasCriticalAlert: Boolean = false,
        remotePulseState: PulseSemantics? = null,
        manualOverride: PulseSemantics? = null,
    ): PulseEvaluation {
        // 离线是最高优先级的安全事实，任何覆盖都不得把灰心洗回其他状态。
        if (health == GuardHealth.OFFLINE) {
            return PulseEvaluation(
                semantics = PulseSemantics.CRITICAL,
                reason = "有设备离线，请检查连接",
            )
        }

        if (manualOverride != null) {
            return PulseEvaluation(
                semantics = manualOverride,
                reason = "手动覆盖为${manualOverride.label}",
            )
        }

        val local = evaluateLocal(
            cpuPercent = cpuPercent,
            memoryPercent = memoryPercent,
            hasActiveWork = hasActiveWork,
            hasReadyWork = hasReadyWork,
            hasWarning = hasWarning,
            hasCriticalAlert = hasCriticalAlert,
        )

        if (remotePulseState == null) return local

        if (remotePulseState.severity > local.semantics.severity) {
            return PulseEvaluation(
                semantics = remotePulseState,
                reason = "服务端有新的状态提醒",
            )
        }
        return PulseEvaluation(
            semantics = local.semantics,
            reason = "${local.reason}",
        )
    }

    private fun evaluateLocal(
        cpuPercent: Float,
        memoryPercent: Float,
        hasActiveWork: Boolean,
        hasReadyWork: Boolean,
        hasWarning: Boolean,
        hasCriticalAlert: Boolean,
    ): PulseEvaluation {
        val cpu = cpuPercent.coerceIn(0f, 100f)
        val memory = memoryPercent.coerceIn(0f, 100f)

        if (hasCriticalAlert) {
            return PulseEvaluation(
                semantics = PulseSemantics.CRITICAL,
                reason = "检测到危急告警，需要立即处理",
            )
        }

        if (hasWarning || cpu >= WARNING_CPU_PERCENT || memory >= WARNING_MEMORY_PERCENT) {
            val trigger = when {
                cpu >= WARNING_CPU_PERCENT -> "电脑 CPU 负载较高，响应可能变慢"
                memory >= WARNING_MEMORY_PERCENT -> "电脑可用内存较少，可关闭闲置应用"
                else -> "存在容量或额度预警"
            }
            return PulseEvaluation(
                semantics = PulseSemantics.WARNING,
                reason = trigger,
            )
        }

        if (hasReadyWork) {
            return PulseEvaluation(
                semantics = PulseSemantics.READY,
                reason = "有任务等你确认",
            )
        }

        if (hasActiveWork || cpu >= ACTIVE_CPU_PERCENT || memory >= ACTIVE_MEMORY_PERCENT) {
            return PulseEvaluation(
                semantics = PulseSemantics.ACTIVE,
                reason = "电脑正在运转",
            )
        }

        return PulseEvaluation(
            semantics = PulseSemantics.CALM,
            reason = "暂无待处理的任务或告警",
        )
    }
}
