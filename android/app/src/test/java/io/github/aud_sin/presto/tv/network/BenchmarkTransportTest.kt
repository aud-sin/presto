package io.github.aud_sin.presto.tv.network

import io.github.aud_sin.presto.tv.measurement.DnsProtocol
import io.github.aud_sin.presto.tv.measurement.DnsRecordType
import io.github.aud_sin.presto.tv.measurement.DnsStatus
import io.github.aud_sin.presto.tv.measurement.HttpTask
import io.github.aud_sin.presto.tv.measurement.Outcome
import io.github.aud_sin.presto.tv.measurement.ResolverProfile
import io.github.aud_sin.presto.tv.measurement.lookupDns
import io.github.aud_sin.presto.tv.measurement.parseAddress
import io.github.aud_sin.presto.tv.playback.PlaybackDownloadSpeed
import io.github.aud_sin.presto.tv.playback.PlaybackHttpSession
import io.github.aud_sin.presto.tv.playback.PlaybackLoadPhase
import io.github.aud_sin.presto.tv.playback.PlaybackLoadResult
import io.github.aud_sin.presto.tv.playback.PlaybackLoadRole
import io.github.aud_sin.presto.tv.playback.PlaybackResolution
import io.github.aud_sin.presto.tv.playback.PlaybackTransportEvidence
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.UnknownHostException
import java.security.KeyStore
import java.util.concurrent.FutureTask
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory
import javax.net.ssl.ExtendedSSLSession
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.xbill.DNS.AAAARecord
import org.xbill.DNS.ARecord
import org.xbill.DNS.CNAMERecord
import org.xbill.DNS.DClass
import org.xbill.DNS.Flags
import org.xbill.DNS.Message
import org.xbill.DNS.Name
import org.xbill.DNS.Section
import org.xbill.DNS.Type

class BenchmarkTransportTest {
    @get:Rule val directory = TemporaryFolder()
    private val ipv4Loopback = ipv4(127, 0, 0, 1)
    private val ipv6Loopback = requireNotNull(parseAddress("::1"))
    private val edge = requireNotNull(parseAddress("2606:4700::2"))
    private val host = "resolver.example"
    private val question = "cdn.example"
    private val tls by lazy { loopbackTls() }

