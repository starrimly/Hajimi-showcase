package com.starrim.andriodhajimi.core.state

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException

/**
 * Runtime network transport and credential security policy:
 * - Public endpoints (Notion, AI APIs, Open-Meteo, public VPS) MUST use HTTPS with system cert validation.
 * - Cleartext HTTP is strictly restricted to loopback (127.0.0.1/localhost), mDNS/LAN (.local/.lan),
 *   RFC1918 private subnets, or Tailscale/WireGuard CGNAT (100.64.0.0/10) for local pairing/probes.
 * - SSH fallback strictly accepts Ed25519 private keys only and rejects password authentication.
 */
object LanSecurityPolicy {

    fun isPrivateOrLoopbackHost(rawHost: String): Boolean {
        val host = rawHost.trim().lowercase().removePrefix("[").removeSuffix("]")
        if (host.isBlank()) return false
        if (host == "localhost" || host == "127.0.0.1" || host == "::1" || host == "10.0.2.2") {
            return true
        }
        if (host.endsWith(".local") || host.endsWith(".lan") || host.endsWith(".home.arpa") || host.endsWith(".ts.net")) {
            return true
        }
        val ipv4 = parseIpv4(host) ?: return false
        val a = ipv4[0]
        val b = ipv4[1]
        // 127.0.0.0/8 loopback
        if (a == 127) return true
        // 10.0.0.0/8 RFC1918
        if (a == 10) return true
        // 172.16.0.0/12 RFC1918
        if (a == 172 && b in 16..31) return true
        // 192.168.0.0/16 RFC1918
        if (a == 192 && b == 168) return true
        // 100.64.0.0/10 Tailscale / WireGuard CGNAT
        if (a == 100 && b in 64..127) return true
        return false
    }

    fun validateExternalHttpsOnly(rawUrl: String): Result<String> {
        val trimmed = rawUrl.trim()
        val parsed = trimmed.toHttpUrlOrNull()
            ?: return Result.failure(IllegalArgumentException("接口地址格式无效"))
        if (!parsed.isHttps) {
            return Result.failure(SecurityException("外部接口仅允许 HTTPS 加密传输"))
        }
        return Result.success(parsed.toString())
    }

    fun validateProbeEndpoint(rawUrl: String): Result<String> {
        val trimmed = rawUrl.trim()
        val parsed = trimmed.toHttpUrlOrNull()
            ?: return Result.failure(IllegalArgumentException("探针 URL 格式无效（需包含 https:// 或内网 http://）"))
        if (parsed.isHttps) {
            return Result.success(parsed.toString())
        }
        if (isPrivateOrLoopbackHost(parsed.host)) {
            return Result.success(parsed.toString())
        }
        return Result.failure(
            SecurityException("公网 VPS 探针强制使用 HTTPS，仅 Tailscale / WireGuard / 局域网地址允许 HTTP"),
        )
    }

    /**
     * Validates an SSH private key block for optional read-only SSH probing.
     * Strictly enforces OpenSSH Ed25519 key format and rejects raw passwords or weak RSA/DSA keys.
     */
    fun validateEd25519PrivateKey(rawPem: String): Result<Unit> {
        val text = rawPem.trim()
        if (text.isBlank()) {
            return Result.failure(IllegalArgumentException("请粘贴 Ed25519 私钥（不支持明文密码登录）"))
        }
        if (!text.contains("-----BEGIN OPENSSH PRIVATE KEY-----") ||
            !text.contains("-----END OPENSSH PRIVATE KEY-----")
        ) {
            return Result.failure(
                IllegalArgumentException("仅接受 OpenSSH 格式的 Ed25519 私钥（-----BEGIN OPENSSH PRIVATE KEY-----），严禁输入密码或旧式弱密钥"),
            )
        }
        // Check embedded key-type marker inside the OpenSSH PEM payload (base64 body decodes to "openssh-key-v1\0...ssh-ed25519")
        val bodyLines = text.lines()
            .map { it.trim() }
            .filter { it.isNotBlank() && !it.startsWith("-----") }
            .joinToString("")
        val decoded = runCatching { java.util.Base64.getDecoder().decode(bodyLines) }.getOrNull()
            ?: return Result.failure(IllegalArgumentException("私钥 Base64 编码损坏，请重新复制完整的 Ed25519 私钥"))
        val asciiView = String(decoded, Charsets.ISO_8859_1)
        if (!asciiView.contains("ssh-ed25519")) {
            return Result.failure(IllegalArgumentException("检测到非 Ed25519 算法私钥；为保证安全仅允许 ssh-ed25519 私钥"))
        }
        return Result.success(Unit)
    }

    /**
     * OkHttp interceptor that blocks any accidental cleartext HTTP traffic to public hosts.
     */
    class StrictTransportInterceptor(
        private val allowPrivateLanCleartext: Boolean = false,
    ) : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val req = chain.request()
            if (!req.url.isHttps) {
                val allowed = allowPrivateLanCleartext && isPrivateOrLoopbackHost(req.url.host)
                if (!allowed) {
                    throw IOException("Blocked cleartext HTTP request to non-local host: ${req.url.host}")
                }
            }
            return chain.proceed(req)
        }
    }

    private fun parseIpv4(host: String): IntArray? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        val out = IntArray(4)
        for (i in 0 until 4) {
            val v = parts[i].toIntOrNull() ?: return null
            if (v !in 0..255) return null
            out[i] = v
        }
        return out
    }
}
