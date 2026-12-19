package io.github.aud_sin.presto.tv.playback

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo

import io.github.aud_sin.presto.tv.AndroidPreviewCatalogue
import io.github.aud_sin.presto.tv.measurement.CurrentNetworkDns
import io.github.aud_sin.presto.tv.measurement.DnsAttempt
import io.github.aud_sin.presto.tv.measurement.DnsCatalogue
import io.github.aud_sin.presto.tv.measurement.DnsProtocol
import io.github.aud_sin.presto.tv.measurement.DnsRecordType
import io.github.aud_sin.presto.tv.measurement.DnsStatus
import io.github.aud_sin.presto.tv.measurement.HttpReply
import io.github.aud_sin.presto.tv.measurement.HttpTask
import io.github.aud_sin.presto.tv.measurement.Outcome
import io.github.aud_sin.presto.tv.measurement.ResolverProfile
import io.github.aud_sin.presto.tv.measurement.SocketEvidence
import io.github.aud_sin.presto.tv.measurement.Transfer
import io.github.aud_sin.presto.tv.measurement.lookupDns
import io.github.aud_sin.presto.tv.measurement.parseIpv4
import io.github.aud_sin.presto.tv.network.AddressScope
import io.github.aud_sin.presto.tv.network.LocalAddress
import io.github.aud_sin.presto.tv.network.LocalLinkDetails
import io.github.aud_sin.presto.tv.network.LocalPrivateDns
import io.github.aud_sin.presto.tv.network.LocalRoute
import io.github.aud_sin.presto.tv.network.ProbeControl
import io.github.aud_sin.presto.tv.network.RouteKind
import io.github.aud_sin.presto.tv.network.VpnObservation
import io.github.aud_sin.presto.tv.playback.setup.PlaybackSetup
import io.github.aud_sin.presto.tv.playback.setup.SetupConfiguration
import io.github.aud_sin.presto.tv.playback.setup.SetupMaterialEvidence
import io.github.aud_sin.presto.tv.playback.setup.SetupMaterialIdentity
import io.github.aud_sin.presto.tv.playback.setup.SetupMaterialPreparation
import io.github.aud_sin.presto.tv.playback.setup.SetupNetworkSnapshot
import io.github.aud_sin.presto.tv.playback.setup.SetupObservedNetwork
import io.github.aud_sin.presto.tv.ui.PlaybackSetupHost
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.UnknownHostException
import kotlin.io.path.createTempDirectory
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Headers.Companion.headersOf
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

@androidx.annotation.OptIn(UnstableApi::class)
class ControlledPlaybackTest {
    @Test fun ownerMasterReachesOneRuntimeAndLateEvidenceIsIgnored() = withSetup { owner, host ->
        val expected = host.context.configuration.value
        val handoff = ControlledPlaybackHandoff()
        val player = RecordingPlayer()
        val attempt = handoff.startFixture(host, expected, current, { true }, host::leave) { evidence ->
            assertEquals(identity, expected.material?.identity)
            assertEquals(master, evidence.original)
            assertEquals(masterUrl, evidence.declarations.effectiveUri.toString())
            assertFalse(owner.state.value.active)
            PlaybackAttempt(player, {}, { 5L }, true)
        } ?: error("The fixture Setup did not reach Runtime.")
        assertNull(handoff.startFixture(host, expected, current, { true }, host::leave) { error("Duplicate Runtime.") })
        attempt.prepare()
        player.receive(PlaybackObservation.Frame(3))
        attempt.stop()
        assertEquals(DevelopmentStop.USER_STOP, attempt.state.value.developmentEndReason())
        player.receive(PlaybackObservation.Input(true, RendererInput("video/avc", null, 1280, 720, null)))
        assertEquals(3L, attempt.state.value.firstFrame?.renderedAtMs)
        assertNull(attempt.state.value.videoInput)
        assertEquals(listOf("prepare", "seal", "release"), player.events)
        assertEquals(PlayerRelease.RETURNED, attempt.state.value.release)
    }

    @Test fun naturalEndSealsAndReleasesThePlayerWithACompletedOutcome() = withSetup { _, host ->
        val player = RecordingPlayer()
        val handoff = ControlledPlaybackHandoff()
        val attempt = requireNotNull(handoff.startFixture(host, host.context.configuration.value, current, { true }, host::leave) {
            PlaybackAttempt(player, {}, { 5L }, true)
        })
        attempt.prepare()
        val playing = EngineState(phase = EnginePhase.READY, playing = true, playWhenReady = true,
            media = Any(), positionMs = 95_000L, durationMs = 120_000L)
        player.receive(PlaybackObservation.State(playing))
        assertNull(attempt.state.value.developmentEndReason())
        player.receive(PlaybackObservation.State(playing.copy(phase = EnginePhase.ENDED, playing = false,
            positionMs = 120_000L)))
        assertEquals(DevelopmentStop.PLAYER_COMPLETED, attempt.state.value.developmentEndReason())
        assertEquals(PlaybackOutcome.COMPLETED, attempt.state.value.terminal?.outcome)
        assertEquals(PlayerRelease.RETURNED, attempt.state.value.release)
        attempt.stop()
        assertEquals(listOf("prepare", "seal", "release"), player.events)
    }

