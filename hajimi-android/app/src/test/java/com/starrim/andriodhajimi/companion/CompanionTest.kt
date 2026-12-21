package com.starrim.andriodhajimi.companion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalTime
import java.time.ZonedDateTime

class CompanionTest {
    @Test fun dailyScheduleAlwaysUsesTheNextLocalWallTime() {
        fun event(at: String, now: String, expected: String) {
            val t = Scenes.next(LocalTime.parse(at), ZonedDateTime.parse(now))
            assertEquals(Instant.parse(expected), Instant.ofEpochMilli(t))
        }
        event("23:30","2026-12-19T22:59:00+08:00","2026-12-19T15:30:00Z")
        event("08:00","2026-12-19T08:00:00+08:00","2026-12-20T00:00:00Z")
        event("06:30","2026-12-31T14:45:00+08:00","2026-12-31T22:30:00Z")
        event("07:00","2026-03-08T01:00:00-08:00[America/Los_Angeles]","2026-03-08T14:00:00Z")
    }

    @Test fun modelEndpointRequiresHttpsAndNoEmbeddedCredentials() {
        assertEquals("example.org", Cloud.check("https://example.org/v1/chat/completions").host)
        listOf("http://example.org/send", "https://user@example.org/send",
            "https://example.org/send?key=test", "https://example.org/#token", "file:///send").forEach {
            assertTrue(runCatching { Cloud.check(it) }.isFailure)
        }
    }
}
