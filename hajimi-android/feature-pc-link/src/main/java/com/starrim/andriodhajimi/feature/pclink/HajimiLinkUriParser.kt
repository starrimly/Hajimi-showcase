package com.starrim.andriodhajimi.feature.pclink

import com.starrim.andriodhajimi.core.state.LanSecurityPolicy
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.URLDecoder
import java.util.Base64

/**
 * `hajimilink://` 统一扫码入口的解析与安全校验。
 *
 * 支持三类 URI：
 * - `hajimilink://pair?...` 电脑配对（沿用 [ParsedQrPairPayload]）
 * - `hajimilink://vps?v=1&n=<name>&u=<url>&t=<token>&h=<optionalHmac>&fp=<optionalFp>`
 * - `hajimilink://sync?v=1&m=<quota|rumi|vps|nodes>&p=<base64urlJson>`
 *
 * 安全约束：公网地址强制 HTTPS；仅 Tailscale（100.64.0.0/10）、RFC1918 私网与 127.0.0.1
 * 可豁免内部明文 HTTP。任何违反约束的 URI 都会被明确拒绝并给出原因。
 * `hajimilink://sync` 解码后的 JSON 硬上限为 16 KB（[MAX_SYNC_PAYLOAD_BYTES]），防止超大恶意二维码。
 * 全程不打印任何 Token / API Key / HMAC 密钥 / 剪贴板正文 / JSON 原文到日志。
 */
object HajimiLinkUriParser {

    const val SCHEME = "hajimilink"

    /** `hajimilink://sync` 解码后 JSON 的硬上限：16 KB，防止超大恶意二维码引发内存 / 存储 DoS。 */
    const val MAX_SYNC_PAYLOAD_BYTES = 16 * 1024

    /** base64url 编码后的字符上限，留出编码膨胀与查询参数余量。 */
    private const val MAX_SYNC_ENCODED_CHARS = (MAX_SYNC_PAYLOAD_BYTES / 3 + 1) * 4 + 64

    /** 单条凭据（Token / HMAC 密钥）长度硬上限，避免异常超长载荷。 */
    private const val MAX_SECRET_CHARS = 512

    fun parse(raw: String): Result<HajimiLinkPayload> = runCatching {
        val trimmed = raw.trim()
        require(trimmed.startsWith("$SCHEME://", ignoreCase = true)) {
            "不是有效的 Hajimi 二维码链接（应以 hajimilink:// 开头）"
        }
        val withoutScheme = trimmed.substringAfter("://")
        val host = withoutScheme.substringBefore('?').substringBefore('/').trim().lowercase()
        val query = if (withoutScheme.contains('?')) withoutScheme.substringAfter('?') else ""
        val params = parseQueryParams(query)

        when (host) {
            "pair" -> {
                ParsedQrPairPayload.parse(trimmed).getOrThrow()
                HajimiLinkPayload.PcPair(trimmed)
            }

            "vps" -> parseVps(params)

            "sync" -> parseSync(params)

            else -> error("不支持的 Hajimi 链接类型「$host」，仅支持 pair / vps / sync")
        }
    }

    fun parseVps(raw: String): Result<HajimiLinkPayload.VpsImport> = runCatching {
        val trimmed = raw.trim()
        require(trimmed.startsWith("$SCHEME://vps", ignoreCase = true)) {
            "不是有效的 VPS 导入链接"
        }
        val query = if (trimmed.contains('?')) trimmed.substringAfter('?') else ""
        parseVps(parseQueryParams(query))
    }

    fun parseSync(raw: String): Result<HajimiLinkPayload.SyncImport> = runCatching {
        val trimmed = raw.trim()
        require(trimmed.startsWith("$SCHEME://sync", ignoreCase = true)) {
            "不是有效的跨端同步链接"
        }
        val query = if (trimmed.contains('?')) trimmed.substringAfter('?') else ""
        parseSync(parseQueryParams(query))
    }