    @Test fun stalledMediaLoadsUseMedia3RetryDelaysThenStopRetrying() {
        val info = LoadEventInfo(1L, DataSpec(Uri.parse("https://vod-ap-aoc.tv.apple.com/fixture.m4s")), 0L)
        fun retryDelay(errors: Int) = ControlledPlaybackLoadErrors.getRetryDelayMsFor(
            LoadErrorInfo(info, MediaLoadData(C.DATA_TYPE_MEDIA), IOException("Fixture read failure."), errors),
        )
        assertEquals(0L, retryDelay(1))
        assertEquals(1_000L, retryDelay(2))
        assertEquals(2_000L, retryDelay(3))
        assertEquals(C.TIME_UNSET, retryDelay(4))
    }

    @Test fun obsoleteContextAndMismatchedMaterialCannotReachRuntime() = withSetup { _, host ->
        val expected = host.context.configuration.value
        val handoff = ControlledPlaybackHandoff()
        val different = ControlledPlaybackAuthority(identity.copy(previewId = "different"),
            ControlledPlaybackDns.CURRENT)
        assertNull(handoff.startFixture(host, expected, different, { true }, host::leave) {
            error("Mismatched Preview reached Runtime.")
        })
        assertTrue(host.leave())
        assertNull(handoff.startFixture(host, expected, current, { true }, host::leave) { error("Departed Setup reached Runtime.") })
    }

    @Test fun cancellationAfterReceiptLeavesTheClaimConsumedAndSkipsPlayerCreation() = withSetup { owner, host ->
        val expected = host.context.configuration.value
        val handoff = ControlledPlaybackHandoff()
        val start = async(start = CoroutineStart.UNDISPATCHED) {
            handoff.startFixture(host, expected, current, { true }, host::leave) { error("Cancelled handoff created a player.") }
        }
        start.cancel()
        start.join()
        assertTrue(owner.state.value.active)
        assertNull(handoff.startFixture(host, expected, current, { true }, host::leave) { error("Consumed claim retried.") })
        assertTrue(host.leave())
    }

    @Test fun changedOwnerWhileMeterWaitsKeepsSetupDepartureWithTheOwner() = withSetup { owner, host ->
        val expected = host.context.configuration.value
        val handoff = ControlledPlaybackHandoff()
        val waiting = CompletableDeferred<Unit>()
        val candidate = CompletableDeferred<Any>()
        var currentOwner = true
        val job = async {
            handoff.start(host, expected, current, { currentOwner }, host::leave, receiveMeter = { qualified ->
                waiting.complete(Unit)
                candidate.await().takeIf { qualified() }
            }) { _, _ -> error("An obsolete owner reached Runtime.") }
        }
        waiting.await()
        assertTrue(owner.state.value.active)
        currentOwner = false
        candidate.complete(Any())
        assertNull(job.await())
        assertTrue(owner.state.value.active)
        assertNull(handoff.startFixture(host, expected, current, { true }, host::leave) { error("Consumed claim retried.") })
        assertTrue(host.leave())
    }

    @Test fun meterReceiptPrecedesSetupDepartureAndOnlyItsCandidateReachesCreation() = withSetup { owner, host ->
        val expected = host.context.configuration.value
        val handoff = ControlledPlaybackHandoff()
        val ready = CompletableDeferred<Any>()
        val waiting = CompletableDeferred<Unit>()
        val job = async {
            handoff.start(host, expected, current, { true }, host::leave, receiveMeter = { qualified ->
                waiting.complete(Unit)
                ready.await().takeIf { qualified() }
            }) { _, meter ->
                assertFalse(owner.state.value.active)
                meter
            }
        }
        waiting.await()
        assertTrue(owner.state.value.active)
        assertFalse(job.isCompleted)
        val candidate = Any()
        ready.complete(candidate)
        assertTrue(job.await() === candidate)
    }

