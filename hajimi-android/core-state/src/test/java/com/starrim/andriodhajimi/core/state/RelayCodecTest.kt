package com.starrim.andriodhajimi.core.state

import org.junit.Assert.*
import org.junit.Test

class RelayCodecTest {
    // Produced by the Windows relay::seal implementation using synthetic data.
    private val packet = "HJM1.G2ITlntkgoZMKuNVwGbJOh4L8sqZBSEovvftBIWOEKlwjZ4uHTvrSEA6HQfMQ70FkKkPSvacDFO5B0zkn_tXxJYp9C7O4hSRxquW9rK5Y4EL5v6LzvfZ2iZDxjmWdDCEybLr1Xi2E_uQwU2hZzO2FXRgq9aycF1TceSFADMCdYltDbGORN_FYFmrERXAnIOvGzeETdfgaPx9ZyjVZeNDmuRtoxvqGKfgT0G2eI3tEq1owRkD_y4"
    private val now = 1_700_000_000_000L
    private val fixture = "z".repeat(32)

    @Test fun windowsTaskOpensOnPhone() {
        val task = requireNotNull(RelayCodec.open(packet, fixture, "work", now))
        assertEquals("hook:task-1:done", task.key)
        assertEquals("已完成 · 编译结束", task.title)
        assertEquals("ok", task.message)
    }

    @Test fun rejectsAlteredExpiredAndUnrelatedMessages() {
        assertNull(RelayCodec.open(packet, fixture, "other", now))
        assertNull(RelayCodec.open(packet, "x".repeat(32), "work", now))
        assertNull(RelayCodec.open(packet, fixture, "work", now + 3_600_001))
        assertNull(RelayCodec.open(packet, fixture, "work", now - 60_001))
        for (bad in listOf("", "HJM1.!", packet.dropLast(4), packet.replaceRange(80,84,"AAAA"), packet.repeat(20))) {
            assertNull(RelayCodec.open(bad, fixture, "work", now))
        }
    }

    @Test fun onlyAllowsOneHttpsTopic() {
        val base = "https://localhost"
        assertEquals("work", RelayCodec.topic("$base/work"))
        for (bad in listOf("http://localhost/work","https://user@localhost/work", "$base/a/b",
            "$base/work?x", "$base/work#x","$base/w%2Fork", "$base:0/work", "$base/")) {
            assertTrue(runCatching { RelayCodec.topic(bad) }.isFailure)
        }
    }
}
