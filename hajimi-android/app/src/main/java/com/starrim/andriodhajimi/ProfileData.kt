package com.starrim.andriodhajimi

import com.starrim.andriodhajimi.feature.pclink.VpsNodeConfig
import com.starrim.andriodhajimi.feature.quota.QuotaAccountConfig
import com.starrim.andriodhajimi.feature.quota.QuotaPlatformType as Platform
import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Configuration only. Local budgets, activity, notes and guard bindings stay on the phone. */
internal object ProfileData {
    private val idFormat = Regex("[A-Za-z0-9_.:-]{1,128}")
    private val pinFormat = Regex("[a-f0-9]{64}")
    private val defaults = mapOf(
        Platform.DEEPSEEK_OFFICIAL to "deepseek",
        Platform.COMMAND_CODE_GOAT to "commandcode",
        Platform.OPENCODE_GO to "opencode",
    )

    private fun origin(url: String): String {
        val uri = URI(url)
        require(url.length in 1..2048 && uri.scheme == "https" && !uri.host.isNullOrBlank())
        require(uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null)
        require(uri.port == -1 || uri.port in 1..65535)
        require(uri.normalize() == uri)
        return "https://" + uri.rawAuthority
    }

    private fun defaultUrl(type: Platform): String {
        if (type == Platform.CUSTOM_MANUAL) return ""
        val url = origin(type.defaultModelsEndpoint)
        return if (type == Platform.OPENCODE_GO) url.replace("://", "://api.") else url
    }

    private fun QuotaAccountConfig.address() = customApiBaseUrl.trimEnd('/').ifBlank {
        if (platform == Platform.CUSTOM_MANUAL) customModelsEndpoint.removeSuffix("/models").trimEnd('/')
        else defaultUrl(platform)
    }

    private fun JSONObject.text(field: String, limit: Int = 4096): String {
        val value = get(field) as String
        require(value.length <= limit && value == value.trim() && value.none { it.isISOControl() || it.category == CharCategory.FORMAT })
        return value
    }

    private fun JSONObject.rows(key: String): Map<String, JSONObject> {
        val array = getJSONArray(key)
        require(array.length() <= 64)
        return buildMap {
            repeat(array.length()) { i ->
                val row = array.getJSONObject(i)
                val id = row.text("id", 128)
                require(idFormat.matches(id) && put(id, row) == null)
            }
        }
    }

    private fun index(accounts: List<QuotaAccountConfig>): Map<String, QuotaAccountConfig> = buildMap {
        for (account in accounts) {
            val url = account.address()
            if (runCatching { origin(url) }.isFailure) continue
            val alias = defaults[account.platform]
            val id = if (alias != null && alias !in this && accounts.none { it.id == alias }) alias else account.id
            require(idFormat.matches(id) && put(id, account) == null)
        }
    }

    fun snapshot(app: HajimiApplication): JSONObject =
        snapshot(app.quotaRepository.accounts.value, app.deviceNodesManager.vpsNodes.value)

    private fun snapshot(accounts: List<QuotaAccountConfig>, nodes: List<VpsNodeConfig>): JSONObject {
        val quotas = JSONArray()
        for ((id, account) in index(accounts)) {
            quotas.put(JSONObject().put("id", id).put("platform", account.platform.name)
                .put("name", account.displayName).put("url", account.address())
                .put("key", account.apiKey).put("enabled", account.enabled))
        }
        val devices = JSONArray()
        for (node in nodes) {
            val url = node.probeUrl
            if (!url.endsWith("/status") || runCatching { origin(url) }.isFailure) continue
            val pin = node.certFingerprint.lowercase().replace(":", "").replace(" ", "")
            devices.put(JSONObject().put("id", node.id).put("name", node.displayName)
                .put("url", url).put("token", node.bearerToken).put("hmac", node.hmacSecret)
                .put("pin", pin).put("enabled", node.enabled))
        }
        return JSONObject().put("quotas", quotas).put("nodes", devices)
    }

