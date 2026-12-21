package com.starrim.andriodhajimi.feature.pclink

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * 扫码导入前的脱敏预览：任何 `hajimilink://` 凭据在写入 Keystore 之前，
 * 必须先经用户确认。本对象只产出可安全展示的摘要，绝不携带任何明文密钥。
 */
data class SecureImportPreview(
    /** 目标类型，如「VPS 探针」「AI 额度」「如蜜 Notion」「节点配置」。 */
    val targetType: String,
    /** 展示用目标名称（节点名或域名）。 */
    val targetName: String,
    /** 脱敏凭据行，如 `Token: 9f3a••••e21c`。 */
    val credentialLines: List<String>,
    /** 补充说明行（协议 / 载荷大小 / 证书指纹等，均非敏感）。 */
    val detailLines: List<String>,
    val isSafe: Boolean = true,
) {
    val hasCredentials: Boolean get() = credentialLines.isNotEmpty()
}

/**
 * 纯 Kotlin 的脱敏与预览构建，便于 JVM 单测直接断言「不出现明文凭据」。
 */
object SecureImportPreviewBuilder {

    private const val MASK = "••••"

    private val json = Json { ignoreUnknownKeys = true }

    /** 凭据脱敏：保留前 4 位与后 4 位，中间固定四个圆点；过短则整体遮蔽。 */
    fun maskCredential(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return "未提供"
        if (trimmed.length <= 8) return MASK
        return trimmed.take(4) + MASK + trimmed.takeLast(4)
    }

    /** 仅展示域名（去掉路径与查询串），避免把探针路径中的临时参数泄露出去。 */
    fun safeHost(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        val withoutScheme = trimmed.substringAfter("://", trimmed)
        return withoutScheme.substringBefore('/').substringBefore('?').ifBlank { trimmed.take(48) }
    }

    fun forVps(vps: HajimiLinkPayload.VpsImport): SecureImportPreview {
        val lines = buildList {
            add("Token: ${maskCredential(vps.token)}")
            if (vps.hmac.isNotBlank()) add("HMAC 密钥: ${maskCredential(vps.hmac)}")
            if (vps.certFingerprint.isNotBlank()) {
                add("证书指纹: ${vps.certFingerprint.take(8)}${MASK}")
            }
        }
        val details = buildList {
            add("协议版本: v${vps.version}")
            add("探针地址: ${safeHost(vps.url)}")
            add("证书固定: ${if (vps.certFingerprint.isNotBlank()) "已启用" else "未提供"}")
        }
        return SecureImportPreview(
            targetType = "VPS 探针",
            targetName = vps.name.ifBlank { safeHost(vps.url) },
            credentialLines = lines,
            detailLines = details,
        )
    }

    fun forSync(sync: HajimiLinkPayload.SyncImport): SecureImportPreview {
        val size = sync.payloadJson.toByteArray(Charsets.UTF_8).size
        val details = buildList {
            add("协议版本: v${sync.version}")
            add("载荷大小: $size 字节（上限 16 KB）")
            topLevelKeys(sync.payloadJson).takeIf { it.isNotEmpty() }?.let {
                add("包含字段: ${it.take(6).joinToString(" / ")}")
            }
        }
        return SecureImportPreview(
            targetType = sync.module.displayName,
            targetName = "${sync.module.displayName}配置同步",
            credentialLines = maskedCredentialHints(sync),
            detailLines = details,
        )
    }

    fun forPayload(payload: HajimiLinkPayload): SecureImportPreview? = when (payload) {
        is HajimiLinkPayload.VpsImport -> forVps(payload)
        is HajimiLinkPayload.SyncImport -> forSync(payload)
        else -> null
    }

    /**
     * 从同步载荷中提取已知的敏感字段并逐一脱敏。
     *
     * 只读取顶层与 `accounts[0]` 中确认存在的敏感字段，输出永远是脱敏摘要；
     * 任何情况下都不返回 JSON 原文，也不做递归遍历以避免放大恶意结构。
     */
    private fun maskedCredentialHints(sync: HajimiLinkPayload.SyncImport): List<String> {
        val root = runCatching { json.parseToJsonElement(sync.payloadJson).jsonObject }.getOrNull()
            ?: return emptyList()
        val candidates = ArrayList<Pair<String, String>>()
        collectSecrets(root, candidates)
        val firstAccount = runCatching {
            (root["accounts"] as? kotlinx.serialization.json.JsonArray)
                ?.firstOrNull()
                ?.jsonObject
        }.getOrNull()
        if (firstAccount != null) collectSecrets(firstAccount, candidates)

        return candidates.distinctBy { it.first }
            .take(4)
            .map { (key, value) -> "${displayKey(key)}: ${maskCredential(value)}" }
    }

    private fun collectSecrets(obj: JsonObject, out: MutableList<Pair<String, String>>) {
        for ((key, element) in obj) {
            if (key.lowercase() !in SECRET_KEY_HINTS) continue
            val value = runCatching { element.jsonPrimitive.contentOrNull }.getOrNull().orEmpty()
            if (value.isNotBlank()) out.add(key to value)
        }
    }

    private fun displayKey(raw: String): String = when (raw.lowercase()) {
        "apikey", "api_key" -> "API Key"
        "notiontoken", "notion_token" -> "Notion Token"
        "bearertoken", "bearer_token" -> "Bearer Token"
        "hmacsecret", "hmac_secret" -> "HMAC 密钥"
        "token", "shared_key", "sharedkey" -> "Token"
        else -> "凭据"
    }

    private fun topLevelKeys(payloadJson: String): List<String> {
        val root = runCatching { json.parseToJsonElement(payloadJson).jsonObject }.getOrNull() ?: return emptyList()
        return root.keys.take(8)
    }

    private val SECRET_KEY_HINTS = setOf(
        "apikey",
        "api_key",
        "token",
        "notiontoken",
        "notion_token",
        "bearertoken",
        "bearer_token",
        "hmac",
        "hmacsecret",
        "hmac_secret",
        "shared_key",
        "sharedkey",
    )
}
