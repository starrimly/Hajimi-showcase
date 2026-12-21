package com.starrim.wristlink

import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.*
import org.junit.Test

class WristChannelTest {
    @Test fun bothDevicesAuthenticateAndExchangeFrames() {
        val secret = WristProtocol.newKey()
        val encoded = WristProtocol.qr(secret)
        val scan = WristProtocol.decode(encoded)
        assertArrayEquals(secret, scan)
        assertThrows(IllegalArgumentException::class.java) { WristProtocol.decode("https://example.org") }
        val a = PipedInputStream(16384)
        val b = PipedInputStream(16384)
        val phone = WristChannel(SecretKeySpec(scan, "AES"), a, PipedOutputStream(b), true)
        val watch = WristChannel(SecretKeySpec(secret, "AES"), b, PipedOutputStream(a), false)
        val worker = Executors.newSingleThreadExecutor()
        try {
            val future = worker.submit<String> {
                phone.authenticate()
                phone.send("审批请求")
                val marker = phone.read()
                phone.send("phone")
                phone.send("pc")
                marker
            }
            watch.authenticate()
            assertEquals("审批请求", watch.read())
            watch.send("如蜜一刻")
            assertEquals("phone", watch.read())
            assertEquals("pc", watch.read())
            assertEquals("如蜜一刻", future.get(5, TimeUnit.SECONDS))
        } finally {
            a.close()
            b.close()
            worker.shutdownNow()
        }
    }
}
