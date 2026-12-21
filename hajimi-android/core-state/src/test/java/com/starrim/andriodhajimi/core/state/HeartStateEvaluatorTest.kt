package com.starrim.andriodhajimi.core.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HeartStateEvaluatorTest {

    @Test
    fun manualOverrideTakesPrecedenceOverEverything() {
        val brokenConfig = HeartVisualConfig(manualOverride = ManualOverride.FORCE_BROKEN)
        val conn = PcConnectionConfig(enabled = true, host = "192.168.1.10")
        val live = PcLiveState(
            phase = ConnectionPhase.CONNECTED,
            allHealthy = true,
            lastHeartbeatAtMillis = 10_000L,
        )

        val result = HeartStateEvaluator.evaluate(brokenConfig, conn, live, nowMillis = 11_000L)
        assertEquals(HeartStatus.BROKEN, result.status)
        assertTrue(result.isManualOverride)
    }

    @Test
    fun disabledConnectionStaysAliveInLocalPreview() {
        val result = HeartStateEvaluator.evaluate(
            visualConfig = HeartVisualConfig(),
            connectionConfig = PcConnectionConfig(enabled = false),
            pcState = PcLiveState(phase = ConnectionPhase.DISCONNECTED),
            nowMillis = 50_000L,
        )
        assertEquals(HeartStatus.ALIVE, result.status)
        assertFalse(result.isManualOverride)
    }

    @Test
    fun unhealthyProcessBreaksImmediatelyWithoutWaitingForGracePeriod() {
        val result = HeartStateEvaluator.evaluate(
            visualConfig = HeartVisualConfig(gracePeriodSec = 30),
            connectionConfig = PcConnectionConfig(enabled = true, host = "192.168.1.10"),
            pcState = PcLiveState(
                phase = ConnectionPhase.CONNECTED,
                allHealthy = false,
                lastHealthyReason = "受监控进程已退出：notepad.exe",
                lastHeartbeatAtMillis = 10_000L,
            ),
            nowMillis = 10_500L,
        )
        assertEquals(HeartStatus.BROKEN, result.status)
        assertTrue(result.reason.contains("notepad.exe"))
    }

    @Test
    fun transientDisconnectStaysAliveDuringGracePeriodAndBreaksAfterTimeout() {
        val visual = HeartVisualConfig(gracePeriodSec = 15)
        val conn = PcConnectionConfig(enabled = true, host = "192.168.1.10")
        val disconnected = PcLiveState(
            phase = ConnectionPhase.DISCONNECTED,
            allHealthy = true,
            lastHeartbeatAtMillis = 10_000L,
            lastError = "网络断开",
        )

        val withinGrace = HeartStateEvaluator.evaluate(visual, conn, disconnected, nowMillis = 20_000L)
        assertEquals(HeartStatus.ALIVE, withinGrace.status)

        val afterGrace = HeartStateEvaluator.evaluate(visual, conn, disconnected, nowMillis = 26_000L)
        assertEquals(HeartStatus.BROKEN, afterGrace.status)
    }

    @Test
    fun authErrorImmediatelyMarksHeartBroken() {
        val result = HeartStateEvaluator.evaluate(
            visualConfig = HeartVisualConfig(),
            connectionConfig = PcConnectionConfig(enabled = true, host = "192.168.1.10"),
            pcState = PcLiveState(
                phase = ConnectionPhase.AUTH_ERROR,
                lastHeartbeatAtMillis = 10_000L,
                lastError = "Token 错误",
            ),
            nowMillis = 10_100L,
        )
        assertEquals(HeartStatus.BROKEN, result.status)
        assertEquals("Token 错误", result.reason)
    }

    @Test
    fun screenOffConnectedToleratesProbeIntervalWithoutFalseBreak() {
        val visual = HeartVisualConfig(
            gracePeriodSec = 15,
            screenOffMonitorEnabled = true,
            screenOffProbeIntervalSec = 30,
        )
        val conn = PcConnectionConfig(enabled = true, host = "192.168.1.10")
        val connectedScreenOff = PcLiveState(
            phase = ConnectionPhase.CONNECTED,
            allHealthy = true,
            lastHeartbeatAtMillis = 10_000L,
            isScreenOff = true,
        )

        // At +25s (between grace 15s and probe interval 30s + 12s), should stay alive
        val duringProbeWait = HeartStateEvaluator.evaluate(visual, conn, connectedScreenOff, nowMillis = 35_000L)
        assertEquals(HeartStatus.ALIVE, duringProbeWait.status)

        // Once probe fails and marks DISCONNECTED past gracePeriodSec, immediately breaks
        val probeFailed = connectedScreenOff.copy(
            phase = ConnectionPhase.DISCONNECTED,
            lastError = "息屏探针连接失败",
        )
        val broken = HeartStateEvaluator.evaluate(visual, conn, probeFailed, nowMillis = 35_000L)
        assertEquals(HeartStatus.BROKEN, broken.status)
    }

    @Test
    fun screenOffProcessExitBreaksImmediately() {
        val visual = HeartVisualConfig(
            gracePeriodSec = 30,
            screenOffMonitorEnabled = true,
            screenOffProbeIntervalSec = 60,
        )
        val conn = PcConnectionConfig(enabled = true, host = "192.168.1.10")
        val processExited = PcLiveState(
            phase = ConnectionPhase.CONNECTED,
            allHealthy = false,
            lastHealthyReason = "受监控进程已退出：code.exe",
            lastHeartbeatAtMillis = 10_000L,
            isScreenOff = true,
        )

        val broken = HeartStateEvaluator.evaluate(visual, conn, processExited, nowMillis = 11_000L)
        assertEquals(HeartStatus.BROKEN, broken.status)
    }
}
