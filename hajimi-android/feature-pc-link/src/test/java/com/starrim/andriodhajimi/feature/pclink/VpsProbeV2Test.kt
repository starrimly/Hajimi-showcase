package com.starrim.andriodhajimi.feature.pclink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VpsProbeV2Test {

    @Test
    fun parsesV2PayloadWithServicesAndCustomCards() {
        val body = """
            {
              "version": 2,
              "node_name": "tokyo-probe",
              "uptime_sec": 1296000,
              "cpu_pct": 12.5,
              "mem_pct": 47.2,
              "disk_pct": 63.0,
              "services": [
                { "id": "dsh", "label": "DeepSeek 代理", "icon": "🛰", "process": "dsh-agent", "alive": true, "uptime_sec": 172800 },
                { "id": "bot", "label": "趣味机器人", "icon": "🤖", "process": "fun-bot", "alive": false, "uptime_sec": 0 }
              ],
              "custom_cards": [
                { "title": "并发任务", "value": "3", "status": "ok" },
                { "title": "队列积压", "value": "12", "status": "warn" }
              ]
            }
        """.trimIndent()

        val snap = DeviceNodesManager.parseProbeResponse(body, trackedWhitelist = emptyList())

        assertTrue(snap.reachable)
        assertEquals(2, snap.version)
        assertEquals("tokyo-probe", snap.host)
        assertEquals(1296000L, snap.uptimeSec)
        assertEquals(12.5f, snap.cpuPct, 0.01f)
        assertEquals(47.2f, snap.memPct, 0.01f)
        assertEquals(63.0f, snap.diskPct, 0.01f)
        assertEquals(2, snap.services.size)
        assertEquals("dsh-agent", snap.services[0].process)
        assertEquals("DeepSeek 代理", snap.services[0].displayLabel)
        assertTrue(snap.services[0].alive)
        assertFalse(snap.services[1].alive)
        assertEquals(2, snap.customCards.size)
        assertEquals("ok", snap.customCards[0].normalizedStatus)
        assertEquals("warn", snap.customCards[1].normalizedStatus)
        assertEquals(15L, snap.runningDays)
    }

    @Test
    fun fallsBackToV1FieldsWhenV2Missing() {
        val body = """
            {
              "host": "legacy-node",
              "uptime_sec": 90000,
              "load_1m": 0.4,
              "mem_pct": 31,
              "processes": [
                { "name": "dsh-agent", "alive": true, "uptime_sec": 3600 }
              ]
            }
        """.trimIndent()

        val snap = DeviceNodesManager.parseProbeResponse(body)

        assertEquals(1, snap.version)
        assertEquals("legacy-node", snap.host)
        assertEquals(1, snap.services.size)
        // load_1m 折算为 CPU 百分比，保证胶囊进度条恒有值
        assertEquals(10.0f, snap.cpuPct, 0.01f)
        assertEquals(31f, snap.memPct, 0.01f)
        assertEquals(0f, snap.diskPct, 0.01f)
        assertTrue(snap.customCards.isEmpty())
    }

    @Test
    fun appliesTrackedWhitelistAndMarksMissingServiceOffline() {
        val body = """
            {
              "version": 2,
              "node_name": "sg",
              "services": [
                { "id": "dsh", "label": "代理", "process": "dsh-agent", "alive": true },
                { "id": "extra", "label": "额外", "process": "misc-worker", "alive": true }
              ]
            }
        """.trimIndent()

        val snap = DeviceNodesManager.parseProbeResponse(body, trackedWhitelist = listOf("dsh-agent", "fun-bot"))

        assertEquals(3, snap.services.size)
        assertEquals("dsh-agent", snap.services[0].process)
        assertEquals("fun-bot", snap.services[1].process)
        assertFalse(snap.services[1].alive)
        assertEquals("misc-worker", snap.services[2].process)
    }

    @Test
    fun rejectsUnknownCustomCardStatusAsInfo() {
        val body = """
            {
              "version": 2,
              "node_name": "n",
              "custom_cards": [
                { "title": "未知", "value": "x", "status": "banana" }
              ]
            }
        """.trimIndent()
        val snap = DeviceNodesManager.parseProbeResponse(body)
        assertEquals("info", snap.customCards.first().normalizedStatus)
    }

    @Test
    fun formatsRunningDaysForFunCardHeadline() {
        assertEquals("运行 15 天", DeviceNodesManager.formatRunningDays(15L * 86_400L))
        assertEquals("运行 0 小时", DeviceNodesManager.formatRunningDays(0L))
        assertEquals("运行 5 小时", DeviceNodesManager.formatRunningDays(5L * 3_600L))
    }

    @Test
    fun convertsSnapshotIntoGuardNodesPerService() {
        val body = """
            {
              "version": 2,
              "node_name": "tokyo",
              "uptime_sec": 86400,
              "services": [
                { "id": "dsh", "label": "代理", "process": "dsh-agent", "alive": true, "uptime_sec": 3600 },
                { "id": "bot", "label": "机器人", "process": "fun-bot", "alive": false }
              ]
            }
        """.trimIndent()
        val snap = DeviceNodesManager.parseProbeResponse(body).copy(reachable = true, latencyMs = 88)

        val guard = snap.toGuardSnapshot(nodeId = "vps-1", nodeLabel = "东京探针")

        assertEquals("vps-1", guard.nodeId)
        assertEquals("东京探针", guard.nodeLabel)
        assertTrue(guard.reachable)
        assertEquals(2, guard.services.size)
        assertTrue(guard.services[0].online)
        assertFalse(guard.services[1].online)
        assertTrue(guard.services[0].id.startsWith("vps-1:"))
    }

    @Test
    fun sanitizesLegacySshModeIntoReadOnlyProbe() {
        assertEquals(VpsProbeAuthMode.HTTPS_READONLY_PROBE, VpsProbeAuthMode.sanitize("SSH_ED25519_READONLY"))
        assertEquals(VpsProbeAuthMode.HTTPS_READONLY_PROBE, VpsProbeAuthMode.sanitize(null))
        assertEquals(VpsProbeAuthMode.HTTPS_READONLY_PROBE, VpsProbeAuthMode.sanitize("HTTPS_READONLY_PROBE"))
    }

    @Test
    fun codecStripsSshOnlyFieldsAndKeepsHttpsProbe() {
        val legacyJson = """
            {
              "enabled": true,
              "displayName": "旧节点",
              "probeMode": "SSH_ED25519_READONLY",
              "probeUrl": "https://probe.example.com/status",
              "bearerToken": "token-abc",
              "sshHost": "203.0.113.9",
              "sshPort": 2222,
              "sshUser": "root"
            }
        """.trimIndent()

        val nodes = VpsNodeCodec.decodeLegacy(legacyJson)
        assertEquals(1, nodes.size)
        assertEquals(VpsProbeAuthMode.HTTPS_READONLY_PROBE.name, nodes[0].probeMode)
        assertFalse(nodes[0].probeMode.contains("SSH"))
    }

    @Test
    fun codecRoundTripsMultipleNodes() {
        val nodes = listOf(
            VpsNodeConfig(id = "vps-1", enabled = true, displayName = "东京", probeUrl = "https://a.example.com/status"),
            VpsNodeConfig(id = "vps-2", enabled = false, displayName = "新加坡", probeUrl = "http://100.70.1.2/status"),
        )
        val encoded = VpsNodeCodec.encodeList(nodes)
        val decoded = VpsNodeCodec.decodeList(encoded)
        assertEquals(2, decoded.size)
        assertEquals("vps-1", decoded[0].id)
        assertEquals("vps-2", decoded[1].id)
    }

    // v3：security_summary --------------------------------------------------------

    @Test
    fun parsesV3SecuritySummaryObjectIntoCustomCard() {
        val body = """
            {
              "version": 3,
              "node_name": "hk-probe",
              "uptime_sec": 864000,
              "cpu_pct": 8.4,
              "mem_pct": 52.1,
              "disk_pct": 71.0,
              "security_summary": { "title": "安全哨兵", "value": "全部通过", "status": "ok" },
              "services": [
                { "id": "dsh", "label": "代理", "process": "dsh-agent", "alive": true, "uptime_sec": 3600 }
              ],
              "custom_cards": [
                { "title": "HTTPS 证书", "value": "剩余 42 天", "status": "warn" }
              ]
            }
        """.trimIndent()

        val snap = DeviceNodesManager.parseProbeResponse(body)

        assertEquals(3, snap.version)
        assertEquals("hk-probe", snap.host)
        assertEquals(2, snap.customCards.size)
        val security = snap.customCards.first { it.title == "安全哨兵" }
        assertEquals("全部通过", security.value)
        assertEquals("ok", security.normalizedStatus)
        assertEquals("warn", snap.customCards.first { it.title == "HTTPS 证书" }.normalizedStatus)
    }

    @Test
    fun parsesV3SecuritySummaryStringWithInferredStatus() {
        val body = """
            {
              "version": 3,
              "node_name": "sg",
              "security_summary": "HTTPS 证书即将过期（剩余 5 天）",
              "custom_cards": []
            }
        """.trimIndent()

        val snap = DeviceNodesManager.parseProbeResponse(body)
        assertEquals(3, snap.version)
        assertEquals(1, snap.customCards.size)
        assertEquals("warn", snap.customCards[0].normalizedStatus)

        val failing = DeviceNodesManager.parseProbeResponse(
            """{"version":3,"node_name":"x","security_summary":"Docker 健康检查失败"}""",
        )
        assertEquals("error", failing.customCards[0].normalizedStatus)
    }

    @Test
    fun securitySummaryBlankOrMissingProducesNoCard() {
        assertNull(DeviceNodesManager.securitySummaryCard(null))
        val snap = DeviceNodesManager.parseProbeResponse(
            """{"version":3,"node_name":"x","security_summary":{}}""",
        )
        assertTrue(snap.customCards.isEmpty())
    }

    // 旧版嵌套 system{} ------------------------------------------------------------

    @Test
    fun parsesLegacyNestedSystemBlockForMemoryDiskAndUptime() {
        val body = """
            {
              "hostname": "legacy-nested",
              "system": {
                "memory": { "used_percent": 61.5 },
                "disk": { "used_percent": 74.25 },
                "uptime_seconds": 259200
              },
              "processes": [
                { "name": "dsh-agent", "alive": true, "uptime_sec": 7200 }
              ]
            }
        """.trimIndent()

        val snap = DeviceNodesManager.parseProbeResponse(body)

        assertEquals("legacy-nested", snap.host)
        assertEquals(61.5f, snap.memPct, 0.01f)
        assertEquals(74.25f, snap.diskPct, 0.01f)
        assertEquals(259200L, snap.uptimeSec)
        assertEquals(3L, snap.runningDays)
        assertEquals(1, snap.processes.size)
        assertTrue(snap.reachable)
    }

    @Test
    fun topLevelV3FieldsWinOverNestedSystemBlock() {
        val body = """
            {
              "version": 3,
              "node_name": "priority",
              "uptime_sec": 172800,
              "mem_pct": 33.0,
              "disk_pct": 44.0,
              "system": {
                "memory": { "used_percent": 99.0 },
                "disk": { "used_percent": 99.0 },
                "uptime_seconds": 1
              }
            }
        """.trimIndent()

        val snap = DeviceNodesManager.parseProbeResponse(body)
        assertEquals(33.0f, snap.memPct, 0.01f)
        assertEquals(44.0f, snap.diskPct, 0.01f)
        assertEquals(172800L, snap.uptimeSec)
    }
}
