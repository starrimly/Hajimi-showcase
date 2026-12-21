package com.starrim.andriodhajimi.feature.quota

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QuotaProvidersTest {

    @Test
    fun parsesDeepSeekOfficialBalanceJson() {
        val sampleJson = """
            {
              "is_available": true,
              "balance_infos": [
                {
                  "currency": "CNY",
                  "total_balance": "110.50",
                  "granted_balance": "10.00",
                  "topped_up_balance": "100.50"
                }
              ]
            }
        """.trimIndent()

        val snap = DeepSeekQuotaProvider.parseResponseBody(
            body = sampleJson,
            preferredCurrency = "CNY",
            consoleUrl = QuotaPlatformType.DEEPSEEK_OFFICIAL.defaultConsoleUrl,
            nowMillis = 1000L,
        )

        assertEquals(QuotaFetchStatus.OK, snap.fetchStatus)
        assertTrue(snap.isAvailable)
        assertEquals("CNY", snap.currency)
        assertEquals(110.50, snap.totalBalance ?: 0.0, 0.001)
        assertEquals(10.00, snap.grantedBalance ?: 0.0, 0.001)
        assertEquals(100.50, snap.toppedUpBalance ?: 0.0, 0.001)
    }

    @Test
    fun parsesOpenCodeGoWindowsAndDegradesGracefullyOnHtml() {
        val account = QuotaAccountConfig(
            platform = QuotaPlatformType.OPENCODE_GO,
            displayName = "OpenCode Go 主力",
            apiKey = "oc_test_1234567890",
            manualBalance = 10.0,
        )

        val validJson = """
            {
              "rolling": { "status": "ok", "percent": 35, "resetsAt": "2026-12-01T04:00:00Z" },
              "weekly": { "status": "ok", "percent": 22, "resetsAt": "2026-12-06T00:00:00Z" },
              "monthly": { "status": "ok", "percent": 18, "resetsAt": "2026-12-31T00:00:00Z" }
            }
        """.trimIndent()

        val okSnap = OpenCodeGoQuotaProvider.parseResponseBody(
            body = validJson,
            account = account,
            consoleUrl = QuotaPlatformType.OPENCODE_GO.defaultConsoleUrl,
            nowMillis = 2000L,
        )
        assertEquals(QuotaFetchStatus.OK, okSnap.fetchStatus)
        assertEquals(3, okSnap.windows.size)
        assertEquals(35, okSnap.windows[0].percent)
        assertEquals("5小时", okSnap.windows[0].label)

        val degradedSnap = OpenCodeGoQuotaProvider.parseResponseBody(
            body = "<html><body>Moved</body></html>",
            account = account,
            consoleUrl = QuotaPlatformType.OPENCODE_GO.defaultConsoleUrl,
            nowMillis = 3000L,
        )
        assertEquals(QuotaFetchStatus.DEGRADED_MANUAL, degradedSnap.fetchStatus)
        assertEquals(10.0, degradedSnap.totalBalance ?: 0.0, 0.001)
    }

    @Test
    fun masksApiKeysAndDetectsThresholdsCorrectly() {
        assertEquals("sk-****3a9f", QuotaFormatting.maskApiKey("sk-1234567890abcdef3a9f"))
        assertEquals("未配置 Key", QuotaFormatting.maskApiKey("   "))

        val lowDeepSeek = QuotaAccountConfig(
            platform = QuotaPlatformType.DEEPSEEK_OFFICIAL,
            displayName = "DS",
            lowBalanceThreshold = 15.0,
            snapshot = QuotaSnapshot(
                fetchStatus = QuotaFetchStatus.OK,
                isAvailable = true,
                currency = "CNY",
                totalBalance = 9.50,
            ),
        )
        assertTrue(QuotaFormatting.isAlertTriggered(lowDeepSeek))

        val highOpenCode = QuotaAccountConfig(
            platform = QuotaPlatformType.OPENCODE_GO,
            displayName = "Go",
            highUsagePercentThreshold = 85,
            snapshot = QuotaSnapshot(
                fetchStatus = QuotaFetchStatus.OK,
                isAvailable = true,
                windows = listOf(QuotaWindowUsage("5小时", 90)),
            ),
        )
        assertTrue(QuotaFormatting.isAlertTriggered(highOpenCode))

        val healthy = lowDeepSeek.copy(snapshot = lowDeepSeek.snapshot.copy(totalBalance = 50.0))
        assertFalse(QuotaFormatting.isAlertTriggered(healthy))
    }

    @Test
    fun formatsResetCountdownInChinese() {
        val base = java.time.Instant.parse("2026-12-01T00:00:00Z").toEpochMilli()
        assertEquals("2小时15分后重置", formatResetCountdown("2026-12-01T02:15:00Z", nowMillis = base))
        assertEquals("3天2小时后重置", formatResetCountdown("2026-12-04T02:00:00Z", nowMillis = base))
        assertEquals("即将重置", formatResetCountdown("2026-11-30T23:55:00Z", nowMillis = base))
    }

    @Test
    fun parsesOpenAiModelsAndFlagsNewlyAppearedModels() {
        val target = ProviderModelsTarget(
            providerKey = "deepseek",
            providerName = "DeepSeek 官方",
            badge = "DS",
            modelsEndpoint = "https://api.deepseek.com/models",
            sourceDescription = "数据来源：DeepSeek 官方 GET /models 接口",
        )
        val firstPayload = """
            {
              "object": "list",
              "data": [
                { "id": "deepseek-chat", "owned_by": "deepseek" },
                { "id": "deepseek-reasoner", "owned_by": "deepseek" }
              ]
            }
        """.trimIndent()
        val firstParsed = ProviderModelsFetcher.parseOpenAiModelsResponse(firstPayload)
        assertEquals(2, firstParsed.size)

        // First fetch builds baseline: existing models should NOT be flagged as "新"
        val baseline = ProviderModelsFetcher.mergeCatalog(target, null, firstParsed, nowMillis = 10_000L)
        assertTrue(baseline.models.none { it.isNew })
        assertEquals(2, baseline.knownModelIds.size)

        // Second fetch adds deepseek-v4: only the newly discovered model should carry isNew = true
        val secondPayload = """
            {
              "data": [
                { "id": "deepseek-chat", "owned_by": "deepseek" },
                { "id": "deepseek-reasoner", "owned_by": "deepseek" },
                { "id": "deepseek-v4", "owned_by": "deepseek" }
              ]
            }
        """.trimIndent()
        val secondParsed = ProviderModelsFetcher.parseOpenAiModelsResponse(secondPayload)
        val updated = ProviderModelsFetcher.mergeCatalog(target, baseline, secondParsed, nowMillis = 20_000L)
        assertEquals(3, updated.models.size)
        val v4 = updated.models.first { it.id == "deepseek-v4" }
        assertTrue(v4.isNew)
        assertFalse(updated.models.first { it.id == "deepseek-chat" }.isNew)
    }

    @Test
    fun parsesCommandCodeGoatCreditsSummaryAndSubscriptionAndPreservesCacheOnError() {
        val baseNow = java.time.Instant.parse("2026-12-01T00:00:00Z").toEpochMilli()
        val account = QuotaAccountConfig(
            platform = QuotaPlatformType.COMMAND_CODE_GOAT,
            displayName = "Command Code GOAT",
            apiKey = "cc_live_demo_key_12345",
        )

        val creditsJson = """
            {
              "currency": "USD",
              "available_credits": 42.75,
              "limits": {
                "five_hour": { "used": 32, "limit": 100, "resets_at": "2026-12-01T03:30:00Z" },
                "weekly": { "percent": 48, "resets_at": "2026-12-07T00:00:00Z" }
              }
            }
        """.trimIndent()
        val summaryJson = """
            {
              "total_cost": 18.25,
              "total_tokens": 2450000,
              "total_requests": 312
            }
        """.trimIndent()
        val subscriptionsJson = """
            {
              "subscriptions": [
                {
                  "plan_name": "GOAT",
                  "status": "active",
                  "current_period_end": "2026-12-20T00:00:00Z"
                }
              ]
            }
        """.trimIndent()

        val snap = CommandCodeGoatQuotaProvider.parseCombinedResponses(
            creditsBody = creditsJson,
            summaryBody = summaryJson,
            subscriptionsBody = subscriptionsJson,
            account = account,
            consoleUrl = QuotaPlatformType.COMMAND_CODE_GOAT.defaultConsoleUrl,
            nowMillis = baseNow,
        )

        assertEquals(QuotaFetchStatus.OK, snap.fetchStatus)
        assertTrue(snap.isAvailable)
        assertEquals(42.75, snap.totalBalance ?: 0.0, 0.001)
        assertEquals("GOAT", snap.subscriptionTier)
        assertEquals("2026-12-20T00:00:00Z", snap.subscriptionResetAtIso)
        assertEquals(2, snap.windows.size)
        assertEquals("5小时", snap.windows[0].label)
        assertEquals(32, snap.windows[0].percent)
        assertEquals("每周", snap.windows[1].label)
        assertEquals(48, snap.windows[1].percent)
        assertTrue(snap.periodSummary.orEmpty().contains("18.25"))
        assertTrue(snap.periodSummary.orEmpty().contains("2.5M tokens"))

        // If upstream temporarily breaks with HTML, cached snapshot values must be preserved cleanly
        val cachedAccount = account.copy(snapshot = snap)
        val degraded = CommandCodeGoatQuotaProvider.parseCombinedResponses(
            creditsBody = "<html>502 Bad Gateway</html>",
            summaryBody = null,
            subscriptionsBody = null,
            account = cachedAccount,
            consoleUrl = QuotaPlatformType.COMMAND_CODE_GOAT.defaultConsoleUrl,
            nowMillis = baseNow + 60_000L,
        )
        assertEquals(QuotaFetchStatus.ERROR, degraded.fetchStatus)
        assertEquals(42.75, degraded.totalBalance ?: 0.0, 0.001)
        assertEquals("GOAT", degraded.subscriptionTier)
        assertEquals(2, degraded.windows.size)
    }

    @Test
    fun enforcesCliUserAgentAndCustomPathsForCommandCodeGoatAndModels() = kotlinx.coroutines.runBlocking {
        val observedHeaders = java.util.concurrent.CopyOnWriteArrayList<Pair<String, String>>()
        val mockClient = okhttp3.OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val ua = req.header("User-Agent").orEmpty()
                observedHeaders.add(req.url.encodedPath to ua)
                val bodyJson = when {
                    req.url.encodedPath.endsWith("/custom/credits") ->
                        """{"remaining_credits": 25.0, "five_hour": {"percent": 20}}"""
                    req.url.encodedPath.endsWith("/alpha/usage/summary") ->
                        """{"cost_usd": 4.5, "requests": 42}"""
                    req.url.encodedPath.endsWith("/alpha/billing/subscriptions") ->
                        """{"plan": "GOAT", "status": "active", "renews_at": "2026-12-31T00:00:00Z"}"""
                    req.url.encodedPath.endsWith("/provider/v1/models") ->
                        """{"data": [{"id": "command-code-goat-pro", "owned_by": "commandcode"}]}"""
                    else -> """{}"""
                }
                okhttp3.Response.Builder()
                    .request(req)
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(bodyJson.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val provider = CommandCodeGoatQuotaProvider(mockClient)
        val acc = QuotaAccountConfig(
            platform = QuotaPlatformType.COMMAND_CODE_GOAT,
            displayName = "CC GOAT",
            apiKey = "cc_secret_unit_test",
            customCreditsPath = "/custom/credits",
        )
        val snap = provider.fetch(acc)
        assertEquals(QuotaFetchStatus.OK, snap.fetchStatus)
        assertEquals(25.0, snap.totalBalance ?: 0.0, 0.001)
        assertEquals("GOAT", snap.subscriptionTier)

        val modelsFetcher = ProviderModelsFetcher(mockClient)
        val catalog = modelsFetcher.fetchCatalog(
            target = ProviderModelsTarget(
                providerKey = "commandcode",
                providerName = "Command Code GOAT",
                badge = "CC",
                modelsEndpoint = QuotaPlatformType.COMMAND_CODE_GOAT.defaultModelsEndpoint,
                sourceDescription = QuotaPlatformType.COMMAND_CODE_GOAT.modelsSourceDescription,
                apiKey = "cc_secret_unit_test",
                customUserAgent = QuotaPlatformType.COMMAND_CODE_GOAT.customUserAgent,
            ),
            previous = null,
            nowMillis = 5000L,
        )
        assertEquals(1, catalog.models.size)
        assertEquals("command-code-goat-pro", catalog.models.first().id)

        // Every single request to Command Code MUST carry User-Agent: cli
        assertEquals(4, observedHeaders.size)
        assertTrue(observedHeaders.all { it.second == "cli" })
        assertTrue(observedHeaders.any { it.first == "/custom/credits" })
        assertTrue(observedHeaders.any { it.first == "/provider/v1/models" })
    }
}