    @Test fun failedPreparationAndFailedPlayerCreationCannotBeRetriedByTheHandoff() {
        withSetup(failPreparation = true) { _, host ->
            val handoff = ControlledPlaybackHandoff()
            assertNull(handoff.startFixture(host, host.context.configuration.value, current, { true }, host::leave) {
                error("Failed preparation reached Runtime.")
            })
        }
        withSetup { owner, host ->
            val handoff = ControlledPlaybackHandoff()
            val expected = host.context.configuration.value
            try {
                handoff.startFixture(host, expected, current, { true }, host::leave) { throw IOException("Fixture player failure.") }
                error("Expected the creation failure.")
            } catch (_: IOException) {
                assertFalse(owner.state.value.active)
            }
            assertNull(handoff.startFixture(host, expected, current, { true }, host::leave) { error("Failed creation retried.") })
        }
    }

    @Test fun expiredAuthorityAndOutOfScopeRequestsAreRefused() {
        for (text in listOf("p v 100 hinet/udp/4", "p v 701 hinet/udp/4", "p p 101 hinet/udp/4",
            "p v 101 hinet/tcp/4", "p v 101 hinet/udp/6", "p v 101",
            "p v 101 35000 24000000 60", "p v 101 90000 24000000 60 hinet/udp/4")) {
            assertThrows(IllegalArgumentException::class.java) { ControlledPlaybackAuthority.read(text, 100) }
        }
        assertEquals(ControlledPlaybackDns.HINET, ControlledPlaybackAuthority.read("p v 700 hinet/udp/4", 100).dns)
        val grant = ControlledPlaybackAuthority.read("p v 101 current-network-dns", 100)
        assertEquals(ControlledPlaybackDns.CURRENT, grant.dns)
        val gate = ControlledPlaybackAdmission(grant) { 0L }
        assertThrows(IOException::class.java) { gate.register("https://vod-ap-aoc.tv.apple.com/segment".toHttpUrl()) }
        assertEquals(DevelopmentStop.ROUTE_REFUSED, gate.stopReason.value)
        val catalogue = "https://uts-api.itunes.apple.com/catalogue".toHttpUrl()
        val refused = gate.readPreparation(HttpTask(catalogue, "catalogue", 1_000), catalogue) {
            error("Refused preparation reached the HTTP client.")
        }
        assertEquals(Outcome.BUDGET_LIMITED, refused.transfer.outcome)
    }

    @Test fun authorityIsDeletedOnceAndASecondStartInTheSameProcessIsRefused() {
        val directory = createTempDirectory("controlled-playback-authority").toFile()
        val file = File(directory, CONTROLLED_PLAYBACK_AUTHORITY)
        try {
            val receiver = ControlledPlaybackAuthorityReceiver()
            file.writeText("p v 100 hinet/udp/4")
            assertNull(receiver.consume(file, 100))
            assertTrue(file.exists())
            file.writeText("p v 101 hinet/udp/4")
            val accepted = requireNotNull(receiver.consume(file, 100))
            assertEquals(SetupMaterialIdentity("p", "v"), accepted.identity)
            assertEquals(ControlledPlaybackDns.HINET, accepted.dns)
            assertFalse(file.exists())
            assertNull(ControlledPlaybackAuthorityReceiver().consume(file, 100))
            file.writeText("p v 101 hinet/udp/4")
            assertNull(receiver.consume(file, 100))
            assertTrue(file.exists())
        } finally {
            file.delete()
            directory.delete()
        }
    }

    @Test fun singleResponseGuardRetainsUsageAndWaitsForCallRetirement() {
        val gate = ControlledPlaybackAdmission(current) { 0L }
        val call = catalogueCall(gate)
        call.platformDns()
        call.connect(InetSocketAddress(publicPeer, 443))
        val body = call.exchange(catalogueUrl)
        body.length(headersOf())
        body.consumed(1_500_000)
        assertThrows(IOException::class.java) { body.consumed(1) }
        assertEquals(DevelopmentStop.RESPONSE_GUARD, gate.stopReason.value)
        assertEquals(DevelopmentResponseGuard.STREAMED_LENGTH_LIMIT, gate.responseGuardFailure())
        assertTrue(gate.usage().contains("bodyBytes=1500001 calls=1 connects=1 exchanges=1 platformDnsAdmissions=1"))
        gate.retired()
        assertFalse(gate.retiredHttp())
        call.finish()
        assertTrue(gate.retiredHttp())
    }

