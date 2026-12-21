package com.starrim.andriodhajimi.core.state

/**
 * 红心守护判定单一出口。
 *
 * 判定顺序：
 * 1. 手动模拟优先（调试用）。
 * 2. 按守护源模式汇总 PC / VPS 节点健康度，得到 [GuardHealth]。联合守护时任一节点掉线立即离线。
 * 3. 结合 [ScreenMode] 与 [GuardHealth] 交给 [HeartDisplayStateMachine] 生成唯一显示状态。
 */
object HeartStateEvaluator {

    fun evaluate(
        visualConfig: HeartVisualConfig,
        connectionConfig: PcConnectionConfig,
        pcState: PcLiveState,
        nowMillis: Long,
    ): HeartEvaluation {
        return evaluate(
            visualConfig = visualConfig,
            connectionConfig = connectionConfig,
            pcState = pcState,
            vpsGuards = emptyList(),
            nowMillis = nowMillis,
        ).evaluation
    }

    fun evaluate(
        visualConfig: HeartVisualConfig,
        connectionConfig: PcConnectionConfig,
        pcState: PcLiveState,
        vpsGuards: List<VpsGuardSnapshot>,
        nowMillis: Long,
    ): GuardEvaluation {
        when (visualConfig.manualOverride) {
            ManualOverride.FORCE_ALIVE -> {
                return GuardEvaluation(
                    evaluation = HeartEvaluation(
                        status = HeartStatus.ALIVE,
                        reason = "手动模拟：正常跳动",
                        isManualOverride = true,
                    ),
                    health = GuardHealth.ONLINE,
                    detail = HeartGuardDetail(
                        health = GuardHealth.ONLINE,
                        summary = "手动模拟：正常跳动",
                    ),
                )
            }
            ManualOverride.FORCE_BROKEN -> {
                return GuardEvaluation(
                    evaluation = HeartEvaluation(
                        status = HeartStatus.BROKEN,
                        reason = "手动模拟：事件断开灰裂",
                        isManualOverride = true,
                    ),
                    health = GuardHealth.OFFLINE,
                    detail = HeartGuardDetail(
                        health = GuardHealth.OFFLINE,
                        summary = "手动模拟：事件断开灰裂",
                        offlineItems = listOf("手动模拟断开"),
                    ),
                )
            }
            ManualOverride.NONE -> Unit
        }

        return when (visualConfig.guardSourceMode) {
            HeartGuardSourceMode.PC_ONLY -> evaluatePcOnly(visualConfig, connectionConfig, pcState, nowMillis)
            HeartGuardSourceMode.VPS_ONLY -> evaluateVpsOnly(visualConfig, vpsGuards)
            HeartGuardSourceMode.COMBINED -> evaluateCombined(visualConfig, connectionConfig, pcState, vpsGuards, nowMillis)
        }
    }

