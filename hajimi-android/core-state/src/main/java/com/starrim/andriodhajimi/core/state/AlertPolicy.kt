package com.starrim.andriodhajimi.core.state

enum class Delivery(val label: String) { NORMAL("通知"), SILENT("静默"), RECORD("只记入历史") }

enum class AlertKind(val label: String, val notificationId: Int) {
    LINK("电脑连接", 8794), WAIT("任务等待输入", 8801), DONE("任务完成", 8802),
    FAILURE("任务失败", 8803), VPS("服务器", 8804), QUOTA("额度", 8805),
    POWER("设备电量", 8806), OTHER("其他告警", 8791);

    companion object {
        fun of(alert: HajimiAlertRecord): AlertKind {
            val key = alert.dedupKey
            return when {
                alert.isConnectionAlert -> LINK
                key.startsWith("hook:") -> when (key.substringAfterLast(':')) {
                    "done" -> DONE
                    "waiting" -> WAIT
                    else -> FAILURE
                }
                key.startsWith("power:") || key.startsWith("remote:alert:power:") -> POWER
                alert.source == AlertSource.VPS -> VPS
                alert.source == AlertSource.QUOTA -> QUOTA
                else -> OTHER
            }
        }
    }
}

enum class RuleCondition(val label: String) {
    ALWAYS("任何时候"), AT_PC("正在使用电脑"), AWAY("未使用电脑"), ERROR("严重告警"), QUIET("静音时段");

    fun applies(atPc: Boolean, error: Boolean, quiet: Boolean): Boolean = when (this) {
        ALWAYS -> true
        AT_PC -> atPc
        AWAY -> !atPc
        ERROR -> error
        QUIET -> quiet
    }
}

data class AlertPolicy(
    val quiet: Boolean = false,
    val startHour: Int = 23,
    val endHour: Int = 7,
    val reduceWhenPresent: Boolean = true,
    val rules: Map<AlertKind, Delivery> = emptyMap(),
    val conditions: Map<AlertKind, RuleCondition> = emptyMap(),
) {
    fun inWindow(hour: Int): Boolean = quiet && when {
        startHour == endHour -> false
        startHour < endHour -> hour in startHour until endHour
        else -> hour >= startHour || hour < endHour
    }

    fun decide(kind: AlertKind, hour: Int, atPc: Boolean, error: Boolean = false): Delivery {
        val condition = conditions[kind] ?: RuleCondition.ALWAYS
        val base = if (condition.applies(atPc, error, inWindow(hour))) rules[kind] ?: Delivery.NORMAL
                   else Delivery.NORMAL
        if (base != Delivery.NORMAL) return base
        if (inWindow(hour)) return Delivery.SILENT
        if (atPc && reduceWhenPresent && kind in listOf(AlertKind.DONE, AlertKind.POWER)) return Delivery.RECORD
        return base
    }
}