    @Test fun successfulMediaStreamsPastSixteenMebibytesWithOrWithoutDeclaredLength() {
        val media = "https://vod-ap-aoc.tv.apple.com/fixture.m4s".toHttpUrl()
        for (headers in listOf(headersOf("Content-Length", "18874368", "Content-Encoding", "identity"), headersOf())) {
            val gate = readyForMedia()
            val call = gate.register(media, mayContainMedia = true)
            val body = call.exchange(media)
            assertNull(body.length(headers))
            repeat(18) {
                body.checkRead()
                body.consumed(1_048_576L)
            }
            assertNull(gate.stopReason.value)
            assertNull(gate.responseGuardFailure())
            assertTrue(gate.usage().contains("bodyBytes=18874368"))
            call.finish()
        }
    }

    @Test fun metadataAndUnsuccessfulMediaKeepTheirDeclaredAndStreamingGuards() {
        val playlist = "https://vod-ap-aoc.tv.apple.com/fixture.m3u8".toHttpUrl()
        val media = "https://vod-ap-aoc.tv.apple.com/fixture.m4s".toHttpUrl()
        val setup = ControlledPlaybackAdmission(current) { 0L }
        val catalogue = catalogueCall(setup).exchange(catalogueUrl)
        assertThrows(IOException::class.java) { catalogue.length(headersOf("Content-Length", "1500001")) }
        assertEquals(DevelopmentResponseGuard.DECLARED_LENGTH_LIMIT, setup.responseGuardFailure())

        val playback = readyForMedia()
        val metadata = playback.register(playlist).exchange(playlist)
        metadata.length(headersOf())
        metadata.consumed(16_777_216L)
        assertThrows(IOException::class.java) { metadata.consumed(1L) }
        assertEquals(DevelopmentResponseGuard.STREAMED_LENGTH_LIMIT, playback.responseGuardFailure())

        val unsuccessful = readyForMedia()
        val error = unsuccessful.register(media, mayContainMedia = true).exchange(media)
        assertThrows(IOException::class.java) {
            error.length(headersOf("Content-Length", "16777217"), successful = false)
        }
        assertEquals(DevelopmentResponseGuard.DECLARED_LENGTH_LIMIT, unsuccessful.responseGuardFailure())
    }

    @Test fun mediaResponseGuardDistinguishesInvalidLengthAndUnsupportedEncodingWithoutHeaderValues() {
        val url = "https://vod-ap-aoc.tv.apple.com/fixture.m4s?token=private-fixture".toHttpUrl()
        val cases = listOf(
            headersOf("Content-Length", "-1") to DevelopmentResponseGuard.INVALID_LENGTH,
            headersOf("Content-Length", "+1") to DevelopmentResponseGuard.INVALID_LENGTH,
            headersOf("Content-Length", "1", "Content-Length", "1") to DevelopmentResponseGuard.INVALID_LENGTH,
            headersOf("Content-Length", "9223372036854775808") to DevelopmentResponseGuard.INVALID_LENGTH,
            headersOf("Content-Encoding", "private-fixture") to DevelopmentResponseGuard.UNSUPPORTED_ENCODING,
            headersOf("Content-Encoding", "identity", "Content-Encoding", "identity") to
                DevelopmentResponseGuard.UNSUPPORTED_ENCODING,
        )
        for ((headers, expected) in cases) {
            val gate = readyForMedia()
            val body = gate.register(url, mayContainMedia = true).exchange(url)
            val error = assertThrows(IOException::class.java) { body.length(headers) }
            assertEquals(DevelopmentStop.RESPONSE_GUARD, gate.stopReason.value)
            assertEquals(expected, gate.responseGuardFailure())
            assertFalse(error.toString().contains("private-fixture"))
        }
    }

    @Test fun nativeOkHttpRouteQualifiesCatalogueOriginBeforeResolution() {
        val url = catalogueUrl.newBuilder().addQueryParameter("fixture", "catalogue").build()
        val gate = ControlledPlaybackAdmission(hinet) { 0L }
        gate.prepare(HttpTask(url, "catalogue", 1_000), url)
        val resolvedHosts = mutableListOf<String>()
        val offlineStop = UnknownHostException("The fixture resolver stops before socket creation.")
        PlaybackHttpSession(bind = { error("The offline fixture attempted a socket connection.") },
            resolve = { host, _ ->
                resolvedHosts += host
                throw offlineStop
            }, elapsedMs = { 0L }, cancelOn = { it.run() }, admission = gate).use { session ->
            val request = Request.Builder().url(url).build()
            assertThrows(UnknownHostException::class.java) { session.newCall(request, followRedirects = false).execute() }
            assertEquals(listOf(url.host), resolvedHosts)
            assertNull(gate.stopReason.value)
        }
    }

