package com.starrim.andriodhajimi.feature.pclink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceNodesTest {

    @Test
    fun parsesVpsReadOnlyProbeJsonAndAppliesTrackedWhitelist() {
        val sample = """
            {
              "host": "vps-node",
              "uptime_sec": 1204800,
              "load_1m": 0.18,
              "mem_pct": 42,
              "processes": [
                { "name": "dsh-agent", "alive": true, "uptime_sec": 86400 },
                { "name": "fun-bot", "alive": true, "uptime_sec": 43200 }
              ]
            }
        """.trimIndent()

        val snap = DeviceNodesManager.parseProbeResponse(
            body = sample,
            trackedWhitelist = listOf("dsh-agent", "missing-worker"),
        )
        assertTrue(snap.reachable)
        assertEquals("vps-node", snap.host)
        assertEquals(1204800L, snap.uptimeSec)
        assertEquals(42f, snap.memPct, 0.01f)
        assertEquals(3, snap.processes.size)
        assertEquals("dsh-agent", snap.processes[0].name)
        assertTrue(snap.processes[0].alive)
        assertEquals("missing-worker", snap.processes[1].name)
        assertFalse(snap.processes[1].alive)
        assertEquals("fun-bot", snap.processes[2].name)
    }

    @Test
    fun formatsUptimeAndComputesDeterministicHmacSha256() {
        assertEquals("13d 22h", DeviceNodesManager.formatUptime(1204800L))
        assertEquals("1d 0h", DeviceNodesManager.formatUptime(86400L))
        assertEquals("12h 0m", DeviceNodesManager.formatUptime(43200L))
        assertEquals("45m", DeviceNodesManager.formatUptime(2700L))

        val sig1 = DeviceNodesManager.computeHmacSha256Hex("test-secret", "GET:1700000000")
        val sig2 = DeviceNodesManager.computeHmacSha256Hex("test-secret", "GET:1700000000")
        assertEquals(64, sig1.length)
        assertEquals(sig1, sig2)
    }
}