    /** 只依据 PC 的既有语义（保持向后兼容的宽限期与超时逻辑）。 */
    private fun evaluatePcOnly(
        visualConfig: HeartVisualConfig,
        connectionConfig: PcConnectionConfig,
        pcState: PcLiveState,
        nowMillis: Long,
    ): GuardEvaluation {
        if (!connectionConfig.enabled || connectionConfig.host.isBlank()) {
            val evaluation = HeartEvaluation(
                status = HeartStatus.ALIVE,
                reason = "本地预览模式（尚未启用电脑心跳联动）",
            )
            return GuardEvaluation(
                evaluation = evaluation,
                health = GuardHealth.ONLINE,
                detail = HeartGuardDetail(
                    health = GuardHealth.ONLINE,
                    summary = evaluation.reason,
                    nodes = listOf(
                        HeartGuardNodeState(
                            id = "pc",
                            label = connectionConfig.deviceName.ifBlank { "本机电脑" },
                            kind = "PC",
                            online = false,
                            detail = "尚未配对",
                        ),
                    ),
                ),
            )
        }

        val graceMillis = visualConfig.gracePeriodSec.coerceAtLeast(3) * 1000L
        val connectedTimeoutMillis = if (pcState.isScreenOff && visualConfig.screenOffMonitorEnabled) {
            maxOf(graceMillis, (visualConfig.screenOffProbeIntervalSec.coerceAtLeast(15) + 12) * 1000L)
        } else {
            graceMillis
        }

        val evaluation = when (pcState.phase) {
            ConnectionPhase.AUTH_ERROR -> HeartEvaluation(
                status = HeartStatus.BROKEN,
                reason = pcState.lastError ?: "电脑配对 Token 校验失败",
            )

            ConnectionPhase.CONNECTED -> {
                if (!pcState.allHealthy) {
                    HeartEvaluation(
                        status = HeartStatus.BROKEN,
                        reason = pcState.lastHealthyReason.ifBlank { "受监控进程已退出" },
                    )
                } else if (pcState.lastHeartbeatAtMillis > 0L &&
                    (nowMillis - pcState.lastHeartbeatAtMillis) > connectedTimeoutMillis
                ) {
                    HeartEvaluation(
                        status = HeartStatus.BROKEN,
                        reason = "电脑心跳响应超时（超过 ${connectedTimeoutMillis / 1000L} 秒）",
                    )
                } else {
                    HeartEvaluation(
                        status = HeartStatus.ALIVE,
                        reason = pcState.lastHealthyReason.ifBlank { "电脑在线，连接正常" },
                    )
                }
            }

            ConnectionPhase.CONNECTING -> {
                if (pcState.lastHeartbeatAtMillis == 0L) {
                    HeartEvaluation(
                        status = HeartStatus.ALIVE,
                        reason = "正在连接电脑...",
                    )
                } else if (!pcState.allHealthy) {
                    HeartEvaluation(
                        status = HeartStatus.BROKEN,
                        reason = pcState.lastHealthyReason.ifBlank { "受监控进程已退出" },
                    )
                } else if ((nowMillis - pcState.lastHeartbeatAtMillis) <= graceMillis) {
                    HeartEvaluation(
                        status = HeartStatus.ALIVE,
                        reason = "连接波动，正在宽限期内重连...",
                    )
                } else {
                    HeartEvaluation(
                        status = HeartStatus.BROKEN,
                        reason = pcState.lastError ?: "电脑心跳超时断开",
                    )
                }
            }

            ConnectionPhase.DISCONNECTED -> {
                if (pcState.lastHeartbeatAtMillis > 0L &&
                    pcState.allHealthy &&
                    (nowMillis - pcState.lastHeartbeatAtMillis) <= graceMillis
                ) {
                    HeartEvaluation(
                        status = HeartStatus.ALIVE,
                        reason = "连接中断，宽限期缓冲中...",
                    )
                } else {
                    HeartEvaluation(
                        status = HeartStatus.BROKEN,
                        reason = pcState.lastError ?: "与电脑的连接已断开",
                    )
                }
            }

            ConnectionPhase.IDLE -> {
                if (pcState.lastHeartbeatAtMillis > 0L && !pcState.allHealthy) {
                    HeartEvaluation(
                        status = HeartStatus.BROKEN,
                        reason = pcState.lastHealthyReason,
                    )
                } else {
                    HeartEvaluation(
                        status = HeartStatus.ALIVE,
                        reason = "待机休眠中（亮屏后自动同步电脑状态）",
                    )
                }
            }
        }

        val pcNode = HeartGuardNodeState(
            id = "pc",
            label = connectionConfig.deviceName.ifBlank { pcState.hostName.ifBlank { "本机电脑" } },
            kind = "PC",
            online = evaluation.status == HeartStatus.ALIVE,
            detail = evaluation.reason,
            latencyMs = pcState.latencyMs,
            uptimeSec = pcState.uptimeSec,
        )
        return GuardEvaluation(
            evaluation = evaluation,
            health = if (evaluation.status == HeartStatus.ALIVE) GuardHealth.ONLINE else GuardHealth.OFFLINE,
            detail = HeartGuardDetail(
                health = if (evaluation.status == HeartStatus.ALIVE) GuardHealth.ONLINE else GuardHealth.OFFLINE,
                summary = evaluation.reason,
                offlineItems = if (pcNode.online) emptyList() else listOf("PC 掉线"),
                nodes = listOf(pcNode),
            ),
        )
    }

    private fun evaluateVpsOnly(
        visualConfig: HeartVisualConfig,
        vpsGuards: List<VpsGuardSnapshot>,
    ): GuardEvaluation {
        val bound = bindGuards(visualConfig, vpsGuards)
        if (bound.isEmpty()) {
            val evaluation = HeartEvaluation(
                status = HeartStatus.ALIVE,
                reason = "尚未绑定 VPS 服务任务",
            )
            return GuardEvaluation(
                evaluation = evaluation,
                health = GuardHealth.ONLINE,
                detail = HeartGuardDetail(health = GuardHealth.ONLINE, summary = evaluation.reason),
            )
        }

        val offline = bound.filter { !it.healthy }
        val nodes = bound.map { it.node }
        val online = offline.isEmpty()
        val summary = if (online) {
            "VPS 守护正常：" + bound.joinToString("、") { it.node.label }
        } else {
            "VPS 掉线：" + offline.joinToString("、") { it.node.label }
        }
        return GuardEvaluation(
            evaluation = HeartEvaluation(
                status = if (online) HeartStatus.ALIVE else HeartStatus.BROKEN,
                reason = summary,
            ),
            health = if (online) GuardHealth.ONLINE else GuardHealth.OFFLINE,
            detail = HeartGuardDetail(
                health = if (online) GuardHealth.ONLINE else GuardHealth.OFFLINE,
                summary = summary,
                offlineItems = offline.map { it.node.label },
                nodes = nodes,
            ),
        )
    }