    @Test fun catalogueOriginStillRequiresItsSchemeHostAndPort() {
        val origins = listOf(
            "http://uts-api.itunes.apple.com:443/",
            "https://play-edge.itunes.apple.com/",
            "https://uts-api.itunes.apple.com:444/",
        )
        for (origin in origins) {
            val gate = ControlledPlaybackAdmission(hinet) { 0L }
            val call = catalogueCall(gate)
            assertThrows(IOException::class.java) { call.checkOrigin(origin.toHttpUrl()) }
            assertEquals(DevelopmentStop.ROUTE_REFUSED, gate.stopReason.value)
        }
    }

    @Test fun aQualifiedOriginDoesNotAuthoriseDifferentCatalogueUrlsOrRoles() {
        val url = catalogueUrl.newBuilder().encodedPath("/uts/v3/shows/${identity.programmeId}")
            .addQueryParameter("fixture", "approved").build()
        val task = HttpTask(url, "catalogue", 1_000)
        val origin = "HTTPS://UTS-API.ITUNES.APPLE.COM:443/".toHttpUrl()
        val changedUrls = listOf(
            url.newBuilder().encodedPath("/uts/v3/shows/different-programme").build(),
            url.newBuilder().setQueryParameter("fixture", "changed").build(),
        )
        for (changed in changedUrls) {
            val registration = ControlledPlaybackAdmission(hinet) { 0L }
            registration.prepare(task, url)
            assertThrows(IOException::class.java) { registration.register(changed) }

            val request = ControlledPlaybackAdmission(hinet) { 0L }
            request.prepare(task, url)
            val requestPermit = request.register(url)
            requestPermit.checkOrigin(origin)
            assertThrows(IOException::class.java) { requestPermit.check(changed) }

            val exchange = ControlledPlaybackAdmission(hinet) { 0L }
            exchange.prepare(task, url)
            val exchangePermit = exchange.register(url)
            exchangePermit.checkOrigin(origin)
            assertThrows(IOException::class.java) { exchangePermit.exchange(changed) }
            assertTrue(exchange.usage().contains("exchanges=0"))
        }
        val rejectedRole = ControlledPlaybackAdmission(hinet) { 0L }
        assertThrows(IOException::class.java) { rejectedRole.prepare(HttpTask(url, "media", 1_000), url) }

        val allowed = ControlledPlaybackAdmission(hinet) { 0L }
        allowed.prepare(task, url)
        val permit = allowed.register(url)
        permit.checkOrigin(origin)
        permit.check(url)
        permit.exchange(url)
        assertTrue(allowed.usage().contains("exchanges=1"))
    }

    @Test fun hinetSetupAndTransportAgreeOnTheCatalogueProfileAndRejectStaleEvidence() = withSetup { owner, host ->
        val before = host.context.configuration.value
        assertEquals(CurrentNetworkDns, before.networkRequest.dns)
        assertTrue(hinet.dns.confirm(owner))
        val expected = host.context.configuration.value
        val profile = expected.networkRequest.dns as ResolverProfile
        assertEquals("hinet/udp/4", profile.id)
        assertEquals(DnsProtocol.UDP, profile.protocol)
        assertEquals(hinet.dns.wireEndpoint?.address, profile.address)
        assertNull(profile.bootstrap)
        val wrongEndpoint = profile.copy(address = parseIpv4("168.95.192.1"))
        assertFalse(hinet.dns.accepts(wrongEndpoint))
        val binding = PlaybackNetworkBinding("fixture Wi-Fi", ipv4Link, profile)
        assertFalse(binding.matches("fixture Wi-Fi", ipv4Link, wrongEndpoint))
        assertFalse(binding.matches("fixture Wi-Fi", ipv4Link, before.networkRequest.dns))
        assertFalse(binding.matches("replacement Wi-Fi", ipv4Link, profile))
        assertFalse(binding.matches("fixture Wi-Fi", ipv4Link.copy(privateDns = LocalPrivateDns(true)), profile))

        val handoff = ControlledPlaybackHandoff()
        assertNull(handoff.startFixture(host, before, hinet, { true }, host::leave) { error("Stale DNS reached Runtime.") })
        assertNull(handoff.startFixture(host, expected, current, { true }, host::leave) { error("Different DNS reached Runtime.") })
        val received = handoff.startFixture(host, expected, hinet, qualified = {
            owner.canReceiveNetworkDns(expected) && binding.matches("fixture Wi-Fi", ipv4Link, owner.confirmed.dns)
        }, depart = host::leave) { it.original }
        assertEquals(master, received)
    }

