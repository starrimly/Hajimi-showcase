package com.starrim.andriodhajimi.core.state

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import java.util.Base64
import org.junit.Test

class LanSecurityPolicyTest {

    @Test
    fun recognizesPrivateLanLoopbackAndTailscaleHosts() {
        assertTrue(LanSecurityPolicy.isPrivateOrLoopbackHost("127.0.0.1"))
        assertTrue(LanSecurityPolicy.isPrivateOrLoopbackHost("localhost"))
        assertTrue(LanSecurityPolicy.isPrivateOrLoopbackHost("192.168.31.12"))
        assertTrue(LanSecurityPolicy.isPrivateOrLoopbackHost("10.0.0.8"))
        assertTrue(LanSecurityPolicy.isPrivateOrLoopbackHost("172.20.1.5"))
        assertTrue(LanSecurityPolicy.isPrivateOrLoopbackHost("100.88.12.34"))
        assertTrue(LanSecurityPolicy.isPrivateOrLoopbackHost("my-node.tail1234.ts.net"))
        assertTrue(LanSecurityPolicy.isPrivateOrLoopbackHost("desktop.local"))

        assertFalse(LanSecurityPolicy.isPrivateOrLoopbackHost("api.notion.com"))
        assertFalse(LanSecurityPolicy.isPrivateOrLoopbackHost("8.8.8.8"))
        assertFalse(LanSecurityPolicy.isPrivateOrLoopbackHost("100.128.0.1"))
        assertFalse(LanSecurityPolicy.isPrivateOrLoopbackHost("172.32.0.1"))
    }

    @Test
    fun enforcesHttpsOnPublicProbeEndpointsAndAllowsTailscaleOrLanHttp() {
        assertTrue(LanSecurityPolicy.validateProbeEndpoint("https://probe.example.com/status").isSuccess)
        assertTrue(LanSecurityPolicy.validateProbeEndpoint("http://100.70.1.2:9100/status").isSuccess)
        assertTrue(LanSecurityPolicy.validateProbeEndpoint("http://127.0.0.1:9100/status").isSuccess)
        assertTrue(LanSecurityPolicy.validateProbeEndpoint("http://vps.tail99.ts.net:9100/status").isSuccess)

        assertTrue(LanSecurityPolicy.validateProbeEndpoint("http://203.0.113.10:9100/status").isFailure)
        assertTrue(LanSecurityPolicy.validateProbeEndpoint("http://example.com/status").isFailure)
        assertTrue(LanSecurityPolicy.validateExternalHttpsOnly("http://api.deepseek.com/user/balance").isFailure)
        assertTrue(LanSecurityPolicy.validateExternalHttpsOnly("https://api.deepseek.com/user/balance").isSuccess)
    }

    @Test
    fun validatesEd25519KeyAndRejectsPasswordsOrNonEd25519() {
        assertTrue(LanSecurityPolicy.validateEd25519PrivateKey("myPlaintextPassword123").isFailure)
        val fakeRsaBody = Base64.getEncoder().encodeToString("openssh-key-v1\u0000ssh-rsa".toByteArray())
        val fakeRsaPem = "-----BEGIN OPENSSH PRIVATE KEY-----\n$fakeRsaBody\n-----END OPENSSH PRIVATE KEY-----"
        assertTrue(LanSecurityPolicy.validateEd25519PrivateKey(fakeRsaPem).isFailure)

        val validEdBody = Base64.getEncoder().encodeToString("openssh-key-v1\u0000none\u0000ssh-ed25519\u0000sample".toByteArray())
        val validEdPem = "-----BEGIN OPENSSH PRIVATE KEY-----\n$validEdBody\n-----END OPENSSH PRIVATE KEY-----"
        assertTrue(LanSecurityPolicy.validateEd25519PrivateKey(validEdPem).isSuccess)
    }
}
