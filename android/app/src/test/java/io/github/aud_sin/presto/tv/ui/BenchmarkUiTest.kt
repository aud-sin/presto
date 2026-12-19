package io.github.aud_sin.presto.tv.ui

import androidx.compose.ui.unit.dp
import io.github.aud_sin.presto.tv.measurement.AssetSelection
import io.github.aud_sin.presto.tv.measurement.BenchmarkMode
import io.github.aud_sin.presto.tv.measurement.BenchmarkProgress
import io.github.aud_sin.presto.tv.measurement.BenchmarkSettings
import io.github.aud_sin.presto.tv.measurement.BenchmarkStage
import io.github.aud_sin.presto.tv.measurement.BodyFault
import io.github.aud_sin.presto.tv.measurement.CandidateOrder
import io.github.aud_sin.presto.tv.measurement.CurrentNetworkDns
import io.github.aud_sin.presto.tv.measurement.DnsProtocol
import io.github.aud_sin.presto.tv.measurement.DnsRecordType
import io.github.aud_sin.presto.tv.measurement.DnsStatus
import io.github.aud_sin.presto.tv.measurement.ExecutionPolicy
import io.github.aud_sin.presto.tv.measurement.FixtureTransport
import io.github.aud_sin.presto.tv.measurement.HttpReply
import io.github.aud_sin.presto.tv.measurement.HttpTask
import io.github.aud_sin.presto.tv.measurement.MeasurementPlan
import io.github.aud_sin.presto.tv.measurement.PlatformDnsResult
import io.github.aud_sin.presto.tv.measurement.Programme
import io.github.aud_sin.presto.tv.measurement.ResolverProfile
import io.github.aud_sin.presto.tv.measurement.ResolverGroup
import io.github.aud_sin.presto.tv.measurement.RoundStatus
import io.github.aud_sin.presto.tv.measurement.controlledDefaults
import io.github.aud_sin.presto.tv.measurement.runBenchmark
import io.github.aud_sin.presto.tv.measurement.bundledCatalogues
import io.github.aud_sin.presto.tv.measurement.parseAddress
import io.github.aud_sin.presto.tv.measurement.runMeasurementPlan
import io.github.aud_sin.presto.tv.measurement.withLegacyFixtureProgramme
import io.github.aud_sin.presto.tv.measurement.BenchmarkTransport
import io.github.aud_sin.presto.tv.network.ProbeControl
import io.github.aud_sin.presto.tv.network.ipv4
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BenchmarkUiTest {
    private val catalogues = bundledCatalogues()
    private val programme = Programme("show.fixture", "Fixture programme")
    private val resolver = catalogues.activeProfiles.entries.single { it.key.id == "alidns" }.value
    private val profile = requireNotNull(resolver.defaultProfile())

    @Test fun referenceViewportKeepsTheSummaryAndRankingInSeparateRegions() {
        // The 960 by 540 dp reference viewport after the shell safe margins.
        assertFalse(resultsPageScrolls(844.dp, 484.dp, 1f))
        val body = 300.dp
        val summary = resultsSummaryLimit(body)
        assertTrue(summary >= 142.dp)
        assertTrue(body - summary >= 100.dp)
    }

    @Test fun constrainedResultsCanScrollThePageAndStillReserveRankingSpaceWhenNeeded() {
        assertTrue(resultsPageScrolls(844.dp, 484.dp, 1.3f))
        assertTrue(resultsPageScrolls(844.dp, 360.dp, 1f))
        assertTrue(resultsPageScrolls(540.dp, 484.dp, 1f))
        val squeezedBody = 160.dp
        val summary = resultsSummaryLimit(squeezedBody)
        assertTrue(summary > 0.dp)
        assertTrue(squeezedBody - summary >= 50.dp)
    }

    @Test fun defaultConfigurationChoosesOnlyCurrentNetworkDnsAndOneCompleteSegment() {
        val config = BenchmarkConfiguration.restore(null)
        assertNull(config.programme)
        assertNull(config.network)
        assertNull(config.preview)
        assertNull(config.resolution)
        assertEquals(listOf(CurrentNetworkDns), config.resolveDns(catalogues))
        assertEquals(BenchmarkMode.STANDARD, config.settings().mode)
        assertEquals(ExecutionPolicy.Ordinary, config.settings().execution)
        assertEquals(listOf(4), config.settings().families)
        assertEquals(1, config.settings().rounds)
        assertEquals(1, config.settings().segments)
        assertTrue(config.canStart(catalogues))
        assertFalse(config.toggleDns(CurrentNetworkDns.id).canStart(catalogues))
    }

    @Test fun restoresStableIdentifiersAndBlocksUntilLegacyAndUnknownProfilesAreRemoved() {
        val legacy = "chongqing/udp/4"
        val unknown = "retired/udp/4"
        val config = BenchmarkConfiguration(
            dns = setOf(CurrentNetworkDns.id, "hinet/udp/4", legacy, unknown), network = PhysicalPreference.ETHERNET,
            programme = catalogues.programmeCatalogue.programmes.last().id, preview = "preview.id",
            resolution = 3840 to 1600, media = MediaFamilies.IPV6, extraRecords = true,
            rounds = 5, segments = 3, order = CandidateOrder.ALTERNATING, paceMs = 250,
        )
        val restored = BenchmarkConfiguration.restore(config.encode())
        assertEquals(config, restored)
        assertEquals(setOf(legacy, unknown), restored.unresolvedDns(catalogues))
        assertFalse(restored.canStart(catalogues))
        assertFalse(restored.toggleDns(legacy).canStart(catalogues))
        val accepted = restored.toggleDns(legacy).toggleDns(unknown)
        assertTrue(accepted.canStart(catalogues))
        assertEquals(listOf(CurrentNetworkDns.id, "hinet/udp/4"), accepted.resolveDns(catalogues).map { it.id })
        assertEquals(accepted, BenchmarkConfiguration.restore(accepted.encode()))
        val empty = BenchmarkConfiguration(dns = setOf(legacy)).toggleDns(legacy)
        assertEquals(empty, BenchmarkConfiguration.restore(empty.encode()))
        assertFalse(empty.canStart(catalogues))
        assertEquals(listOf(DnsRecordType.A, DnsRecordType.AAAA), restored.settings().recordTypes)
        assertEquals(listOf(6), restored.settings().families)
        assertEquals(BenchmarkConfiguration(), BenchmarkConfiguration.restore("{invalid"))
    }

    @Test fun bundledServicesNeverInventIpv4UdpAndCanRetainMultipleAdvancedProfiles() {
        val config = BenchmarkConfiguration()
        assertEquals(listOf("alidns", "dnspod", "114dns", "baidu", "hinet", "quad101", "kt", "ntt",
            "cloudflare", "google", "quad9", "opendns"), catalogues.activeServices.map { it.id })
        for ((service, profiles) in catalogues.activeProfiles) {
            val toggled = config.toggleService(profiles)
            assertEquals(listOf(CurrentNetworkDns.id, "${service.id}/udp/4"), toggled.resolveDns(catalogues).map { it.id })
        }
        val ipv6Only = listOf(ResolverProfile("ipv6", "IPv6-only", checkNotNull(parseAddress("2606:4700::123")), DnsProtocol.UDP))
        assertEquals(config, config.toggleService(ipv6Only))
        val advanced = resolver.take(2).map { it.id }.toSet()
        val picked = config.copy(dns = advanced)
        assertEquals(advanced, picked.resolveDns(catalogues).map { it.id }.toSet())
        assertTrue(picked.toggleService(resolver).dns.isEmpty())
        val expectedCounts = mapOf("114dns" to 2, "baidu" to 4, "hinet" to 6, "cloudflare" to 8, "dnspod" to 8)
        assertEquals(expectedCounts, catalogues.activeProfiles.mapKeys { it.key.id }.mapValues { it.value.size }
            .filterKeys { it in expectedCounts })
        assertTrue(catalogues.activeProfiles.values.flatten().filter { it.resolver == "dnspod" && it.endpoint != null }
            .all { it.address == null && it.tlsHostname in setOf("doh.pub", "dot.pub") })
    }

    @Test fun setupCountsServicesSeparatelyFromAdvancedProfiles() {
        val config = resolver.fold(BenchmarkConfiguration()) { selection, item ->
            selection.toggleDns(item.id)
        }
        assertTrue(config.resolveDns(catalogues).size > 2)
        assertEquals(listOf(CurrentNetworkDns, profile), config.selectedDnsServices(catalogues))
        assertEquals(listOf(CurrentNetworkDns), config.selectedDnsServices(null))
        assertEquals(listOf(profile), config.toggleDns(CurrentNetworkDns.id).selectedDnsServices(catalogues))
        assertTrue(BenchmarkConfiguration(dns = emptySet()).selectedDnsServices(catalogues).isEmpty())
    }

    @Test fun advancedDnsKeepsTheInvokingPickerInTheBackStack() {
        for (parent in listOf(BenchmarkPageId.DNS, BenchmarkPageId.ADVANCED)) {
            val session = BenchmarkSession(BenchmarkConfiguration())
            session.open(parent)
            session.open(BenchmarkPageId.PROFILES)
            session.configuration = session.configuration.toggleDns(profile.id)
            session.parent()

            assertEquals(parent, session.page)
            assertEquals(listOf(CurrentNetworkDns, profile), session.configuration.selectedDnsServices(catalogues))
        }
    }

    @Test fun reviewingAPlanKeepsTheExistingConfigurationUntilExplicitUse() {
        val ordinary = BenchmarkConfiguration(rounds = 3)
        val session = BenchmarkSession(ordinary)
        val original = MeasurementPlan(catalogues.programmeCatalogue.programmes.first().id, AssetSelection(),
            listOf(ResolverGroup("control", listOf(profile.id))), listOf(profile.id),
            BenchmarkSettings(BenchmarkMode.STANDARD))
        val candidate = original.resolve(catalogues)
        session.open(BenchmarkPageId.ADVANCED)
        session.open(BenchmarkPageId.QUALITY)
        session.open(BenchmarkPageId.PLANS)
        session.previewPlan(candidate)
        assertEquals(BenchmarkPageId.PLAN_SUMMARY, session.page)
        assertEquals(candidate, session.pendingPlan)
        assertNull(session.plan)
        session.parent()
        assertEquals(BenchmarkPageId.PLANS, session.page)
        assertNull(session.pendingPlan)
        assertNull(session.plan)
        session.parent()
        assertEquals(BenchmarkPageId.QUALITY, session.page)

        session.open(BenchmarkPageId.PLANS)
        session.previewPlan(candidate)
        session.usePendingPlan()
        assertEquals(BenchmarkPageId.CONFIGURATION, session.page)
        assertEquals(candidate, session.plan)
        assertNull(session.pendingPlan)
        assertEquals(ordinary, session.configuration)

        session.open(BenchmarkPageId.PLANS)
        val replacement = original.copy(settings = original.settings.copy(rounds = 2)).resolve(catalogues)
        session.previewPlan(replacement)
        assertEquals(candidate, session.plan)
        session.parent()
        session.usePendingPlan()
        assertEquals(candidate, session.plan)
        assertNull(session.pendingPlan)
    }

    @Test fun controlledPlansKeepSeparateSettingsGroupsAndMediaFamilies() {
        val hinet = catalogues.profiles.single { it.id == "hinet/udp/4" }
        val settings = BenchmarkSettings(BenchmarkMode.STANDARD, families = listOf(4, 6))
        val plan = MeasurementPlan(programme.id, AssetSelection(sequences = listOf(21)),
            listOf(ResolverGroup("control", listOf(profile.id)), ResolverGroup("test", listOf(profile.id, hinet.id))),
            listOf(profile.id), settings)
        val result = runMeasurementPlan(FixtureTransport(), plan.resolve(catalogues.withLegacyFixtureProgramme()), ProbeControl())
        assertEquals(settings, result.settings)
        assertEquals(plan.limits.maxRequests, result.budget.maxRequests)
        val comparisons = result.comparisons()
        assertEquals(listOf("control" to 4, "control" to 6, "test" to 4, "test" to 6),
            comparisons.map { it.group to it.family })
        assertEquals(1, comparisons.first().rankedCount)
        val tied = comparisons.first { it.group == "test" }
        assertTrue(tied.tiedFirst)
        assertNull(tied.bestProfile)
        assertTrue(tied.rows.all { it.provisional })
        assertEquals(ExecutionPolicy.Ordinary, BenchmarkConfiguration().settings().execution)
    }

    @Test fun quickShowsRangeCompletionAndNoTimelinessOrDeliveryRatio() {
        val quick = BenchmarkSettings(BenchmarkMode.QUICK, quickRange = 4)
        val result = runBenchmark(FixtureTransport(), programme, AssetSelection(sequences = listOf(21)),
            listOf(profile), quick, ProbeControl())
        val comparison = result.comparisons().single()
        val row = comparison.rows.single()
        assertEquals(BenchmarkMode.QUICK, comparison.mode)
        assertEquals(1.0, row.successRate)
        assertNull(row.onTimeRate)
        assertNull(row.roundMedianDeliveryRatio.median)
        assertTrue(row.provisional)
    }

    @Test fun comparesWithCurrentNetworkDnsOnlyWithinComparableWindows() {
        val fixture = FixtureTransport()
        val transport = object : BenchmarkTransport by fixture {
            override fun platformDns(
                host: String, recordType: DnsRecordType?, timeoutMs: Int, control: ProbeControl, begin: () -> Boolean,
            ): PlatformDnsResult {
                assertTrue(begin())
                return PlatformDnsResult(DnsStatus.ANSWERED, listOf(ipv4(17, 253, 117, 135)))
            }
        }
        val result = runBenchmark(transport, programme, AssetSelection(sequences = listOf(21)), listOf(CurrentNetworkDns, profile),
            BenchmarkConfiguration().settings(), ProbeControl())
        val comparison = result.comparisons().single()
        val candidate = comparison.rows.single { it.profile == profile.id }
        val current = comparison.rows.single { it.profile == CurrentNetworkDns.id }
        assertEquals(ComparisonDifference(0.0, 0.0, 0.0), comparison.difference(candidate))
        assertNull(comparison.difference(current))
        val missingSpeed = candidate.copy(endToEndMbps = candidate.endToEndMbps.copy(median = null))
        assertNull(comparison.difference(missingSpeed)?.mbps)
        assertNotNull(comparison.difference(missingSpeed)?.successPoints)
        assertEquals(ComparisonDifference(-100.0, -100.0, null),
            comparison.difference(missingSpeed.copy(rank = null, onTimeRate = 0.0, successRate = 0.0)))
        assertNull(comparison.difference(candidate.copy(comparisonRounds = 0)))
        assertNull(comparison.copy(rows = listOf(candidate, current.copy(comparisonRounds = 0))).difference(candidate))
        assertNull(comparison.copy(rows = listOf(candidate)).difference(candidate))
        assertNull(comparison.difference(missingSpeed.copy(onTimeRate = null, successRate = null)))
    }

    @Test fun standardSummaryUsesTheEngineLeaderAndAComparableCurrentDnsBaseline() {
        val fixture = FixtureTransport()
        val baselinePeer = ipv4(199, 232, 163, 6)
        val transport = object : BenchmarkTransport by fixture {
            override fun platformDns(
                host: String, recordType: DnsRecordType?, timeoutMs: Int, control: ProbeControl, begin: () -> Boolean,
            ): PlatformDnsResult {
                assertTrue(begin())
                return PlatformDnsResult(DnsStatus.ANSWERED, listOf(baselinePeer))
            }

            override fun http(task: HttpTask, limit: Long, timeoutMs: Int, control: ProbeControl, receive: (Int) -> Unit): HttpReply {
                val reply = fixture.http(task, limit, timeoutMs, control, receive)
                return if (task.kind == "segment" && task.target == baselinePeer) {
                    HttpReply(reply.transfer.copy(totalSeconds = 6.0), reply.body)
                } else reply
            }
        }
        val result = runBenchmark(transport, programme, AssetSelection(sequences = listOf(21)),
            listOf(CurrentNetworkDns, profile), BenchmarkConfiguration().settings(), ProbeControl())
        val comparison = result.comparisons().single()
        val leader = comparison.leaders.single()
        assertEquals(listOf(profile.id, CurrentNetworkDns.id), comparison.rows.map { it.profile })
        assertTrue(leader.provisional)
        assertEquals(100.0, comparison.difference(leader)?.onTimePoints)
        assertEquals(0.0, comparison.difference(leader)?.successPoints)
        assertTrue(requireNotNull(comparison.difference(leader)?.mbps) > 0)
    }

    @Test fun ringUsesOnlyTheValidatedCurrentFamilyRoundWork() {
        val updates = mutableListOf<BenchmarkProgress>()
        runBenchmark(FixtureTransport(), programme, AssetSelection(sequences = listOf(21)), listOf(profile),
            BenchmarkConfiguration().settings(), ProbeControl(), progress = updates::add)
        for (stage in BenchmarkStage.entries.filter { it != BenchmarkStage.MEDIA }) {
            val events = updates.filter { it.stage == stage }
            assertTrue(events.isNotEmpty())
            assertTrue(events.all { it.determinateWork() == null })
        }
        val first = updates.first { it.determinateWork() != null }
        val work = requireNotNull(first.determinateWork())
        assertEquals(1, work.round)
        assertEquals(4, work.family)
        assertEquals(0, work.completed)
        assertEquals(1, work.total)
        assertEquals(1, updates.mapNotNull { it.determinateWork() }.last().completed)
        assertNull(first.copy(media = work.copy(total = 0)).determinateWork())
        assertNull(first.copy(media = work.copy(completed = 2)).determinateWork())
        assertNull(first.copy(stage = BenchmarkStage.RESULTS).determinateWork())
    }

    @Test fun preservesDeferredFailedAndInterruptedEvidenceWithUnknownSpeed() {
        val settings = BenchmarkSettings(BenchmarkMode.STANDARD, execution =
            controlledDefaults(BenchmarkMode.STANDARD).copy(maxRequests = 4))
        val deferred = runBenchmark(FixtureTransport(), programme, AssetSelection(sequences = listOf(21)),
            listOf(profile), settings, ProbeControl()).comparisons().single()
        assertEquals(RoundStatus.DEFERRED_BUDGET, deferred.rounds.single().status)
        assertTrue(deferred.incomplete)
        for (fault in listOf(BodyFault.TIMEOUT, BodyFault.CANCELLED)) {
            val fixture = FixtureTransport().apply { this.fault = fault }
            val result = runBenchmark(fixture, programme, AssetSelection(sequences = listOf(21)),
                listOf(profile), BenchmarkConfiguration().settings(), ProbeControl())
            val comparison = result.comparisons().single()
            assertEquals(0, comparison.rankedCount)
            assertTrue(comparison.leaders.isEmpty())
            assertNull(comparison.rows.single().endToEndMbps.median)
            assertEquals(3L, comparison.rounds.single().samples.single().transfer.bytes)
            assertEquals(fault == BodyFault.CANCELLED, result.stopped != null)
        }
    }

    @Test fun backConfirmsCancellationAndDetailsReturnToResults() {
        val session = BenchmarkSession(BenchmarkConfiguration())
        assertEquals(BenchmarkBack.ANDROID, session.page.backAction())
        session.open(BenchmarkPageId.ADVANCED)
        session.open(BenchmarkPageId.DNS)
        assertEquals(BenchmarkBack.PARENT, session.page.backAction())
        session.parent()
        assertEquals(BenchmarkPageId.ADVANCED, session.page)
        session.running()
        assertEquals(BenchmarkBack.CONFIRM_CANCEL, session.page.backAction())
        assertEquals(BenchmarkBack.CONFIGURATION, BenchmarkPageId.RESULTS.backAction())
        assertEquals(BenchmarkBack.PARENT, BenchmarkPageId.DETAILS.backAction())
        assertEquals(BenchmarkBack.PARENT, BenchmarkPageId.TECHNICAL.backAction())
    }

    @Test fun advancedDnsReturnsToItsActualEntry() {
        for (entry in listOf(BenchmarkPageId.DNS, BenchmarkPageId.ADVANCED)) {
            val session = BenchmarkSession(BenchmarkConfiguration())
            session.open(entry)
            session.open(BenchmarkPageId.PROFILES)
            assertEquals(BenchmarkBack.PARENT, session.page.backAction())
            session.parent()
            assertEquals(entry, session.page)
            session.parent()
            assertEquals(BenchmarkPageId.CONFIGURATION, session.page)
        }
    }

    @Test fun screenWakeClosesOnceAndPreservesAnExistingWindowRequest() {
        val changes = mutableListOf<Boolean>()
        val wake = BenchmarkScreenWake(false, { changes.add(true) }, { changes.add(false) })
        assertEquals(listOf(true), changes)
        wake.close()
        wake.close()
        BenchmarkScreenWake(true, { error("Already awake.") }, { error("Preserve the existing flag.") }).close()
        assertEquals(listOf(true, false), changes)
    }

    @Test fun numbersUseDecimalUnitsAndKeepUnknownValuesSeparate() {
        assertEquals(DecimalAmount(999.0, "B"), decimalBytes(999))
        assertEquals(DecimalAmount(1.024, "KB"), decimalBytes(1_024))
        assertEquals(DecimalAmount(1.048576, "MB"), decimalBytes(1_048_576))
        assertEquals(DecimalAmount(1.5, "GB"), decimalBytes(1_500_000_000))
        for (locale in listOf(Locale.UK, Locale.SIMPLIFIED_CHINESE)) {
            val format = BenchmarkNumbers(locale)
            assertEquals("1.05 MB", format.bytes(1_048_576))
            assertEquals("35.501", format.seconds(35_501))
            assertEquals("12.5%", format.percent(0.125))
            assertEquals("+2.5", format.signed(2.5))
        }
    }
}