    @Test fun hinetRequiresEligibleIpv4AndPrivateDnsFacts() {
        val profile = catalogueHiNet()
        assertTrue(hinet.dns.eligibleLink(ipv4Link))
        assertFalse(hinet.dns.eligibleLink(ipv4Link.copy(addresses = emptyList())))
        assertFalse(hinet.dns.eligibleLink(ipv4Link.copy(routes = listOf(LocalRoute("::/0", null, "wlan0", true, null)))))
        assertFalse(hinet.dns.eligibleLink(ipv4Link.copy(routes = listOf(
            LocalRoute("0.0.0.0/0", null, "wlan0", true, RouteKind.UNREACHABLE),
        ))))
        for ((vpn, privateDns) in listOf(
            VpnObservation.DETECTED to LocalPrivateDns(false),
            VpnObservation.NOT_DETECTED to LocalPrivateDns(true),
            VpnObservation.NOT_DETECTED to LocalPrivateDns(false, "resolver.example"),
            VpnObservation.NOT_DETECTED to LocalPrivateDns(null),
        )) {
            val observed = ipv4Link.copy(privateDns = privateDns)
            assertFalse(playbackNetworkDnsAdmitted(vpn, observed, profile, true))
            val owner = PlaybackSetup(DnsCatalogue.load(::readAsset))
            owner.observeNetworks({ SetupNetworkSnapshot(vpn, listOf(SetupObservedNetwork(1, "Wi-Fi", true, observed))) },
                { it() }, true) { _, _, _, _ -> Closeable {} }
            assertFalse(hinet.dns.confirm(owner))
            assertEquals(CurrentNetworkDns, owner.confirmed.dns)
            owner.close()
        }
    }

    @Test fun hiNetOnlyFallsBackToTcpAtTheCatalogueEndpointForApprovedFailures() {
        val profile = catalogueHiNet()
        val endpoint = InetSocketAddress(requireNotNull(profile.address), profile.protocol.port)
        assertEquals(hinet.dns.wireEndpoint, endpoint)
        val cases = mapOf(
            DnsStatus.ANSWERED to false, DnsStatus.DNS_ERROR to false, DnsStatus.INVALID_RESPONSE to false,
            DnsStatus.TRUNCATED to true, DnsStatus.TIMEOUT to true, DnsStatus.NETWORK_ERROR to true,
        )
        for ((status, fallback) in cases) {
            var now = 0L
            val gate = ControlledPlaybackAdmission(hinet) { now }
            val permit = catalogueCall(gate)
            now = CONTROLLED_METADATA_TIMEOUT_MS - 500L
            val sent = mutableListOf<Pair<InetSocketAddress, DnsProtocol>>()
            val resolved = lookupDns(catalogueUrl.host, profile, DnsRecordType.A, { host, protocol ->
                playbackWireDns(permit, false, host, endpoint, protocol) { timeout ->
                    assertEquals(500, timeout)
                    sent += endpoint to protocol
                    val result = if (protocol == DnsProtocol.UDP) status else DnsStatus.ANSWERED
                    DnsAttempt(host, protocol, result, addresses = if (result == DnsStatus.ANSWERED) listOf(publicPeer) else emptyList())
                }
            }, ProbeControl())
            val protocols = if (fallback) listOf(DnsProtocol.UDP, DnsProtocol.TCP) else listOf(DnsProtocol.UDP)
            assertEquals(protocols.map { endpoint to it }, sent)
            assertEquals(status.takeIf { fallback }, resolved.evidence.attempts.last().fallbackCause)
            assertTrue(gate.usage().contains("udpDnsAdmissions=1"))
            assertTrue(gate.usage().contains("tcpDnsAdmissions=${if (fallback) 1 else 0}"))
            permit.finish()
        }
    }

    @Test fun cancellationSuppressesTcpFallbackAndRetirementWaitsForWireDnsToReturn() {
        val endpoint = requireNotNull(hinet.dns.wireEndpoint)
        val cancelled = ControlledPlaybackAdmission(hinet) { 0L }
        val inFlight = catalogueCall(cancelled)
        val control = ProbeControl()
        val result = lookupDns(catalogueUrl.host, catalogueHiNet(), DnsRecordType.A, { host, protocol ->
            playbackWireDns(inFlight, false, host, endpoint, protocol) {
                assertEquals(DnsProtocol.UDP, protocol)
                control.stop("Fixture cancellation.")
                cancelled.stop(DevelopmentStop.USER_STOP)
                inFlight.finish()
                cancelled.retired()
                assertFalse(cancelled.retiredHttp())
                DnsAttempt(host, protocol, DnsStatus.NETWORK_ERROR)
            }
        }, control)
        assertEquals(DnsStatus.INTERRUPTED, result.evidence.status)
        assertEquals(1, result.evidence.attempts.size)
        assertTrue(cancelled.usage().contains("udpDnsAdmissions=1 tcpDnsAdmissions=0"))
        assertTrue(cancelled.retiredHttp())
    }

