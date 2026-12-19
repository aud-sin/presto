package io.github.aud_sin.presto.tv.network

import java.time.Instant
import okhttp3.Headers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MasterResponseFreshnessTest {
    private val received = Instant.parse("2026-12-15T03:00:10Z")
    private val headers = Headers.headersOf("Date", "Tue, 15 Dec 2026 03:00:00 GMT", "Cache-Control", "max-age=60")

    @Test fun explicitAgeAndRequestTimeConstrainTheOriginLifetime() {
        assertEquals(Instant.parse("2026-12-15T03:01:00Z"), masterResponseFreshness(headers, received, 1_000_000_000))
        assertEquals(Instant.parse("2026-12-15T03:00:49Z"),
            masterResponseFreshness(headers.newBuilder().add("Age", "20").build(), received, 1_000_000_000))
    }

    @Test fun missingConflictingOrStaleInstructionsDoNotQualifyReuse() {
        assertNull(masterResponseFreshness(headers.newBuilder().removeAll("Date").build(), received, 0))
        assertNull(masterResponseFreshness(headers.newBuilder().add("Cache-Control", "no-cache").build(), received, 0))
        assertNull(masterResponseFreshness(headers.newBuilder().add("Cache-Control", "max-age=120").build(), received, 0))
        assertNull(masterResponseFreshness(headers.newBuilder().add("Age", "60").build(), received, 0))
    }
}