    private fun evaluateCombined(
        visualConfig: HeartVisualConfig,
        connectionConfig: PcConnectionConfig,
        pcState: PcLiveState,
        vpsGuards: List<VpsGuardSnapshot>,
        nowMillis: Long,
    ): GuardEvaluation {
        val pcOnly = evaluatePcOnly(visualConfig, connectionConfig, pcState, nowMillis)
        val bound = bindGuards(visualConfig, vpsGuards)
        if (bound.isEmpty()) return pcOnly

        val allNodes = pcOnly.detail.nodes + bound.map { it.node }
        val pcOnline = pcOnly.health == GuardHealth.ONLINE
        val offlineVps = bound.filter { !it.healthy }
        val vpsNames = bound.map { it.node.label }
        val offlineLabels = buildList {
            if (!pcOnline) add("PC")
            offlineVps.forEach { add(it.node.label) }
        }
        val online = offlineLabels.isEmpty()

        val summary = if (online) {
            "PC 在线，VPS 在线：" + vpsNames.joinToString("、")
        } else {
            buildString {
                append(if (pcOnline) "PC 在线" else "PC 掉线")
                if (offlineVps.isNotEmpty()) {
                    append("，VPS 掉线：")
                    append(offlineVps.joinToString("、") { it.node.label })
                }
            }
        }

        return GuardEvaluation(
            evaluation = HeartEvaluation(
                status = if (online) HeartStatus.ALIVE else HeartStatus.BROKEN,
                reason = summary,
                isManualOverride = pcOnly.evaluation.isManualOverride,
            ),
            health = if (online) GuardHealth.ONLINE else GuardHealth.OFFLINE,
            detail = HeartGuardDetail(
                health = if (online) GuardHealth.ONLINE else GuardHealth.OFFLINE,
                summary = summary,
                offlineItems = offlineLabels,
                nodes = allNodes,
            ),
        )
    }

    /** 将配置中绑定的 VPS 节点 ID 与实时快照对齐，保证 UI 与判定使用同一份顺序。 */
    private fun bindGuards(
        visualConfig: HeartVisualConfig,
        vpsGuards: List<VpsGuardSnapshot>,
    ): List<BoundGuard> {
        val byId = vpsGuards.associateBy { it.nodeId }
        val ordered = if (visualConfig.guardVpsNodeIds.isEmpty()) {
            vpsGuards
        } else {
            visualConfig.guardVpsNodeIds.mapNotNull { id -> byId[id] }
        }
        return ordered.flatMap { snapshot ->
            if (snapshot.services.isEmpty()) {
                val label = snapshot.nodeLabel.ifBlank { "VPS" }
                listOf(
                    BoundGuard(
                        node = HeartGuardNodeState(
                            id = snapshot.nodeId,
                            label = label,
                            kind = "VPS",
                            online = snapshot.reachable,
                            detail = if (snapshot.reachable) "只读探针正常" else "只读探针不可达",
                            latencyMs = snapshot.latencyMs,
                            uptimeSec = snapshot.uptimeSec,
                        ),
                        healthy = snapshot.reachable,
                    ),
                )
            } else {
                snapshot.services.map { service ->
                    BoundGuard(
                        node = service.copy(
                            detail = if (service.detail.isBlank()) {
                                if (service.online) "服务存活" else "服务已退出"
                            } else {
                                service.detail
                            },
                        ),
                        healthy = snapshot.reachable && service.online,
                    )
                }
            }
        }
    }

    private data class BoundGuard(
        val node: HeartGuardNodeState,
        val healthy: Boolean,
    )

    /** 汇总一次评估的全部结果：红心状态 + 健康度 + 首页明细。 */
    data class GuardEvaluation(
        val evaluation: HeartEvaluation,
        val health: GuardHealth,
        val detail: HeartGuardDetail,
    )
}
