package com.starrim.andriodhajimi.feature.quota

import com.starrim.andriodhajimi.core.state.AlertSeverity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 额度烧钱速率熔断哨兵：15 分钟窗口速率、单次跳变、余额红线、过期淘汰与无敏感字段持久化。
 */
class QuotaBurnMonitorTest {

    private val minuteMs = 60_000L

    private fun sample(
        tsMillis: Long,
        remaining: Double,
        used: Double = 0.0,
        accountId: String = "acct-1",
    ) = QuotaBalanceSample(
        accountId = accountId,
        tsMillis = tsMillis,
        remainingUsd = remaining,
        usedUsd = used,
    )

    @Test
    fun fifteenMinuteWindowComputesBurnRateAndTriggersAlert() {
        val monitor = QuotaBurnMonitor()
        assertTrue(monitor.record(sample(tsMillis = 0L, remaining = 100.0, used = 0.0)).isEmpty())

        val alerts = monitor.record(sample(tsMillis = 15 * minuteMs, remaining = 90.0, used = 10.0))

        val windowAlert = alerts.first { it.title == "AI 额度消耗过快" }
        assertEquals(AlertSeverity.WARN, windowAlert.severity)
        assertEquals(10.0, windowAlert.windowDeltaUsd, 0.0001)
        assertEquals(40.0, windowAlert.burnRatePerHourUsd, 0.0001)
        assertTrue(windowAlert.detail.contains("15 分钟"))
    }

    @Test
    fun singleJumpTriggersEvenBelowWindowThreshold() {
        val policy = QuotaBurnPolicy(windowBurnThresholdUsd = 20.0, singleJumpThresholdUsd = 4.0)
        val monitor = QuotaBurnMonitor(policy = policy)
        monitor.record(sample(tsMillis = 0L, remaining = 100.0))

        val alerts = monitor.record(sample(tsMillis = 5 * minuteMs, remaining = 95.5))

        assertFalse(alerts.any { it.title == "AI 额度消耗过快" })
        val jumpAlert = alerts.first { it.title == "AI 额度出现单次跳变" }
        assertEquals(4.5, jumpAlert.singleJumpUsd, 0.0001)
    }

    @Test
    fun balanceBelowRedLineTriggersCriticalAlert() {
        val monitor = QuotaBurnMonitor()
        val alerts = monitor.record(sample(tsMillis = 0L, remaining = 1.5))

        val balanceAlert = alerts.first { it.title == "AI 额度余额跌破红线" }
        assertEquals(AlertSeverity.ERROR, balanceAlert.severity)
        assertTrue(balanceAlert.detail.contains("1.50"))
    }

    @Test
    fun expiredSamplesAreEvictedFromWindow() {
        val monitor = QuotaBurnMonitor()
        monitor.record(sample(tsMillis = 0L, remaining = 100.0))

        val alerts = monitor.record(sample(tsMillis = 16 * minuteMs, remaining = 100.0))

        assertTrue(alerts.isEmpty())
        assertEquals(1, monitor.samplesFor("acct-1").size)
        assertEquals(16 * minuteMs, monitor.samplesFor("acct-1").single().tsMillis)
    }

    @Test
    fun persistenceContainsNumbersOnlyWithoutSensitiveFields() {
        val encoded = QuotaBurnSampleCodec.encode(
            listOf(sample(tsMillis = 15 * minuteMs, remaining = 12.34, used = 5.67)),
        )

        assertTrue(encoded.contains("remainingUsd"))
        assertTrue(encoded.contains("usedUsd"))
        for (forbidden in listOf("apiKey", "api_key", "token", "secret", "sk-", "Bearer")) {
            assertFalse("持久化不应包含敏感字段：$forbidden", encoded.contains(forbidden, ignoreCase = true))
        }

        val decoded = QuotaBurnSampleCodec.decode(encoded)
        assertEquals(1, decoded.size)
        assertEquals(12.34, decoded.single().remainingUsd, 0.0001)
    }

    @Test
    fun monitorRestoresPersistedWindowOnNextLaunch() {
        val store = InMemoryBurnPersistence()
        val first = QuotaBurnMonitor(persistence = store)
        val baseMs = 1_700_000_000_000L
        first.record(sample(tsMillis = baseMs, remaining = 100.0))
        first.record(sample(tsMillis = baseMs + 5 * minuteMs, remaining = 99.0))

        val restored = QuotaBurnMonitor(persistence = store)
        assertEquals(2, restored.samplesFor("acct-1").size)
        assertEquals(99.0, restored.samplesFor("acct-1").last().remainingUsd, 0.0001)
    }

    @Test
    fun evaluatorIsPureAndDoesNotMutateHistory() {
        val history = mutableListOf(
            sample(tsMillis = 0L, remaining = 100.0),
            sample(tsMillis = 10 * minuteMs, remaining = 93.0),
        )
        val snapshot = history.toList()

        val alerts = QuotaBurnEvaluator.evaluate(
            history = history,
            current = sample(tsMillis = 15 * minuteMs, remaining = 90.0),
            policy = QuotaBurnPolicy(),
        )

        assertTrue(alerts.any { it.windowDeltaUsd == 10.0 })
        assertEquals(snapshot, history)
    }

    private class InMemoryBurnPersistence : QuotaBurnSamplePersistence {
        private var text: String? = null
        override fun read(): String? = text
        override fun write(text: String) {
            this.text = text
        }
    }
}
