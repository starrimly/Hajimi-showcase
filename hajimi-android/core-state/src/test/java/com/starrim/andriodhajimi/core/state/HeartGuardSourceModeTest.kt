package com.starrim.andriodhajimi.core.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HeartGuardSourceModeTest {

    private val healthyPc = PcLiveState(
        phase = ConnectionPhase.CONNECTED,
        allHealthy = true,
        lastHeartbeatAtMillis = 10_000L,
        lastHealthyReason = "电脑在线，连接正常",
        hostName = "STARRIM-WIN11",
    )

    private val healthyPcConfig = PcConnectionConfig(
        enabled = true,
        host = "192.168.1.10",
        deviceName = "书房电脑",
    )

    @Test
    fun pcOnlyIgnoresVpsGuardsEntirely() {
        val visual = HeartVisualConfig(guardSourceMode = HeartGuardSourceMode.PC_ONLY)
        val offlineVps = listOf(
            VpsGuardSnapshot(nodeId = "vps-1", nodeLabel = "东京探针", reachable = false),
        )

        val result = HeartStateEvaluator.evaluate(
            visualConfig = visual,
            connectionConfig = healthyPcConfig,
            pcState = healthyPc,
            vpsGuards = offlineVps,
            nowMillis = 11_000L,
        )

        assertEquals(HeartStatus.ALIVE, result.evaluation.status)
        assertEquals(GuardHealth.ONLINE, result.health)
        assertEquals(1, result.detail.nodes.size)
        assertEquals("PC", result.detail.nodes.first().kind)
    }

    @Test
    fun vpsOnlyIgnoresPcStateAndTracksBoundServices() {
        val disconnectedPc = PcLiveState(phase = ConnectionPhase.DISCONNECTED, lastError = "电脑关机")
        val visual = HeartVisualConfig(
            guardSourceMode = HeartGuardSourceMode.VPS_ONLY,
            guardVpsNodeIds = listOf("vps-1"),
        )
        val vpsOnline = listOf(
            VpsGuardSnapshot(
                nodeId = "vps-1",
                nodeLabel = "东京探针",
                reachable = true,
                services = listOf(
                    HeartGuardNodeState(id = "vps-1:dsh", label = "dsh-agent", kind = "VPS", online = true),
                ),
            ),
        )

        val ok = HeartStateEvaluator.evaluate(visual, healthyPcConfig, disconnectedPc, vpsOnline, 10_000L)
        assertEquals(HeartStatus.ALIVE, ok.evaluation.status)
        assertEquals(GuardHealth.ONLINE, ok.health)

        val vpsOffline = listOf(vpsOnline.first().copy(reachable = false))
        val broken = HeartStateEvaluator.evaluate(visual, healthyPcConfig, disconnectedPc, vpsOffline, 10_000L)
        assertEquals(HeartStatus.BROKEN, broken.evaluation.status)
        assertEquals(GuardHealth.OFFLINE, broken.health)
        assertTrue(broken.evaluation.reason.contains("VPS 掉线"))
    }

    @Test
    fun vpsOnlyWithNoBoundServiceStaysAlive() {
        val visual = HeartVisualConfig(guardSourceMode = HeartGuardSourceMode.VPS_ONLY)
        val result = HeartStateEvaluator.evaluate(
            visual,
            healthyPcConfig,
            PcLiveState(phase = ConnectionPhase.DISCONNECTED),
            emptyList(),
            10_000L,
        )
        assertEquals(HeartStatus.ALIVE, result.evaluation.status)
        assertTrue(result.evaluation.reason.contains("尚未绑定"))
    }

    @Test
    fun combinedRequiresBothPcAndEveryBoundVpsService() {
        val visual = HeartVisualConfig(
            guardSourceMode = HeartGuardSourceMode.COMBINED,
            guardVpsNodeIds = listOf("vps-1", "vps-2"),
        )
        val vpsGuards = listOf(
            VpsGuardSnapshot(
                nodeId = "vps-1",
                nodeLabel = "东京探针",
                reachable = true,
                services = listOf(
                    HeartGuardNodeState(id = "vps-1:dsh", label = "dsh-agent", kind = "VPS", online = true),
                ),
            ),
            VpsGuardSnapshot(
                nodeId = "vps-2",
                nodeLabel = "新加坡探针",
                reachable = true,
                services = listOf(
                    HeartGuardNodeState(id = "vps-2:ru", label = "fun-bot", kind = "VPS", online = false),
                ),
            ),
        )

        val result = HeartStateEvaluator.evaluate(visual, healthyPcConfig, healthyPc, vpsGuards, 10_000L)
        assertEquals(HeartStatus.BROKEN, result.evaluation.status)
        assertEquals(GuardHealth.OFFLINE, result.health)
        // 明确标注具体掉线项，格式："PC 在线，VPS 掉线: xxx"
        assertTrue(result.evaluation.reason.startsWith("PC 在线"))
        assertTrue(result.evaluation.reason.contains("VPS 掉线"))
        assertTrue(result.evaluation.reason.contains("fun-bot"))
        assertFalse(result.evaluation.reason.contains("PC 掉线"))
        assertTrue(result.detail.offlineItems.any { it.contains("fun-bot") })
    }

    @Test
    fun combinedMarksPcDropWhenVpsHealthy() {
        val visual = HeartVisualConfig(
            guardSourceMode = HeartGuardSourceMode.COMBINED,
            guardVpsNodeIds = listOf("vps-1"),
        )
        val disconnectedPc = PcLiveState(
            phase = ConnectionPhase.DISCONNECTED,
            lastError = "电脑已关机",
            lastHeartbeatAtMillis = 0L,
        )
        val vpsGuards = listOf(
            VpsGuardSnapshot(
                nodeId = "vps-1",
                nodeLabel = "东京探针",
                reachable = true,
                services = listOf(
                    HeartGuardNodeState(id = "vps-1:dsh", label = "dsh-agent", kind = "VPS", online = true),
                ),
            ),
        )

        val result = HeartStateEvaluator.evaluate(visual, healthyPcConfig, disconnectedPc, vpsGuards, 10_000L)
        assertEquals(HeartStatus.BROKEN, result.evaluation.status)
        assertTrue(result.evaluation.reason.contains("PC 掉线"))
        assertTrue(result.detail.offlineItems.contains("PC"))
    }

    @Test
    fun combinedAllHealthyStaysOnlineWithPcOnlinePrefix() {
        val visual = HeartVisualConfig(
            guardSourceMode = HeartGuardSourceMode.COMBINED,
            guardVpsNodeIds = listOf("vps-1"),
        )
        val vpsGuards = listOf(
            VpsGuardSnapshot(
                nodeId = "vps-1",
                nodeLabel = "东京探针",
                reachable = true,
                services = listOf(
                    HeartGuardNodeState(id = "vps-1:dsh", label = "dsh-agent", kind = "VPS", online = true),
                ),
            ),
        )

        val result = HeartStateEvaluator.evaluate(visual, healthyPcConfig, healthyPc, vpsGuards, 10_000L)
        assertEquals(HeartStatus.ALIVE, result.evaluation.status)
        assertEquals(GuardHealth.ONLINE, result.health)
        assertTrue(result.evaluation.reason.startsWith("PC 在线"))
        // 明细必须同时包含 PC 与 VPS 服务
        assertTrue(result.detail.nodes.any { it.kind == "PC" })
        assertTrue(result.detail.nodes.any { it.label == "dsh-agent" })
    }

    @Test
    fun combinedWithNoBoundNodesFallsBackToPcOnlySemantics() {
        val visual = HeartVisualConfig(guardSourceMode = HeartGuardSourceMode.COMBINED)
        val result = HeartStateEvaluator.evaluate(visual, healthyPcConfig, healthyPc, emptyList(), 10_000L)
        assertEquals(HeartStatus.ALIVE, result.evaluation.status)
        assertEquals(1, result.detail.nodes.size)
    }

    @Test
    fun manualOverrideStillWinsOverGuardSourceMode() {
        val visual = HeartVisualConfig(
            guardSourceMode = HeartGuardSourceMode.COMBINED,
            manualOverride = ManualOverride.FORCE_ALIVE,
        )
        val result = HeartStateEvaluator.evaluate(
            visual,
            healthyPcConfig,
            PcLiveState(phase = ConnectionPhase.DISCONNECTED),
            emptyList(),
            10_000L,
        )
        assertEquals(HeartStatus.ALIVE, result.evaluation.status)
        assertTrue(result.evaluation.isManualOverride)
    }

    @Test
    fun legacySingleShotEvaluateKeepsPcOnlyBehaviourForBackwardCompatibility() {
        val result = HeartStateEvaluator.evaluate(
            visualConfig = HeartVisualConfig(),
            connectionConfig = healthyPcConfig,
            pcState = healthyPc,
            nowMillis = 11_000L,
        )
        assertEquals(HeartStatus.ALIVE, result.status)
    }

    @Test
    fun guardSourceModeDefaultsToPcOnlyAndParsesSafely() {
        assertEquals(HeartGuardSourceMode.PC_ONLY, HeartGuardSourceMode.DEFAULT)
        assertEquals(HeartGuardSourceMode.VPS_ONLY, HeartGuardSourceMode.fromName("VPS_ONLY"))
        assertEquals(HeartGuardSourceMode.COMBINED, HeartGuardSourceMode.fromName("COMBINED"))
        assertEquals(HeartGuardSourceMode.PC_ONLY, HeartGuardSourceMode.fromName("garbage"))
        assertEquals(HeartGuardSourceMode.PC_ONLY, HeartGuardSourceMode.fromName(null))
    }
}
