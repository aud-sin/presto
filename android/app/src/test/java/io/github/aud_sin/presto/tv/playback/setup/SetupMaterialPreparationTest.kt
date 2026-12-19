package io.github.aud_sin.presto.tv.playback.setup

import android.graphics.Bitmap
import io.github.aud_sin.presto.tv.AndroidPreviewCatalogue
import io.github.aud_sin.presto.tv.AtomicPreviewCatalogueStorage
import io.github.aud_sin.presto.tv.measurement.ArtworkMetadata
import io.github.aud_sin.presto.tv.measurement.CurrentNetworkDns
import io.github.aud_sin.presto.tv.measurement.ArtworkRepresentation
import io.github.aud_sin.presto.tv.measurement.DISCOVERY_LIMIT
import io.github.aud_sin.presto.tv.measurement.DnsCatalogue
import io.github.aud_sin.presto.tv.measurement.DnsCatalogueStatus
import io.github.aud_sin.presto.tv.measurement.HlsAttributeState
import io.github.aud_sin.presto.tv.measurement.HttpReply
import io.github.aud_sin.presto.tv.measurement.HttpTask
import io.github.aud_sin.presto.tv.measurement.Outcome
import io.github.aud_sin.presto.tv.measurement.PendingPreviewCatalogueWrite
import io.github.aud_sin.presto.tv.measurement.PreviewAvailability
import io.github.aud_sin.presto.tv.measurement.PreviewCatalogueStorage
import io.github.aud_sin.presto.tv.measurement.PreviewRefreshStatus
import io.github.aud_sin.presto.tv.measurement.SocketEvidence
import io.github.aud_sin.presto.tv.measurement.Transfer
import io.github.aud_sin.presto.tv.measurement.bundledCatalogueAsset
import io.github.aud_sin.presto.tv.network.LocalPrivateDns
import io.github.aud_sin.presto.tv.network.DefaultDnsExit
import io.github.aud_sin.presto.tv.network.ProbeControl
import io.github.aud_sin.presto.tv.network.VpnObservation
import io.github.aud_sin.presto.tv.network.httpsExchange
import io.github.aud_sin.presto.tv.playback.FormalPlayRejection
import io.github.aud_sin.presto.tv.playback.PlaybackDnsValidity
import io.github.aud_sin.presto.tv.playback.PlaybackFeature
import io.github.aud_sin.presto.tv.playback.OfficialAppleTv
import io.github.aud_sin.presto.tv.playback.SetupMaterialWork
import io.github.aud_sin.presto.tv.playback.SetupDnsWorkSource
import io.github.aud_sin.presto.tv.playback.artwork.ArtworkCandidate
import io.github.aud_sin.presto.tv.playback.artwork.ArtworkIdentity
import io.github.aud_sin.presto.tv.playback.artwork.ArtworkLoader
import io.github.aud_sin.presto.tv.playback.artwork.ArtworkPriority
import io.github.aud_sin.presto.tv.playback.artwork.ArtworkRequest
import io.github.aud_sin.presto.tv.playback.artwork.backgroundCandidates
import io.github.aud_sin.presto.tv.ui.PlaybackSetupControl
import io.github.aud_sin.presto.tv.ui.AppleTvFailure
import io.github.aud_sin.presto.tv.ui.PlaybackSetupHost
import io.github.aud_sin.presto.tv.ui.PlaybackSetupPage
import io.github.aud_sin.presto.tv.ui.TrailerSelectionVisit
import java.io.File
import java.io.IOException
import java.net.UnknownHostException
import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.ContinuationInterceptor
import kotlin.random.Random
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlinx.coroutines.currentCoroutineContext
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SetupMaterialPreparationTest {
    @Test fun formalPlayRejectsRequestsFromRetiredOrControlledSetupWithoutStartingWork() = exercise { fixture ->
        val observations = mutableListOf<SetupNetworkFixture>()
        val feature = fixture.feature(ownerDispatcher(), observations)
        val context = requireNotNull(feature.enterUserSetup())
        try {
            assertSame(context, feature.enterUserSetup())
            assertEquals(SetupMaterialOutcome.COMMITTED, context.outcome())
            val host = PlaybackSetupHost(feature, context)
            val current = context.configuration.value
            val before = fixture.requests.toList()
            repeat(2) {
                assertEquals(FormalPlayRejection.SETUP_INELIGIBLE, host.confirmFormalPlay(current))
            }
            host.openDns()
            assertEquals(FormalPlayRejection.STALE_CONFIRMATION, host.confirmFormalPlay(current))
            assertTrue(host.back())
            assertSame(current, context.configuration.value)
            observations.single().update(observed())
            assertEquals(FormalPlayRejection.STALE_CONFIRMATION, host.confirmFormalPlay(current))
            assertEquals(before, fixture.requests.toList())
            assertTrue(host.leave())
            assertEquals(FormalPlayRejection.STALE_CONFIRMATION, feature.confirmFormalPlay(context, current))

            val controlled = requireNotNull(feature.enterSetup(
                { PlaybackSetup(DnsCatalogue.load(::bundledCatalogueAsset)) },
                { throw IOException("Controlled preparation unavailable.") },
            ))
            assertNull(feature.enterUserSetup())
            assertEquals(FormalPlayRejection.STALE_CONFIRMATION,
                feature.confirmFormalPlay(controlled, controlled.configuration.value))
        } finally {
            feature.currentSetup?.let(feature::endSetup)
        }
    }

    @get:Rule val folder = TemporaryFolder()

    @Test fun nativeHostReceivesInitialPreparationAndBilingualLocalTitlesOnce() = exercise { fixture ->
        val observations = mutableListOf<SetupNetworkFixture>()
        val mayOpen = CompletableDeferred<Unit>()
        val feature = fixture.feature(ownerDispatcher(), observations) { mayOpen.await() }
        val localPreview = fixture.catalogue.local(fixture.first).previews.first()
        fixture.discovery = { task, _ ->
            fixture.collectionReply(task, rows = listOf(
                fixture.row(localPreview.metadata.id, fixture.first).put("title", localPreview.metadata.title),
            ))
        }
        assertNull(feature.currentSetup)
        assertTrue(fixture.requests.isEmpty())

        val host = PlaybackSetupHost(feature)
        val context = host.context
        try {
            assertTrue(context.materialWork.value is SetupMaterialWork.Preparing)
            assertNull(context.configuration.value.material)
            assertEquals(SetupPlayReadiness.MATERIAL_UNRESOLVED, context.configuration.value.playReadiness)
            assertSame(context, PlaybackSetupHost(feature).context)
            val setupFocus = host.focus
            setupFocus.record(PlaybackSetupControl.DNS)
            host.openDns()
            val dnsFocus = host.focus
            dnsFocus.record(PlaybackSetupControl.NETWORK)
            host.openNetwork()
            assertTrue(host.back())
            assertSame(dnsFocus, host.focus)
            assertEquals(PlaybackSetupControl.NETWORK, host.focus.previousId)
            assertTrue(host.back())
            assertSame(setupFocus, host.focus)
            assertEquals(PlaybackSetupControl.DNS, host.focus.previousId)
            assertFalse(host.back())
            assertSame(context, feature.currentSetup)
            assertTrue(fixture.requests.isEmpty())
            mayOpen.complete(Unit)

            assertEquals(SetupMaterialOutcome.COMMITTED, context.outcome())
            val state = context.configuration.value
            val lock = requireNotNull(state.material)
            assertEquals(SetupMaterialValidity.PREPARED, state.materialValidity)
            assertEquals(OutstandingAt2Initialisation, state.at2Initialisation)
            assertEquals(SetupPlayReadiness.NETWORK_UNAVAILABLE, state.playReadiness)
            assertNull(host.lockedTitles(fixture.identity(fixture.second)))
            val titles = requireNotNull(host.lockedTitles(lock.identity))
            val programme = requireNotNull(fixture.catalogue.programmes.find(fixture.first))
            assertEquals(programme.title, titles.programme?.displayTitle(false))
            assertEquals(programme.simplifiedChineseTitle, titles.programme?.displayTitle(true))
            assertEquals(localPreview.metadata.title, titles.preview?.displayTitle(false))
            assertEquals(localPreview.metadata.approvedChineseTitle, titles.preview?.displayTitle(true))
            assertEquals(listOf("catalogue", "master_playlist"), fixture.requests.map { it.kind })
        } finally {
            host.leave()
        }
        assertEquals(1, observations.single().closes)
        assertNull(feature.currentSetup)
    }

    @Test fun nativeHostRoundTripsAnExactProfileThroughTheSingleDnsRequest() = exercise { fixture ->
        val observations = mutableListOf<SetupNetworkFixture>()
        val host = PlaybackSetupHost(fixture.feature(ownerDispatcher(), observations))
        val context = host.context
        val networks = observations.single()
        val wifi = observed()
        val exact = "hinet/tcp/4"
        try {
            networks.update(wifi)
            host.openDns()
            host.confirmCurrentNetworkDns()
            val initial = context.configuration.value.networkRequest
            host.openAdvancedDns()
            val services = context.configuration.value.dnsServices
            assertEquals(DnsCatalogue.load(::bundledCatalogueAsset).services.map { it.id }, services.map { it.id })
            assertTrue(services.filter { it.status == DnsCatalogueStatus.LEGACY }.all { it.profiles.isEmpty() })
            assertFalse(host.confirmProfile("not-a-profile"))
            host.browseService("google")
            assertFalse(host.confirmProfile(exact))
            assertTrue(host.back())
            assertSame(initial, context.configuration.value.networkRequest)

            host.openAdvancedDns()
            host.browseService("hinet")
            host.recordProfileFocus("hinet", exact)
            assertEquals(exact, host.preferredProfile(services.single { it.id == "hinet" }))
            assertSame(initial, context.configuration.value.networkRequest)
            assertTrue(host.confirmProfile(exact))
            assertEquals(PlaybackSetupPage.ADVANCED_DNS, host.page)
            val confirmed = context.configuration.value.networkRequest
            assertEquals(exact, confirmed.dns.id)
            assertTrue(host.back())
            assertEquals(PlaybackSetupPage.DNS, host.page)
            assertSame(confirmed, context.configuration.value.networkRequest)
            val beforeRepeat = context.configuration.value
            val materialWork = context.materialWork.value
            val requests = fixture.requests.toList()
            val reads = networks.reads
            assertTrue(host.confirmOrdinaryDns("hinet"))
            assertSame(beforeRepeat, context.configuration.value)
            assertSame(materialWork, context.materialWork.value)
            assertEquals(requests, fixture.requests.toList())
            assertEquals(reads, networks.reads)

            host.openAdvancedDns()
            val stale = requireNotNull(context.proposeDns("hinet/udp/4"))
            networks.update(observed(policy = LocalPrivateDns(true, "resolver.example")))
            assertFalse(context.confirmDns(stale))
            assertFalse(host.confirmProfile("hinet/udp/4"))
            assertEquals(PlaybackDnsValidity.INCOMPATIBLE, context.configuration.value.dnsValidity)
            assertSame(confirmed, context.configuration.value.networkRequest)
            val invalidService = context.configuration.value.dnsServices.single { it.id == "hinet" }
            assertNull(host.preferredProfile(invalidService))
            networks.update()
            assertEquals(PlaybackDnsValidity.PENDING, context.configuration.value.dnsValidity)
            assertSame(confirmed, context.configuration.value.networkRequest)
            assertTrue(host.back())
            val retained = context.configuration.value
            assertTrue(host.confirmOrdinaryDns("hinet"))
            assertSame(retained, context.configuration.value)
            assertFalse(host.confirmOrdinaryDns("cloudflare"))
            networks.update(wifi)
            assertTrue(host.confirmOrdinaryDns("google"))
            assertEquals("google/udp/4", context.configuration.value.networkRequest.dns.id)
            host.confirmCurrentNetworkDns()
            assertTrue(host.back())
            assertEquals(PlaybackSetupPage.SETUP, host.page)
            assertSame(CurrentNetworkDns, context.configuration.value.networkRequest.dns)
        } finally {
            host.leave()
        }
    }

    @Test fun setupNetworkDnsReceptionRequiresTheLiveOwnerAndCurrentApplicableEvidence() = exercise { fixture ->
        val observations = mutableListOf<SetupNetworkFixture>()
        val feature = fixture.feature(ownerDispatcher(), observations)
        val context = feature.enterSetup()
        val networks = observations.single()
        val wifi = observed()
        val ethernet = observed(2, isDefault = false, transport = "Ethernet")
        try {
            networks.update(wifi, ethernet)
            val automatic = context.configuration.value
            assertSame(AutomaticPlaybackNetwork, automatic.networkRequest.network)
            assertTrue(feature.canReceiveSetupNetworkDns(context, automatic))
            networks.update(wifi.copy(isDefault = false), ethernet)
            assertFalse(feature.canReceiveSetupNetworkDns(context, context.configuration.value))
            networks.update(wifi, ethernet)
            assertFalse(feature.canReceiveSetupNetworkDns(context, automatic))

            val target = context.configuration.value.networkCandidates.first()
            assertTrue(context.confirmNetwork(target))
            assertTrue(context.confirmOrdinaryDns("hinet"))
            val explicit = context.configuration.value
            assertSame(target, explicit.networkRequest.network)
            assertTrue(feature.canReceiveSetupNetworkDns(context, explicit))
            networks.change()
            val pending = context.configuration.value
            assertFalse(pending.networkDnsEvidenceSettled)
            assertSame(explicit.networkDnsEvidenceVersion, pending.networkDnsEvidenceVersion)
            assertFalse(feature.canReceiveSetupNetworkDns(context, explicit))
            networks.update(wifi.copy(isDefault = false), ethernet.copy(isDefault = true))
            assertTrue(feature.canReceiveSetupNetworkDns(context, explicit))
            assertFalse(feature.canReceiveSetupNetworkDns(context, pending))
            networks.update(wifi.copy(link = null), ethernet)
            assertFalse(feature.canReceiveSetupNetworkDns(context, context.configuration.value))
            networks.update(wifi, ethernet)
            assertFalse(feature.canReceiveSetupNetworkDns(context, explicit))
            assertTrue(feature.canReceiveSetupNetworkDns(context, context.configuration.value))

            networks.lose(wifi.connection)
            networks.available(wifi.connection)
            networks.update(wifi, ethernet)
            assertSame(target, context.configuration.value.networkRequest.network)
            assertFalse(feature.canReceiveSetupNetworkDns(context, context.configuration.value))
            assertFalse(context.confirmNetwork(target))

            assertTrue(feature.endSetup(context))
            val next = feature.enterSetup()
            try {
                observations.last().update(wifi)
                assertFalse(feature.canReceiveSetupNetworkDns(context, explicit))
                assertFalse(feature.canReceiveSetupNetworkDns(next, explicit))
                assertTrue(feature.canReceiveSetupNetworkDns(next, next.configuration.value))
            } finally {
                feature.endSetup(next)
            }
        } finally {
            feature.endSetup(context)
        }
    }

    @Test fun nativeHostRequiresAnUnambiguousExplicitNetworkAndRetainsThePreviousTarget() = exercise { fixture ->
        val observations = mutableListOf<SetupNetworkFixture>()
        val host = PlaybackSetupHost(fixture.feature(ownerDispatcher(), observations))
        val configuration = host.context.configuration
        val networks = observations.single()
        val wifi = observed()
        val ethernet = observed(2, isDefault = false, transport = "Ethernet")
        try {
            host.openDns()
            host.openNetwork()
            networks.update(wifi, ethernet)
            val target = requireNotNull(configuration.value.networkOptions.first { it.transport == "Wi-Fi" }.target)
            networks.update(wifi, observed(3, isDefault = false).copy(link = null), ethernet)
            val ambiguous = configuration.value.networkOptions.first { it.transport == "Wi-Fi" }
            assertEquals(SetupNetworkAvailability.AMBIGUOUS, ambiguous.availability)
            assertNull(ambiguous.target)
            assertFalse(host.confirmNetwork(target))
            assertSame(AutomaticPlaybackNetwork, configuration.value.networkRequest.network)

            networks.update(wifi, ethernet)
            assertTrue(host.confirmNetwork(target))
            networks.update(wifi.copy(isDefault = false), ethernet.copy(isDefault = true))
            assertSame(target, configuration.value.networkRequest.network)
            assertEquals(SetupNetworkAvailability.AVAILABLE, configuration.value.networkAvailability)
            networks.update(wifi.copy(link = null), ethernet)
            assertEquals(SetupNetworkAvailability.PENDING, configuration.value.networkAvailability)
            networks.update(wifi, ethernet, vpn = VpnObservation.DETECTED)
            assertEquals(SetupNetworkAvailability.VPN_BLOCKED, configuration.value.networkAvailability)
            assertFalse(host.confirmNetwork(target))
            networks.update(wifi, ethernet)
            networks.lose(wifi.connection)
            networks.available(wifi.connection)
            networks.update(wifi, ethernet)
            val replacement = requireNotNull(configuration.value.networkOptions.first { it.transport == "Wi-Fi" }.target)
            assertNotSame(target, replacement)
            assertSame(target, configuration.value.networkRequest.network)
            assertEquals(SetupNetworkAvailability.UNAVAILABLE, configuration.value.networkAvailability)
            assertFalse(host.confirmNetwork(target))
            assertTrue(host.confirmNetwork(AutomaticPlaybackNetwork))
            assertTrue(host.confirmNetwork(replacement))
        } finally {
            host.leave()
        }
    }

    @Test fun isolatedSetupInputsCannotReplaceAnActiveHostOrReviveADepartedContext() = exercise { fixture ->
        val observations = mutableListOf<SetupNetworkFixture>()
        val feature = fixture.feature(ownerDispatcher(), observations)
        val ordinary = PlaybackSetupHost(feature)
        assertNull(feature.enterSetup({ error("Setup already active") }, { error("Setup already active") }))
        assertSame(ordinary.context, feature.currentSetup)
        assertEquals(SetupMaterialOutcome.COMMITTED, ordinary.context.outcome())
        assertTrue(ordinary.leave())

        val controlled = requireNotNull(feature.enterSetup(
            { PlaybackSetup(DnsCatalogue.load(::bundledCatalogueAsset)).also { observations += SetupNetworkFixture(it) } },
            { throw java.io.IOException("Controlled material failure.") },
        ))
        val host = PlaybackSetupHost(feature, controlled)
        try {
            assertEquals(SetupMaterialOutcome.GLOBAL_FAILURE, controlled.outcome())
            assertNull(host.resourceCessation?.catalogue)
            assertNull(controlled.configuration.value.material)
            assertEquals(SetupPlayReadiness.MATERIAL_UNRESOLVED, controlled.configuration.value.playReadiness)
            assertFalse(ordinary.leave())
            ordinary.openDns()
            assertEquals(PlaybackSetupPage.SETUP, ordinary.page)
            observations.first().update(observed())
            assertNull(controlled.configuration.value.networkOptions.singleOrNull())
            assertSame(controlled, feature.currentSetup)
        } finally {
            host.leave()
        }
        assertNull(feature.currentSetup)
        assertEquals(listOf(1, 1), observations.map { it.closes })
    }

    @Test fun featureReceivesMaterialAndNetworkRequestsAcrossOrdinaryReentry() = exercise { fixture ->
        val observations = mutableListOf<SetupNetworkFixture>()
        lateinit var setup: PlaybackSetup
        val feature = fixture.feature(ownerDispatcher(), observations, onOpenSetup = { setup = it })
        val masterWithIFrame = "$masterText\n$iFrameDeclaration"
        fixture.master = { task, _, _ -> reply(task, body = masterWithIFrame) }
        assertNull(feature.currentSetup)
        assertTrue(observations.isEmpty())
        assertTrue(fixture.requests.isEmpty())

        val context = feature.enterSetup()
        try {
            assertEquals(SetupMaterialOutcome.COMMITTED, context.outcome())
            val initial = context.configuration.value
            val lock = requireNotNull(initial.material)
            assertEquals(fixture.identity(fixture.first), lock.identity)
            assertEquals(SetupMaterialValidity.PREPARED, initial.materialValidity)
            assertEquals(OutstandingAt2Initialisation, initial.at2Initialisation)
            assertEquals(SetupPlayReadiness.NETWORK_UNAVAILABLE, initial.playReadiness)
            assertTrue(initial.hasApplicablePreparation)
            assertEquals(SetupNetworkRequest(), initial.networkRequest)
            val initialEvidence = requireNotNull(setup.materialEvidence)
            val declarations = initialEvidence.declarations
            val iFrame = declarations.iFrames.single()
            assertEquals(initialEvidence.master.resolve("iframe.m3u8"), iFrame.uri.effectiveUri)
            assertEquals(12_345_678_999uL, iFrame.bandwidth.value)
            assertTrue(declarations.audio.single().ordinal < declarations.variants.single().ordinal)
            assertTrue(declarations.variants.single().ordinal < iFrame.ordinal)
            val initialVideo = requireNotNull(declarations.logicalVideos.single().identity)

            val networks = observations.single()
            networks.update(observed())
            val target = context.configuration.value.networkCandidates.single()
            assertTrue(context.confirmNetwork(target))
            val dns = requireNotNull(context.proposeDns(fixture.profileId))
            assertTrue(context.confirmDns(dns))
            val requests = context.configuration.value.networkRequest
            assertEquals(SetupPlayReadiness.EXACT_AUDIO_REQUIRED, context.configuration.value.playReadiness)
            assertEquals(SetupPlayReadiness.READY, context.configuration.value.nativePlayReadiness)
            assertNull(context.configuration.value.audioRequest)
            assertSame(context, feature.enterSetup())
            assertSame(lock, context.configuration.first().material)
            assertEquals(2, fixture.requests.size)

            context.confirmPreview(lock.identity)
            assertEquals(SetupMaterialOutcome.REUSED, context.outcome())
            assertTrue(context.configuration.value.hasApplicablePreparation)
            assertEquals(2, fixture.requests.size)
            assertSame(lock, context.configuration.value.material)
            fixture.master = { task, _, _ -> reply(task, body = "#EXTM3U\n$iFrameDeclaration") }
            context.confirmPreview(fixture.identity(fixture.second))
            assertEquals(SetupMaterialOutcome.INSUFFICIENT, context.outcome())
            assertSame(lock, context.configuration.value.material)
            assertEquals(SetupMaterialValidity.PREPARED, context.configuration.value.materialValidity)
            assertEquals(SetupPlayReadiness.EXACT_AUDIO_REQUIRED, context.configuration.value.playReadiness)
            assertSame(initialEvidence, setup.materialEvidence)

            fixture.master = { task, _, _ -> reply(task, body = encryptedMaster) }
            context.confirmPreview(lock.identity, refresh = true)
            assertEquals(SetupMaterialOutcome.BLOCKING_DECLARATION, context.outcome())
            assertSame(lock, context.configuration.value.material)
            assertEquals(SetupMaterialValidity.BLOCKING_DECLARATION, context.configuration.value.materialValidity)
            assertEquals(SetupPlayReadiness.MATERIAL_INVALID, context.configuration.value.playReadiness)
            assertFalse(context.configuration.value.hasApplicablePreparation)
            assertSame(requests, context.configuration.value.networkRequest)

            fixture.master = { task, _, _ -> reply(task, body = masterWithIFrame) }
            context.random()
            assertEquals(SetupMaterialOutcome.COMMITTED, context.outcome())
            val replacement = context.configuration.value
            assertEquals(fixture.identity(fixture.second), replacement.material?.identity)
            assertEquals(AutomaticSetupVideo, replacement.videoRequest)
            assertEquals(OutstandingAt2Initialisation, replacement.at2Initialisation)
            assertSame(requests, context.configuration.value.networkRequest)
            val replacementEvidence = requireNotNull(setup.materialEvidence)
            assertEquals(iFrame.bandwidth, replacementEvidence.declarations.iFrames.single().bandwidth)
            assertNotSame(initialVideo, requireNotNull(replacementEvidence.declarations.logicalVideos.single().identity))
        } finally {
            feature.endSetup(context)
        }
        assertEquals(1, observations.single().closes)

        fixture.requests.clear()
        fixture.discovery = { task, _ -> reply(task, code = 503) }
        val unresolved = feature.enterSetup()
        try {
            assertEquals(SetupMaterialOutcome.GLOBAL_FAILURE, unresolved.outcome())
            assertNull(unresolved.configuration.value.material)
            assertSame(unresolved, feature.enterSetup())
            assertEquals(SetupPlayReadiness.MATERIAL_UNRESOLVED, unresolved.configuration.first().playReadiness)
            assertEquals(listOf("catalogue"), fixture.requests.map { it.kind })
        } finally {
            feature.endSetup(unresolved)
        }
    }

    @Test fun featureRejectsSupersededWorkAndLateResultsFromAnEndedContext() = exercise { fixture ->
        val observations = mutableListOf<SetupNetworkFixture>()
        val feature = fixture.feature(ownerDispatcher(), observations)
        val held = HeldResponse()
        fixture.master = { task, control, _ -> held.receive(control) { reply(task, body = masterText) } }
        val old = feature.enterSetup()
        try {
            val control = held.awaitEntry()
            val initial = old.materialWork.value as SetupMaterialWork.Preparing
            fixture.master = { task, _, _ -> reply(task, body = masterText) }
            old.confirmPreview(fixture.identity(fixture.second))
            assertFalse(old.cancelMaterialWork(initial))
            assertEquals(SetupMaterialOutcome.COMMITTED, old.outcome())
            assertEquals(fixture.identity(fixture.second), old.configuration.value.material?.identity)
            assertNotNull(control.stopped)

            val networks = observations.single()
            networks.update(observed())
            val request = requireNotNull(old.proposeDns(fixture.profileId))
            networks.change()
            val reads = networks.reads
            assertTrue(feature.endSetup(old))
            assertEquals(1, networks.closes)
            networks.update(observed(connection = 2))
            assertEquals(reads, networks.reads)
            assertFalse(old.confirmDns(request))
            assertNull(old.random())
            assertNull(old.configuration.value.material)
            assertEquals(SetupPlayReadiness.CONTEXT_ENDED, old.configuration.value.playReadiness)

            val replacement = feature.enterSetup()
            assertFalse(feature.endSetup(old))
            assertFalse(replacement.confirmDns(request))
            assertEquals(SetupMaterialOutcome.COMMITTED, replacement.outcome())
            assertEquals(fixture.identity(fixture.first), replacement.configuration.value.material?.identity)
            assertEquals(SetupNetworkRequest(), replacement.configuration.value.networkRequest)
        } finally {
            held.release.countDown()
            feature.currentSetup?.let(feature::endSetup)
        }
    }

    @Test fun featurePreservesCancelledAndExpiredInitialRandomUntilAnExplicitAction() = exercise { fixture ->
        val available = CompletableDeferred<Unit>()
        val feature = fixture.feature(ownerDispatcher(), mutableListOf()) { available.await() }
        val cancelled = feature.enterSetup()
        try {
            val initial = cancelled.materialWork.value as SetupMaterialWork.Preparing
            assertTrue(cancelled.cancelMaterialWork(initial))
            assertEquals(SetupMaterialOutcome.CANCELLED, cancelled.outcome())
            assertSame(cancelled, feature.enterSetup())
            assertNull(cancelled.configuration.value.material)
            fixture.elapsed.set(30_000)
            available.complete(Unit)
            assertNotNull(cancelled.local(fixture.first))
            assertTrue(fixture.requests.isEmpty())
        } finally {
            feature.endSetup(cancelled)
        }

        val secondOpening = CompletableDeferred<Unit>()
        val openingStarted = CompletableDeferred<Unit>()
        val expiredFeature = fixture.feature(ownerDispatcher(), mutableListOf()) {
            openingStarted.complete(Unit)
            secondOpening.await()
        }
        val expired = expiredFeature.enterSetup()
        try {
            openingStarted.await()
            fixture.elapsed.addAndGet(30_000)
            secondOpening.complete(Unit)
            assertEquals(SetupMaterialOutcome.DEADLINE, expired.outcome())
            assertSame(expired, expiredFeature.enterSetup())
            assertTrue(fixture.requests.isEmpty())
            expired.random()
            assertEquals(SetupMaterialOutcome.COMMITTED, expired.outcome())
            assertEquals(2, fixture.requests.size)
        } finally {
            expiredFeature.endSetup(expired)
        }
    }

    private fun CoroutineScope.ownerDispatcher() = coroutineContext[ContinuationInterceptor] as CoroutineDispatcher

    private suspend fun PlaybackFeature.SetupContext.outcome() =
        (materialWork.first { it is SetupMaterialWork.Finished } as SetupMaterialWork.Finished).outcome

    @Test fun materialHostConfirmsNewAndSameTrailerWithTheActualSetupRequests() = exercise { fixture ->
        val observations = mutableListOf<SetupNetworkFixture>()
        val host = PlaybackSetupHost(fixture.feature(ownerDispatcher(), observations))
        try {
            val context = host.context
            assertEquals(SetupMaterialOutcome.COMMITTED, context.outcome())
            observations.single().update(observed())
            assertTrue(context.confirmNetwork(context.configuration.value.networkCandidates.single()))
            assertTrue(context.confirmDns(requireNotNull(context.proposeDns(fixture.profileId))))
            val earlier = context.configuration.value
            val preview = fixture.catalogue.local(fixture.second).selectable.first().metadata
            val identity = SetupMaterialIdentity(preview.programmeId, preview.id)
            fixture.discovery = { task, _ ->
                fixture.collectionReply(task, rows = listOf(fixture.row(preview.id, preview.programmeId)))
            }

            val visit = host.enterTrailers(fixture, fixture.second)
            waitUntil { visit.catalogue?.previews?.any { it.availability == PreviewAvailability.AVAILABLE } == true }
            host.confirmPreview(visit, identity.previewId)
            assertEquals(SetupMaterialOutcome.COMMITTED, context.outcome())
            assertEquals(PlaybackSetupPage.SETUP, host.page)
            assertEquals(PlaybackSetupControl.TRAILER, host.focus.previousId)
            val after = context.configuration.value
            val replacement = requireNotNull(after.material)
            assertEquals(identity, replacement.identity)
            assertNotSame(earlier.material, replacement)
            assertEquals(AutomaticSetupVideo, after.videoRequest)
            assertEquals(OutstandingAt2Initialisation, after.at2Initialisation)
            assertSame(earlier.networkRequest, after.networkRequest)

            val same = host.enterTrailers(fixture, fixture.second)
            waitUntil { same.localReadComplete }
            val count = fixture.requests.size
            host.confirmPreview(visit, identity.previewId)
            assertFalse(host.selectingMaterial)
            host.confirmPreview(same, identity.previewId)
            assertEquals(SetupMaterialOutcome.REUSED, context.outcome())
            assertEquals(PlaybackSetupPage.SETUP, host.page)
            assertSame(replacement, context.configuration.value.material)
            assertSame(after.networkRequest, context.configuration.value.networkRequest)
            assertEquals(count, fixture.requests.size)
        } finally {
            host.leave()
        }
    }

    @Test fun programmeRandomReturnsToSetupAndExcludesTheExistingLock() = exercise { fixture ->
        val host = PlaybackSetupHost(fixture.feature(ownerDispatcher(), mutableListOf()))
        try {
            val context = host.context
            assertEquals(SetupMaterialOutcome.COMMITTED, context.outcome())
            val first = context.configuration.value
            fixture.requests.clear()
            host.openProgrammes()
            val visit = requireNotNull(host.programmeVisit)
            host.randomMaterial(visit)
            assertEquals(SetupMaterialOutcome.COMMITTED, context.outcome())
            assertEquals(listOf(fixture.second), fixture.requests.filter { it.kind == "catalogue" }.map { it.url.pathSegments.last() })
            assertEquals(PlaybackSetupPage.SETUP, host.page)
            assertEquals(PlaybackSetupControl.TRAILER, host.focus.previousId)
            val after = context.configuration.value
            assertEquals(fixture.identity(fixture.second), after.material?.identity)
            assertEquals(OutstandingAt2Initialisation, after.at2Initialisation)
            assertEquals(AutomaticSetupVideo, after.videoRequest)
            assertSame(first.networkRequest, after.networkRequest)
        } finally {
            host.leave()
        }
    }

    @Test fun programmeRandomReportsFailureAndCanBeCancelledWithoutReplacingTheLock() = exercise { fixture ->
        val host = PlaybackSetupHost(fixture.feature(ownerDispatcher(), mutableListOf()))
        val response = HeldResponse()
        try {
            val context = host.context
            assertEquals(SetupMaterialOutcome.COMMITTED, context.outcome())
            val original = context.configuration.value
            host.openProgrammes()
            val visit = requireNotNull(host.programmeVisit)
            fixture.discovery = { task, _ -> reply(task, code = 503) }
            host.randomMaterial(visit)
            assertEquals(SetupMaterialOutcome.GLOBAL_FAILURE, context.outcome())
            assertEquals(SetupMaterialOutcome.GLOBAL_FAILURE, host.selectionOutcome)
            assertEquals(PlaybackSetupPage.PROGRAMME, host.page)
            assertSame(original, context.configuration.value)

            fixture.discovery = { task, control -> response.receive(control) { fixture.collectionReply(task) } }
            host.randomMaterial(visit)
            val control = response.awaitEntry()
            host.cancelSelection(visit)
            assertEquals(SetupMaterialOutcome.CANCELLED, context.outcome())
            assertEquals(SetupMaterialOutcome.CANCELLED, host.selectionOutcome)
            waitUntil { control.stopped != null }
            assertEquals(PlaybackSetupPage.PROGRAMME, host.page)
            assertSame(original, context.configuration.value)
        } finally {
            response.release.countDown()
            host.leave()
        }
    }

    @Test fun browsingUsesLocalRowsBeforePartialMaintenanceAndRestoresTheProgrammeWithoutACommit() = exercise { fixture ->
        val feature = fixture.feature(ownerDispatcher(), mutableListOf())
        val host = PlaybackSetupHost(feature)
        val response = HeldResponse()
        try {
            val context = host.context
            assertEquals(SetupMaterialOutcome.COMMITTED, context.outcome())
            val original = context.configuration.value
            fixture.requests.clear()
            val programme = requireNotNull(fixture.catalogue.programmes.find(fixture.second))
            val known = fixture.catalogue.local(programme.id).previews.first().metadata
            fixture.discovery = { task, control ->
                response.receive(control) { fixture.collectionReply(task, partial = true) }
            }
            host.openProgrammes()
            val parent = requireNotNull(host.programmeVisit)
            host.filterProgrammes(parent, programme.type)
            assertEquals(programme.type, host.programmeType)
            assertTrue(fixture.requests.isEmpty())
            val programmeFocus = host.focus
            host.openTrailers(parent, programme)
            val trailer = requireNotNull(host.trailerVisit)
            response.awaitEntry()
            assertTrue(trailer.localReadComplete)
            assertEquals(PreviewAvailability.UNCHECKED,
                trailer.catalogue?.previews?.first { it.metadata.id == known.id }?.availability)
            response.release.countDown()
            waitUntil { trailer.catalogue?.previews?.any { it.availability == PreviewAvailability.AVAILABLE } == true }
            assertNull(trailer.catalogue?.lastCompleteSuccess)
            assertEquals(PreviewAvailability.UNCHECKED,
                trailer.catalogue?.previews?.first { it.metadata.id == known.id }?.availability)
            assertSame(context, feature.currentSetup)
            assertTrue(host.back())
            assertSame(programmeFocus, host.focus)
            assertEquals(programme.id, host.focus.previousId)
            assertEquals(programme.type, host.programmeType)
            assertTrue(host.back())
            assertEquals(PlaybackSetupPage.SETUP, host.page)
            assertEquals(PlaybackSetupControl.TRAILER, host.focus.previousId)
            assertSame(original, context.configuration.value)
            assertEquals(listOf("catalogue"), fixture.requests.map { it.kind })
        } finally {
            response.release.countDown()
            host.leave()
        }
    }

    @Test fun setupReceivesPreviewIntentImmediatelyAndKeepsFailureCancellationAndReplacementDistinct() = exercise { fixture ->
        val host = PlaybackSetupHost(fixture.feature(ownerDispatcher(), mutableListOf()))
        val held = HeldResponse()
        val superseded = HeldResponse()
        try {
            val context = host.context
            assertEquals(SetupMaterialOutcome.COMMITTED, context.outcome())
            val original = context.configuration.value
            val visit = host.enterTrailers(fixture, fixture.second)
            val candidate = fixture.identity(fixture.second)
            waitUntil { visit.catalogue?.selectable?.any { it.metadata.id == candidate.previewId } == true }
            fixture.master = { task, _, _ -> reply(task, body = "#EXTM3U\n#EXTINF:1,\nsegment.m4s") }
            host.confirmPreview(visit, candidate.previewId)
            assertEquals(PlaybackSetupPage.SETUP, host.page)
            assertEquals(candidate, host.requestedPreview?.identity)
            assertEquals(candidate.previewId, host.requestedPreview?.titles?.preview?.metadata?.id)
            assertNull(host.requestedPreview?.outcome)
            assertFalse(requireNotNull(host.requestedPreview).receivedBy(original))
            assertEquals(SetupMaterialOutcome.INSUFFICIENT, context.outcome())
            assertNull(host.trailerVisit)
            assertEquals(SetupMaterialOutcome.INSUFFICIENT, host.requestedPreview?.outcome)
            assertSame(original, context.configuration.value)

            fixture.master = { task, control, _ -> held.receive(control) { reply(task, body = masterText) } }
            host.retryPreview()
            val control = held.awaitEntry()
            host.cancelPreviewPreparation()
            assertNotNull(control.stopped)
            assertEquals(SetupMaterialOutcome.CANCELLED, host.requestedPreview?.outcome)
            assertSame(original, context.configuration.value)
            held.release.countDown()

            fixture.master = { task, probe, _ -> superseded.receive(probe) { reply(task, body = masterText) } }
            host.retryPreview()
            val old = superseded.awaitEntry()
            val replacement = host.enterTrailers(fixture, fixture.first)
            val replacementIdentity = requireNotNull(original.material).identity
            waitUntil { replacement.catalogue?.selectable?.any { it.metadata.id == replacementIdentity.previewId } == true }
            host.confirmPreview(replacement, replacementIdentity.previewId)
            assertEquals(SetupMaterialOutcome.REUSED, context.outcome())
            assertNotNull(old.stopped)
            superseded.release.countDown()
            assertTrue(requireNotNull(host.requestedPreview).receivedBy(context.configuration.value))
            assertSame(original.material, context.configuration.value.material)

            fixture.master = { task, _, _ -> reply(task, body = masterText) }
            val next = host.enterTrailers(fixture, fixture.second)
            waitUntil { next.catalogue?.selectable?.any { it.metadata.id == candidate.previewId } == true }
            host.confirmPreview(next, candidate.previewId)
            assertEquals(SetupMaterialOutcome.COMMITTED, context.outcome())
            assertEquals(PlaybackSetupPage.SETUP, host.page)
            assertEquals(candidate, context.configuration.value.material?.identity)
        } finally {
            held.release.countDown()
            superseded.release.countDown()
            host.leave()
        }
    }

    @Test fun exactCatalogueUnavailabilityInvalidatesPreparationButKeepsTheLockedRequests() = exercise { fixture ->
        val host = PlaybackSetupHost(fixture.feature(ownerDispatcher(), mutableListOf()))
        try {
            val context = host.context
            assertEquals(SetupMaterialOutcome.COMMITTED, context.outcome())
            val initial = context.configuration.value
            fixture.discovery = { task, _ -> fixture.collectionReply(task, count = 0) }
            assertEquals(PreviewRefreshStatus.COMPLETE, fixture.catalogue.refresh(fixture.first, explicit = true).status)
            val visit = host.enterTrailers(fixture, fixture.first)
            waitUntil { visit.localReadComplete }
            assertTrue(visit.catalogue?.selectable?.isEmpty() == true)
            val current = context.configuration.value
            assertEquals(SetupMaterialValidity.CATALOGUE_UNAVAILABLE, current.materialValidity)
            assertSame(initial.material, current.material)
            assertSame(initial.networkRequest, current.networkRequest)
            host.confirmPreview(visit, requireNotNull(initial.material).identity.previewId)
            assertFalse(host.selectingMaterial)
        } finally {
            host.leave()
        }
    }

    @Test fun leavingTrailerSelectionWithdrawsItsMaintenanceAndRejectsTheOldVisit() = exercise { fixture ->
        val host = PlaybackSetupHost(fixture.feature(ownerDispatcher(), mutableListOf()))
        val response = HeldResponse()
        try {
            val context = host.context
            assertEquals(SetupMaterialOutcome.COMMITTED, context.outcome())
            val original = context.configuration.value
            val known = fixture.catalogue.local(fixture.second).selectable.first().metadata
            fixture.discovery = { task, control -> response.receive(control) { fixture.collectionReply(task, count = 0) } }
            val visit = host.enterTrailers(fixture, fixture.second)
            val control = response.awaitEntry()
            assertTrue(visit.localReadComplete)
            assertTrue(host.back())
            waitUntil { control.stopped != null }
            response.release.countDown()
            host.confirmPreview(visit, known.id)
            assertEquals(PlaybackSetupPage.PROGRAMME, host.page)
            assertFalse(host.selectingMaterial)
            assertSame(original, context.configuration.value)
        } finally {
            response.release.countDown()
            host.leave()
        }
    }

    @Test fun appleTvReturnKeepsTheVisitAndExactRequestsWhileSharedCatalogueWorkFinishes() = exercise { fixture ->
        var assessments = 0
        fixture.at2Assessment = At2CapabilityAssessment { video, audio ->
            assessments++
            At2Capabilities(video.associateWith { At2Compatibility.SUPPORTED },
                audio.associateWith { At2Compatibility.SUPPORTED })
        }
        fixture.master = { task, _, _ -> reply(task, body = prePlayMaster()) }
        val observations = mutableListOf<SetupNetworkFixture>()
        val artworkWorkers = ArrayDeque<Runnable>()
        val artwork = ArtworkLoader<Bitmap>({ artworkWorkers.addLast(it) }, { 0L }) { _, _ -> null }
        val feature = fixture.feature(ownerDispatcher(), observations, artwork = artwork)
        val host = PlaybackSetupHost(feature)
        val context = host.context
        val held = HeldResponse()
        try {
            observations.single().update(observed())
            assertTrue(context.confirmNetwork(context.configuration.value.networkCandidates.single()))
            assertTrue(context.confirmDns(requireNotNull(context.proposeDns(fixture.profileId))))
            assertEquals(SetupMaterialOutcome.COMMITTED, context.outcome())
            val initial = context.configuration.value
            val fixed = initial.mediaOptions.video.first().request
            assertTrue(context.configureMediaAndWait(initial, fixed))
            val constrained = context.configuration.value
            val audio = constrained.mediaOptions.audio.single { it.description }.request
            assertTrue(context.configureMediaAndWait(constrained, audio))
            val original = context.configuration.value
            val initialAssessments = assessments
            assertEquals(fixed, original.videoRequest)
            assertEquals(audio, original.audioRequest)
            assertEquals(fixture.profileId, original.networkRequest.dns.id)
            assertTrue(original.networkRequest.network is ExplicitPlaybackNetwork)
            assertEquals(SetupPlayReadiness.READY, original.playReadiness)
            fixture.requests.clear()
            fixture.discovery = { task, control -> held.receive(control) { fixture.collectionReply(task) } }
            val visit = host.enterTrailers(fixture, fixture.second)
            val control = held.awaitEntry()
            val shared = async(start = CoroutineStart.UNDISPATCHED) { fixture.catalogue.refresh(fixture.second) }
            val view = visit.catalogue
            host.appleTvHostResumed()
            val background = requireNotNull(visit.background)
            val hero = requireNotNull(background.current).request(ArtworkRepresentation.HERO, 960)
            val owner = Any()
            host.artwork.attach(owner)
            val admission = requireNotNull(context.artwork)
            host.updateArtwork(visit, owner, admission.demandGeneration.value, mapOf(hero to ArtworkPriority.BACKGROUND))
            assertEquals(1, artwork.cessation().workers)
            val watch = PlaybackSetupControl.WATCH_ON_APPLE_TV
            visit.focus.record(watch)
            visit.scroll.requestScrollToItem(1, 12)
            val scroll = visit.scroll
            val attempts = mutableListOf<Pair<String, String>>()
            val target = "com.apple.atve.androidtv.appletv"
            val appleTv = OfficialAppleTv({ name, _ -> name == target }) { name, url -> attempts += name to url.toString() }

            host.watchOnAppleTv(visit, appleTv)
            val pending = requireNotNull(visit.appleTvRequest)
            val scoped = requireNotNull(host.resourceCessation)
            val stoppingArtwork = requireNotNull(scoped.artwork)
            assertTrue(stoppingArtwork.owned.admissionClosed)
            assertFalse(stoppingArtwork.activeResourcesReleased)
            waitUntil { fixture.catalogue.cessation.outstanding.single().demand == mapOf(null to 1) }
            val independent = requireNotNull(host.resourceCessation?.catalogue).outstanding.single()
            assertSame(control.defaultDnsOwner, independent.operation)
            assertEquals(mapOf(null to 1), independent.demand)
            assertFalse(independent.cancellationRequested)
            assertEquals(0, artwork.cessation().demandCount)
            assertEquals(1, artwork.cessation().cancellationRequested)
            assertFalse(artwork.cessation().workStopped)
            host.watchOnAppleTv(visit, appleTv)
            host.confirmPreview(visit, fixture.identity(fixture.second).previewId)
            host.appleTvHostResumed()
            assertFalse(host.selectingMaterial)
            assertSame(pending, visit.appleTvRequest)
            assertFalse(visit.programme.id == original.material?.identity?.programmeId)
            assertEquals(listOf(target to requireNotNull(visit.programme.canonicalUrl)), attempts)
            host.appleTvHostPaused()
            assertNull(control.stopped)
            held.release.countDown()
            assertEquals(PreviewRefreshStatus.COMPLETE, shared.await().status)
            assertSame(view, visit.catalogue)
            visit.focus.record(PlaybackSetupControl.DONE)
            host.appleTvHostResumed()
            waitUntil { visit.catalogue?.lastCompleteSuccess != null }
            val currentArtwork = requireNotNull(host.resourceCessation?.artwork)
            assertFalse(currentArtwork.owned.admissionClosed)
            assertNotSame(stoppingArtwork.admissionRevision, currentArtwork.admissionRevision)
            assertTrue(requireNotNull(host.resourceCessation?.catalogue).outstanding.isEmpty())
            host.appleTvHostStayedInForeground(visit, pending)
            assertEquals(watch, visit.focusRequest)
            assertSame(visit, host.trailerVisit)
            assertSame(scroll, visit.scroll)
            assertSame(background, visit.background)
            host.updateArtwork(visit, owner, admission.demandGeneration.value, mapOf(hero to ArtworkPriority.BACKGROUND))
            assertEquals(1, artwork.cessation().queuedCount)
            artworkWorkers.removeFirst().run()
            assertEquals(1, artwork.cessation().demandCount)
            assertEquals(0, artwork.cessation().cancellationRequested)
            assertNull(visit.appleTvRequest)
            assertNull(visit.appleTvFailure)
            assertSame(original, context.configuration.value)
            assertEquals(initialAssessments, assessments)
            assertEquals(listOf("catalogue"), fixture.requests.map { it.kind })
        } finally {
            held.release.countDown()
            host.leave()
            while (artworkWorkers.isNotEmpty()) artworkWorkers.removeFirst().run()
            assertTrue(feature.artworkCessation().resourcesReleased)
        }
    }

    @Test fun artworkStartsInForegroundAndResumesOnlyTheCurrentViewport() = exercise { fixture ->
        val observations = mutableListOf<SetupNetworkFixture>()
        val workers = ArrayDeque<Runnable>()
        val starts = mutableListOf<ArtworkRequest>()
        val artwork = ArtworkLoader<Bitmap>({ workers.addLast(it) }, { 0L }) { request, _ ->
            starts += request
            null
        }
        val feature = fixture.feature(ownerDispatcher(), observations, artwork = artwork)
        assertTrue(feature.artworkAvailable)
        val host = PlaybackSetupHost(feature)
        val admission = requireNotNull(host.context.artwork)
        try {
            observations.single().update(observed())
            assertEquals(SetupMaterialOutcome.COMMITTED, host.context.outcome())
            val configuration = host.context.configuration.value
            host.appleTvHostResumed()
            host.openProgrammes()
            val programmeVisit = requireNotNull(host.programmeVisit)
            val programme = requireNotNull(fixture.catalogue.programmes.find(fixture.second))
            val posterReference = programme.poster as ArtworkMetadata.Usable
            val poster = ArtworkCandidate(ArtworkIdentity(programme.id), posterReference)
                .request(ArtworkRepresentation.POSTER, 320)
            val posterOwner = Any()
            host.artwork.attach(posterOwner)
            val posterGeneration = requireNotNull(admission.demandGeneration.value)
            assertTrue(workers.isEmpty())
            host.updateArtwork(programmeVisit, posterOwner, posterGeneration, mapOf(poster to ArtworkPriority.VISIBLE))
            assertEquals(1, feature.artworkCessation().demandCount)
            host.appleTvHostPaused()
            assertEquals(1, feature.artworkCessation().cancellationRequested)
            assertFalse(feature.artworkCessation().workStopped)
            workers.removeFirst().run()
            assertTrue(feature.artworkCessation().workStopped)
            assertTrue(starts.isEmpty())
            assertSame(programmeVisit, host.programmeVisit)

            host.appleTvHostResumed()
            host.openTrailers(programmeVisit, programme)
            val visit = requireNotNull(host.trailerVisit)
            waitUntil { visit.catalogue?.lastCompleteSuccess != null }
            val view = requireNotNull(visit.catalogue)
            val candidates = view.backgroundCandidates()
            val initialBackground = requireNotNull(visit.background)
            val background = initialBackground.failed(requireNotNull(initialBackground.current), candidates)
            visit.background = background
            assertNotSame(initialBackground, background)
            val candidate = requireNotNull(background.current)
            val hero = candidate.request(ArtworkRepresentation.HERO, 960)
            val thumbnail = candidate.request(ArtworkRepresentation.THUMBNAIL, 640)
            val neighbour = candidates.first { it.identity != candidate.identity }
                .request(ArtworkRepresentation.THUMBNAIL, 640)
            val oldViewport = mapOf(hero to ArtworkPriority.BACKGROUND, thumbnail to ArtworkPriority.VISIBLE,
                neighbour to ArtworkPriority.NEARBY)
            val owner = Any()
            host.artwork.attach(owner)
            visit.focus.record(PlaybackSetupControl.WATCH_ON_APPLE_TV)
            val scroll = visit.scroll
            val requests = fixture.requests.toList()
            assertTrue(workers.isEmpty())
            val oldGeneration = requireNotNull(admission.demandGeneration.value)
            host.updateArtwork(visit, owner, oldGeneration, oldViewport)
            assertEquals(3, feature.artworkCessation().demandCount)
            assertEquals(1, feature.artworkCessation().queuedCount)

            host.appleTvHostPaused()
            val stopping = requireNotNull(host.resourceCessation?.artwork)
            assertTrue(stopping.owned.admissionClosed)
            assertEquals(0, stopping.owned.demandCount)
            assertEquals(0, stopping.owned.queuedCount)
            assertEquals(2, stopping.owned.cancellationRequested)
            assertFalse(stopping.activeResourcesReleased)
            assertNull(admission.demand(hero, ArtworkPriority.BACKGROUND))
            assertNull(admission.demand(thumbnail, ArtworkPriority.VISIBLE))
            assertNull(admission.demandGeneration.value)
            host.appleTvHostResumed()
            val currentGeneration = requireNotNull(admission.demandGeneration.value)
            assertNotSame(oldGeneration, currentGeneration)
            assertEquals(0, feature.artworkCessation().demandCount)
            host.updateArtwork(visit, owner, oldGeneration, oldViewport)
            host.updateArtwork(programmeVisit, posterOwner, currentGeneration, mapOf(poster to ArtworkPriority.VISIBLE))
            assertEquals(0, feature.artworkCessation().demandCount)
            host.updateArtwork(visit, owner, currentGeneration, mapOf(hero to ArtworkPriority.BACKGROUND))
            assertEquals(1, feature.artworkCessation().demandCount)
            while (workers.isNotEmpty()) workers.removeFirst().run()
            assertEquals(listOf(hero), starts)
            assertEquals(0, feature.artworkCessation().cancellationRequested)
            assertTrue(feature.artworkCessation().workStopped)
            assertSame(programmeVisit, host.programmeVisit)
            assertSame(visit, host.trailerVisit)
            assertSame(view, visit.catalogue)
            assertSame(background, visit.background)
            assertSame(scroll, visit.scroll)
            assertEquals(PlaybackSetupControl.WATCH_ON_APPLE_TV, visit.focus.previousId)
            assertSame(configuration, host.context.configuration.value)
            assertEquals(requests, fixture.requests.toList())
        } finally {
            host.leave()
            while (workers.isNotEmpty()) workers.removeFirst().run()
        }
    }

    @Test fun artworkCapabilityOpensOnlyInForegroundSetup() = exercise { fixture ->
        val observations = mutableListOf<SetupNetworkFixture>()
        val disabled = fixture.feature(ownerDispatcher(), observations)
        assertFalse(disabled.artworkAvailable)
        assertTrue(observations.isEmpty())
        val unavailableHost = PlaybackSetupHost(disabled)
        try {
            unavailableHost.appleTvHostResumed()
            assertNull(unavailableHost.context.artwork)
            assertTrue(disabled.artworkCessation().resourcesReleased)
        } finally {
            unavailableHost.leave()
        }

        observations.clear()
        val artwork = ArtworkLoader<Bitmap>({ error("No valid viewport demand.") }, { 0L }) { _, _ -> null }
        val enabled = fixture.feature(ownerDispatcher(), observations, artwork = artwork)
        assertTrue(enabled.artworkAvailable)
        assertTrue(observations.isEmpty())
        assertTrue(enabled.artworkCessation().admissionClosed)
        val availableHost = PlaybackSetupHost(enabled)
        try {
            assertTrue(enabled.artworkCessation().admissionClosed)
            availableHost.appleTvHostResumed()
            assertFalse(enabled.artworkCessation().admissionClosed)
            assertEquals(0, enabled.artworkCessation().demandCount)
        } finally {
            availableHost.leave()
        }
    }

    @Test fun withdrawnCatalogueWaiterStillReceivesItsIndependentDefaultLookup() = exercise { fixture ->
        val host = PlaybackSetupHost(fixture.feature(ownerDispatcher(), mutableListOf()))
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        try {
            assertEquals(SetupMaterialOutcome.COMMITTED, host.context.outcome())
            fixture.discovery = { task, control ->
                httpsExchange(task, null, "offline_fixture", task.cap, 5_000, control, defaultLookup = Dns {
                    entered.complete(Unit)
                    check(release.await(8, TimeUnit.SECONDS))
                    throw UnknownHostException("Fixture lookup returned.")
                })
            }
            host.enterTrailers(fixture, fixture.second)
            entered.await()
            val active = requireNotNull(host.resourceCessation)
            val lookup = requireNotNull(active.defaultDns)
            val refresh = requireNotNull(active.catalogue).outstanding.single()
            assertEquals(SetupDnsWorkSource.CATALOGUE, lookup.source)
            assertSame(refresh.operation, lookup.lookup.owner)
            assertSame(active.owner, refresh.demand.keys.single()?.group)
            val configuration = host.context.configuration.value
            assertTrue(configuration.hasApplicablePreparation)
            assertEquals(SetupPlayReadiness.NETWORK_UNAVAILABLE, configuration.playReadiness)
            assertEquals(refresh, host.resourceCessation?.catalogue?.outstanding?.single())
            assertSame(lookup.lookup, host.resourceCessation?.defaultDns?.lookup)

            assertTrue(host.back())
            waitUntil {
                val state = requireNotNull(host.resourceCessation)
                requireNotNull(state.catalogue).outstanding.isEmpty() && state.jobs.outstanding.isEmpty()
            }
            assertEquals(lookup, host.resourceCessation?.defaultDns)
            release.countDown()
            assertEquals(DefaultDnsExit.RETURNED, lookup.lookup.awaitExit())
            assertNull(host.resourceCessation?.defaultDns)
        } finally {
            release.countDown()
            host.leave()
        }
    }

    @Test fun replacementSetupReceivesKnownCatalogueEvidenceWhilePreparationOpens() = exercise(
        storage = { file ->
            val delegate = AtomicPreviewCatalogueStorage(file)
            val failFirstClose = AtomicBoolean(true)
            object : PreviewCatalogueStorage by delegate {
                override fun stage(text: String): PendingPreviewCatalogueWrite {
                    val pending = delegate.stage(text)
                    return object : PendingPreviewCatalogueWrite by pending {
                        override fun close() {
                            pending.close()
                            if (failFirstClose.getAndSet(false)) throw IOException("Fixture could not confirm settlement.")
                        }
                    }
                }
            }
        },
    ) { fixture ->
        val lookupEntered = CompletableDeferred<Unit>()
        val releaseLookup = CountDownLatch(1)
        val openingEntered = CompletableDeferred<Unit>()
        val releaseOpening = CompletableDeferred<Unit>()
        var openings = 0
        val feature = fixture.feature(ownerDispatcher(), mutableListOf()) {
            if (++openings == 2) {
                openingEntered.complete(Unit)
                releaseOpening.await()
            }
        }
        val old = PlaybackSetupHost(feature)
        try {
            assertEquals(SetupMaterialOutcome.COMMITTED, old.context.outcome())
            val unsettled = requireNotNull(old.resourceCessation?.catalogue?.unconfirmedSettlement)
            fixture.discovery = { task, control ->
                if (task.url.pathSegments.last() == fixture.second) {
                    httpsExchange(task, null, "offline_fixture", task.cap, 5_000, control, defaultLookup = Dns {
                        lookupEntered.complete(Unit)
                        check(releaseLookup.await(8, TimeUnit.SECONDS))
                        emptyList()
                    })
                }
                fixture.collectionReply(task)
            }
            val oldVisit = old.enterTrailers(fixture, fixture.second)
            lookupEntered.await()
            val oldView = requireNotNull(oldVisit.catalogue)
            val lookup = requireNotNull(old.resourceCessation?.defaultDns)
            val independent = async(start = CoroutineStart.UNDISPATCHED) { fixture.catalogue.refresh(fixture.second) }
            assertTrue(old.leave())
            val replacement = PlaybackSetupHost(feature)
            openingEntered.await()
            assertNull(old.resourceCessation)
            assertNull(replacement.context.configuration.value.material)
            waitUntil { replacement.resourceCessation?.catalogue?.outstanding?.singleOrNull()?.demand == mapOf(null to 1) }

            val duringOpening = requireNotNull(replacement.resourceCessation)
            val catalogue = requireNotNull(duringOpening.catalogue)
            assertTrue(duringOpening.jobs.outstanding.any {
                it.kind == SetupWorkKind.OPENING && it.operation.group === duringOpening.owner
            })
            assertSame(unsettled, catalogue.unconfirmedSettlement)
            assertSame(lookup.lookup.owner, catalogue.outstanding.single().operation)
            assertEquals(SetupDnsWorkSource.CATALOGUE, duringOpening.defaultDns?.source)
            assertSame(lookup.lookup, duringOpening.defaultDns?.lookup)

            releaseLookup.countDown()
            assertEquals(PreviewRefreshStatus.COMPLETE, independent.await().status)
            assertEquals(DefaultDnsExit.RETURNED, lookup.lookup.awaitExit())
            releaseOpening.complete(Unit)
            assertEquals(SetupMaterialOutcome.COMMITTED, replacement.context.outcome())
            assertEquals(fixture.identity(fixture.first), replacement.context.configuration.value.material?.identity)
            assertSame(oldView, oldVisit.catalogue)
            val established = requireNotNull(replacement.resourceCessation)
            assertSame(duringOpening.owner, established.owner)
            assertSame(unsettled, established.catalogue?.unconfirmedSettlement)
            assertTrue(requireNotNull(established.catalogue).outstanding.isEmpty())
            assertNull(established.defaultDns)
        } finally {
            releaseLookup.countDown()
            releaseOpening.complete(Unit)
            feature.currentSetup?.let(feature::endSetup)
        }
    }

    @Test fun cancelledMaterialJobLeavesOnlyItsOwnDefaultLookupUntilTheResolverReturns() = exercise { fixture ->
        val feature = fixture.feature(ownerDispatcher(), mutableListOf())
        val context = feature.enterSetup()
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        try {
            assertEquals(SetupMaterialOutcome.COMMITTED, context.outcome())
            val original = context.configuration.value
            fixture.master = { task, control, _ ->
                httpsExchange(task, null, "offline_fixture", task.cap, 5_000, control, defaultLookup = Dns {
                    entered.complete(Unit)
                    check(release.await(8, TimeUnit.SECONDS))
                    throw UnknownHostException("Fixture lookup returned.")
                })
            }
            val work = requireNotNull(context.confirmPreview(fixture.identity(fixture.second)))
            entered.await()
            val working = requireNotNull(feature.setupCessation(context))
            val lookup = requireNotNull(working.defaultDns)
            val material = working.jobs.outstanding.single { it.kind == SetupWorkKind.MATERIAL }
            assertEquals(SetupDnsWorkSource.SETUP, lookup.source)
            assertSame(material.operation, lookup.lookup.owner)
            assertSame(working.owner, material.operation.group)
            assertTrue(context.cancelMaterialWork(work))
            assertEquals(SetupMaterialOutcome.CANCELLED, context.outcome())
            waitUntil { feature.setupCessation(context)?.jobs?.outstanding?.isEmpty() == true }
            assertEquals(lookup, feature.setupCessation(context)?.defaultDns)
            assertSame(original, context.configuration.value)
            release.countDown()
            assertEquals(DefaultDnsExit.RETURNED, lookup.lookup.awaitExit())
            assertNull(feature.setupCessation(context)?.defaultDns)
        } finally {
            release.countDown()
            feature.endSetup(context)
        }
    }

    @Test fun appleTvRequestWithdrawsSoleDemandAndRestoresOnlyTheCurrentVisit() = exercise { fixture ->
        val host = PlaybackSetupHost(fixture.feature(ownerDispatcher(), mutableListOf()))
        val held = HeldResponse()
        val independentResponse = HeldResponse()
        try {
            assertEquals(SetupMaterialOutcome.COMMITTED, host.context.outcome())
            fixture.requests.clear()
            fixture.discovery = { task, control -> held.receive(control) { fixture.collectionReply(task, count = 0) } }
            val visit = host.enterTrailers(fixture, fixture.second)
            val oldControl = held.awaitEntry()
            val view = visit.catalogue
            var attempts = 0
            val appleTv = OfficialAppleTv({ name, _ -> name == "com.apple.atve.sony.appletv" }) { _, _ -> attempts++ }
            host.watchOnAppleTv(visit, appleTv)
            val oldRequest = requireNotNull(visit.appleTvRequest)
            waitUntil { oldControl.stopped != null }
            assertSame(view, visit.catalogue)
            assertEquals(listOf("catalogue"), fixture.requests.map { it.kind })

            fixture.discovery = { task, control ->
                if (task.url.pathSegments.last() == fixture.first) {
                    independentResponse.receive(control) { fixture.collectionReply(task) }
                } else fixture.collectionReply(task)
            }
            held.release.countDown()
            val independent = async(start = CoroutineStart.UNDISPATCHED) {
                fixture.catalogue.refresh(fixture.first, explicit = true)
            }
            val independentControl = independentResponse.awaitEntry()
            host.appleTvHostStayedInForeground(visit, oldRequest)
            assertEquals(AppleTvFailure.NO_FOREGROUND_CHANGE, visit.appleTvFailure)
            yield()
            assertNull(independentControl.stopped)
            assertEquals(2, fixture.requests.size)
            independentResponse.release.countDown()
            assertEquals(PreviewRefreshStatus.COMPLETE, independent.await().status)
            waitUntil { visit.catalogue?.lastCompleteSuccess != null }
            assertTrue(visit.catalogue?.selectable?.isNotEmpty() == true)
            assertEquals(listOf(fixture.second, fixture.first, fixture.second), fixture.requests.map { it.url.pathSegments.last() })
            host.dismissAppleTvFailure(visit)

            host.watchOnAppleTv(visit, appleTv)
            host.appleTvHostPaused()
            assertTrue(host.back())
            val parent = requireNotNull(host.programmeVisit)
            host.openTrailers(parent, visit.programme)
            val next = requireNotNull(host.trailerVisit)
            host.appleTvHostResumed()
            host.appleTvHostStayedInForeground(visit, oldRequest)
            host.watchOnAppleTv(visit, appleTv)
            assertNotSame(visit, next)
            assertNull(next.focusRequest)
            assertNull(next.appleTvRequest)
            assertEquals(2, attempts)
        } finally {
            held.release.countDown()
            independentResponse.release.countDown()
            host.leave()
        }
    }

    @Test fun appleTvRejectsObsoleteProgrammesAndHandlesUnavailableAndFailedTargets() = exercise { fixture ->
        val host = PlaybackSetupHost(fixture.feature(ownerDispatcher(), mutableListOf()))
        val held = HeldResponse()
        try {
            assertEquals(SetupMaterialOutcome.COMMITTED, host.context.outcome())
            val programme = requireNotNull(fixture.catalogue.programmes.find(fixture.second))
            val queried = mutableListOf<String>()
            val unavailable = OfficialAppleTv({ name, _ -> queried += name; false }) { _, _ -> error("Unexpected dispatch.") }
            host.openProgrammes()
            val parent = requireNotNull(host.programmeVisit)
            for (url in listOf(null, "${programme.canonicalUrl}?source=fixture")) {
                host.openTrailers(parent, programme.copy(canonicalUrl = url))
                val invalid = requireNotNull(host.trailerVisit)
                waitUntil { invalid.localReadComplete }
                host.watchOnAppleTv(invalid, unavailable)
                assertNull(host.appleTvLink(invalid))
                assertTrue(queried.isEmpty())
                assertTrue(host.back())
            }

            fixture.requests.clear()
            fixture.discovery = { task, control -> held.receive(control) { fixture.collectionReply(task) } }
            host.openTrailers(parent, programme)
            val visit = requireNotNull(host.trailerVisit)
            assertNull(visit.catalogue)
            assertEquals(programme.canonicalDetailUrl(), host.appleTvLink(visit))
            host.watchOnAppleTv(visit, unavailable)
            assertEquals(AppleTvFailure.UNAVAILABLE, visit.appleTvFailure)
            host.dismissAppleTvFailure(visit)
            queried.clear()
            val control = held.awaitEntry()
            host.watchOnAppleTv(visit, unavailable)
            assertEquals(listOf("com.apple.atve.sony.appletv", "com.apple.atve.androidtv.appletv"), queried)
            assertEquals(AppleTvFailure.UNAVAILABLE, visit.appleTvFailure)
            assertNull(visit.appleTvRequest)
            assertNull(control.stopped)
            host.dismissAppleTvFailure(visit)
            val failed = OfficialAppleTv({ _, _ -> true }) { _, _ -> throw SecurityException("Fixture refusal.") }
            host.watchOnAppleTv(visit, failed)
            assertEquals(AppleTvFailure.FAILED, visit.appleTvFailure)
            assertNull(control.stopped)
            host.dismissAppleTvFailure(visit)
            held.release.countDown()
            waitUntil { visit.catalogue?.lastCompleteSuccess != null }
            assertEquals(listOf("catalogue"), fixture.requests.map { it.kind })

            val material = HeldResponse()
            try {
                fixture.master = { task, probe, _ -> material.receive(probe) { reply(task, body = masterText) } }
                host.confirmPreview(visit, fixture.identity(fixture.second).previewId)
                material.awaitEntry()
                queried.clear()
                host.watchOnAppleTv(visit, unavailable)
                assertTrue(queried.isEmpty())
                assertEquals(PlaybackSetupPage.SETUP, host.page)
                assertTrue(host.context.materialWork.value is SetupMaterialWork.Preparing)
                material.release.countDown()
                assertEquals(SetupMaterialOutcome.COMMITTED, host.context.outcome())
                assertEquals(PlaybackSetupPage.SETUP, host.page)
            } finally {
                material.release.countDown()
            }
        } finally {
            held.release.countDown()
            host.leave()
        }
    }

    private fun PlaybackSetupHost.enterTrailers(fixture: Fixture, programme: String): TrailerSelectionVisit {
        openProgrammes()
        val selected = requireNotNull(fixture.catalogue.programmes.find(programme))
        val parent = requireNotNull(programmeVisit)
        filterProgrammes(parent, null)
        openTrailers(parent, selected)
        return requireNotNull(trailerVisit)
    }

    private suspend fun waitUntil(ready: () -> Boolean) = withTimeout(5_000) {
        while (!ready()) delay(1)
    }

    @Test fun initialRandomReadsSharedLocalCatalogueAndCommitsEffectiveDeclarations() = exercise { fixture ->
        val local = fixture.flow.local(fixture.first)
        assertTrue(local.selectable.isNotEmpty())
        assertTrue(local.selectable.all { it.availability == PreviewAvailability.UNCHECKED })
        assertTrue(fixture.requests.isEmpty())
        fixture.networks.update(observed())
        fixture.confirmCatalogueDns()
        val confirmedNetwork = fixture.setup.confirmed
        fixture.master = { task, _, _ ->
            if (task.url.host == "play-edge.itunes.apple.com") reply(task, 302, location = redirected)
            else reply(task, body = masterText)
        }

        assertEquals(SetupMaterialOutcome.COMMITTED, fixture.flow.initialise())
        val lock = requireNotNull(fixture.setup.material)
        assertEquals(fixture.identity(fixture.first), lock.identity)
        assertEquals(AutomaticSetupVideo, lock.video)
        assertEquals(OutstandingAt2Initialisation, lock.at2Initialisation)
        assertSame(confirmedNetwork, fixture.setup.confirmed)
        val declarations = requireNotNull(fixture.setup.materialEvidence).declarations
        assertEquals(redirected.toHttpUrl(), declarations.effectiveUri)
        val row = declarations.variants.single()
        assertEquals(redirected.toHttpUrl().resolve("video.m3u8"), row.uri.effectiveUri)
        assertEquals(HlsAttributeState.UNKNOWN, row.videoRange.state)
        assertEquals(HlsAttributeState.MISSING, row.resolution.state)
        assertEquals(1, declarations.compatibleAudio(declarations.logicalVideos.single()).size)
        assertEquals(listOf("catalogue", "master_playlist", "master_playlist"), fixture.requests.map { it.kind })
        assertTrue(fixture.requests.all { it.keepBody && it.cap == DISCOVERY_LIMIT && it.span == null && it.target == null })
        assertTrue(fixture.flow.local(fixture.first).selectable.any { it.metadata.id == lock.identity.previewId })
        assertFalse(fixture.store.readText().contains("route-b-fixture"))
        assertNull(fixture.flow.initialise())
        assertEquals(SetupMaterialOutcome.REUSED, fixture.flow.confirmPreview(lock.identity))
        assertSame(lock, fixture.setup.material)
        assertEquals(3, fixture.requests.size)
    }

    @Test fun boundedExplicitRandomChargesCandidatesWithoutRefundsAndExcludesTheLock() = exercise { fixture ->
        assertEquals(SetupMaterialOutcome.COMMITTED, fixture.flow.initialise())
        val original = fixture.setup.material
        fixture.requests.clear()
        fixture.discovery = { task, _ -> fixture.collectionReply(task, count = 3) }
        fixture.master = { task, _, _ -> reply(task, 404) }

        assertEquals(SetupMaterialOutcome.EXHAUSTED, fixture.flow.random())
        val programmes = fixture.requests.filter { it.kind == "catalogue" }.map { it.url.pathSegments.last() }
        assertEquals(3, programmes.distinct().size)
        assertFalse(fixture.first in programmes)
        val attempted = fixture.requests.filter { it.kind == "master_playlist" }.map { it.url.pathSegments[1] }
        assertEquals(6, attempted.distinct().size)
        assertTrue(programmes.all { programme -> attempted.count { it.startsWith("$programme.") } == 2 })
        assertSame(original, fixture.setup.material)
    }

    @Test fun partialAndFailedDiscoveryPreserveLocalEvidenceAndOnlyExactPositivePartialCanPrepare() = exercise { fixture ->
        val bundledRow = fixture.flow.local(fixture.first).selectable.first()
        fixture.discovery = { task, _ ->
            if (task.url.pathSegments.last() == fixture.first) fixture.collectionReply(task, partial = true)
            else reply(task, 404)
        }
        assertEquals(SetupMaterialOutcome.EXHAUSTED, fixture.flow.initialise())
        assertNull(fixture.setup.material)
        assertEquals(3, fixture.requests.size)
        assertTrue(fixture.requests.all { it.kind == "catalogue" })
        val partialView = fixture.flow.local(fixture.first)
        assertNull(partialView.lastCompleteSuccess)
        assertTrue(bundledRow in partialView.selectable)
        assertTrue(partialView.selectable.any { it.metadata.id == fixture.identity(fixture.first).previewId })

        assertEquals(SetupMaterialOutcome.INSUFFICIENT,
            fixture.flow.confirmPreview(SetupMaterialIdentity(fixture.first, bundledRow.metadata.id)))
        assertTrue(fixture.requests.all { it.kind == "catalogue" })
        assertEquals(SetupMaterialOutcome.COMMITTED, fixture.flow.confirmPreview(fixture.identity(fixture.first)))
        assertEquals(fixture.identity(fixture.first), fixture.setup.material?.identity)
        assertEquals(1, fixture.requests.count { it.kind == "master_playlist" })

        fixture.discovery = { task, _ -> fixture.collectionReply(task, count = 0) }
        assertEquals(SetupMaterialOutcome.INSUFFICIENT,
            fixture.flow.confirmPreview(fixture.identity(fixture.first), refresh = true))
        assertEquals(fixture.identity(fixture.first), fixture.setup.material?.identity)
        assertNull(fixture.setup.materialEvidence)
        assertTrue(fixture.flow.local(fixture.first).selectable.isEmpty())
    }

    @Test fun serviceAndGlobalFailuresStopAtTheCurrentProgrammeOrMaster() = exercise { fixture ->
        assertEquals(SetupMaterialOutcome.COMMITTED, fixture.flow.initialise())
        val original = fixture.setup.material
        val outcomes = mapOf(401 to SetupMaterialOutcome.AUTHENTICATION, 403 to SetupMaterialOutcome.ACCESS_DENIED,
            429 to SetupMaterialOutcome.RATE_LIMITED, 503 to SetupMaterialOutcome.GLOBAL_FAILURE)
        for ((code, outcome) in outcomes) {
            fixture.requests.clear()
            fixture.discovery = { task, _ -> reply(task, code) }
            assertEquals(outcome, fixture.flow.random())
            assertEquals(listOf("catalogue"), fixture.requests.map { it.kind })

            fixture.requests.clear()
            fixture.discovery = { task, _ -> fixture.collectionReply(task, count = 3) }
            fixture.master = { task, _, _ -> reply(task, code) }
            assertEquals(outcome, fixture.flow.random())
            assertEquals(listOf("catalogue", "master_playlist"), fixture.requests.map { it.kind })
            assertSame(original, fixture.setup.material)
        }
    }

    @Test fun retryAfterStopsLaterMasterRequestsThroughTheSameService() = exercise { fixture ->
        fixture.master = { task, _, _ -> reply(task, 503, retryAfter = "120") }
        assertEquals(SetupMaterialOutcome.RATE_LIMITED, fixture.flow.initialise())
        assertNull(fixture.setup.material)
        fixture.wallTime = fixture.wallTime.plusSeconds(119)
        assertEquals(SetupMaterialOutcome.RATE_LIMITED, fixture.flow.random())
        assertEquals(1, fixture.requests.count { it.kind == "master_playlist" })

        fixture.wallTime = fixture.wallTime.plusSeconds(1)
        fixture.master = { task, _, _ -> reply(task, body = masterText) }
        assertEquals(SetupMaterialOutcome.COMMITTED, fixture.flow.random())
        assertEquals(2, fixture.requests.count { it.kind == "master_playlist" })
    }

    @Test fun oneDeadlineCoversDiscoveryAndNecessaryPreparationAndRejectsOverdueSuccess() = exercise { fixture ->
        fixture.discovery = { task, _ ->
            fixture.elapsed.set(23_000)
            fixture.collectionReply(task)
        }
        fixture.master = { task, _, timeout ->
            assertEquals(7_000, timeout)
            fixture.elapsed.set(30_000)
            reply(task, body = masterText)
        }
        assertEquals(SetupMaterialOutcome.DEADLINE, fixture.flow.initialise())
        assertEquals(listOf("catalogue", "master_playlist"), fixture.requests.map { it.kind })
        assertNull(fixture.setup.material)
        assertNull(fixture.setup.materialEvidence)
        assertNull(fixture.flow.initialise())
    }

    @Test fun deadlineIncludesTimeSpentWaitingForSharedDiscovery() = exercise { fixture ->
        val held = HeldResponse()
        fixture.discovery = { task, control -> held.receive(control) { fixture.collectionReply(task) } }
        val shared = async { fixture.catalogue.refresh(fixture.first) }
        held.awaitEntry()
        val initial = async(start = CoroutineStart.UNDISPATCHED) { fixture.flow.initialise() }
        fixture.elapsed.set(30_000)
        held.release.countDown()
        assertEquals(SetupMaterialOutcome.DEADLINE, initial.await())
        assertEquals(PreviewRefreshStatus.COMPLETE, shared.await().status)
        assertEquals(listOf("catalogue"), fixture.requests.map { it.kind })
        assertNull(fixture.setup.material)
    }

    @Test fun missingMisassociatedAndBlockedEvidenceCannotEstablishAnAudioObligation() = exercise { fixture ->
        fixture.discovery = { task, _ -> reply(task, 404) }
        assertEquals(SetupMaterialOutcome.EXHAUSTED, fixture.flow.initialise())
        val identity = fixture.identity(fixture.first)
        for (row in listOf(fixture.row(identity.previewId, parent = fixture.second),
            fixture.row(identity.previewId, address = "http://play-edge.itunes.apple.com/route-b-fixture/master.m3u8"),
            fixture.row("another.preview"))) {
            fixture.discovery = { task, _ -> fixture.collectionReply(task, rows = listOf(row)) }
            assertEquals(SetupMaterialOutcome.INSUFFICIENT, fixture.flow.confirmPreview(identity))
            assertNull(fixture.setup.material)
            assertTrue(fixture.requests.all { it.kind == "catalogue" })
        }

        fixture.discovery = { task, _ -> fixture.collectionReply(task) }
        val insufficient = listOf("#EXTM3U\n#EXTINF:5,\nsegment.ts", masterText.replace("BANDWIDTH=96000,", ""),
            "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=96000,CODECS=mp4a.40.2\naudio.m3u8")
        for (text in insufficient) {
            fixture.master = { task, _, _ -> reply(task, body = text) }
            assertEquals(SetupMaterialOutcome.INSUFFICIENT, fixture.flow.confirmPreview(identity))
            assertNull(fixture.setup.material)
        }
        fixture.master = { task, _, _ -> reply(task, 302, location = "https://fixtures.invalid/other.m3u8") }
        assertEquals(SetupMaterialOutcome.INSUFFICIENT, fixture.flow.confirmPreview(identity))
        assertTrue(fixture.requests.none { it.url.host == "fixtures.invalid" })
        fixture.master = { task, _, _ -> reply(task, body = encryptedMaster) }
        assertEquals(SetupMaterialOutcome.BLOCKING_DECLARATION, fixture.flow.confirmPreview(identity))
        assertNull(fixture.setup.material)
        assertNull(fixture.setup.materialEvidence)
    }

    @Test fun samePreviewRetainsRequestsAndRefreshesOnlyAffectedEvidence() = exercise { fixture ->
        assertEquals(SetupMaterialOutcome.COMMITTED, fixture.flow.initialise())
        val lock = requireNotNull(fixture.setup.material)
        val original = fixture.setup.materialEvidence
        fixture.networks.update(observed())
        val target = fixture.setup.networkCandidates.single()
        assertTrue(fixture.setup.confirmNetwork(target))
        fixture.confirmCatalogueDns()
        val requests = fixture.setup.confirmed
        fixture.networks.update(observed(policy = LocalPrivateDns(true)))
        assertEquals(PlaybackDnsValidity.INCOMPATIBLE, fixture.setup.dnsValidity)
        assertSame(requests, fixture.setup.confirmed)
        fixture.flow.local(fixture.second).selectable.firstOrNull()?.displayTitle(true)
        assertNull(fixture.flow.initialise())
        assertEquals(SetupMaterialOutcome.REUSED, fixture.flow.confirmPreview(lock.identity))
        assertSame(original, fixture.setup.materialEvidence)
        assertEquals(2, fixture.requests.size)

        fixture.discovery = { task, _ -> fixture.collectionReply(task, partial = true, version = "refreshed") }
        val held = HeldResponse()
        fixture.master = { task, control, _ -> held.receive(control) {
            reply(task, body = masterText.replace("video.m3u8", "changed.m3u8"))
        } }
        val refreshing = async { fixture.flow.confirmPreview(lock.identity, refresh = true) }
        val control = held.awaitEntry()
        try {
            fixture.networks.lose(1)
            fixture.networks.update(observed(2), observed(3, isDefault = false))
            assertSame(requests, fixture.setup.confirmed)
            assertEquals(SetupNetworkAvailability.UNAVAILABLE, fixture.setup.networkAvailability)
            assertEquals(PlaybackDnsValidity.PENDING, fixture.setup.dnsValidity)
            assertNull(control.stopped)
        } finally {
            held.release.countDown()
        }
        assertEquals(SetupMaterialOutcome.COMMITTED, refreshing.await())
        val replacement = requireNotNull(fixture.setup.materialEvidence)
        assertEquals("refreshed.m3u8", replacement.master.pathSegments.last())
        assertEquals("changed.m3u8", replacement.declarations.variants.single().uri.effectiveUri?.pathSegments?.last())
        assertSame(lock, fixture.setup.material)
        assertSame(requests, fixture.setup.confirmed)

        fixture.discovery = { task, _ -> reply(task, 502) }
        assertEquals(SetupMaterialOutcome.GLOBAL_FAILURE, fixture.flow.confirmPreview(lock.identity, refresh = true))
        assertSame(replacement, fixture.setup.materialEvidence)
        fixture.discovery = { task, _ -> fixture.collectionReply(task) }
        fixture.master = { task, _, _ -> reply(task, body = encryptedMaster) }
        assertEquals(SetupMaterialOutcome.BLOCKING_DECLARATION, fixture.flow.confirmPreview(lock.identity, refresh = true))
        assertSame(lock, fixture.setup.material)
        assertNull(fixture.setup.materialEvidence)
        assertSame(requests, fixture.setup.confirmed)
    }

    @Test fun featureRetainsOnlyEstablishedContinuityAfterSamePreviewRenewal() = exercise { fixture ->
        lateinit var setup: PlaybackSetup
        val feature = fixture.feature(ownerDispatcher(), mutableListOf(), onOpenSetup = { setup = it })
        val affected = """
            #EXT-X-STREAM-INF:BANDWIDTH=88000,FRAME-RATE=24,CODECS="avc1.42C01E,mp4a.40.2",AUDIO="sound"
            affected.m3u8
        """.trimIndent()
        fixture.master = { task, _, _ -> reply(task, body = "$masterText\n$affected") }
        val context = feature.enterSetup()
        try {
            assertEquals(SetupMaterialOutcome.COMMITTED, context.outcome())
            val original = requireNotNull(setup.materialEvidence)
            val lock = requireNotNull(setup.material)
            val requests = setup.confirmed
            context.confirmPreview(lock.identity)
            assertEquals(SetupMaterialOutcome.REUSED, context.outcome())
            assertEquals(2, fixture.requests.size)
            assertSame(original, setup.materialEvidence)

            val renewed = original.master.newBuilder().addQueryParameter("example", "renewed").build()
            fixture.discovery = { task, _ -> fixture.collectionReply(task,
                rows = listOf(fixture.row(lock.identity.previewId, lock.identity.programmeId, renewed.toString()))) }
            val reordered = affected.replace("FRAME-RATE=24", "FRAME-RATE=60") + "\n" +
                masterText.substringAfter('\n').replace("BANDWIDTH=96000", "BANDWIDTH=112000")
            fixture.master = { task, _, _ -> reply(task, body = "#EXTM3U\n$reordered") }
            context.confirmPreview(lock.identity, refresh = true)
            assertEquals(SetupMaterialOutcome.COMMITTED, context.outcome())

            val refreshed = requireNotNull(setup.materialEvidence)
            val (oldVideo, oldAffected) = original.declarations.logicalVideos
            val (newAffected, newVideo) = refreshed.declarations.logicalVideos
            assertEquals(renewed, refreshed.declarations.effectiveUri)
            assertSame(requireNotNull(oldVideo.identity), newVideo.identity)
            assertNotSame(requireNotNull(oldAffected.identity), requireNotNull(newAffected.identity))
            assertSame(requireNotNull(original.declarations.logicalAudio.single().identity), refreshed.declarations.logicalAudio.single().identity)
            assertEquals(112_000uL, newVideo.declarations.single().bandwidth.value)
            assertSame(lock, setup.material)
            assertSame(requests, setup.confirmed)
        } finally {
            feature.endSetup(context)
        }
    }

    @Test fun featureRetainsEvidenceWhenSamePreviewRefreshFailsOrIsCancelled() = exercise { fixture ->
        lateinit var setup: PlaybackSetup
        val feature = fixture.feature(ownerDispatcher(), mutableListOf(), onOpenSetup = { setup = it })
        val held = HeldResponse()
        val superseded = HeldResponse()
        val context = feature.enterSetup()
        try {
            assertEquals(SetupMaterialOutcome.COMMITTED, context.outcome())
            val original = requireNotNull(setup.materialEvidence)
            val lock = requireNotNull(setup.material)
            val requests = setup.confirmed
            fixture.master = { task, _, _ -> reply(task, 502) }
            context.confirmPreview(lock.identity, refresh = true)
            assertEquals(SetupMaterialOutcome.GLOBAL_FAILURE, context.outcome())
            assertTrue(context.configuration.value.hasApplicablePreparation)
            assertSame(original, setup.materialEvidence)

            fixture.discovery = { task, _ -> fixture.collectionReply(task, version = "renewed") }
            context.confirmPreview(lock.identity, refresh = true)
            assertEquals(SetupMaterialOutcome.GLOBAL_FAILURE, context.outcome())
            assertEquals(SetupMaterialValidity.ADDRESS_CHANGED, context.configuration.value.materialValidity)
            assertSame(original, setup.materialEvidence)

            fixture.master = { task, _, _ -> reply(task, 404) }
            context.confirmPreview(lock.identity, refresh = true)
            assertEquals(SetupMaterialOutcome.FAILED, context.outcome())
            assertEquals(SetupMaterialValidity.MANIFEST_UNAVAILABLE, context.configuration.value.materialValidity)
            assertEquals(SetupPlayReadiness.MATERIAL_UNVERIFIABLE, context.configuration.value.playReadiness)
            assertSame(original, setup.materialEvidence)

            fixture.master = { task, _, _ -> reply(task, body = "#EXTM3U\n#EXTINF:1,\nsegment.m4s") }
            context.confirmPreview(lock.identity)
            assertEquals(SetupMaterialOutcome.INSUFFICIENT, context.outcome())
            assertEquals(SetupMaterialValidity.INSUFFICIENT_DECLARATIONS, context.configuration.value.materialValidity)
            assertEquals(SetupPlayReadiness.MATERIAL_EVIDENCE_INSUFFICIENT, context.configuration.value.playReadiness)
            assertSame(original, setup.materialEvidence)

            fixture.master = { task, control, _ -> held.receive(control) { reply(task, body = masterText) } }
            val pending = requireNotNull(context.confirmPreview(lock.identity))
            val control = held.awaitEntry()
            assertEquals(SetupMaterialValidity.ADDRESS_CHANGED, context.configuration.value.materialValidity)
            assertSame(original, setup.materialEvidence)
            assertTrue(context.cancelMaterialWork(pending))
            assertEquals(SetupMaterialOutcome.CANCELLED, context.outcome())
            assertNotNull(control.stopped)
            assertEquals(SetupPlayReadiness.MATERIAL_REVALIDATION_REQUIRED, context.configuration.value.playReadiness)
            assertSame(original, setup.materialEvidence)
            assertSame(lock, setup.material)
            assertSame(requests, setup.confirmed)
            held.release.countDown()

            fixture.master = { task, candidate, _ -> superseded.receive(candidate) { reply(task, body = masterText) } }
            val staleWork = requireNotNull(context.confirmPreview(lock.identity))
            val staleControl = superseded.awaitEntry()
            fixture.discovery = { task, _ -> fixture.collectionReply(task, version = "latest") }
            fixture.master = { task, _, _ -> reply(task, body = masterText) }
            context.confirmPreview(lock.identity)
            assertEquals(SetupMaterialOutcome.COMMITTED, context.outcome())
            assertNotNull(staleControl.stopped)
            assertFalse(context.cancelMaterialWork(staleWork))
            val latest = requireNotNull(setup.materialEvidence)
            assertEquals("latest.m3u8", latest.master.pathSegments.last())
            assertTrue(feature.endSetup(context))
            superseded.release.countDown()
            assertNull(setup.materialEvidence)
            assertNull(context.confirmPreview(lock.identity, refresh = true))
        } finally {
            held.release.countDown()
            superseded.release.countDown()
            feature.endSetup(context)
        }
    }

    @Test fun cancelledInitialSetupWaiterDoesNotCancelAnIndependentCatalogueConsumer() = exercise { fixture ->
        val held = HeldResponse()
        fixture.discovery = { task, control -> held.receive(control) { fixture.collectionReply(task) } }
        val initial = async { fixture.flow.initialise() }
        val control = held.awaitEntry()
        val shared = async(start = CoroutineStart.UNDISPATCHED) { fixture.catalogue.refresh(fixture.first) }
        fixture.setup.cancelMaterialOperation()
        assertEquals(SetupMaterialOutcome.CANCELLED, initial.await())
        assertNull(control.stopped)
        held.release.countDown()
        assertEquals(PreviewRefreshStatus.COMPLETE, shared.await().status)
        assertTrue(fixture.flow.local(fixture.first).selectable.any { it.metadata.id == fixture.identity(fixture.first).previewId })
        assertEquals(listOf("catalogue"), fixture.requests.map { it.kind })
        assertNull(fixture.setup.material)
        assertNull(fixture.flow.initialise())
    }

    @Test fun catalogueCancellationTakesPrecedenceOverALateCandidateFailure() = exercise { fixture ->
        val held = HeldResponse()
        fixture.discovery = { task, control -> held.receive(control) { reply(task, 404) } }
        val initial = async { fixture.flow.initialise() }
        val control = held.awaitEntry()
        try {
            fixture.catalogue.cancelRefresh(fixture.first)
            assertNotNull(control.stopped)
        } finally {
            held.release.countDown()
        }
        assertEquals(SetupMaterialOutcome.CANCELLED, initial.await())
        assertEquals(listOf("catalogue"), fixture.requests.map { it.kind })
        assertNull(fixture.setup.material)
    }

    @Test fun lateSuccessfulResponseFromSupersededExplicitPreparationCannotChangeNewerCommit() = exercise { fixture ->
        assertEquals(SetupMaterialOutcome.COMMITTED, fixture.flow.initialise())
        fixture.networks.update(observed())
        fixture.confirmCatalogueDns()
        val requests = fixture.setup.confirmed
        val original = fixture.setup.material
        val held = HeldResponse()
        fixture.master = { task, control, _ -> held.receive(control) { reply(task, body = masterText) } }
        val obsolete = async { fixture.flow.confirmPreview(fixture.identity(fixture.second)) }
        val obsoleteControl = held.awaitEntry()
        assertSame(original, fixture.setup.material)
        fixture.master = { task, _, _ -> reply(task, body = masterText) }
        val third = fixture.identity(fixture.catalogue.programmes.programmes[2].id)
        try {
            assertEquals(SetupMaterialOutcome.COMMITTED, fixture.flow.confirmPreview(third))
            assertNotNull(obsoleteControl.stopped)
            assertEquals(third, fixture.setup.material?.identity)
        } finally {
            held.release.countDown()
        }
        assertEquals(SetupMaterialOutcome.CANCELLED, obsolete.await())
        assertEquals(third, fixture.setup.material?.identity)
        assertSame(requests, fixture.setup.confirmed)
        assertEquals(OutstandingAt2Initialisation, fixture.setup.material?.at2Initialisation)
        assertEquals(6, fixture.requests.size)
        fixture.setup.close()
        assertNull(fixture.setup.material)
        assertNull(fixture.setup.materialEvidence)
    }

    @Test fun cancelledExplicitConfirmationRetainsTheLockAndRejectsALateRedirect() = exercise { fixture ->
        assertEquals(SetupMaterialOutcome.COMMITTED, fixture.flow.initialise())
        val lock = fixture.setup.material
        val evidence = fixture.setup.materialEvidence
        val requests = fixture.setup.confirmed
        val held = HeldResponse()
        fixture.master = { task, control, _ -> held.receive(control) { reply(task, 302, location = redirected) } }
        val explicit = async { fixture.flow.confirmPreview(fixture.identity(fixture.second)) }
        val control = held.awaitEntry()
        try {
            fixture.setup.cancelMaterialOperation()
            assertNotNull(control.stopped)
        } finally {
            held.release.countDown()
        }
        assertEquals(SetupMaterialOutcome.CANCELLED, explicit.await())
        assertEquals(4, fixture.requests.size)
        assertSame(lock, fixture.setup.material)
        assertSame(evidence, fixture.setup.materialEvidence)
        assertSame(requests, fixture.setup.confirmed)
    }

    @Test fun featureConfirmsExactAudioFromTheRedirectedNativeAssociationOnce() = exercise { fixture ->
        var assessments = 0
        fixture.at2Assessment = At2CapabilityAssessment { video, audio ->
            assessments++
            val picture = video.single()
            val sound = audio.single()
            assertEquals("video/avc", picture.sampleMimeType)
            assertEquals(1280, picture.width)
            assertEquals(720, picture.height)
            assertEquals("audio/mp4a-latm", sound.sampleMimeType)
            assertEquals(48_000, sound.sampleRate)
            assertEquals(2, sound.channelCount)
            At2Capabilities(video.associateWith { At2Compatibility.SUPPORTED },
                audio.associateWith { At2Compatibility.SUPPORTED })
        }
        val original = at2Master(At2FixtureAudio("Main"))
        fixture.master = { task, _, _ ->
            if (task.url.host == "play-edge.itunes.apple.com") reply(task, 302, location = redirected)
            else reply(task, body = original)
        }
        val observations = mutableListOf<SetupNetworkFixture>()
        lateinit var setup: PlaybackSetup
        val feature = fixture.feature(ownerDispatcher(), observations, onOpenSetup = { setup = it })
        val context = feature.enterSetup()
        try {
            observations.single().update(observed())
            assertTrue(context.confirmNetwork(context.configuration.value.networkCandidates.single()))
            assertTrue(context.confirmDns(requireNotNull(context.proposeDns(fixture.profileId))))
            val requests = setup.confirmed
            assertEquals(SetupMaterialOutcome.COMMITTED, context.outcome())
            val lock = requireNotNull(setup.material)
            val declarations = requireNotNull(setup.materialEvidence).declarations
            assertEquals(redirected.toHttpUrl(), declarations.effectiveUri)
            val request = lock.at2Initialisation as At2Initialisation.ExactRequest
            assertSame(declarations.logicalAudio.single().identity, request.identity)
            assertSame(AutomaticSetupVideo, lock.video)
            assertSame(requests, setup.confirmed)
            assertEquals(SetupPlayReadiness.READY, context.configuration.value.playReadiness)
            assertSame(context, feature.enterSetup())
            context.confirmPreview(lock.identity, refresh = true)
            assertEquals(SetupMaterialOutcome.COMMITTED, context.outcome())
            assertSame(lock, setup.material)
            assertSame(request, lock.at2Initialisation)
            assertSame(request.identity, setup.materialEvidence?.declarations?.logicalAudio?.single()?.identity)
            assertEquals(1, assessments)
        } finally {
            feature.endSetup(context)
        }
    }

    @Test fun featurePrefersExactAudioUsingDeclarationsAndKnownCapability() = exercise { fixture ->
        data class Case(
            val rows: List<At2FixtureAudio>,
            val assessed: Map<String, At2Compatibility>,
            val expected: Any,
        )
        val original = At2FixtureAudio("Original", original = true)
        val ordinary = At2FixtureAudio("Ordinary", default = false)
        val dolby = At2FixtureAudio("Dolby", codec = "ac-3", channels = 6)
        val plus = At2FixtureAudio("Plus", codec = "ec-3", channels = 6)
        val french = original.copy(name = "French", key = "French", group = "French", language = "fr-CA")
        val description = At2FixtureAudio("Description", original = true, description = true)
        val cases = listOf(
            Case(listOf(original, ordinary, dolby, plus), mapOf("Plus" to At2Compatibility.UNKNOWN), "Plus"),
            Case(listOf(original, dolby, plus), mapOf("Plus" to At2Compatibility.INCOMPATIBLE), "Dolby"),
            Case(listOf(plus, french), emptyMap(), "French"),
            Case(listOf(description, ordinary), mapOf("Ordinary" to At2Compatibility.INCOMPATIBLE), "Description"),
            Case(listOf(description, ordinary), mapOf("Ordinary" to At2Compatibility.UNKNOWN), "Ordinary"),
            Case(listOf(ordinary, original), emptyMap(), "Ordinary"),
            Case(listOf(ordinary), mapOf("Ordinary" to At2Compatibility.INCOMPATIBLE), At2Initialisation.Blocked),
            Case(listOf(ordinary, original.copy(codec = "unknown")), emptyMap(), "Ordinary"),
        )
        for ((rows, assessed, expected) in cases) {
            fixture.at2Assessment = At2CapabilityAssessment { video, audio ->
                At2Capabilities(video.associateWith { At2Compatibility.SUPPORTED },
                    audio.associateWith { assessed[it.label] ?: At2Compatibility.SUPPORTED })
            }
            fixture.master = { task, _, _ -> reply(task, body = at2Master(*rows.toTypedArray())) }
            val observations = mutableListOf<SetupNetworkFixture>()
            val feature = fixture.feature(ownerDispatcher(), observations)
            val context = feature.enterSetup()
            try {
                observations.single().update(observed())
                assertEquals(SetupMaterialOutcome.COMMITTED, context.outcome())
                val result = context.configuration.value.at2Initialisation
                val reported = if (result is At2Initialisation.ExactRequest) result.identity.audioComparisonKey else result
                assertEquals(rows.toString(), expected, reported)
                if (reported == "Description") {
                    assertFalse(requireNotNull(context.configuration.value.audioCaption).original)
                }
                if (assessed[reported] == At2Compatibility.UNKNOWN) {
                    assertEquals(SetupMediaValidity.AUDIO_CAPABILITY_UNESTABLISHED, context.configuration.value.mediaOptions.validity)
                    assertEquals(SetupPlayReadiness.READY, context.configuration.value.playReadiness)
                }
                assertNotNull(context.configuration.value.material)
            } finally {
                feature.endSetup(context)
            }
        }
    }

    @Test fun featureRejectsAnObsoleteAssessmentAfterAConfirmedNetworkRequestChanges() = exercise { fixture ->
        val entered = CompletableDeferred<Unit>()
        val retired = CompletableDeferred<Unit>()
        fixture.at2Assessment = At2CapabilityAssessment { _, _ ->
            try {
                entered.complete(Unit)
                CompletableDeferred<At2Capabilities>().await()
            } finally {
                retired.complete(Unit)
            }
        }
        fixture.master = { task, _, _ -> reply(task, body = at2Master(At2FixtureAudio("Main"))) }
        val observations = mutableListOf<SetupNetworkFixture>()
        val feature = fixture.feature(ownerDispatcher(), observations)
        val context = feature.enterSetup()
        try {
            observations.single().update(observed())
            assertTrue(context.confirmOrdinaryDns("hinet"))
            entered.await()
            val lock = requireNotNull(context.configuration.value.material)
            assertTrue(context.confirmOrdinaryDns("hinet"))
            assertTrue(context.confirmNetwork(AutomaticPlaybackNetwork))
            assertFalse(retired.isCompleted)
            val explicit = context.configuration.value.networkCandidates.single()
            assertTrue(context.confirmNetwork(explicit))
            retired.await()
            assertEquals(SetupMaterialOutcome.COMMITTED, context.outcome())
            assertSame(lock, context.configuration.value.material)
            assertSame(explicit, context.configuration.value.networkRequest.network)
            assertEquals(OutstandingAt2Initialisation, context.configuration.value.at2Initialisation)
        } finally {
            feature.endSetup(context)
        }
    }

    @Test fun compatibilityReceptionReconcilesQueuedNetworkEvidenceBeforeAcceptingTheResult() = exercise { fixture ->
        fixture.master = { task, _, _ -> reply(task, body = at2Master(At2FixtureAudio("Main"))) }
        for (affected in listOf(false, true)) {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            fixture.at2Assessment = At2CapabilityAssessment { video, audio ->
                entered.complete(Unit)
                release.await()
                At2Capabilities(video.associateWith { At2Compatibility.SUPPORTED },
                    audio.associateWith { At2Compatibility.SUPPORTED })
            }
            val observations = mutableListOf<SetupNetworkFixture>()
            val feature = fixture.feature(ownerDispatcher(), observations)
            val context = feature.enterSetup()
            val networks = observations.single()
            val wifi = observed()
            val ethernet = observed(2, isDefault = false, transport = "Ethernet")
            try {
                networks.update(wifi, ethernet)
                assertTrue(context.confirmNetwork(context.configuration.value.networkCandidates.first()))
                assertTrue(context.confirmOrdinaryDns("hinet"))
                entered.await()
                val current = context.configuration.value
                val next = if (affected) observed(isDefault = false, policy = LocalPrivateDns(true))
                    else wifi.copy(isDefault = false)
                networks.queueUpdate(next, ethernet.copy(isDefault = true))
                release.complete(Unit)
                assertEquals(SetupMaterialOutcome.COMMITTED, context.outcome())
                val result = context.configuration.value
                assertSame(current.material, result.material)
                assertSame(current.networkRequest, result.networkRequest)
                if (affected) {
                    assertEquals(OutstandingAt2Initialisation, result.at2Initialisation)
                    assertEquals(PlaybackDnsValidity.INCOMPATIBLE, result.dnsValidity)
                } else {
                    assertTrue(result.at2Initialisation is At2Initialisation.ExactRequest)
                    assertEquals(PlaybackDnsValidity.POLICY_COMPATIBLE, result.dnsValidity)
                }
            } finally {
                feature.endSetup(context)
            }
        }
    }

    @Test fun lateNetworkAndItsReplacementPrepareTheLockedManifestWithoutAnotherRequest() = exercise { fixture ->
        var assessments = 0
        fixture.at2Assessment = At2CapabilityAssessment { video, audio ->
            assessments++
            At2Capabilities(video.associateWith { At2Compatibility.SUPPORTED },
                audio.associateWith { At2Compatibility.SUPPORTED })
        }
        fixture.master = { task, _, _ -> reply(task, body = prePlayMaster()) }
        val observations = mutableListOf<SetupNetworkFixture>()
        val feature = fixture.feature(ownerDispatcher(), observations)
        val context = feature.enterSetup()
        try {
            assertEquals(SetupMaterialOutcome.COMMITTED, context.outcome())
            val material = requireNotNull(context.configuration.value.material)
            assertEquals(0, assessments)
            val before = fixture.requests.toList()
            observations.single().update(observed())
            val ready = context.configuration.first { it.playReadiness == SetupPlayReadiness.READY }
            assertTrue(ready.mediaOptions.canOpenVideo)
            assertTrue(ready.mediaOptions.canOpenAudio)
            waitUntil { !context.preparingMedia.value }
            assertEquals(1, assessments)
            assertTrue(context.confirmOrdinaryDns("hinet"))
            val changed = context.configuration.first {
                it.networkDnsEvidenceVersion !== ready.networkDnsEvidenceVersion && it.playReadiness == SetupPlayReadiness.READY
            }
            waitUntil { !context.preparingMedia.value }
            assertEquals(2, assessments)
            assertSame(material, changed.material)
            assertEquals(ready.audioRequest, changed.audioRequest)
            context.confirmPreview(material.identity)
            assertEquals(SetupMaterialOutcome.REUSED, context.outcome())
            assertEquals(2, assessments)
            assertEquals(before, fixture.requests.toList())
        } finally {
            feature.endSetup(context)
        }
    }

    @Test fun reusingDeclarationsWithMissingCompatibilityReceivesAt2() = exercise { fixture ->
        var assessments = 0
        fixture.at2Assessment = At2CapabilityAssessment { video, audio ->
            assessments++
            At2Capabilities(video.associateWith { At2Compatibility.SUPPORTED },
                audio.associateWith { At2Compatibility.SUPPORTED })
        }
        fixture.master = { task, _, _ -> reply(task, body = prePlayMaster()) }
        val flow = fixture.preparation(fixture.setup)
        val identity = fixture.identity(fixture.first)
        assertEquals(SetupMaterialOutcome.COMMITTED, flow.confirmPreview(identity))
        assertEquals(0, assessments)
        val before = fixture.requests.toList()
        fixture.networks.update(observed())
        assertEquals(SetupMaterialOutcome.REUSED, flow.confirmPreview(identity))
        assertEquals(SetupPlayReadiness.READY, fixture.setup.state.value.playReadiness)
        assertEquals(1, assessments)
        assertEquals(before, fixture.requests.toList())
    }

    @Test fun featureRejectsExactAudioFromAnEndedSetupContext() = exercise { fixture ->
        val entered = CompletableDeferred<Unit>()
        val releaseOldResult = CompletableDeferred<Unit>()
        val oldResultReady = CompletableDeferred<Unit>()
        var assessments = 0
        fixture.at2Assessment = At2CapabilityAssessment { video, audio ->
            val cleanup = requireNotNull(currentCoroutineContext()[SetupWork]).cleanup
            val result = At2Capabilities(video.associateWith { At2Compatibility.SUPPORTED },
                audio.associateWith { At2Compatibility.SUPPORTED })
            assessments++
            if (assessments == 1) withContext(NonCancellable) {
                cleanup.pending()
                entered.complete(Unit)
                releaseOldResult.await()
                try {
                    cleanup.release { throw IllegalStateException("Fixture could not release the assessment.") }
                } catch (_: IllegalStateException) {
                    // The native assessment also withholds capability evidence when cleanup throws.
                }
                oldResultReady.complete(Unit)
            }
            result
        }
        fixture.master = { task, _, _ -> reply(task, body = at2Master(At2FixtureAudio("Main"))) }
        val observations = mutableListOf<SetupNetworkFixture>()
        val feature = fixture.feature(ownerDispatcher(), observations)
        val old = feature.enterSetup()
        try {
            observations.single().update(observed())
            entered.await()
            val oldConfiguration = old.configuration.value
            assertNotNull(oldConfiguration.material)
            val oldState = requireNotNull(feature.setupCessation(old))
            val operation = oldState.jobs.outstanding.single { it.kind == SetupWorkKind.MATERIAL }.operation
            assertTrue(feature.endSetup(old))
            val replacement = feature.enterSetup()
            observations.last().update(observed())
            assertEquals(SetupMaterialOutcome.COMMITTED, replacement.outcome())
            val request = replacement.configuration.value.at2Initialisation as At2Initialisation.ExactRequest
            val replacing = requireNotNull(feature.setupCessation(replacement))
            val retiring = replacing.jobs.outstanding.single { it.operation === operation }
            assertTrue(retiring.cancellationRequested)
            assertEquals(AssessmentExit.RUNNING, retiring.assessmentExit)
            assertEquals(AssessmentRelease.PENDING, retiring.assessmentRelease)
            assertNotSame(replacing.owner, retiring.operation.group)
            assertNull(feature.setupCessation(old))
            releaseOldResult.complete(Unit)
            oldResultReady.await()
            waitUntil { feature.setupCessation(replacement)?.jobs?.outstanding?.none { it.operation === operation } == true }
            val failure = requireNotNull(feature.setupCessation(replacement)?.jobs?.unconfirmed)
            assertSame(operation, failure.operation)
            assertEquals(AssessmentExit.EXITED, failure.assessmentExit)
            assertEquals(AssessmentRelease.FAILED, failure.assessmentRelease)
            assertSame(OutstandingAt2Initialisation, oldConfiguration.at2Initialisation)
            assertSame(request, replacement.configuration.value.at2Initialisation)
            assertEquals(2, assessments)
        } finally {
            releaseOldResult.complete(Unit)
            feature.currentSetup?.let(feature::endSetup)
        }
    }

    @Test fun prePlaySelectorsFilterBothDirectionsAndKeepConfirmationIndependent() = exercise { fixture ->
        var assessments = 0
        fixture.at2Assessment = At2CapabilityAssessment { video, audio ->
            assessments++
            At2Capabilities(video.associateWith { At2Compatibility.SUPPORTED },
                audio.associateWith { At2Compatibility.SUPPORTED })
        }
        val master = prePlayMaster()
        fixture.master = { task, _, _ -> reply(task, body = master) }
        val observations = mutableListOf<SetupNetworkFixture>()
        val feature = fixture.feature(ownerDispatcher(), observations)
        val context = feature.enterSetup()
        try {
            observations.single().update(observed())
            assertTrue(context.confirmDns(requireNotNull(context.proposeDns(fixture.profileId))))
            assertEquals(SetupMaterialOutcome.COMMITTED, context.outcome())
            val initial = context.configuration.value
            assertEquals(2, initial.mediaOptions.video.size)
            assertEquals(3, initial.mediaOptions.audio.size)
            assertEquals(setOf(null, 1_104_000uL), initial.mediaOptions.video.map { it.average }.toSet())
            assertTrue(initial.mediaOptions.video.all { it.codec == "avc1.64001f" })
            assertEquals("1.10", io.github.aud_sin.presto.tv.ui.setupAverageMbps(1_104_000uL, 2))
            assertEquals(1_104_000uL, initial.mediaOptions.video.sortedWith(io.github.aud_sin.presto.tv.playback.videoQualityOrder).first().average)
            assertEquals(initial.audioRequest,
                io.github.aud_sin.presto.tv.ui.orderSetupAudio(initial.mediaOptions.audio, initial.audioRequest).first().request)
            val fixed = initial.mediaOptions.video.first().request
            val french = initial.mediaOptions.audio.single { it.language == "fr-CA" }.request
            assertTrue(context.configureMediaAndWait(initial, fixed))
            val constrained = context.configuration.value
            assertEquals(fixed, constrained.videoRequest)
            assertEquals(initial.audioRequest, constrained.audioRequest)
            assertEquals(2, constrained.mediaOptions.audio.size)
            assertFalse(context.configureMediaAndWait(initial, french))
            assertFalse(context.configureMediaAndWait(constrained, french))
            val checked = assessments
            assertTrue(context.configureMediaAndWait(constrained, fixed))
            assertEquals(checked, assessments)

            val description = constrained.mediaOptions.audio.single { it.description }.request
            assertTrue(context.configureMediaAndWait(constrained, description))
            val changedAudio = context.configuration.value
            assertEquals(fixed, changedAudio.videoRequest)
            assertEquals(description, changedAudio.audioRequest)
            assertSame(initial.networkRequest, changedAudio.networkRequest)
            assertSame(initial.material, changedAudio.material)
            assertSame(AutomaticSetupVideo, initial.videoRequest)
            assertEquals(initial.audioRequest, constrained.audioRequest)
            assertTrue(description != initial.audioRequest)
            assertTrue(context.configureMediaAndWait(changedAudio, AutomaticSetupVideo))
            assertEquals(3, context.configuration.value.mediaOptions.audio.size)
            assertTrue(context.configureMediaAndWait(context.configuration.value, french))
            assertEquals(1, context.configuration.value.mediaOptions.video.size)

            fixture.master = { task, _, _ -> reply(task, body = master.replace("1104000", "1200000")) }
            context.confirmPreview(requireNotNull(initial.material).identity, refresh = true)
            assertEquals(SetupMaterialOutcome.COMMITTED, context.outcome())
            assertEquals(french, context.configuration.value.audioRequest)
            assertSame(initial.at2Initialisation, context.configuration.value.at2Initialisation)
            context.confirmPreview(fixture.identity(fixture.first.takeUnless { it == initial.material.identity.programmeId } ?: fixture.second))
            assertEquals(SetupMaterialOutcome.COMMITTED, context.outcome())
            val replacement = context.configuration.value
            assertNotSame(initial.material, replacement.material)
            assertSame(AutomaticSetupVideo, replacement.videoRequest)
            assertEquals("en-GB", replacement.audioCaption?.language)
            assertSame(initial.networkRequest, replacement.networkRequest)
            assertEquals(SetupPlayReadiness.READY, replacement.playReadiness)
        } finally {
            feature.endSetup(context)
        }
    }

    @Test fun readinessUsesCurrentNetworkDnsAndMediaEvidenceWithoutChangingConfirmedRequests() = exercise { fixture ->
        fixture.at2Assessment = At2CapabilityAssessment { video, audio ->
            At2Capabilities(video.associateWith { At2Compatibility.SUPPORTED },
                audio.associateWith { At2Compatibility.SUPPORTED })
        }
        fixture.master = { task, _, _ -> reply(task, body = prePlayMaster()) }
        val observations = mutableListOf<SetupNetworkFixture>()
        val host = PlaybackSetupHost(fixture.feature(ownerDispatcher(), observations))
        val context = host.context
        val networks = observations.single()
        val link = observed()
        try {
            networks.update(link)
            assertTrue(context.confirmOrdinaryDns("hinet"))
            assertEquals(SetupMaterialOutcome.COMMITTED, context.outcome())
            val qualified = context.configuration.value
            val audio = requireNotNull(qualified.audioRequest)
            assertEquals(SetupPlayReadiness.READY, qualified.playReadiness)

            networks.queueUpdate(link.copy(link = link.link?.copy(privateDns = LocalPrivateDns(true))))
            val reads = networks.reads
            val pending = context.configuration.value
            assertEquals(SetupPlayReadiness.NETWORK_UNVERIFIABLE, pending.playReadiness)
            assertEquals(reads, networks.reads)
            assertSame(qualified.networkDnsEvidenceVersion, pending.networkDnsEvidenceVersion)
            assertFalse(context.configureMediaAndWait(qualified, audio))
            val blocked = context.configuration.value
            assertEquals(SetupPlayReadiness.DNS_INCOMPATIBLE, blocked.playReadiness)
            assertSame(qualified.networkRequest, blocked.networkRequest)
            assertEquals(audio, blocked.audioRequest)

            networks.update(link)
            val restored = context.configuration.value
            assertTrue(restored.hasApplicablePreparation)
            assertEquals(audio, restored.audioRequest)
            assertEquals(SetupPlayReadiness.MEDIA_EVIDENCE_INSUFFICIENT, restored.playReadiness)
            assertFalse(restored.canRetryMedia)
            assertFalse(context.configureMediaAndWait(qualified, null))
            val ready = context.configuration.first { it.playReadiness == SetupPlayReadiness.READY }
            assertFalse(ready.canRetryMedia)
            assertSame(qualified.networkRequest, ready.networkRequest)
            assertEquals(audio, ready.audioRequest)
        } finally {
            host.leave()
        }
    }

    @Test fun prePlayRecoveryPreservesRequestsUntilTheSoleEligibleAudioIsConfirmed() = exercise { fixture ->
        var status = At2Compatibility.SUPPORTED
        fixture.at2Assessment = At2CapabilityAssessment { video, audio ->
            At2Capabilities(video.associateWith { At2Compatibility.SUPPORTED }, audio.associateWith {
                if (it.label == "Original") status else At2Compatibility.SUPPORTED
            })
        }
        fixture.master = { task, _, _ -> reply(task, body = prePlayMaster()) }
        val observations = mutableListOf<SetupNetworkFixture>()
        val feature = fixture.feature(ownerDispatcher(), observations)
        val context = feature.enterSetup()
        try {
            observations.single().update(observed())
            assertEquals(SetupMaterialOutcome.COMMITTED, context.outcome())
            val initial = context.configuration.value
            val fixed = initial.mediaOptions.video.first().request
            assertTrue(context.configureMediaAndWait(initial, fixed))
            for ((evidence, expected) in listOf(At2Compatibility.UNKNOWN to SetupMediaValidity.AUDIO_CAPABILITY_UNESTABLISHED,
                At2Compatibility.CONFLICT to SetupMediaValidity.CONFLICT,
                At2Compatibility.INCOMPATIBLE to SetupMediaValidity.INCOMPATIBLE)) {
                status = evidence
                assertTrue(context.configureMediaAndWait(context.configuration.value, null))
                assertEquals(expected, context.configuration.value.mediaOptions.validity)
                assertEquals(expected != SetupMediaValidity.AUDIO_CAPABILITY_UNESTABLISHED,
                    context.configuration.value.canRetryMedia)
                assertEquals(when (expected) {
                    SetupMediaValidity.AUDIO_CAPABILITY_UNESTABLISHED -> SetupPlayReadiness.READY
                    SetupMediaValidity.CONFLICT -> SetupPlayReadiness.MEDIA_CONFLICT
                    SetupMediaValidity.INCOMPATIBLE -> SetupPlayReadiness.MEDIA_INCOMPATIBLE
                    else -> error("Unexpected fixture qualification.")
                }, context.configuration.value.playReadiness)
                assertEquals(fixed, context.configuration.value.videoRequest)
                assertEquals(initial.audioRequest, context.configuration.value.audioRequest)
                assertEquals(expected != SetupMediaValidity.CONFLICT, context.configuration.value.mediaOptions.canOpenAudio)
            }
            val recovery = context.configuration.value
            val soleCandidate = recovery.mediaOptions.audio.single()
            assertTrue(soleCandidate.description)
            assertTrue(context.configureMediaAndWait(recovery, soleCandidate.request))
            assertEquals(fixed, context.configuration.value.videoRequest)
            assertEquals(SetupMediaValidity.SUPPORTED, context.configuration.value.mediaOptions.validity)
        } finally {
            feature.endSetup(context)
        }
    }

    @Test fun prePlayExplicitChoiceCanReplaceTheDefaultWithoutRerunningInitialisation() = exercise { fixture ->
        fixture.at2Assessment = At2CapabilityAssessment { video, audio ->
            At2Capabilities(video.associateWith { At2Compatibility.SUPPORTED },
                audio.associateWith { At2Compatibility.SUPPORTED })
        }
        val master = at2Master(At2FixtureAudio("First"), At2FixtureAudio("Second"))
        fixture.master = { task, _, _ -> reply(task, body = master) }
        val observations = mutableListOf<SetupNetworkFixture>()
        val feature = fixture.feature(ownerDispatcher(), observations)
        val context = feature.enterSetup()
        try {
            observations.single().update(observed())
            assertEquals(SetupMaterialOutcome.COMMITTED, context.outcome())
            val initial = context.configuration.value
            assertTrue(initial.at2Initialisation is At2Initialisation.ExactRequest)
            assertEquals(initial.mediaOptions.audio.first().request, initial.audioRequest)
            assertEquals(SetupPlayReadiness.READY, initial.playReadiness)
            assertEquals(2, initial.mediaOptions.audio.size)
            val chosen = initial.mediaOptions.audio.last().request
            assertTrue(context.configureMediaAndWait(initial, chosen))
            assertEquals(chosen, context.configuration.value.audioRequest)
            assertSame(AutomaticSetupVideo, context.configuration.value.videoRequest)
            val qualified = context.configuration.value
            assertEquals(SetupPlayReadiness.READY, qualified.playReadiness)

            fixture.master = { task, _, _ -> reply(task, body = master.replace("1500000", "1700000")) }
            context.confirmPreview(requireNotNull(initial.material).identity, refresh = true)
            assertEquals(SetupMaterialOutcome.COMMITTED, context.outcome())
            assertEquals(chosen, context.configuration.value.audioRequest)
            assertSame(initial.at2Initialisation, context.configuration.value.at2Initialisation)
            assertSame(qualified.material, context.configuration.value.material)
            assertFalse(context.configureMediaAndWait(qualified, chosen))
        } finally {
            feature.endSetup(context)
        }
    }

    @Test fun prePlayPendingConfirmationCannotCommitAfterRelevantContextChanges() = exercise { fixture ->
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var rechecking = false
        fixture.at2Assessment = At2CapabilityAssessment { video, audio ->
            if (rechecking) {
                val cleanup = requireNotNull(currentCoroutineContext()[SetupWork]).cleanup
                cleanup.pending()
                withContext(NonCancellable) {
                    entered.complete(Unit)
                    release.await()
                    cleanup.release {}
                }
            }
            At2Capabilities(video.associateWith { At2Compatibility.SUPPORTED },
                audio.associateWith { At2Compatibility.SUPPORTED })
        }
        fixture.master = { task, _, _ -> reply(task, body = prePlayMaster()) }
        val observations = mutableListOf<SetupNetworkFixture>()
        val feature = fixture.feature(ownerDispatcher(), observations)
        val context = feature.enterSetup()
        try {
            observations.single().update(observed())
            assertEquals(SetupMaterialOutcome.COMMITTED, context.outcome())
            val initial = context.configuration.value
            val fixed = initial.mediaOptions.video.first().request
            rechecking = true
            val result = CompletableDeferred<Boolean>()
            val job = context.configureMedia(initial, fixed) { result.complete(it) }
            entered.await()
            val inAssessment = requireNotNull(feature.setupCessation(context)).jobs.outstanding
                .single { it.kind == SetupWorkKind.CONFIGURE_MEDIA }
            assertTrue(context.confirmNetwork(context.configuration.value.networkCandidates.single()))
            val retiring = requireNotNull(feature.setupCessation(context)).jobs.outstanding
                .single { it.operation === inAssessment.operation }
            assertTrue(retiring.assessmentCancellationRequested)
            assertEquals(AssessmentExit.RUNNING, retiring.assessmentExit)
            assertEquals(AssessmentRelease.PENDING, retiring.assessmentRelease)
            release.complete(Unit)
            assertFalse(result.await())
            job.join()
            assertTrue(requireNotNull(feature.setupCessation(context)).jobs.outstanding.none {
                it.operation === inAssessment.operation
            })
            assertNull(feature.setupCessation(context)?.jobs?.unconfirmed)
            assertFalse(context.configureMediaAndWait(initial, fixed))
            assertSame(AutomaticSetupVideo, context.configuration.value.videoRequest)
            assertEquals(initial.audioRequest, context.configuration.value.audioRequest)
            val current = context.configuration.first { it.playReadiness == SetupPlayReadiness.READY }
            assertSame(AutomaticSetupVideo, current.videoRequest)
            assertEquals(initial.audioRequest, current.audioRequest)
        } finally {
            release.complete(Unit)
            feature.endSetup(context)
        }
    }

    private suspend fun PlaybackFeature.SetupContext.configureMediaAndWait(expected: SetupConfiguration,
        request: SetupMediaRequest?): Boolean {
        val result = CompletableDeferred<Boolean>()
        configureMedia(expected, request) { result.complete(it) }
        return result.await()
    }

    private fun prePlayMaster() = at2Master(
        At2FixtureAudio("Original", original = true, group = "primary"),
        At2FixtureAudio("Description", default = false, description = true, group = "primary"),
        At2FixtureAudio("French", language = "fr-CA"),
    ).replace("BANDWIDTH=1500000", "BANDWIDTH=1500000,AVERAGE-BANDWIDTH=1104000")
        .replace("avc1.64001f,mp4a.40.2", "mp4a.40.2,avc1.64001f")
        .lines().joinToString("\n") {
            if ("Description-video" in it) it.replace("AVERAGE-BANDWIDTH=1104000,", "") else it
        }

    private data class At2FixtureAudio(
        val name: String,
        val key: String = name,
        val codec: String = "mp4a.40.2",
        val channels: Int? = 2,
        val default: Boolean = true,
        val original: Boolean = false,
        val description: Boolean = false,
        val group: String = name,
        val language: String = "en-GB",
    )

    private fun at2Master(vararg rows: At2FixtureAudio) = buildString {
        appendLine("#EXTM3U")
        for (row in rows) {
            val characteristics = listOfNotNull("public.original-content".takeIf { row.original },
                "public.accessibility.describes-video".takeIf { row.description })
            val role = if (characteristics.isEmpty()) "" else ",CHARACTERISTICS=\"${characteristics.joinToString(",")}\""
            val channels = row.channels?.let { ",CHANNELS=\"$it\"" }.orEmpty()
            val default = if (row.default) "YES" else "NO"
            appendLine("#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"${row.group}\",NAME=\"${row.name}\",LANGUAGE=\"${row.language}\"," +
                "DEFAULT=$default,AUTOSELECT=YES,SAMPLE-RATE=48000,STABLE-RENDITION-ID=\"${row.key}\"" +
                "$channels$role,URI=\"${row.name}-audio.m3u8\"")
            appendLine("#EXT-X-STREAM-INF:BANDWIDTH=1500000,CODECS=\"avc1.64001f,${row.codec}\"," +
                "RESOLUTION=1280x720,FRAME-RATE=30,VIDEO-RANGE=SDR,STABLE-VARIANT-ID=\"${row.name}-video\"," +
                "AUDIO=\"${row.group}\"")
            appendLine("${row.name}-video.m3u8")
        }
    }

    @Test fun explicitPreviewUsesWarmCatalogueAndMasterAndMissesAfterRouteChanges() = exercise { fixture ->
        var route = "first-network"
        val cache = PlaybackPreparationCache({ route }, { fixture.wallTime }, fixture.elapsed::get)
        val future = Instant.now().plusSeconds(60)
        val subtitle = """#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="text",NAME="French",LANGUAGE="fr",FORCED=YES,URI="text.m3u8""""
        fixture.discovery = { task, _ ->
            val response = fixture.collectionReply(task)
            HttpReply(response.transfer, response.body, freshUntilUtc = future)
        }
        fixture.master = { task, _, _ ->
            val response = reply(task, body = masterText.replace("#EXTM3U", "#EXTM3U\n$subtitle"))
            HttpReply(response.transfer, response.body, freshUntilUtc = fixture.wallTime.plusSeconds(60))
        }
        val identity = fixture.identity(fixture.first)
        val confirmation = fixture.preparation(fixture.setup, cache) { route }
        val result = fixture.catalogue.refresh(fixture.first, runtimeAssets = true, route = route)
        val master = result.assets.getValue(identity.previewId).hlsMasters.single()
        cache.master(master) { task ->
            fixture.requests += task
            fixture.master(task, ProbeControl(), 15_000)
        }
        assertEquals(SetupMaterialOutcome.COMMITTED, confirmation.confirmPreview(identity))
        assertEquals(listOf("catalogue", "master_playlist"), fixture.requests.map { it.kind })

        route = "second-network"
        assertEquals(SetupMaterialOutcome.COMMITTED, confirmation.confirmPreview(identity))
        assertEquals(listOf("catalogue", "master_playlist", "catalogue", "master_playlist"),
            fixture.requests.map { it.kind })
        val evidence = requireNotNull(fixture.setup.materialEvidence)
        assertTrue(cache.fresh(evidence))
        val text = evidence.declarations.text.single()
        assertEquals("fr", text.language.value)
        assertEquals(true, text.forced.value)
    }

    private fun exercise(
        storage: (File) -> PreviewCatalogueStorage = ::AtomicPreviewCatalogueStorage,
        test: suspend CoroutineScope.(Fixture) -> Unit,
    ) = runBlocking {
        val file = folder.newFile()
        val fixture = Fixture(file, storage(file))
        try {
            withTimeout(15_000) { test(fixture) }
        } finally {
            fixture.setup.close()
            fixture.scope.cancel()
        }
    }

    private class HeldResponse {
        private val entered = CompletableDeferred<ProbeControl>()
        val release = CountDownLatch(1)

        fun receive(control: ProbeControl, reply: () -> HttpReply): HttpReply {
            entered.complete(control)
            check(release.await(8, TimeUnit.SECONDS)) { "Fixture response was not released." }
            return reply()
        }

        suspend fun awaitEntry(): ProbeControl = withTimeout(5_000) { entered.await() }
    }

    private class Fixture(val store: File, storage: PreviewCatalogueStorage) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val requests = ConcurrentLinkedQueue<HttpTask>()
        val elapsed = AtomicLong()
        var wallTime: Instant = Instant.parse("2026-12-01T12:00:00Z")
        var at2Assessment: At2CapabilityAssessment? = null
        @Volatile var discovery: (HttpTask, ProbeControl) -> HttpReply = { task, _ -> collectionReply(task) }
        @Volatile var master: (HttpTask, ProbeControl, Int) -> HttpReply = { task, _, _ -> reply(task, body = masterText) }
        val catalogue = AndroidPreviewCatalogue.create(::bundledCatalogueAsset, storage, scope) { task, control ->
            requests += task
            discovery(task, control)
        }
        private val dns = DnsCatalogue.load(::bundledCatalogueAsset)
        val setup = PlaybackSetup(dns)
        val networks = SetupNetworkFixture(setup)
        fun preparation(setup: PlaybackSetup, cache: PlaybackPreparationCache? = null, route: () -> Any? = { null }) =
            SetupMaterialPreparation(setup, catalogue, { task, control, timeout ->
                requests += task
                master(task, control, timeout)
            }, elapsed::get, object : Random() {
                override fun nextBits(bitCount: Int) = 0
            }, { wallTime }, at2Assessment, prepared = cache, defaultRoute = route)
        val flow = preparation(setup)
        val profileId = dns.services.first().profiles.first { it.id.endsWith("/udp/4") }.id
        val first = catalogue.programmes.programmes[0].id
        val second = catalogue.programmes.programmes[1].id

        fun confirmCatalogueDns() {
            assertTrue(setup.confirmDns(requireNotNull(setup.proposeDns(profileId))))
        }

        fun feature(
            dispatcher: CoroutineDispatcher,
            observations: MutableList<SetupNetworkFixture>,
            onOpenSetup: (PlaybackSetup) -> Unit = {},
            artwork: ArtworkLoader<Bitmap>? = null,
            beforeOpen: suspend () -> Unit = {},
        ) = PlaybackFeature(
            openSetup = {
                PlaybackSetup(dns).also {
                    observations += SetupNetworkFixture(it)
                    onOpenSetup(it)
                }
            },
            openPreparation = { setup -> beforeOpen(); preparation(setup) },
            dispatcher = dispatcher,
            elapsedMs = elapsed::get,
            artwork = artwork,
        )

        fun identity(programme: String) = SetupMaterialIdentity(programme, "$programme.fixture.1")

        fun row(id: String, parent: String? = null, address: String = masterAddress(id, "master")): JSONObject =
            JSONObject().put("id", id).put("type", "Preview").put("title", "Synthetic trailer")
                .put("parentId", parent).put("playables", JSONArray().put(JSONObject().put("assets", JSONObject().put("hlsUrl", address))))

        fun collectionReply(
            task: HttpTask, count: Int = 1, partial: Boolean = false, version: String = "master", rows: List<JSONObject>? = null,
        ): HttpReply {
            val id = task.url.pathSegments.last()
            val items = rows ?: (1..count).map { index ->
                val preview = "$id.fixture.$index"
                row(preview, id, masterAddress(preview, version))
            }
            val shelf = JSONObject().put("id", "uts.col.Trailers.$id").put("items", JSONArray(items))
            if (partial) shelf.put("hasMore", true)
            val canvas = JSONObject().put("shelves", JSONArray().put(shelf))
            return reply(task, body = JSONObject().put("data", JSONObject().put("canvas", canvas)).toString())
        }
    }

    private companion object {
        const val redirected = "https://fixture-cdn.apple.com/route-b-fixture/effective/master.m3u8"
        const val iFrameDeclaration = "#EXT-X-I-FRAME-STREAM-INF:BANDWIDTH=12345678999,URI=\"iframe.m3u8\""
        val masterText = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="sound",NAME="Fixture",DEFAULT=YES,URI="audio.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=96000,CODECS="avc1.42C01E,mp4a.40.2",AUDIO="sound",VIDEO-RANGE=FUTURE
            video.m3u8
        """.trimIndent()
        val encryptedMaster = masterText.replace("#EXTM3U", "#EXTM3U\n#EXT-X-SESSION-KEY:METHOD=SAMPLE-AES,URI=\"key\"")

        fun masterAddress(preview: String, version: String) =
            "https://play-edge.itunes.apple.com/route-b-fixture/$preview/$version.m3u8"

        fun reply(task: HttpTask, code: Int = 200, body: String = "", location: String? = null, retryAfter: String? = null) =
            HttpReply(Transfer(task.url.host, if (code == 200) Outcome.COMPLETE else Outcome.HTTP_ERROR,
                route = SocketEvidence("offline_fixture"), status = code), body.encodeToByteArray(), location, retryAfter)
    }
}