    private fun parseVps(params: Map<String, String>): HajimiLinkPayload.VpsImport {
        val version = params["v"]?.toIntOrNull() ?: 1
        val name = params["n"].orEmpty().trim()
        val rawUrl = params["u"].orEmpty().trim()
        val token = params["t"].orEmpty().trim()
        val hmac = params["h"].orEmpty().trim()
        val fp = PinnedLanTlsFactory.normalizeFingerprint(params["fp"].orEmpty())

        if (rawUrl.isBlank()) {
            throw IllegalArgumentException("VPS 导入链接缺少探针地址（u 参数）")
        }
        val validated = LanSecurityPolicy.validateProbeEndpoint(rawUrl).getOrElse { err ->
            throw SecurityException(
                err.message ?: "VPS 探针地址不符合安全策略：公网必须使用 HTTPS",
            )
        }
        // 严格校验 URL 协议与主机名：显式拒绝公网明文 http://，并给出安全说明
        val parsedUrl = validated.toHttpUrlOrNull()
            ?: throw SecurityException("VPS 探针地址不是合法的 HTTP(S) URL")
        if (!parsedUrl.isHttps && !LanSecurityPolicy.isPrivateOrLoopbackHost(parsedUrl.host)) {
            throw SecurityException(
                "安全拒绝：公网明文 http:// 探针一律不允许，请改用 HTTPS 或 Tailscale / 局域网地址",
            )
        }
        if (parsedUrl.host.isBlank()) {
            throw SecurityException("安全拒绝：VPS 探针地址缺少有效主机名")
        }
        if (token.isBlank()) {
            throw IllegalArgumentException("VPS 导入链接缺少只读 Token（t 参数）")
        }
        if (hmac.length > MAX_SECRET_CHARS) {
            throw IllegalArgumentException("VPS 导入链接的 HMAC 密钥过长，已拒绝导入")
        }
        if (token.length > MAX_SECRET_CHARS) {
            throw IllegalArgumentException("VPS 导入链接的 Token 过长，已拒绝导入")
        }
        if (fp.isNotBlank() && !PinnedLanTlsFactory.isValidSha256Hex(fp)) {
            throw IllegalArgumentException("VPS 导入链接的证书指纹（fp）格式无效")
        }

        return HajimiLinkPayload.VpsImport(
            version = if (version <= 0) 1 else version,
            name = name.ifBlank { "VPS 节点" },
            url = validated,
            token = token,
            hmac = hmac,
            certFingerprint = fp,
        )
    }

    private fun parseSync(params: Map<String, String>): HajimiLinkPayload.SyncImport {
        val version = params["v"]?.toIntOrNull() ?: 1
        val module = SyncModule.fromWire(params["m"])
            ?: throw IllegalArgumentException("同步链接的模块（m）无效，仅支持 quota / rumi / vps / nodes")
        val encoded = params["p"].orEmpty().trim()
        if (encoded.isBlank()) {
            throw IllegalArgumentException("同步链接缺少载荷（p 参数）")
        }
        if (encoded.length > MAX_SYNC_ENCODED_CHARS) {
            throw IllegalArgumentException("同步载荷过大（上限 16 KB），已拒绝导入")
        }
        val decoded = decodeBase64UrlJson(encoded)
            ?: throw IllegalArgumentException("同步载荷不是合法的 base64url JSON")
        // 解码后再按真实字节数复核，防止编码层绕过
        val byteSize = decoded.toByteArray(Charsets.UTF_8).size
        if (byteSize > MAX_SYNC_PAYLOAD_BYTES) {
            throw IllegalArgumentException("同步载荷过大（${byteSize} 字节，上限 16 KB），已拒绝导入")
        }
        return HajimiLinkPayload.SyncImport(
            version = if (version <= 0) 1 else version,
            module = module,
            payloadJson = decoded,
        )
    }

    /** base64url（无填充）优先，兜底标准 base64，最后兜底 URL 解码后的文本。 */
    fun decodeBase64UrlJson(encoded: String): String? {
        val normalized = encoded.trim().trimEnd('=').replace('-', '+').replace('_', '/')
        val padded = when (normalized.length % 4) {
            2 -> "$normalized=="
            3 -> "$normalized="
            0 -> normalized
            else -> return null
        }
        val bytes = runCatching { Base64.getDecoder().decode(padded) }.getOrNull()
            ?: runCatching { Base64.getUrlDecoder().decode(encoded.trim()) }.getOrNull()
            ?: return null
        val text = runCatching { String(bytes, Charsets.UTF_8) }.getOrNull() ?: return null
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) return null
        return trimmed
    }

    fun encodeBase64UrlJson(json: String): String {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray(Charsets.UTF_8))
    }

    private fun parseQueryParams(query: String): Map<String, String> {
        if (query.isBlank()) return emptyMap()
        val map = LinkedHashMap<String, String>()
        query.split('&').forEach { pair ->
            if (pair.isBlank()) return@forEach
            val idx = pair.indexOf('=')
            val rawKey = if (idx >= 0) pair.substring(0, idx) else pair
            val rawVal = if (idx >= 0) pair.substring(idx + 1) else ""
            val key = runCatching { URLDecoder.decode(rawKey, "UTF-8") }.getOrDefault(rawKey)
            val value = runCatching { URLDecoder.decode(rawVal, "UTF-8") }.getOrDefault(rawVal)
            if (key.isNotBlank()) map[key] = value
        }
        return map
    }
}