    @Test fun dnsAdmissionsRejectPlatformSubstitutionAndUnexpectedWireDestinations() {
        val wireOnly = ControlledPlaybackAdmission(hinet) { 0L }
        val wireCall = catalogueCall(wireOnly)
        assertThrows(IOException::class.java, wireCall::platformDns)
        assertEquals(DevelopmentStop.ROUTE_REFUSED, wireOnly.stopReason.value)

        for ((grant, target) in listOf(
            current to requireNotNull(hinet.dns.wireEndpoint),
            hinet to InetSocketAddress(requireNotNull(parseIpv4("168.95.192.1")), 53),
            hinet to InetSocketAddress(requireNotNull(hinet.dns.wireEndpoint).address, 5353),
        )) {
            val gate = ControlledPlaybackAdmission(grant) { 0L }
            assertThrows(IOException::class.java) {
                playbackWireDns(catalogueCall(gate), false, catalogueUrl.host, target, DnsProtocol.UDP) {
                    error("An unexpected DNS destination was dispatched.")
                }
            }
            assertEquals(DevelopmentStop.ROUTE_REFUSED, gate.stopReason.value)
        }
    }

    @Test fun catalogueMasterAndMediaShareUsageBeyondTheHistoricalTotalsWithoutStopping() {
        var now = 0L
        val gate = ControlledPlaybackAdmission(hinet) { now }
        val endpoint = requireNotNull(hinet.dns.wireEndpoint)
        val transportLookup: (PlaybackHttpPermit, String) -> DnsAttempt = { permit, host ->
            playbackWireDns(permit, false, host, endpoint, DnsProtocol.UDP) {
                DnsAttempt(host, DnsProtocol.UDP, DnsStatus.ANSWERED, addresses = listOf(publicPeer))
            }
        }
        for ((kind, url) in listOf("catalogue" to catalogueUrl, "master_playlist" to masterUrl.toHttpUrl())) {
            val task = HttpTask(url, kind, 1_000)
            val response = gate.readPreparation(task, catalogueUrl) {
                val call = gate.register(url)
                transportLookup(call, url.host)
                call.finish()
                reply(task, "")
            }
            assertEquals(Outcome.COMPLETE, response.transfer.outcome)
        }
        gate.beginPlayback()
        val media = "https://vod-ap-aoc.tv.apple.com/segment".toHttpUrl()
        repeat(25) {
            val call = gate.register(media, mayContainMedia = true)
            transportLookup(call, media.host)
            call.connect(InetSocketAddress(publicPeer, 443))
            val body = call.exchange(media)
            body.length(headersOf("Content-Length", "1000000"))
            body.consumed(600_000)
            now += 5_000
            body.checkRead()
            body.consumed(400_000)
            call.finish()
        }
        assertEquals(125_000L, now)
        assertNull(gate.stopReason.value)
        assertTrue(gate.usage().contains("bodyBytes=25000000 calls=27 connects=25 exchanges=25"))
        assertTrue(gate.usage().contains("udpDnsAdmissions=27"))
        val lateCall = gate.register(media, mayContainMedia = true)
        val lateBody = lateCall.exchange(media)
        gate.stop(DevelopmentStop.USER_STOP)
        gate.closeAdmission()
        gate.retired()
        assertFalse(gate.retiredHttp())
        assertThrows(IOException::class.java, lateBody::checkRead)
        assertThrows(IOException::class.java) { gate.register(media) }
        lateCall.finish()
        assertTrue(gate.retiredHttp())
    }

    private suspend fun <T> ControlledPlaybackHandoff.startFixture(
        host: PlaybackSetupHost,
        expected: SetupConfiguration,
        authorised: ControlledPlaybackAuthority,
        qualified: () -> Boolean,
        depart: () -> Boolean,
        create: (SetupMaterialEvidence) -> T,
    ): T? = start(host, expected, authorised, qualified, depart, { if (it()) Unit else null }) { evidence, _ ->
        create(evidence)
    }

