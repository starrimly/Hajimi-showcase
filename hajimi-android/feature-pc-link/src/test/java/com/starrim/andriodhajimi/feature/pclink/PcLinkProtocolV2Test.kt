package com.starrim.andriodhajimi.feature.pclink

import com.starrim.andriodhajimi.core.state.ProtocolRealm
import com.starrim.andriodhajimi.core.state.ProtocolV3Envelope
import com.starrim.andriodhajimi.core.state.PulseSemantics
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PcLinkProtocolV2Test {

    private val sampleFp = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun parsesV2EncryptedQrPayloadWithOneTimeTokenAndCertFingerprint() {
        val raw = "hajimilink://pair?v=2&n=DESKTOP-STARRIM&p=8765&h=192.168.1.105,127.0.0.1&pt=ot_token_xyz987&fp=$sampleFp&tls=1"
        val parsed = ParsedQrPairPayload.parse(raw).getOrThrow()

        assertEquals(2, parsed.protocolVersion)
        assertEquals("DESKTOP-STARRIM", parsed.deviceName)
        assertEquals(8765, parsed.port)
        assertEquals("ot_token_xyz987", parsed.oneTimePairToken)
        assertTrue(parsed.useTls)
        assertEquals(sampleFp, parsed.certFingerprint)
        assertEquals(listOf("192.168.1.105", "127.0.0.1"), parsed.hosts)
    }

    @Test
    fun rejectsTlsQrWithoutValidSha256Fingerprint() {
        val bad = "hajimilink://pair?v=2&n=PC&p=8765&h=192.168.1.2&pt=abc&fp=deadbeef&tls=1"
        assertTrue(ParsedQrPairPayload.parse(bad).isFailure)
    }

    @Test
    fun preservesBackwardCompatibilityWithV1LegacyQr() {
        val legacy = "hajimilink://pair?n=LegacyPC&p=8765&t=legacy_secret&h=127.0.0.1"
        val parsed = ParsedQrPairPayload.parse(legacy).getOrThrow()
        assertEquals(1, parsed.protocolVersion)
        assertFalse(parsed.useTls)
        assertEquals("legacy_secret", parsed.token)
        assertEquals("", parsed.oneTimePairToken)
    }

    @Test
    fun parsesUdpDiscoveryAnnounceWithTlsPinning() {
        val announceJson = """
            {
              "type": "hajimi_announce",
              "v": 2,
              "host_name": "STARRIM-WIN11",
              "port": 8765,
              "tls": true,
              "cert_fingerprint": "${sampleFp.uppercase()}",
              "hosts": ["192.168.50.88", "127.0.0.1"]
            }
        """.trimIndent()
        val pc = LanPcDiscovery.parseUdpAnnounce(announceJson, "192.168.50.88")
        assertNotNull(pc)
        assertEquals("STARRIM-WIN11", pc!!.hostName)
        assertEquals("192.168.50.88", pc.ipAddress)
        assertEquals(8765, pc.port)
        assertTrue(pc.useTls)
        assertEquals(sampleFp, pc.certFingerprint)
    }

    @Test
    fun validatesAndComputesSha256CertFingerprints() {
        assertTrue(PinnedLanTlsFactory.isValidSha256Hex(sampleFp.uppercase().chunked(2).joinToString(":")))
        assertFalse(PinnedLanTlsFactory.isValidSha256Hex("not_a_fingerprint"))
        val digest = PinnedLanTlsFactory.sha256FingerprintHex("hajimi-test".toByteArray())
        assertEquals(64, digest.length)
        assertTrue(PinnedLanTlsFactory.isValidSha256Hex(digest))
    }

    // GET /api/processes/running -------------------------------------------------

    @Test
    fun parsesRunningProcessesStringArrayResponse() {
        val body = """{"processes":["chrome.exe","Code.exe","chrome.exe"],"total":2}"""
        val parsed = RunningProcessCodec.parse(body).getOrThrow()
        // 去重 + 忽略大小写排序
        assertEquals(listOf("chrome.exe", "Code.exe"), parsed)
    }

    @Test
    fun parsesRunningProcessesObjectArrayResponse() {
        val body = """
            {
              "processes": [
                { "name": "WeChat.exe", "pid_count": 3 },
                { "process_name": "dsh-agent.exe", "pid_count": 1 },
                { "name": "  " }
              ]
            }
        """.trimIndent()
        val parsed = RunningProcessCodec.parse(body).getOrThrow()
        assertEquals(listOf("dsh-agent.exe", "WeChat.exe"), parsed)
    }

    @Test
    fun parsesRunningProcessesBareArrayResponse() {
        val body = """["fun-bot.exe","notepad.exe"]"""
        assertEquals(listOf("fun-bot.exe", "notepad.exe"), RunningProcessCodec.parse(body).getOrThrow())
    }

    @Test
    fun rejectsMalformedRunningProcessesResponse() {
        assertTrue(RunningProcessCodec.parse("<html>502</html>").isFailure)
        assertTrue(RunningProcessCodec.parse("""{"processes":[]}""").getOrThrow().isEmpty())
    }

    @Test
    fun normalizesAndMergesProcessSelectionForPutRequest() {
        val merged = RunningProcessCodec.mergeSelection(
            currentlyWatched = listOf("Old.exe", " Chrome.exe "),
            selected = listOf("chrome.exe", "Code.exe", ""),
            keepUnselectedExisting = true,
        )
        assertEquals(listOf("Chrome.exe", "Code.exe", "Old.exe"), merged)

        val replaced = RunningProcessCodec.mergeSelection(
            currentlyWatched = listOf("Old.exe"),
            selected = listOf("Code.exe"),
            keepUnselectedExisting = false,
        )
        assertEquals(listOf("Code.exe"), replaced)
    }

    @Test
    fun capsProcessNameLengthAndCount() {
        val longName = "a".repeat(300) + ".exe"
        assertEquals(128, RunningProcessCodec.normalize(listOf(longName)).first().length)
        val many = (1..600).map { "proc-$it.exe" }
        assertEquals(500, RunningProcessCodec.normalize(many).size)
    }

    // Protocol v3 五态脉搏 ---------------------------------------------------------

    @Test
    fun parsesPulseStateReadyAndWarningFromStatusPayload() {
        val ready = json.decodeFromString<PcStatusPayload>(
            """{"type":"status","protocol_version":3,"pulse_state":"ready"}""",
        )
        assertEquals("ready", ready.pulseState)
        assertEquals(PulseSemantics.READY, ready.pulseSemantics)

        val warning = json.decodeFromString<PcStatusPayload>(
            """{"type":"status","protocol_version":3,"pulse_state":"warning"}""",
        )
        assertEquals("warning", warning.pulseState)
        assertEquals(PulseSemantics.WARNING, warning.pulseSemantics)
    }

    @Test
    fun missingOrUnknownPulseStateKeepsV2BackwardCompatibility() {
        val legacy = json.decodeFromString<PcStatusPayload>(
            """{"type":"status","protocol_version":2,"host_name":"OLD-PC","cpu_percent":12.5}""",
        )
        assertNull(legacy.pulseState)
        assertNull(legacy.pulseSemantics)
        assertEquals(12.5f, legacy.cpuPercent, 0.001f)

        val unknown = json.decodeFromString<PcStatusPayload>(
            """{"type":"status","protocol_version":2,"pulse_state":"unknown_state"}""",
        )
        assertNull(unknown.pulseSemantics)
    }

    @Test
    fun protocolV3EnvelopeMatchesV2ModuleEventParsing() {
        val v2Raw = """
            {"type":"module_event","module":"quota","action":"updated","payload":{"accounts":2,"ts":1796136900123}}
        """.trimIndent()
        val v3Raw = """
            {"v":3,"realm":"watch","action":"updated","payload":{"accounts":2,"ts":1796136900123},"ts":1796136900123}
        """.trimIndent()

        val v2 = ProtocolV3Envelope.decode(v2Raw)
        val v3 = ProtocolV3Envelope.decode(v3Raw)
        assertNotNull(v2)
        assertNotNull(v3)
        assertEquals(ProtocolRealm.WATCH, v2!!.realm)
        assertEquals(v3!!.realm, v2.realm)
        assertEquals(v3.action, v2.action)
        assertEquals(v3.payloadJson, v2.payloadJson)
        assertEquals(v3.ts, v2.ts)
    }

    // 剪贴板预览脱敏 ---------------------------------------------------------------

    @Test
    fun clipboardPreviewMasksTextAndKeepsMetadata() {
        val preview = ClipboardPreview.of(
            text = "https://example.com/secret-token-abcdef",
            originDevice = "STARRIM-WIN11",
            fromPc = true,
            nowMillis = 1_700_000_000_000L,
        )
        assertEquals("STARRIM-WIN11", preview.originDevice)
        assertTrue(preview.fromPc)
        assertEquals("https://example.com/secret-token-abcdef".length, preview.totalChars)
        assertFalse(preview.maskedText.contains("secret"))
        assertTrue(preview.maskedText.contains("•"))
    }
}
