package com.starrim.andriodhajimi.feature.pclink

import com.starrim.andriodhajimi.core.state.LanSecurityPolicy
import okhttp3.OkHttpClient
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/**
 * Certificate-fingerprint-pinned TLS factory for private LAN / loopback Hajimi Desktop connections.
 *
 * Security guarantees:
 * - Strictly requires a 64-char SHA-256 hex leaf certificate fingerprint scanned from the desktop QR
 *   or verified during pairing.
 * - Uses constant-time digest comparison to reject any unpinned or MITM certificate.
 * - Restricts custom pinned TLS strictly to private LAN / loopback hosts via [LanSecurityPolicy].
 */
object PinnedLanTlsFactory {

    fun normalizeFingerprint(raw: String): String {
        return raw.trim().lowercase().replace(":", "").replace(" ", "")
    }

    fun isValidSha256Hex(raw: String): Boolean {
        val norm = normalizeFingerprint(raw)
        return norm.length == 64 && norm.all { it in '0'..'9' || it in 'a'..'f' }
    }

    fun sha256FingerprintHex(encodedCert: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(encodedCert)
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun hexToBytes(hex: String): ByteArray {
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            out[i] = hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return out
    }

    fun buildPinnedClient(baseClient: OkHttpClient, expectedSha256Hex: String): OkHttpClient {
        val normalized = normalizeFingerprint(expectedSha256Hex)
        require(isValidSha256Hex(normalized)) { "无效的桌面端证书 SHA-256 指纹" }
        val expectedBytes = hexToBytes(normalized)

        val trustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                throw CertificateException("Client cert authentication not used")
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                if (chain.isNullOrEmpty()) {
                    throw CertificateException("对端未提供 TLS 证书")
                }
                val peerDigest = MessageDigest.getInstance("SHA-256").digest(chain[0].encoded)
                if (!MessageDigest.isEqual(peerDigest, expectedBytes)) {
                    throw CertificateException("桌面端 TLS 证书指纹不匹配，已拒绝连接")
                }
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }

        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(null, arrayOf(trustManager), SecureRandom())

        val verifier = HostnameVerifier { hostname, session ->
            if (!LanSecurityPolicy.isPrivateOrLoopbackHost(hostname)) {
                return@HostnameVerifier false
            }
            val peerCert = runCatching { session.peerCertificates.firstOrNull() }.getOrNull()
                ?: return@HostnameVerifier false
            val peerDigest = MessageDigest.getInstance("SHA-256").digest(peerCert.encoded)
            MessageDigest.isEqual(peerDigest, expectedBytes)
        }

        return baseClient.newBuilder()
            .sslSocketFactory(sslContext.socketFactory, trustManager)
            .hostnameVerifier(verifier)
            .build()
    }
}
