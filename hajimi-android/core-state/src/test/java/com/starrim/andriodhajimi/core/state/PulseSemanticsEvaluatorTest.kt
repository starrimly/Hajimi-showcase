package com.starrim.andriodhajimi.core.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 五态语义脉搏判定真值表：覆盖 5 态转移、严格优先级、离线兜底与手动覆盖。
 */
class PulseSemanticsEvaluatorTest {

    @Test
    fun calmWhenEverythingIsIdle() {
        val result = PulseSemanticsEvaluator.evaluate()

        assertEquals(PulseSemantics.CALM, result.semantics)
        assertTrue(result.reason.isNotBlank())
    }

    @Test
    fun activeWhenWorkIsRunning() {
        val result = PulseSemanticsEvaluator.evaluate(hasActiveWork = true)

        assertEquals(PulseSemantics.ACTIVE, result.semantics)
        assertTrue(result.reason.contains("运转"))
    }

    @Test
    fun activeWhenCpuOrMemoryEntersWorkingRange() {
        assertEquals(
            PulseSemantics.ACTIVE,
            PulseSemanticsEvaluator.evaluate(cpuPercent = 55f).semantics,
        )
        assertEquals(
            PulseSemantics.ACTIVE,
            PulseSemanticsEvaluator.evaluate(memoryPercent = 75f).semantics,
        )
    }

    @Test
    fun readyOutranksActive() {
        val result = PulseSemanticsEvaluator.evaluate(
            hasActiveWork = true,
            hasReadyWork = true,
        )

        assertEquals(PulseSemantics.READY, result.semantics)
    }

    @Test
    fun warningOutranksReady() {
        val result = PulseSemanticsEvaluator.evaluate(
            hasReadyWork = true,
            hasWarning = true,
        )

        assertEquals(PulseSemantics.WARNING, result.semantics)
        assertTrue(result.reason.contains("预警"))
    }

    @Test
    fun warningWhenLoadExceedsThreshold() {
        assertEquals(
            PulseSemantics.WARNING,
            PulseSemanticsEvaluator.evaluate(cpuPercent = 95f).semantics,
        )
        assertEquals(
            PulseSemantics.WARNING,
            PulseSemanticsEvaluator.evaluate(memoryPercent = 95f).semantics,
        )
    }

    @Test
    fun criticalOutranksWarning() {
        val result = PulseSemanticsEvaluator.evaluate(
            hasReadyWork = true,
            hasWarning = true,
            hasCriticalAlert = true,
        )

        assertEquals(PulseSemantics.CRITICAL, result.semantics)
    }

    @Test
    fun offlineAlwaysFallsToCriticalEvenWithManualOrRemoteCalm() {
        val result = PulseSemanticsEvaluator.evaluate(
            health = GuardHealth.OFFLINE,
            remotePulseState = PulseSemantics.CALM,
            manualOverride = PulseSemantics.CALM,
        )

        assertEquals(PulseSemantics.CRITICAL, result.semantics)
        assertTrue(result.reason.contains("离线"))
    }

    @Test
    fun manualOverrideWinsOverLocalAndRemoteWhenOnline() {
        val result = PulseSemanticsEvaluator.evaluate(
            cpuPercent = 99f,
            hasCriticalAlert = true,
            remotePulseState = PulseSemantics.CRITICAL,
            manualOverride = PulseSemantics.READY,
        )

        assertEquals(PulseSemantics.READY, result.semantics)
        assertTrue(result.reason.contains("手动覆盖"))
    }

    @Test
    fun remoteStateCanRaisePriorityButNeverDowngradeLocal() {
        val raised = PulseSemanticsEvaluator.evaluate(
            remotePulseState = PulseSemantics.WARNING,
        )
        assertEquals(PulseSemantics.WARNING, raised.semantics)

        val notDowngraded = PulseSemanticsEvaluator.evaluate(
            hasWarning = true,
            remotePulseState = PulseSemantics.CALM,
        )
        assertEquals(PulseSemantics.WARNING, notDowngraded.semantics)
    }

    @Test
    fun remoteReadyOverridesLocalActive() {
        val result = PulseSemanticsEvaluator.evaluate(
            hasActiveWork = true,
            remotePulseState = PulseSemantics.READY,
        )

        assertEquals(PulseSemantics.READY, result.semantics)
        assertTrue(result.reason.contains("服务端"))
    }

    @Test
    fun fromWireNameParsesAllStatesAndToleratesFormatting() {
        for (state in PulseSemantics.entries) {
            assertEquals(state, PulseSemantics.fromWireName(state.wireName))
            assertEquals(state, PulseSemantics.fromWireName("  ${state.wireName.uppercase()}  "))
            assertEquals(state, PulseSemantics.fromWireName(state.name))
        }
        assertNull(PulseSemantics.fromWireName(null))
        assertNull(PulseSemantics.fromWireName(""))
        assertNull(PulseSemantics.fromWireName("   "))
        assertNull(PulseSemantics.fromWireName("unknown"))
        assertEquals(PulseSemantics.CALM, PulseSemantics.fromWireNameOrDefault("unknown"))
    }

    @Test
    fun everyStateExposesWireMetadataAndMultiplier() {
        val expected = mapOf(
            PulseSemantics.CALM to ("calm" to "静息"),
            PulseSemantics.ACTIVE to ("active" to "运转中"),
            PulseSemantics.READY to ("ready" to "待验收"),
            PulseSemantics.WARNING to ("warning" to "预警"),
            PulseSemantics.CRITICAL to ("critical" to "危急"),
        )
        for ((state, pair) in expected) {
            assertEquals(pair.first, state.wireName)
            assertEquals(pair.second, state.label)
            assertTrue(state.bpmMultiplier > 0f)
        }
        assertTrue(PulseSemantics.CRITICAL.bpmMultiplier > PulseSemantics.ACTIVE.bpmMultiplier)
        assertEquals(
            listOf(
                PulseSemantics.CALM,
                PulseSemantics.ACTIVE,
                PulseSemantics.READY,
                PulseSemantics.WARNING,
                PulseSemantics.CRITICAL,
            ),
            PulseSemantics.entries.sortedBy { it.severity },
        )
    }

    @Test
    fun everyReasonIsConciseChineseWithoutMiddleDot() {
        val results = listOf(
            PulseSemanticsEvaluator.evaluate(),
            PulseSemanticsEvaluator.evaluate(hasActiveWork = true),
            PulseSemanticsEvaluator.evaluate(hasReadyWork = true),
            PulseSemanticsEvaluator.evaluate(hasWarning = true),
            PulseSemanticsEvaluator.evaluate(hasCriticalAlert = true),
            PulseSemanticsEvaluator.evaluate(health = GuardHealth.OFFLINE),
            PulseSemanticsEvaluator.evaluate(remotePulseState = PulseSemantics.READY),
        )
        for (result in results) {
            assertTrue(result.reason.isNotBlank())
            assertFalse("原因中禁止出现中间点分隔符", result.reason.contains('\u00B7'))
            assertNotNull(result.semantics)
        }
    }
}