    private fun withSetup(failPreparation: Boolean = false,
        test: suspend CoroutineScope.(PlaybackSetup, PlaybackSetupHost) -> Unit) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val owner = PlaybackSetup(DnsCatalogue.load(::readAsset))
        val link = LocalLinkDetails(null, emptyList(), emptyList(), LocalPrivateDns(false), emptyList())
        owner.observeNetworks({ SetupNetworkSnapshot(VpnObservation.NOT_DETECTED,
            listOf(SetupObservedNetwork(1, "Wi-Fi", true, link))) }, { it() }, true) { _, _, _, _ -> Closeable {} }
        val catalogue = AndroidPreviewCatalogue.create(::readAsset, MemoryPreviewStorage(), scope) { task, _ ->
            reply(task, """{"data":{"canvas":{"shelves":[{"id":"uts.col.Trailers.${identity.programmeId}","items":[{
                "id":"${identity.previewId}","type":"Preview","parentId":"${identity.programmeId}","title":"Fixture",
                "playables":[{"assets":{"hlsUrl":"$masterUrl"}}]}]}]}}}""")
        }
        val preparation = SetupMaterialPreparation(owner, catalogue, exchange = { task, _, _ ->
            if (failPreparation) reply(task, "", 404) else reply(task, master)
        })
        val feature = PlaybackFeature({ error("Ordinary Setup opened.") }, { error("Ordinary preparation opened.") },
            coroutineContext[ContinuationInterceptor] as CoroutineDispatcher)
        val host = PlaybackSetupHost(feature,
            requireNotNull(feature.enterSetup({ owner }, { preparation }, initialPreview = identity)))
        try {
            withTimeout(5_000) {
                host.context.materialWork.first { it is SetupMaterialWork.Finished }
                if (!failPreparation) {
                    while (host.receivePreparedMaterial(host.context.configuration.value) == null) delay(1)
                }
                assertNull(owner.receiveAutomaticNetwork(host.context.configuration.value))
                test(owner, host)
            }
        } finally {
            host.leave()
            scope.cancel()
        }
    }

    private class RecordingPlayer : AttemptPlayer {
        val events = mutableListOf<String>()
        lateinit var receive: (PlaybackObservation) -> Unit
        override fun prepare(playing: Boolean, observe: (PlaybackObservation) -> Unit) {
            events += "prepare"
            receive = observe
        }
        override fun playWhenReady(playing: Boolean) = Unit
        override fun seek(positionMs: Long) = Unit
        override fun closeAdmission(cutOffMs: Long): Long { events += "seal"; return cutOffMs }
        override fun release() { events += "release" }
    }

    private companion object {
        val identity = SetupMaterialIdentity("umc.cmc.1srk2goyh2q2zdxcx605w8vtx", "fixture-preview")
        val current = ControlledPlaybackAuthority(identity, ControlledPlaybackDns.CURRENT)
        val hinet = ControlledPlaybackAuthority(identity, ControlledPlaybackDns.HINET)
        val catalogueUrl = "https://uts-api.itunes.apple.com/catalogue".toHttpUrl()
        val publicPeer = checkNotNull(parseIpv4("17.253.117.135"))
        val ipv4Link = LocalLinkDetails("wlan0",
            listOf(LocalAddress(checkNotNull(parseIpv4("192.168.1.2")), 24, AddressScope.SITE_LOCAL)),
            emptyList(), LocalPrivateDns(false), listOf(LocalRoute("0.0.0.0/0", null, "wlan0", true, null)))
        const val masterUrl = "https://play-edge.itunes.apple.com/offline-test/master.m3u8"
        val master = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=96000,CODECS="avc1.42C01E,mp4a.40.2"
            video.m3u8
        """.trimIndent()

        fun readAsset(path: String): String = File("src/main/assets", path).readText()

        fun catalogueHiNet(): ResolverProfile {
            val owner = PlaybackSetup(DnsCatalogue.load(::readAsset))
            owner.observeNetworks({ SetupNetworkSnapshot(VpnObservation.NOT_DETECTED,
                listOf(SetupObservedNetwork(1, "Wi-Fi", true, ipv4Link))) }, { it() }, true) { _, _, _, _ -> Closeable {} }
            return try {
                check(hinet.dns.confirm(owner))
                owner.confirmed.dns as ResolverProfile
            } finally {
                owner.close()
            }
        }

        fun catalogueCall(gate: ControlledPlaybackAdmission): PlaybackHttpPermit {
            gate.prepare(HttpTask(catalogueUrl, "catalogue", 1_000), catalogueUrl)
            return gate.register(catalogueUrl)
        }

        fun readyForMedia(): ControlledPlaybackAdmission {
            val gate = ControlledPlaybackAdmission(current) { 0L }
            catalogueCall(gate).finish()
            val uri = masterUrl.toHttpUrl()
            gate.prepare(HttpTask(uri, "master_playlist", 1_000), catalogueUrl)
            gate.register(uri).finish()
            gate.beginPlayback()
            return gate
        }

        fun reply(task: HttpTask, body: String, status: Int = 200) = HttpReply(
            Transfer(task.url.host, if (status == 200) Outcome.COMPLETE else Outcome.HTTP_ERROR,
                route = SocketEvidence("offline_fixture"), status = status), body.encodeToByteArray(),
        )
    }
}
