package com.starrim.andriodhajimi.feature.pclink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HajimiLinkUriSecurityTest {

    private val sampleFp = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
    // hajimilink://vps -----------------------------------------------------------

    @Test
    fun importsHttpsVpsProbeUri() {
        val raw = "hajimilink://vps?v=1&n=Tokyo%20Probe&u=https%3A%2F%2Fprobe.example.com%2Fstatus" +
            "&t=secret-token&h=hmac-key&fp=$sampleFp"

        val parsed = HajimiLinkUriParser.parseVps(raw).getOrThrow()
        assertEquals(1, parsed.version)
        assertEquals("Tokyo Probe", parsed.name)
        assertEquals("https://probe.example.com/status", parsed.url)
        assertEquals("secret-token", parsed.token)
        assertEquals("hmac-key", parsed.hmac)
        assertEquals(sampleFp, parsed.certFingerprint)
    }

    @Test
    fun allowsCleartextHttpOnlyForTailscaleAndPrivateLan() {
        val tailscale = "hajimilink://vps?v=1&n=ts&u=http%3A%2F%2F100.70.1.2%3A9100%2Fstatus&t=tk"
        assertTrue(HajimiLinkUriParser.parseVps(tailscale).isSuccess)

        val loopback = "hajimilink://vps?v=1&n=local&u=http%3A%2F%2F127.0.0.1%3A9100%2Fstatus&t=tk"
        assertTrue(HajimiLinkUriParser.parseVps(loopback).isSuccess)

        val lan10 = "hajimilink://vps?v=1&n=lan&u=http%3A%2F%2F10.0.0.8%2Fstatus&t=tk"
        assertTrue(HajimiLinkUriParser.parseVps(lan10).isSuccess)

        val lan172 = "hajimilink://vps?v=1&n=lan&u=http%3A%2F%2F172.20.1.5%2Fstatus&t=tk"
        assertTrue(HajimiLinkUriParser.parseVps(lan172).isSuccess)

        val lan192 = "hajimilink://vps?v=1&n=lan&u=http%3A%2F%2F192.168.31.12%2Fstatus&t=tk"
        assertTrue(HajimiLinkUriParser.parseVps(lan192).isSuccess)
    }

    @Test
    fun rejectsPlainHttpPublicVpsUriWithSecurityReason() {
        val raw = "hajimilink://vps?v=1&n=bad&u=http%3A%2F%2F203.0.113.10%3A9100%2Fstatus&t=tk"
        val result = HajimiLinkUriParser.parseVps(raw)
        assertTrue(result.isFailure)
        val message = result.exceptionOrNull()?.message.orEmpty()
        assertTrue("必须给出安全原因，实际：$message", message.contains("HTTPS") || message.contains("安全"))
    }

    @Test
    fun rejectsPublicDomainHttpUri() {
        val raw = "hajimilink://vps?v=1&n=bad&u=http%3A%2F%2Fprobe.example.com%2Fstatus&t=tk"
        assertTrue(HajimiLinkUriParser.parseVps(raw).isFailure)
    }

    @Test
    fun rejectsVpsUriWithoutToken() {
        val raw = "hajimilink://vps?v=1&n=no-token&u=https%3A%2F%2Fprobe.example.com%2Fstatus"
        val result = HajimiLinkUriParser.parseVps(raw)
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("Token"))
    }

    @Test
    fun rejectsVpsUriWithoutUrl() {
        val raw = "hajimilink://vps?v=1&n=no-url&t=tk"
        assertTrue(HajimiLinkUriParser.parseVps(raw).isFailure)
    }

    @Test
    fun rejectsMalformedCertFingerprint() {
        val raw = "hajimilink://vps?v=1&n=fp&u=https%3A%2F%2Fa.example.com%2Fstatus&t=tk&fp=deadbeef"
        assertTrue(HajimiLinkUriParser.parseVps(raw).isFailure)
    }

    // hajimilink://sync ----------------------------------------------------------

    @Test
    fun parsesSyncQuotaUriWithBase64UrlPayload() {
        val json = """{"accounts":[{"id":"a1"}],"version":1}"""
        val encoded = HajimiLinkUriParser.encodeBase64UrlJson(json)
        val raw = "hajimilink://sync?v=1&m=quota&p=$encoded"

        val parsed = HajimiLinkUriParser.parseSync(raw).getOrThrow()
        assertEquals(1, parsed.version)
        assertEquals(SyncModule.QUOTA, parsed.module)
        assertEquals(json, parsed.payloadJson)
    }

    @Test
    fun parsesEverySyncModule() {
        val json = """{"ok":true}"""
        val encoded = HajimiLinkUriParser.encodeBase64UrlJson(json)
        for (module in SyncModule.entries) {
            val raw = "hajimilink://sync?v=1&m=${module.wireName}&p=$encoded"
            val parsed = HajimiLinkUriParser.parseSync(raw).getOrThrow()
            assertEquals(module, parsed.module)
            assertEquals(json, parsed.payloadJson)
        }
    }

    @Test
    fun roundTripsVpsNodePayloadThroughSyncUri() {
        val nodes = listOf(
            VpsNodeConfig(
                id = "vps-1",
                enabled = true,
                displayName = "东京",
                probeUrl = "https://probe.example.com/status",
                bearerToken = "tk",
                hmacSecret = "hm",
            ),
        )
        val encoded = HajimiLinkUriParser.encodeBase64UrlJson(VpsNodeCodec.encodeList(nodes))
        val raw = "hajimilink://sync?v=1&m=vps&p=$encoded"

        val parsed = HajimiLinkUriParser.parseSync(raw).getOrThrow()
        val decoded = VpsNodeCodec.decodeList(parsed.payloadJson)
        assertEquals(1, decoded.size)
        assertEquals("东京", decoded[0].displayName)
        assertEquals("https://probe.example.com/status", decoded[0].probeUrl)
    }

    @Test
    fun rejectsSyncWithUnknownModule() {
        val encoded = HajimiLinkUriParser.encodeBase64UrlJson("""{"a":1}""")
        val raw = "hajimilink://sync?v=1&m=evil&p=$encoded"
        val result = HajimiLinkUriParser.parseSync(raw)
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("quota"))
    }

    @Test
    fun rejectsSyncWithMissingPayload() {
        assertTrue(HajimiLinkUriParser.parseSync("hajimilink://sync?v=1&m=quota").isFailure)
    }

    @Test
    fun rejectsSyncPayloadThatIsNotJson() {
        val encoded = HajimiLinkUriParser.encodeBase64UrlJson("not-a-json-object")
        val raw = "hajimilink://sync?v=1&m=quota&p=$encoded"
        assertTrue(HajimiLinkUriParser.parseSync(raw).isFailure)
    }

    @Test
    fun rejectsSyncPayloadThatIsNotBase64() {
        val raw = "hajimilink://sync?v=1&m=quota&p=%%%notbase64%%%"
        assertTrue(HajimiLinkUriParser.parseSync(raw).isFailure)
    }

    // 统一入口 -------------------------------------------------------------------

    @Test
    fun dispatchesPairUriToPcPairing() {
        val raw = "hajimilink://pair?n=PC&p=8765&t=legacy_secret&h=127.0.0.1"
        val payload = HajimiLinkUriParser.parse(raw).getOrThrow()
        assertTrue(payload is HajimiLinkPayload.PcPair)
        assertEquals(raw, (payload as HajimiLinkPayload.PcPair).raw)
    }

    @Test
    fun dispatchesVpsAndSyncUriFromUnifiedEntry() {
        val vps = "hajimilink://vps?v=1&n=n&u=https%3A%2F%2Fa.example.com%2Fstatus&t=tk"
        assertTrue(HajimiLinkUriParser.parse(vps).getOrThrow() is HajimiLinkPayload.VpsImport)

        val encoded = HajimiLinkUriParser.encodeBase64UrlJson("""{"k":1}""")
        val sync = "hajimilink://sync?v=1&m=nodes&p=$encoded"
        assertTrue(HajimiLinkUriParser.parse(sync).getOrThrow() is HajimiLinkPayload.SyncImport)
    }

    @Test
    fun rejectsNonHajimiSchemeAndUnknownHost() {
        assertTrue(HajimiLinkUriParser.parse("https://example.com/vps").isFailure)
        assertTrue(HajimiLinkUriParser.parse("hajimilink://unknown?v=1").isFailure)
        assertTrue(HajimiLinkUriParser.parse("").isFailure)
    }

    @Test
    fun decodesBase64UrlWithOrWithoutPadding() {
        val json = """{"hello":"世界"}"""
        val encoded = HajimiLinkUriParser.encodeBase64UrlJson(json)
        assertFalse(encoded.contains('='))
        assertEquals(json, HajimiLinkUriParser.decodeBase64UrlJson(encoded))
        assertEquals(json, HajimiLinkUriParser.decodeBase64UrlJson("$encoded=="))
    }

    // 载荷边界：16 KB 上限 ---------------------------------------------------------

    @Test
    fun rejectsSyncPayloadLargerThan16Kb() {
        val hugeValue = "A".repeat(17 * 1024)
        val hugeJson = """{"blob":"$hugeValue"}"""
        val encoded = HajimiLinkUriParser.encodeBase64UrlJson(hugeJson)
        val raw = "hajimilink://sync?v=1&m=quota&p=$encoded"

        val result = HajimiLinkUriParser.parseSync(raw)
        assertTrue("超 16 KB 载荷必须被拒绝", result.isFailure)
        val message = result.exceptionOrNull()?.message.orEmpty()
        assertTrue("必须给出体积超限原因，实际：$message", message.contains("过大") || message.contains("16 KB"))
        assertEquals(16 * 1024, HajimiLinkUriParser.MAX_SYNC_PAYLOAD_BYTES)
    }

    @Test
    fun acceptsSyncPayloadJustUnder16Kb() {
        // 构造刚好小于 16 KB 的合法 JSON
        val padding = "B".repeat(15 * 1024)
        val json = """{"blob":"$padding"}"""
        val encoded = HajimiLinkUriParser.encodeBase64UrlJson(json)
        val raw = "hajimilink://sync?v=1&m=quota&p=$encoded"
        val parsed = HajimiLinkUriParser.parseSync(raw).getOrThrow()
        assertEquals(json, parsed.payloadJson)
        assertTrue(parsed.payloadJson.toByteArray(Charsets.UTF_8).size <= HajimiLinkUriParser.MAX_SYNC_PAYLOAD_BYTES)
    }

    @Test
    fun rejectsOverlongVpsSecretInsteadOfStoringIt() {
        val longToken = "t".repeat(600)
        val raw = "hajimilink://vps?v=1&n=n&u=https%3A%2F%2Fa.example.com%2Fstatus&t=$longToken"
        val result = HajimiLinkUriParser.parseVps(raw)
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("过长"))
    }

    // 含 hmacSecret 的 VPS 导入 ---------------------------------------------------

    @Test
    fun importsVpsUriWithHmacSecretAndFingerprint() {
        val raw = "hajimilink://vps?v=1&n=Tokyo&u=https%3A%2F%2Fprobe.example.com%2Fstatus" +
            "&t=token-123456&h=hmac-abcdef0123456789&fp=$sampleFp"

        val parsed = HajimiLinkUriParser.parseVps(raw).getOrThrow()
        assertEquals("hmac-abcdef0123456789", parsed.hmac)
        assertEquals(sampleFp, parsed.certFingerprint)

        val preview = SecureImportPreviewBuilder.forVps(parsed)
        // 脱敏摘要绝不出现完整凭据
        assertFalse(preview.credentialLines.joinToString(" ").contains("hmac-abcdef0123456789"))
        assertFalse(preview.credentialLines.joinToString(" ").contains("token-123456"))
        assertTrue(preview.credentialLines.any { it.startsWith("HMAC 密钥:") })
        assertTrue(preview.credentialLines.any { it.startsWith("Token:") })
        assertEquals("VPS 探针", preview.targetType)
        assertEquals("Tokyo", preview.targetName)
    }

    @Test
    fun rejectsPlainHttpPublicVpsUriEvenWhenTokenLooksValid() {
        val raw = "hajimilink://vps?v=1&n=bad&u=http%3A%2F%2Fevil.example.com%2Fprobe&t=tk&h=hm"
        val message = HajimiLinkUriParser.parseVps(raw).exceptionOrNull()?.message.orEmpty()
        assertTrue("必须明确拒绝公网明文 HTTP，实际：$message", message.contains("HTTPS") || message.contains("http"))
    }

    // 凭据脱敏格式化 ---------------------------------------------------------------

    @Test
    fun masksCredentialsKeepingOnlyShortHeadAndTail() {
        assertEquals("9f3a••••e21c", SecureImportPreviewBuilder.maskCredential("9f3a111122223333e21c"))
        assertEquals("••••", SecureImportPreviewBuilder.maskCredential("short"))
        assertEquals("未提供", SecureImportPreviewBuilder.maskCredential("   "))
        // 无论输入多长，输出都不含完整原文
        val long = "A".repeat(200) + "Z".repeat(200)
        val masked = SecureImportPreviewBuilder.maskCredential(long)
        assertFalse(masked.contains(long))
        assertTrue(masked.length < 20)
    }

    @Test
    fun buildsMaskedPreviewForQuotaSyncPayload() {
        val payloadJson = """{"accounts":[{"id":"a1","apiKey":"sk-local-test-only"}],"version":2}"""
        val encoded = HajimiLinkUriParser.encodeBase64UrlJson(payloadJson)
        val sync = HajimiLinkUriParser.parseSync("hajimilink://sync?v=2&m=quota&p=$encoded").getOrThrow()

        val preview = SecureImportPreviewBuilder.forSync(sync)
        assertEquals("AI 额度", preview.targetType)
        val joined = preview.credentialLines.joinToString(" ")
        assertTrue("必须展示脱敏后的 API Key 行", joined.contains("API Key: sk-l"))
        assertFalse("绝不出现完整 API Key", joined.contains("sk-local-test-only"))
        assertFalse("绝不出现 JSON 原文", joined.contains("\"accounts\""))
        assertTrue(preview.detailLines.any { it.contains("16 KB") })
    }

    @Test
    fun safeHostStripsPathAndQueryForPreview() {
        assertEquals(
            "probe.example.com:9100",
            SecureImportPreviewBuilder.safeHost("https://probe.example.com:9100/status?token=secret"),
        )
    }
}