    @Test fun timedOutDefaultDnsWaitKeepsItsOwnWorkerAndTheSingleFlightSlot() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val task = HttpTask("https://resolver.example/fixture".toHttpUrl(), "catalogue", 32)
        val owner = ProbeControl()
        val reply = FutureTask {
            httpsExchange(task, null, "offline_fixture", task.cap, 1_000, owner, defaultLookup = Dns {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                throw UnknownHostException("Fixture lookup returned.")
            })
        }
        serve { reply.run() }
        val lookup = try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val pending = requireNotNull(outstandingDefaultDns())
            assertSame(owner.defaultDnsOwner, pending.owner)
            val transfer = reply.get(5, TimeUnit.SECONDS).transfer
            assertEquals(Outcome.TIMEOUT, transfer.outcome)
            assertEquals(0L, transfer.bytes)
            assertSame(pending, outstandingDefaultDns())
            val competing = httpsExchange(task, null, "offline_fixture", task.cap, 1_000, ProbeControl(),
                defaultLookup = Dns { error("A second lookup was admitted.") })
            assertEquals(Outcome.NETWORK_ERROR, competing.transfer.outcome)
            assertSame(pending, outstandingDefaultDns())
            pending
        } finally {
            release.countDown()
        }
        assertEquals(DefaultDnsExit.RETURNED, withTimeout(5_000) { lookup.awaitExit() })
        assertNull(outstandingDefaultDns())
    }

    @Test fun playbackRetainsItsBoundTlsConnectionForARedirectAndRange() {
        tlsServer().use { server ->
            val lookups = AtomicInteger()
            val binds = AtomicInteger()
            var elapsedNanos = 0L
            val evidence = PlaybackTransportEvidence({ elapsedNanos / 1_000_000 }, clockNanos = { elapsedNanos })
            val spec = Any()
            val ticket = evidence.begin(spec, 3, 3)
            val task = onConnection(server) { socket ->
                val input = socket.getInputStream().buffered()
                assertEquals("GET /redirect HTTP/1.1", input.httpLine())
                assertEquals("$host:${server.localPort}", input.httpHeaders()["host"])
                socket.getOutputStream().write("HTTP/1.1 302 Found\r\nLocation: /range\r\nContent-Length: 0\r\n\r\n".encodeToByteArray())
                assertEquals("GET /range HTTP/1.1", input.httpLine())
                assertEquals("bytes=3-5", input.httpHeaders()["range"])
                socket.getOutputStream().write("HTTP/1.1 206 Partial Content\r\nContent-Range: bytes 3-5/10\r\nContent-Length: 3\r\nConnection: close\r\n\r\nabc".encodeToByteArray())
            }
            PlaybackHttpSession(bind = { binds.incrementAndGet() }, resolve = { hostname, _ ->
                assertEquals(host, hostname)
                lookups.incrementAndGet()
                PlaybackResolution(listOf(ipv6Loopback))
            }, elapsedMs = { 1L }, cancelOn = { it.run() }, validLocal = InetAddress::isLoopbackAddress,
                tls = tls.client.socketFactory to tls.trust, evidence = evidence).use { session ->
                val request = Request.Builder().url("https://$host:${server.localPort}/redirect").header("Range", "bytes=3-5").build()
                val call = session.newCall(request, ticket = ticket)
                elapsedNanos = 1_234_567
                call.execute().use { response ->
                    assertEquals(206, response.code)
                    assertEquals("abc", response.body.string())
                    assertTrue(response.handshake != null)
                }
                evidence.effective(ticket, 3)
                evidence.load(spec, PlaybackLoadResult(1, PlaybackLoadRole.VIDEO, PlaybackLoadPhase.COMPLETED))
                val observed = evidence.snapshot()
                assertEquals(3L, observed.latest?.completeObjectBytes)
                assertEquals(listOf(302, 206), observed.exchanges.map { it.status })
                assertEquals(1, observed.exchanges.map { it.connectionId }.distinct().size)
                assertEquals(observed.exchanges.last().id, observed.latest?.exchangeId)
                val increment = observed.bodyIncrements.single()
                assertEquals(1L, increment.occurredAtMs)
                assertEquals(3L, increment.bytes)
                assertEquals(3L, increment.mediaBytes)
                assertEquals(observed.exchanges.last().id, increment.exchangeId)
                assertEquals(observed.latest?.callId, increment.callId)
                assertEquals(observed.latest?.connectionId, increment.connectionId)
                assertEquals(3L..5L, observed.transfers.single().completeRange)
                elapsedNanos = 1_000_000_001
                val window = session.downloadSpeed() as PlaybackDownloadSpeed.Measured
                assertEquals(0.000024, window.mbps, 1e-12)
                call.cancel()
                assertEquals(1, lookups.get())
                assertEquals(1, binds.get())
                task.get(8, TimeUnit.SECONDS)
                session.close()
                assertThrows(IOException::class.java) { session.newCall(request) }
            }
        }
    }

    @Test fun playbackCancelsARegisteredResolutionWithoutStartingAConnection() {
        val entered = CountDownLatch(1)
        val released = CountDownLatch(1)
        val binds = AtomicInteger()
        PlaybackHttpSession(bind = { binds.incrementAndGet() }, resolve = { _, work ->
            work.control.during(released::countDown) {
                entered.countDown()
                assertTrue(released.await(5, TimeUnit.SECONDS))
                PlaybackResolution(listOf(ipv6Loopback))
            }
        }, elapsedMs = { 1L }, cancelOn = { it.run() }).use { session ->
            val call = session.newCall(Request.Builder().url("https://$host:444/test").build())
            val result = serve { assertThrows(IOException::class.java) { call.execute() } }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            session.close()
            result.get(8, TimeUnit.SECONDS)
            assertEquals(0, binds.get())
        }
    }

    @Test fun playbackRejectsAMismatchedPartialResponseAndCancelsAnOwnedBody() {
        PlaybackHttpSession(bind = {}, resolve = { _, _ -> PlaybackResolution(listOf(ipv6Loopback)) },
            elapsedMs = { 1L }, cancelOn = { it.run() }, tls = tls.client.socketFactory to tls.trust,
            evidence = PlaybackTransportEvidence({ 1L })).use { session ->
            tlsServer().use { server ->
                val replying = onConnection(server) { socket ->
                    val input = socket.getInputStream().buffered()
                    assertEquals("GET /bad HTTP/1.1", input.httpLine())
                    input.httpHeaders()
                    socket.getOutputStream().write("HTTP/1.1 206 Partial Content\r\nContent-Range: bytes 2-4/10\r\nContent-Length: 3\r\nConnection: close\r\n\r\nabc".encodeToByteArray())
                }
                val call = session.newCall(Request.Builder().url("https://$host:${server.localPort}/bad").header("Range", "bytes=3-5").build())
                assertThrows(IOException::class.java) { call.execute() }
                call.cancel()
                replying.get(5, TimeUnit.SECONDS)
            }
            val serverReleased = CountDownLatch(1)
            tlsServer().use { server ->
                val replying = onConnection(server) { socket ->
                    val input = socket.getInputStream().buffered()
                    assertEquals("GET /body HTTP/1.1", input.httpLine())
                    input.httpHeaders()
                    socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\n".encodeToByteArray())
                    assertTrue(serverReleased.await(5, TimeUnit.SECONDS))
                }
                val request = Request.Builder().url("https://$host:${server.localPort}/body").build()
                session.newCall(request).execute().use { response ->
                    val started = CountDownLatch(1)
                    val reading = serve {
                        started.countDown()
                        assertThrows(IOException::class.java) { response.body.source().readByte() }
                    }
                    try {
                        assertTrue(started.await(2, TimeUnit.SECONDS))
                        session.close()
                        reading.get(5, TimeUnit.SECONDS)
                    } finally {
                        serverReleased.countDown()
                    }
                }
                replying.get(5, TimeUnit.SECONDS)
            }
        }
    }

    @Test fun ipv4UdpCarriesAaaaAndChecksTheBoundSocket() {
        DatagramSocket(InetSocketAddress(ipv4Loopback, 0)).use { server ->
            server.soTimeout = 3_000
            val task = serve {
                val packet = DatagramPacket(ByteArray(4_096), 4_096)
                server.receive(packet)
                val query = Message(packet.data.copyOf(packet.length))
                assertEquals(Type.AAAA, query.question.type)
                val wire = answer(query).toWire()
                server.send(DatagramPacket(wire, wire.size, packet.socketAddress))
            }
            val attempt = dnsExchange(InetSocketAddress(ipv4Loopback, server.localPort), question, DnsRecordType.AAAA,
                DnsProtocol.UDP, 3_000, ProbeControl(), ::loopbackSource,
                bindDatagram = { it.bind(InetSocketAddress(ipv4Loopback, 0)) })
            task.get(3, TimeUnit.SECONDS)
            assertEquals(DnsStatus.ANSWERED, attempt.status)
            assertEquals(listOf(edge), attempt.addresses)
            assertEquals(listOf(42L, 31L), attempt.records.map { it.ttl })
            assertTrue(attempt.verifiedBinding)
        }
    }

    @Test fun ipv6UdpCarriesAAndFallsBackToTcpOnTheSamePeer() {
        ServerSocket(0, 1, ipv6Loopback).use { server ->
            val target = InetSocketAddress(ipv6Loopback, server.localPort)
            DatagramSocket(target).use { udp ->
                udp.soTimeout = 3_000
                val datagram = serve {
                    val packet = DatagramPacket(ByteArray(4_096), 4_096)
                    udp.receive(packet)
                    val query = Message(packet.data.copyOf(packet.length))
                    assertEquals(Type.A, query.question.type)
                    val wire = response(query).apply { header.setFlag(Flags.TC.toInt()) }.toWire()
                    udp.send(DatagramPacket(wire, wire.size, packet.socketAddress))
                }
                val stream = onConnection(server) { socket ->
                    val query = readFrame(socket.getInputStream())
                    assertEquals(Type.A, query.question.type)
                    val wire = answer(query).toWire()
                    DataOutputStream(socket.getOutputStream()).apply { writeShort(wire.size); write(wire) }
                }
                val profile = ResolverProfile("fixture", "Fixture", ipv6Loopback, DnsProtocol.UDP)
                val control = ProbeControl()
                val lookup = lookupDns(question, profile, DnsRecordType.A, { name, protocol ->
                    dnsExchange(target, name, DnsRecordType.A, protocol, 3_000, control, ::loopbackSource,
                        bindDatagram = { it.bind(InetSocketAddress(ipv6Loopback, 0)) })
                }, control)
                datagram.get(3, TimeUnit.SECONDS)
                stream.get(3, TimeUnit.SECONDS)
                assertEquals(listOf(ipv4(17, 253, 117, 135)), lookup.addresses)
                assertEquals(listOf(DnsProtocol.UDP, DnsProtocol.TCP), lookup.evidence.attempts.map { it.protocol })
                assertEquals(DnsStatus.TRUNCATED, lookup.evidence.attempts.last().fallbackCause)
                assertTrue(lookup.evidence.attempts.all { it.verifiedBinding && it.peer == socketAddress(target) })
            }
        }
    }

    @Test fun dotUsesTheBootstrapSocketAndVerifiesTheTlsNameAndCertificate() {
        tlsServer().use { server ->
            val task = onConnection(server) { socket ->
                val query = readFrame(socket.getInputStream())
                assertEquals(Type.AAAA, query.question.type)
                assertEquals(host, receivedSni(socket as SSLSocket))
                val wire = answer(query).toWire()
                DataOutputStream(socket.getOutputStream()).apply { writeShort(wire.size); write(wire) }
            }
            val attempt = dot(server, host)
            task.get(3, TimeUnit.SECONDS)
            assertEquals(DnsStatus.ANSWERED, attempt.status)
            assertTrue(attempt.verifiedBinding)
            assertTrue(attempt.tlsVerified)
            assertEquals(host, attempt.sni)
            assertEquals(listOf(edge), attempt.addresses)
            assertEquals(0L, attempt.bytes)
        }
        for ((name, trusted) in listOf("wrong.example" to true, host to false)) {
            tlsServer().use { server ->
                val task = onConnection(server) { socket ->
                    try { assertEquals(-1, socket.getInputStream().read()) } catch (_: IOException) { }
                }
                val attempt = dot(server, name, trusted)
                task.get(3, TimeUnit.SECONDS)
                assertEquals(DnsStatus.TLS_ERROR, attempt.status)
                assertFalse(attempt.tlsVerified)
                assertTrue(attempt.verifiedBinding)
                assertTrue(attempt.records.isEmpty())
            }
        }
    }

    @Test fun dotBoundsTheHandshakeAndCancelsAnActiveQuery() {
        ServerSocket(0, 1, ipv6Loopback).use { server ->
            val task = onConnection(server) { socket -> socket.getInputStream().readBytes() }
            assertEquals(DnsStatus.TIMEOUT, dot(server, host, timeoutMs = 350).status)
            task.get(3, TimeUnit.SECONDS)
        }
        tlsServer().use { server ->
            val control = ProbeControl()
            val task = onConnection(server) { socket ->
                readFrame(socket.getInputStream())
                control.stop("Cancelled by the user.")
            }
            val attempt = dot(server, host, control = control)
            task.get(3, TimeUnit.SECONDS)
            assertEquals(DnsStatus.INTERRUPTED, attempt.status)
            assertTrue(attempt.tlsVerified)
        }
    }

    @Test fun dohPostsDnsOnTheIpv6BootstrapAndVerifiesTheOriginalHostname() {
        for ((mediaType, expected) in listOf(DNS_MEDIA_TYPE to DnsStatus.ANSWERED, "text/plain" to DnsStatus.INVALID_RESPONSE)) {
            tlsServer().use { server ->
                val task = onConnection(server) { socket ->
                    val input = socket.getInputStream().buffered()
                    assertEquals("POST /dns-query HTTP/1.1", input.httpLine())
                    val headers = input.httpHeaders()
                    assertEquals("$host:${server.localPort}", headers["host"])
                    assertEquals(DNS_MEDIA_TYPE, headers["content-type"])
                    assertEquals(DNS_MEDIA_TYPE, headers["accept"])
                    assertEquals(host, receivedSni(socket as SSLSocket))
                    val wire = ByteArray(headers.getValue("content-length").toInt()).also { DataInputStream(input).readFully(it) }
                    val query = Message(wire)
                    assertEquals(Type.A, query.question.type)
                    writeHttp(socket, answer(query).toWire(), mediaType)
                }
                val profile = ResolverProfile("fixture", "Fixture", ipv6Loopback, DnsProtocol.DOH,
                    "https://$host:${server.localPort}/dns-query")
                var received = 0
                val attempt = dohExchange(question, DnsRecordType.A, profile) {
                    https(it) { count -> received += count }
                }
                task.get(3, TimeUnit.SECONDS)
                assertEquals(expected, attempt.status)
                assertTrue(attempt.tlsVerified && attempt.verifiedBinding)
                assertEquals("$host:${server.localPort}", attempt.httpHost)
                assertEquals(200, attempt.httpStatus)
                assertEquals(socketAddress(InetSocketAddress(ipv6Loopback, server.localPort)), attempt.peer)
                assertTrue(received > 0)
                assertEquals(received.toLong(), attempt.bytes)
            }
        }
        tlsServer().use { server ->
            val task = onConnection(server) { socket ->
                try { assertEquals(-1, socket.getInputStream().read()) } catch (_: IOException) { }
            }
            val profile = ResolverProfile("fixture", "Fixture", ipv6Loopback, DnsProtocol.DOH,
                "https://wrong.example:${server.localPort}/dns-query")
            val attempt = dohExchange(question, DnsRecordType.A, profile) { https(it) }
            task.get(3, TimeUnit.SECONDS)
            assertEquals(DnsStatus.TLS_ERROR, attempt.status)
            assertFalse(attempt.tlsVerified)
            assertEquals(0L, attempt.bytes)
        }
    }

    @Test fun ipv6PinnedMediaUsesTheOriginalHostAndKeepsSocketEvidence() {
        tlsServer().use { server ->
            val task = onConnection(server) { socket ->
                val input = socket.getInputStream().buffered()
                assertEquals("GET /video.m4s HTTP/1.1", input.httpLine())
                assertEquals("$host:${server.localPort}", input.httpHeaders()["host"])
                assertEquals(host, receivedSni(socket as SSLSocket))
                writeHttp(socket, byteArrayOf(1, 2, 3), "video/mp4")
            }
            val request = HttpTask("https://$host:${server.localPort}/video.m4s".toHttpUrl(), "segment", 128, ipv6Loopback)
            val transfer = https(request).transfer
            task.get(3, TimeUnit.SECONDS)
            assertEquals(Outcome.COMPLETE, transfer.outcome)
            assertTrue(transfer.tlsVerified && transfer.route.verifiedBinding)
            assertEquals(3L, transfer.bytes)
            assertTrue(transfer.route.local.orEmpty().startsWith("["))
            assertEquals(socketAddress(InetSocketAddress(ipv6Loopback, server.localPort)), transfer.route.peer)
        }
    }

    @Test fun retainsRetryAfterForTheCallerWithoutAnAutomaticHttpsRetry() {
        for (status in listOf(429, 503)) {
            tlsServer().use { server ->
                val task = onConnection(server) { socket ->
                    val input = socket.getInputStream().buffered()
                    assertEquals("GET /catalogue HTTP/1.1", input.httpLine())
                    input.httpHeaders()
                    val response = "HTTP/1.1 $status Retry\r\nRetry-After: 0\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    socket.getOutputStream().write(response.encodeToByteArray())
                }
                val request = HttpTask("https://$host:${server.localPort}/catalogue".toHttpUrl(), "catalogue", 128, ipv6Loopback)
                val reply = https(request)
                task.get(3, TimeUnit.SECONDS)
                assertEquals(Outcome.HTTP_ERROR, reply.transfer.outcome)
                assertEquals(status, reply.transfer.status)
                assertEquals("0", reply.retryAfter)
                assertFalse(reply.transfer.headers.containsKey("retry-after"))
            }
        }
    }

    private fun dot(
        server: ServerSocket, name: String, trusted: Boolean = true, timeoutMs: Int = 3_000,
        control: ProbeControl = ProbeControl(),
    ) = dnsExchange(InetSocketAddress(ipv6Loopback, server.localPort), question, DnsRecordType.AAAA, DnsProtocol.DOT,
        timeoutMs, control, ::loopbackSource, tlsHostname = name,
        tlsFactory = { if (trusted) tls.client.socketFactory else SSLContext.getDefault().socketFactory })

    @Test fun pinnedMediaDeadlineStopsAContinuouslyTricklingBody() {
        tlsServer().use { server ->
            val task = onConnection(server) { socket ->
                val input = socket.getInputStream().buffered()
                input.httpLine()
                input.httpHeaders()
                val out = socket.getOutputStream()
                out.write("HTTP/1.1 200 OK\r\nContent-Length: 20\r\nConnection: close\r\n\r\n".encodeToByteArray())
                try {
                    repeat(20) {
                        out.write(1)
                        out.flush()
                        Thread.sleep(100)
                    }
                } catch (_: IOException) {
                    // The client may close the socket during the next write.
                }
            }
            val request = HttpTask("https://$host:${server.localPort}/video.m4s".toHttpUrl(), "segment", 128, ipv6Loopback)
            var accounted = 0L
            val reply = https(request, timeoutMs = 1_200) { accounted += it }
            task.get(4, TimeUnit.SECONDS)
            assertEquals(Outcome.TIMEOUT, reply.transfer.outcome)
            assertTrue(accounted in 1L..19L)
            assertEquals(accounted, reply.transfer.bytes)
            assertTrue(reply.body.isEmpty())
        }
    }

    private fun https(task: HttpTask, timeoutMs: Int = 3_000, receive: (Int) -> Unit = {}) =
        httpsExchange(task, SocketFactory.getDefault(), "loopback", task.cap, timeoutMs, ProbeControl(),
            ::loopbackSource, receive, OkHttpClient.Builder().sslSocketFactory(tls.client.socketFactory, tls.trust))

    private fun loopbackSource(address: InetSocketAddress?) = address?.address?.isLoopbackAddress == true

    private fun tlsServer(): ServerSocket = tls.server.serverSocketFactory.createServerSocket(0, 1, ipv6Loopback)

    private fun onConnection(server: ServerSocket, action: (Socket) -> Unit) = serve {
        server.soTimeout = 3_000
        server.accept().use { socket ->
            socket.soTimeout = 3_000
            action(socket)
        }
    }

    private fun serve(action: () -> Unit) = FutureTask(action, Unit).apply {
        Thread(this, "Presto loopback test server").apply { isDaemon = true }.start()
    }

    private fun response(query: Message): Message = Message(query.header.getID()).apply {
        header.setFlag(Flags.QR.toInt())
        addRecord(query.question, Section.QUESTION)
    }

    private fun answer(query: Message): Message = response(query).apply {
        val alias = Name.fromString("edge.example.")
        addRecord(CNAMERecord(query.question.name, DClass.IN, 42, alias), Section.ANSWER)
        val address = if (query.question.type == Type.AAAA) AAAARecord(alias, DClass.IN, 31, edge)
            else ARecord(alias, DClass.IN, 31, ipv4(17, 253, 117, 135))
        addRecord(address, Section.ANSWER)
    }

    private fun readFrame(input: InputStream) = DataInputStream(input).let { data ->
        Message(ByteArray(data.readUnsignedShort()).also(data::readFully))
    }

    private fun receivedSni(socket: SSLSocket): String =
        (socket.session as ExtendedSSLSession).requestedServerNames.filterIsInstance<SNIHostName>().single().asciiName

    private fun InputStream.httpLine(): String = buildString {
        while (true) {
            val byte = read()
            check(byte >= 0) { "Unexpected end of HTTP headers." }
            if (byte == 10) break
            if (byte != 13) append(byte.toChar())
        }
    }

    private fun InputStream.httpHeaders(): Map<String, String> = generateSequence { httpLine().takeIf { it.isNotEmpty() } }
        .associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }

    private fun writeHttp(socket: Socket, body: ByteArray, mediaType: String) {
        val headers = "HTTP/1.1 200 OK\r\nContent-Type: $mediaType\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        socket.getOutputStream().write(headers.encodeToByteArray() + body)
    }

    private data class LoopbackTls(val server: SSLContext, val client: SSLContext, val trust: X509TrustManager)

    private fun loopbackTls(): LoopbackTls {
        val keytool = File(System.getProperty("java.home"), "bin/keytool")
        val file = directory.root.resolve("loopback.p12")
        val password = "loopback".toCharArray()
        val process = ProcessBuilder(keytool.path, "-genkeypair", "-alias", "loopback", "-keyalg", "RSA",
            "-dname", "CN=$host", "-ext", "SAN=dns:$host", "-validity", "1", "-storetype", "PKCS12",
            "-keystore", file.path, "-storepass", String(password), "-noprompt").redirectErrorStream(true).start()
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            error("The loopback certificate generator timed out.")
        }
        assertEquals(process.inputStream.bufferedReader().use { it.readText() }, 0, process.exitValue())
        val keys = KeyStore.getInstance("PKCS12").apply { file.inputStream().use { load(it, password) } }
        val serverKeys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keys, password) }
        val anchors = KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setCertificateEntry("loopback", keys.getCertificate("loopback"))
        }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(anchors) }
        val server = SSLContext.getInstance("TLS").apply { init(serverKeys.keyManagers, null, null) }
        val client = SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, null) }
        return LoopbackTls(server, client, trust.trustManagers.filterIsInstance<X509TrustManager>().single())
    }
}
