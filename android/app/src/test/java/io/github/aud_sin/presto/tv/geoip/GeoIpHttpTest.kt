package io.github.aud_sin.presto.tv.geoip

import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.BlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import okhttp3.EventListener
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GeoIpHttpTest {
    @get:Rule val directory = TemporaryFolder()

    @Test
    fun H01_validIpv4UsesOneMinimalGetAndSupportsCountryOnly() = Loopback().use { server ->
        server.respond(body = json(TEST_IP, 4, optional = false))
        val result = server.query(TEST_IP) as GeoIpOutcome.Success
        assertEquals(countryOnly, result.geography)
        val request = server.requests.next()
        assertEquals("GET", request.method)
        assertEquals("/api/v1/json/$TEST_IP", request.path)
        assertEquals("application/json", request.accept)
        assertEquals(0, request.bodyBytes)
        assertTrue(request.headerNames.all { it in setOf("host", "connection", "accept-encoding", "user-agent", "accept") })
        assertEquals(1, server.count)
    }

    @Test
    fun H01_acceptsSanitisedProviderIpv4ResponseWithExtraFields() = Loopback().use { server ->
        val response = requireNotNull(javaClass.getResource("/geoip/freeipapi-ipv4.json")).readText()
        server.respond(body = response, headers = mapOf("Content-Type" to "application/json"))
        val result = server.query(TEST_IP) as GeoIpOutcome.Success
        assertEquals(testGeography, result.geography)
        assertEquals("/api/v1/json/$TEST_IP", server.requests.next().path)
        assertEquals(response.encodeToByteArray().size.toLong(), server.bodyBytes.get())
        assertEquals(1, server.count)
    }

    @Test
    fun H02_validIpv6AndMappedIpv4ResponsesUseCanonicalIdentity() = Loopback().use { server ->
        server.respond(body = json("2600:140E:0003:001B:0000:0000:B81C:07AE", 6))
        assertEquals(testGeography, (server.query(TEST_IPV6) as GeoIpOutcome.Success).geography)
        assertEquals("/api/v1/json/$TEST_IPV6", server.requests.next().path)
        server.respond(body = json("::ffff:$TEST_IP", 4))
        assertEquals(testGeography, (server.query("::ffff:$TEST_IP") as GeoIpOutcome.Success).geography)
        assertEquals("/api/v1/json/$TEST_IP", server.requests.next().path)
        assertEquals(2, server.count)
    }

    @Test
    fun H03_mismatchedIpOrNormalisedFamilyIsRejected() = Loopback().use { server ->
        val responses = listOf(json(TEST_IP_2, 4), json(TEST_IP, 6), json("::ffff:$TEST_IP", 6), json("localhost", 4))
        for (response in responses) {
            server.respond(body = response)
            assertFailure(GeoIpFailure.INVALID_RESPONSE, server.query(TEST_IP))
        }
        assertEquals(responses.size, server.count)
    }

    @Test
    fun H04_invalidJsonOrRequiredFieldsAreRejectedAndOptionalFieldsStayUnknown() = Loopback().use { server ->
        val valid = json(TEST_IP, 4, optional = false)
        val invalid = listOf("{", "[]", "$valid {}", valid.replace('"', '\''), valid.replace("JP", "00"),
            JSONObject(valid).put("ipVersion", "4").toString(), """{"ipAddress":"$TEST_IP","ipVersion":4}""",
            """{"\u0069pAddress":"$TEST_IP_2",${valid.drop(1)}""")
        for (response in invalid) {
            server.respond(body = response)
            assertFailure(GeoIpFailure.INVALID_RESPONSE, server.query(TEST_IP))
        }
        server.respond(body = JSONObject(valid).put("cityName", 12).put("regionName", "  ")
            .put("countryName", JSONObject.NULL).put("isProxy", "false").toString())
        assertEquals(countryOnly, (server.query(TEST_IP) as GeoIpOutcome.Success).geography)
        assertEquals(invalid.size + 1, server.count)
    }

    @Test
    fun H05_bodyLimitAcceptsExactCapAndRejectsLargerFixedAndChunkedBodies() = Loopback().use { server ->
        val original = json(TEST_IP, 4)
        val exact = original + " ".repeat(32 * 1024 - original.encodeToByteArray().size)
        server.respond(body = exact)
        assertTrue(server.query(TEST_IP) is GeoIpOutcome.Success)
        assertEquals(32_768L, server.bodyBytes.get())
        server.respond(body = "$exact ")
        assertFailure(GeoIpFailure.BODY_LIMIT, server.query(TEST_IP))
        assertEquals(32_768L, server.bodyBytes.get())
        server.respond(body = "$exact ", chunked = true)
        assertFailure(GeoIpFailure.BODY_LIMIT, server.query(TEST_IP))
        assertEquals(65_536L, server.bodyBytes.get())
        assertEquals(3, server.count)
    }

    @Test(timeout = 10_000)
    fun H06_completeDeadlineIncludesAStalledBodyWithoutRetry() = Loopback().use { server ->
        val release = CountDownLatch(1)
        server.script { exchange ->
            exchange.headers(200, "Content-Length" to "128")
            exchange.body(byteArrayOf('{'.code.toByte()))
            release.await(6, TimeUnit.SECONDS)
        }
        val clock = ManualGeoIpClock()
        scenario(server, clock) {
            val started = System.nanoTime()
            try {
                foundation.requestLocation()
                assertFailure(GeoIpFailure.TIMEOUT, outcome())
                val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
                assertTrue("Complete deadline took $elapsed ms.", elapsed in 2_700..5_500)
                assertEquals(1, server.count)
                assertEquals(1L, server.bodyBytes.get())
            } finally {
                release.countDown()
            }
            verifyCooldown(server, clock, 30_000)
        }
    }

    @Test
    fun H07_both301And302SendExactlyOneRequestPerDemand() {
        for (status in listOf(301, 302)) Loopback().use { server ->
            server.respond(status, headers = mapOf("Location" to "/unexpected"))
            server.respond(body = json(TEST_IP, 4))
            assertFailure(GeoIpFailure.HTTP, server.query(TEST_IP), status)
            assertEquals(1, server.count)
        }
    }

    @Test
    fun H08_503RetryAfterZeroCannotCauseAnOkHttpFollowUp() = Loopback().use { server ->
        server.respond(503, headers = mapOf("Retry-After" to "0"))
        server.respond(body = json(TEST_IP, 4))
        assertEquals(GeoIpOutcome.Failure(GeoIpFailure.HTTP, 503, "0"), server.query(TEST_IP))
        assertEquals(1, server.count)
    }

    @Test
    fun H09_429RespectsPositiveRetryAfterAcrossTransitions() = Loopback().use { server ->
        val clock = ManualGeoIpClock()
        scenario(server, clock) {
            server.respond(429, headers = mapOf("Retry-After" to "180"))
            foundation.requestLocation()
            assertFailure(GeoIpFailure.HTTP, outcome(), 429)
            foundation.setNetwork(2)
            foundation.setDelivery(testDelivery(TEST_IP_2))
            foundation.withdrawConsent()
            foundation.grantConsent()
            clock.advance(179_999)
            repeat(100) { foundation.requestLocation() }
            worker.drain()
            assertEquals(1, server.count)
            clock.advance(1)
            server.respond(body = json(TEST_IP_2, 4))
            foundation.requestLocation()
            assertTrue(outcome() is GeoIpOutcome.Success)
            assertEquals(2, server.count)
        }
        assertEquals(Long.MAX_VALUE, geoIpCooldown(
            GeoIpOutcome.Failure(GeoIpFailure.HTTP, 429, "9223372036854775808"), clock.wall)?.durationMs)
    }

    @Test
    fun H10_429WithoutAUsableRetryAfterDefaultsToSixtySeconds() {
        for (header in listOf(null, "broken", "0", "Thu, 01 Jan 1970 00:00:00 GMT")) Loopback().use { server ->
            val clock = ManualGeoIpClock()
            scenario(server, clock) {
                server.respond(429, headers = if (header == null) emptyMap() else mapOf("Retry-After" to header))
                foundation.requestLocation()
                assertFailure(GeoIpFailure.HTTP, outcome(), 429)
                verifyCooldown(server, clock, 60_000)
            }
        }
    }

    @Test
    fun H11_503HonoursFutureHttpDateAndPositiveDeltaSeconds() {
        for (dateForm in listOf(false, true)) Loopback().use { server ->
            val clock = ManualGeoIpClock()
            scenario(server, clock) {
                val header = if (dateForm) httpDate(clock.wall + 90_000) else "90"
                server.respond(503, headers = mapOf("Retry-After" to header))
                foundation.requestLocation()
                assertFailure(GeoIpFailure.HTTP, outcome(), 503)
                verifyCooldown(server, clock, 90_000)
            }
        }
    }

    @Test
    fun H12_ordinary5xxAndTransportFailuresCoolDownForThirtySeconds() {
        for (status in listOf(500, 503, null)) Loopback().use { server ->
            val clock = ManualGeoIpClock()
            scenario(server, clock) {
                if (status == null) server.script { it.close() } else server.respond(status)
                foundation.requestLocation()
                assertFailure(if (status == null) GeoIpFailure.TRANSPORT else GeoIpFailure.HTTP, outcome(), status)
                assertNull(store.read(GeoIpFile.COOLDOWN))
                verifyCooldown(server, clock, 30_000)
            }
        }
    }

    @Test
    fun H13_oneHundredOverlappingSameIpDemandsSendOneRequest() = Loopback().use { server ->
        scenario(server) {
            val release = server.hold(TEST_IP)
            try {
                foundation.requestLocation()
                server.requests.next()
                repeat(99) {
                    foundation.setDelivery(testDelivery(if (it % 2 == 0) "::ffff:$TEST_IP" else TEST_IP))
                    foundation.requestLocation()
                }
                worker.drain()
                assertEquals(1, server.count)
            } finally {
                release.countDown()
            }
            assertTrue(outcome() is GeoIpOutcome.Success)
            assertEquals(1, server.count)
        }
    }

    @Test
    fun H14_H15_globalSingleFlightKeepsOnlyTheLatestPendingDemand() = Loopback().use { server ->
        val clock = ManualGeoIpClock()
        scenario(server, clock) {
            val release = server.hold(TEST_IP)
            try {
                foundation.requestLocation()
                assertEquals("/api/v1/json/$TEST_IP", server.requests.next().path)
                foundation.setDelivery(testDelivery(TEST_IP_2))
                foundation.requestLocation()
                foundation.setDelivery(testDelivery(TEST_IPV6))
                foundation.requestLocation()
                clock.advance(2_000)
                worker.drain()
                assertEquals(1, server.count)
                server.respond(body = json(TEST_IPV6, 6))
            } finally {
                release.countDown()
            }
            assertTrue(outcome() is GeoIpOutcome.Success)
            assertTrue(outcome() is GeoIpOutcome.Success)
            assertEquals("/api/v1/json/$TEST_IPV6", server.requests.next().path)
            assertEquals(2, server.count)
        }
    }

    @Test
    fun H16_pendingDemandCannotStartBeforeExactTwoSecondBoundary() = Loopback().use { server ->
        val clock = ManualGeoIpClock()
        val pauses = LinkedBlockingQueue<Pair<Long, CompletableDeferred<Unit>>>()
        scenario(server, clock, waitForInterval = { ms ->
            val resume = CompletableDeferred<Unit>()
            pauses.add(ms to resume)
            resume.await()
        }) {
            server.respond(body = json(TEST_IP, 4))
            foundation.requestLocation()
            assertTrue(outcome() is GeoIpOutcome.Success)
            foundation.setDelivery(testDelivery(TEST_IP_2))
            clock.advance(1_999)
            foundation.requestLocation()
            val (remaining, resume) = pauses.next()
            assertEquals(1L, remaining)
            assertEquals(1, server.count)
            clock.advance(1)
            server.respond(body = json(TEST_IP_2, 4))
            resume.complete(Unit)
            assertTrue(outcome() is GeoIpOutcome.Success)
            assertEquals(2, server.count)
        }
    }

    @Test
    fun H17_negativeCacheSkipsSameIpForFiveMinutesAndOtherIpCanRun() = Loopback().use { server ->
        val clock = ManualGeoIpClock()
        scenario(server, clock) {
            server.respond(404)
            foundation.requestLocation()
            assertFailure(GeoIpFailure.HTTP, outcome(), 404)
            clock.advance(2_000)
            foundation.requestLocation()
            worker.drain()
            assertEquals(1, server.count)
            foundation.setDelivery(testDelivery(TEST_IP_2))
            server.respond(body = json(TEST_IP_2, 4))
            foundation.requestLocation()
            assertTrue(outcome() is GeoIpOutcome.Success)
            clock.advance(NEGATIVE_TTL_MS - 2_001)
            foundation.setDelivery(testDelivery())
            foundation.requestLocation()
            worker.drain()
            assertEquals(2, server.count)
            clock.advance(1)
            server.respond(body = json(TEST_IP, 4))
            foundation.requestLocation()
            assertTrue(outcome() is GeoIpOutcome.Success)
            assertEquals(3, server.count)
        }
    }

    @Test
    fun H18_expiryOfPositiveNegativeAndCooldownStateNeverCreatesDemand() = Loopback().use { server ->
        val clock = ManualGeoIpClock()
        scenario(server, clock) {
            server.respond(body = json(TEST_IP, 4))
            foundation.requestLocation()
            assertTrue(outcome() is GeoIpOutcome.Success)
            clock.advance(2_000)
            foundation.setDelivery(testDelivery(TEST_IP_2))
            server.respond(429, headers = mapOf("Retry-After" to "10"))
            foundation.requestLocation()
            assertFailure(GeoIpFailure.HTTP, outcome(), 429)
            for (delta in listOf(10_000L, NEGATIVE_TTL_MS, POSITIVE_TTL_MS)) {
                clock.advance(delta)
                foundation.currentLocation()
                worker.drain()
                assertEquals(2, server.count)
            }
            foundation.setDelivery(testDelivery())
            assertNull(foundation.estimate())
            assertNull(store.read(GeoIpFile.COOLDOWN))
            server.respond(body = json(TEST_IP, 4))
            foundation.requestLocation()
            assertTrue(outcome() is GeoIpOutcome.Success)
        }
    }

    @Test
    fun H19_429AndValid503CooldownSurviveRestartWithoutTheTargetIp() {
        for (status in listOf(429, 503)) Loopback().use { server ->
            val clock = ManualGeoIpClock()
            val storage = AtomicGeoIpStorage(directory.newFolder())
            scenario(server, clock, storage) {
                server.respond(status, headers = mapOf("Retry-After" to httpDate(clock.wall + 75_000)))
                foundation.requestLocation()
                assertFailure(GeoIpFailure.HTTP, outcome(), status)
                val cooldown = JSONObject(requireNotNull(storage.read(GeoIpFile.COOLDOWN)))
                assertEquals(setOf("schema_version", "source", "received_at", "retry_not_before"),
                    cooldown.keys().asSequence().toSet())
                assertFalse(cooldown.toString().contains(TEST_IP))
            }
            clock.advance(30_000)
            clock.elapsed = 0
            scenario(server, clock, storage, grant = false) {
                assertEquals(GeoIpConsentState.GRANTED, foundation.consentState())
                verifyCooldown(server, clock, 45_000)
            }
        }
    }

    @Test
    fun H20_emptyInvalidAndUnconnectedAddressesSendZeroRequests() = Loopback().use { server ->
        scenario(server) {
            for (ip in listOf(null, "", "example.invalid", "999.184.216.2", "198.18.0.1", "::1")) {
                foundation.setDelivery(testDelivery(ip))
                foundation.requestLocation()
            }
            worker.drain()
            assertEquals(0, server.count)
        }
    }

    @Test
    fun G4_7_oneHundredUnconsentedAndOneHundredCacheHitDemandsSendZeroRequests() = Loopback().use { server ->
        val clock = ManualGeoIpClock()
        val storage = AtomicGeoIpStorage(directory.newFolder())
        scenario(server, clock, storage, grant = false) {
            repeat(100) { foundation.requestLocation() }
            worker.drain()
            assertEquals(0, server.count)
        }
        seedConsent(storage, clock, GeoIpConsentState.GRANTED)
        seedCache(storage, testRecord(TEST_IP, clock))
        scenario(server, clock, storage, grant = false) {
            repeat(100) { foundation.requestLocation() }
            worker.drain()
            assertNotNull(foundation.estimate())
            assertEquals(0, server.count)
        }
    }

    private fun Scenario.verifyCooldown(server: Loopback, clock: ManualGeoIpClock, remaining: Long) {
        foundation.setDelivery(testDelivery(TEST_IP_2))
        clock.advance(remaining - 1)
        foundation.requestLocation()
        worker.drain()
        assertEquals(1, server.count)
        clock.advance(1)
        server.respond(body = json(TEST_IP_2, 4))
        foundation.requestLocation()
        assertTrue(outcome() is GeoIpOutcome.Success)
        assertEquals(2, server.count)
    }

    private fun scenario(
        server: Loopback,
        clock: ManualGeoIpClock = ManualGeoIpClock(),
        store: GeoIpStorage = AtomicGeoIpStorage(directory.newFolder()),
        grant: Boolean = true,
        waitForInterval: suspend (Long) -> Unit = { error("Unexpected scheduled wait of $it ms.") },
        check: Scenario.() -> Unit,
    ) = GeoIpTestWorker().use { worker ->
        val outcomes = LinkedBlockingQueue<GeoIpOutcome>()
        val client = GeoIpLookup { address, start -> server.client.lookup(address, start).also(outcomes::add) }
        val foundation = worker.open(store, clock, client, waitForInterval = waitForInterval)
        foundation.activate(grant = grant)
        Scenario(foundation, worker, store, outcomes).check()
    }

    private class Scenario(
        val foundation: GeoIpFoundation,
        val worker: GeoIpTestWorker,
        val store: GeoIpStorage,
        private val outcomes: BlockingQueue<GeoIpOutcome>,
    ) {
        fun outcome(): GeoIpOutcome = outcomes.next().also { worker.drain() }
    }

    private class Loopback : AutoCloseable {
        private val scripts = LinkedBlockingQueue<(Exchange) -> Unit>()
        val requests = LinkedBlockingQueue<ActualRequest>()
        val bodyBytes = AtomicLong()
        private val received = AtomicInteger()
        val count: Int get() = received.get()
        private val executor = Executors.newCachedThreadPool()
        private val server = ServerSocket(0, 8, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
        val client: FreeIpApiClient

        init {
            executor.execute {
                try {
                    while (!server.isClosed) {
                        val socket = server.accept()
                        executor.execute { socket.use(::receive) }
                    }
                } catch (error: SocketException) {
                    if (!server.isClosed) throw error
                }
            }
            val loopback = HttpUrl.Builder().scheme("http").host("127.0.0.1").port(server.localPort).build()
            // The production constructor exposes no endpoint override.
            val receiveBytes: (Long) -> Unit = { bodyBytes.addAndGet(it) }
            client = FreeIpApiClient::class.java.getDeclaredConstructor(
                HttpUrl::class.java, EventListener::class.java, Function1::class.java,
            ).apply {
                isAccessible = true
            }.newInstance(loopback, EventListener.NONE, receiveBytes)
        }

        private fun receive(socket: Socket) {
            socket.soTimeout = 4_000
            try {
                val input = DataInputStream(socket.getInputStream().buffered())
                val (method, path) = input.httpLine().split(' ')
                val headers = generateSequence { input.httpLine().takeIf(String::isNotEmpty) }.associate {
                    it.substringBefore(':').lowercase() to it.substringAfter(':').trim()
                }
                val body = ByteArray(headers["content-length"]?.toInt() ?: 0).also(input::readFully)
                received.incrementAndGet()
                requests.add(ActualRequest(method, path, headers["accept"], headers.keys, body.size))
                val exchange = Exchange(socket)
                scripts.poll()?.invoke(exchange) ?: exchange.send(500, "", emptyMap(), false)
            } catch (_: IOException) {
                // The client can close the socket after a cancellation, a body cap or a deadline.
            }
        }

        fun script(handler: (Exchange) -> Unit) {
            scripts.add(handler)
        }

        fun respond(status: Int = 200, body: String = "", headers: Map<String, String> = emptyMap(), chunked: Boolean = false) =
            script { it.send(status, body, headers, chunked) }

        fun hold(ip: String): CountDownLatch = CountDownLatch(1).also { release ->
            script { exchange ->
                check(release.await(5, TimeUnit.SECONDS))
                exchange.send(200, json(ip, 4), emptyMap(), false)
            }
        }

        fun query(ip: String) = runBlocking {
            client.lookup(testAddress(ip)) { enqueue ->
                enqueue()
                true
            }
        }

        override fun close() {
            server.close()
            executor.shutdownNow()
        }
    }

    private class Exchange(private val socket: Socket) {
        private val output = socket.getOutputStream()

        fun headers(status: Int, vararg headers: Pair<String, String>) {
            body(buildString {
                append("HTTP/1.1 $status Test\r\nConnection: close\r\n")
                for ((name, value) in headers) append("$name: $value\r\n")
                append("\r\n")
            }.encodeToByteArray())
        }

        fun body(bytes: ByteArray) {
            output.write(bytes)
            output.flush()
        }

        fun send(status: Int, content: String, headers: Map<String, String>, chunked: Boolean) {
            val bytes = content.encodeToByteArray()
            val framing = if (chunked) "Transfer-Encoding" to "chunked" else "Content-Length" to bytes.size.toString()
            headers(status, *headers.toList().toTypedArray(), framing)
            if (chunked) body("${bytes.size.toString(16)}\r\n".encodeToByteArray())
            body(bytes)
            if (chunked) body("\r\n0\r\n\r\n".encodeToByteArray())
        }

        fun close() = socket.close()
    }

    private data class ActualRequest(
        val method: String,
        val path: String,
        val accept: String?,
        val headerNames: Set<String>,
        val bodyBytes: Int,
    )

    private companion object {
        fun <T> BlockingQueue<T>.next(): T = requireNotNull(poll(6, TimeUnit.SECONDS)) { "Expected loopback activity." }

        fun json(ip: String, family: Int, optional: Boolean = true): String =
            JSONObject().put("ipAddress", ip).put("ipVersion", family).put("countryCode", "JP").apply {
                if (optional) put("countryName", "Japan").put("regionName", "Tōkyō")
                    .put("cityName", "Chiyoda City").put("isProxy", false)
            }.toString()

        fun InputStream.httpLine(): String = buildString {
            while (true) {
                val byte = read()
                if (byte < 0) throw IOException("Unexpected end of HTTP headers.")
                if (byte == 10) break
                if (byte != 13) append(byte.toChar())
            }
        }

        fun httpDate(utc: Long): String = DateTimeFormatter.RFC_1123_DATE_TIME
            .format(Instant.ofEpochMilli(utc).atOffset(ZoneOffset.UTC))

        fun assertFailure(category: GeoIpFailure, result: GeoIpOutcome, status: Int? = null) {
            val failure = result as GeoIpOutcome.Failure
            assertEquals(category, failure.category)
            assertEquals(status, failure.status)
        }
    }
}
