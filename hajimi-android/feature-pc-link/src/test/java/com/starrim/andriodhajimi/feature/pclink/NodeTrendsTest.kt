package com.starrim.andriodhajimi.feature.pclink

import org.junit.Assert.*
import org.junit.Test

class NodeTrendsTest {
    private fun sample(n: Int, bytes: Long? = n * 20480L) = VpsLiveSnapshot(
        reachable = true, cpuPct = 93f, checkedAtMillis = n * 20000L,
        net = NetworkCounters(bytes, null))
    @Test fun boundedSamplesAndCounterReset() {
        var points = emptyList<NodePoint>()
        for (i in 1..90) points = NodeTrends.advance(points, sample(i)).trend
        assertEquals(60, points.size)
        assertEquals(points, NodeTrends.advance(points, sample(90)).trend)
        assertEquals(1.0, NodeTrends.rate(points, true)!!, 0.001)
        assertNull(NodeTrends.rate(points, false))
        assertNull(NodeTrends.rate(NodeTrends.advance(points, sample(91, 2L)).trend,true))
        assertEquals(1, NodeTrends.advance(points, sample(1)).trend.size)
        assertEquals(points, NodeTrends.advance(points, VpsLiveSnapshot()).trend)
    }
    @Test fun warningOnlyAfterSustainedHighUsage() {
        val a = NodeTrends.advance(emptyList(),sample(1))
        val b = NodeTrends.advance(a.trend,sample(2))
        assertTrue(b.customCards.isEmpty())
        val c = NodeTrends.advance(b.trend,sample(3))
        assertEquals("warn", c.customCards.single().status)
        assertTrue(NodeTrends.advance(c.trend, sample(4).copy(cpuPct = 40f)).customCards.isEmpty())
    }
}