    private fun mergeAccounts(old: List<QuotaAccountConfig>, data: JSONObject): List<QuotaAccountConfig> {
        val existing = index(old)
        val result = old.associateByTo(linkedMapOf()) { it.id }
        for ((id, row) in data.rows("quotas")) {
            val previous = existing[id]
            val key = row.text("key")
            if (previous == null && key.isBlank()) continue
            val type = Platform.valueOf(row.text("platform", 64))
            require(id !in defaults.values || defaults[type] == id)
            require(previous?.platform == type || (previous == null && id !in result))
            val name = row.text("name", 128).also { require(it.isNotBlank() && '<' !in it) }
            val url = row.text("url", 2048).trimEnd('/')
            val host = origin(url)
            val canonical = defaultUrl(type)
            require(type == Platform.CUSTOM_MANUAL || type == Platform.COMMAND_CODE_GOAT || url == canonical)
            if (previous != null && previous.apiKey.isNotBlank()) {
                require(key.isNotBlank() && origin(previous.address()) == host)
                if (previous.apiKey != key && previous.customModelsEndpoint.isNotBlank()) {
                    require(origin(previous.customModelsEndpoint) == host ||
                        previous.customModelsEndpoint == type.defaultModelsEndpoint)
                }
            }
            val account = previous ?: QuotaAccountConfig(id = id, platform = type, displayName = name)
            val changed = key != account.apiKey || url != account.address()
            result[account.id] = account.copy(
                displayName = name, apiKey = key, enabled = row.get("enabled") as Boolean,
                customApiBaseUrl = if (url == account.address()) account.customApiBaseUrl else url,
                customModelsEndpoint = when {
                    type == Platform.CUSTOM_MANUAL && account.customModelsEndpoint.isBlank() -> "$url/models"
                    type == Platform.COMMAND_CODE_GOAT && host != canonical &&
                        (account.customModelsEndpoint.isBlank() || account.customModelsEndpoint == type.defaultModelsEndpoint) ->
                        url + URI(type.defaultModelsEndpoint).rawPath
                    else -> account.customModelsEndpoint
                },
                snapshot = if (!changed) account.snapshot else QuotaAccountConfig(
                    platform = type, displayName = name, currency = account.currency,
                    manualBalance = account.manualBalance).snapshot,
            )
        }
        return result.values.toList()
    }

    private fun mergeNodes(old: List<VpsNodeConfig>, data: JSONObject): List<VpsNodeConfig> {
        val result = old.associateByTo(linkedMapOf()) { it.id }
        for ((id, row) in data.rows("nodes")) {
            val previous = result[id]
            val url = row.text("url", 2048)
            val host = origin(url)
            require(url.endsWith("/status"))
            val token = row.text("token")
            val hmac = row.text("hmac")
            val pin = row.text("pin", 64)
            val enabled = row.get("enabled") as Boolean
            require(pin.isEmpty() || pinFormat.matches(pin))
            require(!enabled || token.isNotBlank() || hmac.isNotBlank())
            if (previous != null) {
                require(previous.probeUrl.endsWith("/status") && origin(previous.probeUrl) == host)
                require(previous.bearerToken.isBlank() || token.isNotBlank())
                require(previous.hmacSecret.isBlank() || hmac.isNotBlank())
                require(previous.certFingerprint.isBlank() || previous.certFingerprint.lowercase().replace(":", "").replace(" ", "") == pin)
            }
            result[id] = (previous ?: VpsNodeConfig(id = id)).copy(
                displayName = row.text("name", 128).also { require(it.isNotBlank() && '<' !in it) },
                enabled = enabled, probeUrl = url, bearerToken = token, hmacSecret = hmac, certFingerprint = pin,
            )
        }
        return result.values.toList()
    }

    /** A new row id must not let a peer redirect an existing secret to another service. */
    private fun checkBindings(accounts: List<QuotaAccountConfig>, nodes: List<VpsNodeConfig>, data: JSONObject) {
        val destinations = mutableMapOf<String, MutableSet<String>>()
        fun remember(secret: String, url: String) {
            if (secret.isNotEmpty()) destinations.getOrPut(secret) { mutableSetOf() }.add(url)
        }
        for (item in accounts) remember(item.apiKey, item.address())
        for (item in nodes) {
            remember(item.bearerToken, item.probeUrl)
            remember(item.hmacSecret, item.probeUrl)
        }
        for ((group, names) in listOf("quotas" to listOf("key"), "nodes" to listOf("token", "hmac"))) {
            for (row in data.rows(group).values) {
                val url = row.text("url", 2048)
                for (name in names) {
                    val secret = row.text(name)
                    destinations[secret]?.let { require(url in it) }
                    remember(secret, url)
                }
            }
        }
    }

    fun validate(app: HajimiApplication, data: JSONObject) = runCatching {
        checkBindings(app.quotaRepository.accounts.value, app.deviceNodesManager.vpsNodes.value, data)
        mergeAccounts(app.quotaRepository.accounts.value, data)
        mergeNodes(app.deviceNodesManager.vpsNodes.value, data)
    }.isSuccess

    suspend fun apply(app: HajimiApplication, data: JSONObject, expected: JSONObject? = null): Boolean =
        withContext(Dispatchers.IO) {
            try {
                app.quotaRepository.ensureLoaded()
                val accounts = app.quotaRepository.accounts.value
                val nodes = app.deviceNodesManager.vpsNodes.value
                if (expected != null && snapshot(accounts, nodes).toString() != expected.toString()) {
                    return@withContext false
                }
                checkBindings(accounts, nodes, data)
                val updated = mergeAccounts(accounts, data)
                val devices = mergeNodes(nodes, data)
                if (updated == accounts && devices == nodes) return@withContext true
                app.quotaRepository.commitProfileUpdate(accounts, updated) { payload ->
                    app.deviceNodesManager.commitProfileUpdate(nodes, devices, payload)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
        }
}
