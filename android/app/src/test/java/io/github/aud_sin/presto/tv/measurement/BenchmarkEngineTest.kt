package io.github.aud_sin.presto.tv.measurement

import io.github.aud_sin.presto.tv.BuildConfig
import io.github.aud_sin.presto.tv.network.ProbeControl
import io.github.aud_sin.presto.tv.network.StopKind
import io.github.aud_sin.presto.tv.network.DNS_MEDIA_TYPE
import io.github.aud_sin.presto.tv.network.awaitPlatformDns
import io.github.aud_sin.presto.tv.network.ipv4
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.xbill.DNS.AAAARecord
import org.xbill.DNS.ARecord
import org.xbill.DNS.DClass
import org.xbill.DNS.Flags
import org.xbill.DNS.Message
import org.xbill.DNS.Section
import org.xbill.DNS.Type

class BenchmarkEngineTest {
    @get:Rule val directory = TemporaryFolder()
    private val programme = Programme("show.fixture", "Fixture programme")
    private val profiles = listOf(
        ResolverProfile("chongqing", "Chongqing Telecom", ipv4(61, 128, 128, 68), DnsProtocol.UDP),
        ResolverProfile("hinet", "Chunghwa Telecom", ipv4(168, 95, 1, 1), DnsProtocol.UDP),
    )
    private val standard = BenchmarkSettings(BenchmarkMode.STANDARD)
    private val standardLimits = checkNotNull(standard.controlled)
    private val ordinary = BenchmarkSettings(BenchmarkMode.STANDARD, execution = ExecutionPolicy.Ordinary)
    private val quick = BenchmarkSettings(BenchmarkMode.QUICK, quickRange = 4)

    private fun run(
        transport: BenchmarkTransport,
        settings: BenchmarkSettings = standard,
        sequences: List<Long> = listOf(21L),
        control: ProbeControl = ProbeControl(),
        selectedProfiles: List<DnsSelection> = profiles,
        ledger: BudgetLedger? = null,
    ): BenchmarkResult = runBenchmark(transport, programme,
        AssetSelection(preview = "preview.fixture", variant = "video.fixture", sequences = sequences),
        selectedProfiles, settings, control, ledger)

    @Test fun automaticFindsTheFirstCompatibleProgrammeAndKeepsItForLaterRounds() {
        val fixture = FixtureTransport()
        val entries = listOf(Programme("missing.fixture", "Missing"), programme, Programme("unused.fixture", "Unused"))
        val catalogues = Catalogues(DnsCatalogue(1, emptyList()),
            fixtureProgrammeCatalogue(entries.reversed(), entries.map { it.id }))
        val progress = mutableListOf<BenchmarkProgress>()
        val result = runAutomaticBenchmark(fixture, catalogues, AssetSelection(), profiles,
            ordinary.copy(rounds = 2), ProbeControl(), progress::add)
        assertEquals(listOf("missing.fixture", programme.id, programme.id),
            fixture.http.filter { it.kind == "catalogue" }.map { it.url.pathSegments.last() })
        assertEquals(listOf(programme, programme), result.rounds.map { it.asset?.programme })
        assertEquals("preview.fixture", result.previewChoices.single().id)
        assertEquals(listOf(BenchmarkStage.DISCOVERY, BenchmarkStage.DNS, BenchmarkStage.SCHEDULING,
            BenchmarkStage.MEDIA, BenchmarkStage.RESULTS), progress.map { it.stage }.distinct())
        val physical = progress.firstNotNullOf { it.media }
        assertEquals(listOf(1, 2), progress.mapNotNull { it.media?.round }.distinct())
        assertEquals(0, physical.completed)
        assertEquals(1, physical.total)
        assertEquals(2, physical.job?.profiles?.size)
        assertEquals(result.budget, progress.last().budget)
        assertTrue(progress.all { "://" !in it.step })
    }

    @Test fun automaticDiscoveryBoundsFailedProgrammesAndDoesNotRetryTheEntireCatalogue() {
        val fixture = FixtureTransport()
        val entries = (1..6).map { Programme("absent-$it.fixture", "Fixture $it") }
        val priorities = entries.take(3).map { it.id }
        val catalogues = Catalogues(DnsCatalogue(1, emptyList()), fixtureProgrammeCatalogue(entries.reversed(), priorities))
        val result = runAutomaticBenchmark(fixture, catalogues, AssetSelection(), profiles,
            ordinary.copy(rounds = 3), ProbeControl())
        assertEquals(priorities, fixture.http.map { it.url.pathSegments.last() })
        assertEquals(RoundStatus.DISCOVERY_FAILED, result.rounds.single().status)
        assertEquals(result.discovery.sumOf { it.transfer.bytes }, result.budget.bytesReceived)
        assertTrue(fixture.dns.isEmpty())
    }

    @Test fun automaticDiscoveryStopsBetweenProgrammesAndKeepsAnInterruptedRound() {
        val fixture = FixtureTransport()
        val control = ProbeControl()
        val transport = object : BenchmarkTransport by fixture {
            override fun http(task: HttpTask, limit: Long, timeoutMs: Int, control: ProbeControl, receive: (Int) -> Unit): HttpReply =
                fixture.http(task, limit, timeoutMs, control, receive).also { control.stop("Cancelled by the user.") }
        }
        val entries = listOf(Programme("absent.fixture", "Missing"), programme)
        val catalogues = Catalogues(DnsCatalogue(1, emptyList()), fixtureProgrammeCatalogue(entries, entries.map { it.id }))
        val result = runAutomaticBenchmark(transport, catalogues, AssetSelection(), profiles,
            ordinary, control)
        assertEquals("absent.fixture", fixture.http.single().url.pathSegments.last())
        assertEquals(RoundStatus.INTERRUPTED, result.rounds.single().status)
        assertEquals(StopKind.CANCELLED, result.stopped?.kind)
        assertTrue(result.budget.bytesReceived > 0)
    }

    @Test fun automaticDiscoveryBoundsPreviewAttemptsEvenWithAnUnmatchedRendition() {
        val fallback = FixtureTransport()
        val transport = object : BenchmarkTransport by fallback {
            override fun http(task: HttpTask, limit: Long, timeoutMs: Int, control: ProbeControl, receive: (Int) -> Unit): HttpReply {
                if (task.kind != "catalogue") return fallback.http(task, limit, timeoutMs, control, receive)
                val catalogue = JSONObject(fixture("catalogue.json"))
                val shelf = catalogue.getJSONObject("data").getJSONObject("canvas").getJSONArray("shelves")
                    .objects().single { it.getString("id") == "uts.col.Trailers.${programme.id}" }
                val previews = shelf.getJSONArray("items")
                val template = previews.objects().first { it.optString("id") == "preview.fixture" }
                for (number in 1..12) previews.put(JSONObject(template.toString()).put("id", "preview.fixture.$number"))
                val body = catalogue.toString().encodeToByteArray()
                receive(body.size)
                return HttpReply(Transfer(task.url.host, Outcome.COMPLETE, route = SocketEvidence("fixture"),
                    bytes = body.size.toLong()), body)
            }
        }
        val catalogues = Catalogues(DnsCatalogue(1, emptyList()), fixtureProgrammeCatalogue(listOf(programme), listOf(programme.id)))
        val result = runAutomaticBenchmark(transport, catalogues,
            AssetSelection(resolution = 1 to 1), profiles, ordinary, ProbeControl())
        assertEquals(8, fallback.http.count { it.kind == "master_playlist" })
        assertEquals(8, result.previewChoices.size)
        assertEquals(RoundStatus.DISCOVERY_FAILED, result.rounds.single().status)
        assertTrue(fallback.dns.isEmpty())
    }

    @Test fun progressPublishesAccountedBodyBytesBeforeAnInterruptedDownloadReturns() {
        val fixture = FixtureTransport().apply { fault = BodyFault.CANCELLED }
        val updates = mutableListOf<BenchmarkProgress>()
        val transport = object : BenchmarkTransport by fixture {
            override fun http(task: HttpTask, limit: Long, timeoutMs: Int, control: ProbeControl, receive: (Int) -> Unit): HttpReply {
                if (task.kind == "segment") Thread.sleep(275)
                return fixture.http(task, limit, timeoutMs, control, receive).also {
                    if (task.kind == "segment") {
                        val bodyUpdate = updates.last()
                        assertEquals(BenchmarkStage.MEDIA, bodyUpdate.stage)
                        assertEquals(0, bodyUpdate.media?.completed)
                        assertEquals(updates.first { update -> update.stage == BenchmarkStage.MEDIA }.budget.bytesReceived + 3,
                            bodyUpdate.budget.bytesReceived)
                    }
                }
            }
        }
        val result = runBenchmark(transport, programme, AssetSelection(sequences = listOf(21L)), profiles,
            ordinary, ProbeControl(), progress = updates::add)
        assertEquals(BenchmarkStage.RESULTS, updates.last().stage)
        assertEquals(result.budget, updates.last().budget)
        assertEquals(RoundStatus.INTERRUPTED, result.rounds.single().status)
        assertEquals(3L, result.rounds.single().samples.single().transfer.bytes)
    }

    @Test fun ordinaryCompletesAWholeSegmentPastBothOldAggregateLimits() {
        val peer = ipv4(17, 253, 117, 135)
        val platform = PlatformFixture(typed = true) { PlatformDnsResult(DnsStatus.ANSWERED, listOf(peer)) }
        val udp = (1..23).map { ResolverProfile("fixture-$it", "Fixture", peer, DnsProtocol.UDP) }
        val doh = ResolverProfile("fixture-doh", "Fixture", peer, DnsProtocol.DOH, "https://dns.example/dns-query")
        val segments = mutableListOf<HttpTask>()
        val bodySize = 81 * MIB
        val transport = object : BenchmarkTransport by platform {
            override fun http(task: HttpTask, limit: Long, timeoutMs: Int, control: ProbeControl, receive: (Int) -> Unit): HttpReply {
                assertEquals(if (task.kind == "dns_doh") 3_000 else 15_000, timeoutMs)
                if (task.kind != "segment") {
                    assertEquals(if (task.kind == "dns_doh") 65_535L else DISCOVERY_LIMIT, limit)
                    return platform.http(task, limit, timeoutMs, control, receive)
                }
                segments += task
                assertEquals(128 * MIB, limit)
                return syntheticMedia(task, limit, bodySize, receive)
            }
        }
        val selections = udp + doh + CurrentNetworkDns
        val result = run(transport, ordinary, selectedProfiles = selections)
        val round = result.rounds.single()
        assertEquals(RoundStatus.FINISHED, round.status)
        assertNull(round.admission)
        assertNull(round.allowance)
        assertEquals(peer, segments.single().target)
        assertEquals(selections.map { it.id }.sorted(), round.samples.single().job.profiles)
        assertTrue(round.samples.single().segments.single().onTime == true)
        val budget = result.budget
        assertEquals(29, budget.requestsUsed)
        assertTrue(budget.requestsUsed > standardLimits.maxRequests && budget.bytesReceived > standardLimits.maxBytes)
        assertEquals(1, budget.attempts["dns_platform"])
        assertEquals(1, budget.attempts["dns_doh"])
        assertTrue(budget.bytesReceived > bodySize + result.discovery.sumOf { it.transfer.bytes })
        assertTrue(result.groupRankings.getValue(DEFAULT_GROUP).getValue(4).all { it.rank == 1 && it.provisional })

        val report = result.report(BuildConfig.VERSION_NAME)
        val settings = report.getJSONObject("settings")
        assertEquals("ordinary", settings.getString("execution_policy"))
        assertTrue(listOf("max_bytes", "max_requests", "run_timeout_s").all { settings.hasNull(it) })
        assertTrue(report.hasNull("measurement_plan"))
        assertEquals(128 * MIB, settings.getLong("max_segment_bytes"))
        assertEquals(15.0, settings.getDouble("request_timeout_s"), 0.0)
        assertEquals(3.0, settings.getDouble("dns_timeout_s"), 0.0)
        val usage = report.getJSONObject("budget")
        assertTrue(usage.hasNull("max_bytes") && usage.hasNull("max_requests") && !usage.has("shared"))
        val output = report.getJSONArray("rounds").getJSONObject(0)
        assertEquals(0, output.getJSONArray("budget_cut_families").length())
        val schedule = output.getJSONArray("admission").getJSONObject(0)
        assertEquals("finished", schedule.getString("status"))
        assertTrue(listOf("available_bytes", "available_requests", "required_bytes", "required_requests")
            .all { schedule.hasNull(it) })
        assertEquals(1, schedule.getJSONArray("jobs").length())

        val controlled = run(platform, selectedProfiles = selections)
        assertEquals(RoundStatus.DEFERRED_BUDGET, controlled.rounds.single().status)
        assertEquals(standardLimits.maxRequests, controlled.budget.requestsUsed)
    }

    @Test fun ordinaryObjectCapRetainsOverLimitBytesAndAcceptsAnExactlySizedObject() {
        for (extra in 0L..1L) {
            val fixture = FixtureTransport()
            val transport = object : BenchmarkTransport by fixture {
                override fun http(task: HttpTask, limit: Long, timeoutMs: Int, control: ProbeControl, receive: (Int) -> Unit): HttpReply =
                    if (task.kind == "segment") syntheticMedia(task, limit, 128 * MIB + extra, receive)
                    else fixture.http(task, limit, timeoutMs, control, receive)
            }
            val result = run(transport, ordinary)
            val round = result.rounds.single()
            val sample = round.samples.single()
            assertEquals(RoundStatus.FINISHED, round.status)
            assertEquals(if (extra == 0L) Outcome.COMPLETE else Outcome.PAYLOAD_LIMIT, sample.transfer.outcome)
            assertEquals(128 * MIB, sample.transfer.bytes)
            assertEquals(128 * MIB + extra, sample.transfer.expectedBytes)
            assertEquals(extra == 0L, sample.segments.single().onTime)
            assertEquals(sample.transfer.bytes + result.discovery.sumOf { it.transfer.bytes }, result.budget.bytesReceived)
        }
    }

    @Test fun ordinaryHasNoWholeRunTimerAndStillHonoursCancellationAndAttemptFailures() {
        val fixture = FixtureTransport()
        val transport = object : BenchmarkTransport by fixture {
            override fun http(task: HttpTask, limit: Long, timeoutMs: Int, control: ProbeControl, receive: (Int) -> Unit): HttpReply {
                if (task.kind == "segment") {
                    val wake = CountDownLatch(1)
                    control.during(wake::countDown) { wake.await(350, TimeUnit.MILLISECONDS) }
                }
                return fixture.http(task, limit, timeoutMs, control, receive)
            }
        }
        assertEquals(RoundStatus.FINISHED, run(transport, ordinary).rounds.single().status)
        val bounded = run(transport, standard.copy(execution = standardLimits.copy(runTimeoutMs = 100)))
        assertEquals(StopKind.DEADLINE, bounded.stopped?.kind)
        assertTrue(bounded.rounds.none { it.comparable })

        for ((fault, outcome) in listOf(BodyFault.TIMEOUT to Outcome.TIMEOUT, BodyFault.CANCELLED to Outcome.INTERRUPTED)) {
            val result = run(FixtureTransport().apply { this.fault = fault }, ordinary)
            val round = result.rounds.single()
            assertEquals(outcome, round.samples.single().transfer.outcome)
            assertEquals(3L, round.samples.single().transfer.bytes)
            assertEquals(outcome != Outcome.INTERRUPTED, round.comparable)
            assertTrue(result.groupRankings.getValue(DEFAULT_GROUP).getValue(4).all { it.rank == null })
        }
    }

    private fun syntheticMedia(task: HttpTask, limit: Long, expected: Long, receive: (Int) -> Unit): HttpReply {
        assertFalse(task.keepBody)
        assertNull(task.span)
        val payload = HttpPayload(task, limit, receive)
        val stream = object : InputStream() {
            override fun read(): Int = error("Media uses bulk reads.")
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int = length
        }
        val outcome = payload.read(200, mapOf("content-length" to listOf(expected.toString())), { stream })
        assertTrue(payload.body().isEmpty())
        return HttpReply(Transfer(task.url.host, outcome, payload.detail,
            SocketEvidence("bound_fixture_network", verifiedBinding = true),
            status = 200, bytes = payload.bytes, expectedBytes = payload.expectedBytes, tlsVerified = true, totalSeconds = 2.0))
    }

    @Test fun sharesOneDualStackPlatformCallAndTheSamePinnedJobsWithExplicitDns() {
        val v4 = ipv4(17, 253, 117, 135)
        val v6 = checkNotNull(parseAddress("2606:4700::2"))
        val transport = PlatformFixture { PlatformDnsResult(DnsStatus.ANSWERED, listOf(v6, v4, v4, v6, ipv4(127, 0, 0, 1))) }
        val settings = BenchmarkSettings(BenchmarkMode.STANDARD, families = listOf(4, 6), order = CandidateOrder.LISTED)
        val result = TestLedgerDatabase(directory.newFile()).use { database ->
            val ledger = BudgetLedger(database)
            ledger.initialise(standardLimits.maxBytes, 8)
            run(transport, settings, selectedProfiles = listOf(CurrentNetworkDns, profiles.first()), ledger = ledger)
        }
        assertEquals(listOf<DnsRecordType?>(null), transport.calls)
        assertEquals(listOf(4, 6), result.rounds.map { it.family })
        assertEquals(listOf(v4, v6), transport.fixture.http.filter { it.kind == "segment" }.map { it.target })
        for (round in result.rounds) {
            assertEquals(listOf(profiles.first().id, CurrentNetworkDns.id), round.samples.single().job.profiles)
            assertEquals(listOf(1, 1), result.groupRankings.getValue(DEFAULT_GROUP).getValue(round.family).map { it.rank })
        }
        val families = result.groupRankings.getValue(DEFAULT_GROUP).values
        assertEquals(1, families.sumOf { rows ->
            rows.single { it.profile == CurrentNetworkDns.id }.dns.attemptOutcomes.values.sum()
        })
        assertEquals(mapOf("catalogue" to 1, "master_playlist" to 1, "media_playlist" to 1,
            "dns_platform" to 1, "dns_udp" to 2, "segment" to 2), result.budget.attempts)
        assertEquals(8, result.budget.shared?.requestsUsed)
        assertEquals(0L, result.budget.shared?.uncertainBytes)
        assertEquals(result.discovery.sumOf { it.transfer.bytes } + 16, result.budget.bytesReceived)
        assertEquals(result.budget.bytesReceived, result.budget.shared?.confirmedBytes)

        val report = result.exportFixture("platform-mixed")
        assertTrue(report.hasNull("measurement_plan"))
        val profile = report.getJSONArray("resolver_profiles").getJSONObject(0)
        assertEquals(CurrentNetworkDns.id, profile.getString("id"))
        assertTrue(listOf("transport", "address", "endpoint").all { profile.hasNull(it) })
        val lookup = report.getJSONArray("rounds").getJSONObject(0).getJSONArray("dns").getJSONObject(0)
        assertTrue(lookup.hasNull("record_type"))
        assertEquals(listOf(v4.hostAddress, v6.hostAddress), lookup.getJSONArray("addresses").strings())
        val attempt = lookup.getJSONArray("attempts").objects().single()
        assertEquals(0L, attempt.getLong("bytes_received"))
        assertEquals(0, attempt.getJSONArray("records").length())
        assertFalse(attempt.has("cache_hit"))
        assertTrue(listOf("transport", "record_type", "rcode", "tls_verified").all { attempt.hasNull(it) })
        val route = attempt.getJSONObject("route")
        assertEquals(transport.measurementRoute, route.getString("android_route"))
        assertTrue(listOf("peer_ip", "peer_port", "target_ip", "target_port", "source_ip").all { route.hasNull(it) })
        assertEquals(2, report.getJSONObject("dns_summary").getJSONArray("shared_nodes").length())
    }

    @Test fun testsTypedPlatformQuestionsIndependentlyOfMediaFamily() {
        val v4 = ipv4(17, 253, 117, 135)
        val v6 = checkNotNull(parseAddress("2606:4700::2"))
        val transport = PlatformFixture(typed = true) { type ->
            PlatformDnsResult(DnsStatus.ANSWERED, listOf(if (type == DnsRecordType.A) v4 else v6))
        }
        val settings = quick.copy(families = listOf(6), recordTypes = listOf(DnsRecordType.A, DnsRecordType.AAAA))
        val result = run(transport, settings, selectedProfiles = listOf(CurrentNetworkDns))
        assertEquals(settings.recordTypes, transport.calls)
        assertEquals(settings.recordTypes, result.rounds.single().dns.map { it.recordType })
        assertEquals(listOf(v6), transport.fixture.http.filter { it.kind == "segment" }.map { it.target })
        assertEquals(2, result.budget.attempts["dns_platform"])
        assertNull(result.groupRankings.getValue(DEFAULT_GROUP).getValue(6).single().onTimeRate)
        result.exportFixture("platform-only")
    }

    @Test fun keepsUnrequestedLegacyAddressesInEvidenceAndSortsTheEligiblePeers() {
        val first = ipv4(17, 253, 117, 135)
        val second = ipv4(199, 232, 163, 6)
        val v6 = checkNotNull(parseAddress("2606:4700::2"))
        val transport = PlatformFixture { PlatformDnsResult(DnsStatus.ANSWERED, listOf(second, v6, first, second)) }
        val result = run(transport, quick.copy(order = CandidateOrder.LISTED), selectedProfiles = listOf(CurrentNetworkDns))
        assertEquals(listOf(first.hostAddress, second.hostAddress, v6.hostAddress), result.rounds.single().dns.single().addresses)
        assertEquals(listOf(first, second), transport.fixture.http.filter { it.kind == "segment" }.map { it.target })
        assertEquals(1, result.budget.attempts["dns_platform"])
    }

    @Test fun keepsEmptyUnusableAndFailedPlatformLookupsInComparableRounds() {
        val cases = listOf(
            PlatformDnsResult(DnsStatus.ANSWERED) to DnsStatus.NO_DATA,
            PlatformDnsResult(DnsStatus.ANSWERED, listOf(ipv4(198, 18, 0, 1))) to DnsStatus.ANOMALOUS_ANSWER,
            PlatformDnsResult(DnsStatus.DNS_ERROR) to DnsStatus.DNS_ERROR,
            PlatformDnsResult(DnsStatus.TIMEOUT) to DnsStatus.TIMEOUT,
        )
        for ((response, status) in cases) {
            val transport = PlatformFixture { response }
            val result = run(transport, selectedProfiles = listOf(CurrentNetworkDns, profiles.first()))
            val lookup = result.rounds.single().dns.single { it.profile == CurrentNetworkDns.id }
            assertEquals(status, lookup.status)
            assertTrue(lookup.addresses.isEmpty())
            val rows = result.groupRankings.getValue(DEFAULT_GROUP).getValue(4).associateBy { it.profile }
            assertEquals(1, rows.getValue(profiles.first().id).rank)
            val row = rows.getValue(CurrentNetworkDns.id)
            assertEquals(1, row.comparisonRounds)
            assertEquals(0.0, row.onTimeRate)
            assertNull(row.rank)
            assertEquals(1, result.budget.attempts["dns_platform"])
        }
    }

    @Test fun budgetCutsBothFamiliesBeforeAnUnaffordableUntypedCall() {
        val transport = PlatformFixture { error("The platform resolver must not be called.") }
        val settings = standard.copy(families = listOf(4, 6), recordTypes = DnsRecordType.entries,
            execution = standardLimits.copy(maxRequests = 3))
        val result = run(transport, settings, selectedProfiles = listOf(CurrentNetworkDns))
        assertTrue(transport.calls.isEmpty())
        assertEquals(3, result.budget.requestsUsed)
        assertTrue(result.rounds.all { it.status == RoundStatus.DEFERRED_BUDGET })
        val round = result.report(BuildConfig.VERSION_NAME).getJSONArray("rounds").getJSONObject(0)
        assertEquals(2, round.getJSONArray("budget_cut_families").length())
        val lookup = round.getJSONArray("dns").getJSONObject(0)
        assertTrue(lookup.getJSONArray("attempts").objects().single().hasNull("started_utc"))
        assertTrue(lookup.hasNull("elapsed_ms"))
    }

    @Test fun cancellingPlatformDnsRetainsItsAttemptAndDiscardsLateAnswersBeforeMedia() {
        for (kind in StopKind.entries) {
            var lateAnswer: (() -> Unit)? = null
            val control = ProbeControl()
            val v4 = ipv4(17, 253, 117, 135)
            val transport = PlatformFixture { error("Use the controlled callback.") }
            transport.submit = { _, complete ->
                lateAnswer = { complete(PlatformDnsResult(DnsStatus.ANSWERED, listOf(v4))) }
                control.stop("Fixture stopped.", kind)
            }
            val result = run(transport, standard.copy(order = CandidateOrder.LISTED), control = control,
                selectedProfiles = listOf(CurrentNetworkDns, profiles.first()))
            checkNotNull(lateAnswer).invoke()
            val round = result.rounds.single()
            assertEquals(kind, result.stopped?.kind)
            assertEquals(RoundStatus.INTERRUPTED, round.status)
            assertEquals(DnsStatus.INTERRUPTED, round.dns.single().status)
            assertTrue(round.dns.single().addresses.isEmpty())
            assertTrue(transport.fixture.http.none { it.kind == "segment" })
            assertEquals(1, result.budget.attempts["dns_platform"])
            assertEquals(1, transport.cancellations)
        }
    }

    @Test fun aRealPlatformWaitTimeoutDoesNotStartMediaForALateAnswer() {
        var lateAnswer: (() -> Unit)? = null
        val transport = PlatformFixture(typed = true) { error("Use the controlled callback.") }
        transport.submit = { _, complete ->
            lateAnswer = { complete(PlatformDnsResult(DnsStatus.ANSWERED, listOf(ipv4(17, 253, 117, 135)))) }
        }
        val result = run(transport, quick.copy(dnsTimeoutMs = 25), selectedProfiles = listOf(CurrentNetworkDns))
        checkNotNull(lateAnswer).invoke()
        assertEquals(DnsStatus.TIMEOUT, result.rounds.single().dns.single().status)
        assertEquals(RoundStatus.NO_ELIGIBLE_ENDPOINTS, result.rounds.single().status)
        assertTrue(transport.fixture.http.none { it.kind == "segment" })
        assertEquals(1, transport.cancellations)
        assertEquals(1, result.budget.attempts["dns_platform"])
        assertEquals(result.discovery.sumOf { it.transfer.bytes }, result.budget.bytesReceived)
    }

    @Test fun discoversAndMeasuresACompleteSegmentOnceForSharedJobs() {
        val transport = FixtureTransport()
        val result = run(transport, sequences = listOf(21, 22))
        val round = result.rounds.single()
        val sample = round.samples.single()
        assertEquals(RoundStatus.FINISHED, round.status)
        assertEquals("preview.fixture", round.asset?.previewId)
        assertEquals("video.fixture", round.asset?.rendition?.stableVariant)
        assertEquals(listOf("catalogue", "master_playlist", "media_playlist", "segment"), transport.http.map { it.kind })
        assertEquals("example=body%2Buri", transport.http.last().url.encodedQuery)
        assertEquals(1, round.jobs.size)
        assertEquals(listOf("chongqing/udp/4", "hinet/udp/4"), sample.job.profiles)
        assertEquals(listOf(21L, 22L), sample.job.sequences)
        assertEquals(8L, sample.transfer.bytes)
        assertEquals(listOf(0.5, 0.4), sample.segments.map { it.downloadToDuration })
        assertTrue(sample.segments.all { it.complete && it.onTime == true })
        assertEquals(0.000032, sample.transfer.e2eMbps!!, 1e-10)
        assertEquals(0.000064, sample.transfer.payloadMbpsAfterHeaders!!, 1e-10)
        assertNull(sample.transfer.payloadMbps)
        assertEquals(6, result.budget.requestsUsed)
        assertEquals(result.discovery.sumOf { it.transfer.bytes } + 8, result.budget.bytesReceived)
        assertEquals("app_default_unverified", result.discovery.first().transfer.route.route)
        assertEquals("bound_fixture_network", sample.transfer.route.route)
        assertEquals("[redacted]", sample.transfer.headers["x-cache"])
        assertEquals("12", sample.transfer.headers["age"])
        assertFalse(result.toString().contains("example="))
        assertFalse(result.toString().contains("body%2Buri"))
    }

    @Test fun usesPortableOrderAndRefreshesDiscoveryAndDnsEveryRound() {
        val transport = FixtureTransport(sharedPeer = false)
        val result = run(transport, standard.copy(rounds = 2, order = CandidateOrder.ALTERNATING))
        assertEquals(2, result.rounds.size)
        assertEquals(6, result.discovery.size)
        assertEquals(listOf("chongqing", "hinet", "hinet", "chongqing"), transport.dns.map { it.first })
        assertEquals(listOf("17.253.117.135", "199.232.163.6"), result.rounds[0].jobs.map { it.address })
        assertEquals(listOf("199.232.163.6", "17.253.117.135"), result.rounds[1].jobs.map { it.address })
    }

    @Test fun defersTheWholeFamilyWhenEitherBudgetCannotFitTheJobs() {
        val configurations = listOf(
            standard.copy(execution = standardLimits.copy(maxBytes = 8_192), objectCap = 4_096, quickRange = 4),
            standard.copy(execution = standardLimits.copy(maxRequests = 6)),
            standard.copy(execution = standardLimits.copy(maxRequests = 4)),
        )
        for (settings in configurations) {
            val transport = FixtureTransport(sharedPeer = false)
            val result = run(transport, settings)
            val round = result.rounds.single()
            assertEquals(RoundStatus.DEFERRED_BUDGET, round.status)
            assertFalse(round.admission!!.admitted)
            assertTrue(round.samples.isEmpty())
            assertEquals(3, transport.http.size)
            assertEquals(2, round.dns.size)
            if (settings.controlled?.maxRequests == 4) assertTrue(round.dns.any { it.status == DnsStatus.BUDGET_LIMITED })
        }
    }

    @Test fun admitsAndRanksEachFamilyInDeterministicOrder() {
        val settings = standard.copy(families = listOf(6, 4), recordTypes = DnsRecordType.entries,
            execution = standardLimits.copy(maxRequests = 9))
        val result = run(FixtureTransport(sharedPeer = false).apply { splitIpv4Only = true }, settings)
        val (ipv6, ipv4) = result.rounds
        assertEquals(listOf(6, 4), result.rounds.map { it.family })
        assertEquals(RoundStatus.FINISHED, ipv6.status)
        assertEquals(1, ipv6.samples.size)
        assertEquals(2, ipv6.samples.single().job.profiles.size)
        assertEquals(RoundStatus.DEFERRED_BUDGET, ipv4.status)
        assertEquals(2, ipv4.jobs.size)
        assertTrue(ipv4.samples.isEmpty())
        val rankings = result.groupRankings.getValue(DEFAULT_GROUP)
        assertTrue(rankings.getValue(6).all { it.rank == 1 })
        assertTrue(rankings.getValue(4).all { it.rank == null })
        val round = result.exportFixture("dual-stack-deferred").getJSONArray("rounds").objects().single()
        assertEquals(6, round.getJSONArray("comparable_families").getInt(0))
        assertEquals(4, round.getJSONArray("budget_cut_families").getInt(0))
        assertEquals(listOf(6, 4), round.getJSONArray("admission").objects().map { it.getInt("family") })
    }

    @Test fun preservesAaaaEvidenceAndSkipsOnlyUnavailableEndpointsAndMediaFamilies() {
        val ipv6Profile = ResolverProfile("fixture", "Fixture", checkNotNull(parseAddress("2606:4700:4700::1111")),
            DnsProtocol.UDP)
        val transport = FixtureTransport().apply { unavailable = setOf(6) }
        val settings = standard.copy(families = listOf(4, 6), recordTypes = listOf(DnsRecordType.AAAA, DnsRecordType.A))
        val result = run(transport, settings, selectedProfiles = listOf(profiles.first(), ipv6Profile))
        assertEquals(listOf(RoundStatus.FINISHED, RoundStatus.INTERFACE_UNAVAILABLE), result.rounds.map { it.status })
        val (ipv4, ipv6) = result.rounds
        assertEquals(listOf(DnsRecordType.AAAA, DnsRecordType.A), transport.questions.map { it.third })
        assertEquals(2, result.budget.attempts["dns_udp"])
        assertTrue(ipv4.dns.any { it.recordType == DnsRecordType.AAAA && it.status == DnsStatus.RESOLVED })
        assertTrue(ipv4.dns.filter { it.profile == ipv6Profile.id }.all { it.status == DnsStatus.NETWORK_UNAVAILABLE })
        assertEquals("No IPv6 route.", ipv6.error)
        assertTrue(ipv6.samples.isEmpty())
        val report = result.report(BuildConfig.VERSION_NAME)
        val round = report.getJSONArray("rounds").objects().single()
        val admission = round.getJSONArray("admission").getJSONObject(1)
        assertEquals("interface_unavailable", admission.getString("status"))
        assertEquals("No IPv6 route.", admission.getString("detail"))
    }

    @Test fun keepsPartialDohBytesAndDoesNotTryAnotherTransport() {
        val profile = ResolverProfile("fixture", "Fixture", ipv4(8, 8, 8, 8), DnsProtocol.DOH,
            "https://resolver.example/dns-query")
        for ((fault, status) in listOf(BodyFault.TIMEOUT to DnsStatus.TIMEOUT,
            BodyFault.CANCELLED to DnsStatus.INTERRUPTED)) {
            val transport = FixtureTransport().apply { dohFault = fault }
            val result = run(transport, selectedProfiles = listOf(profile))
            val round = result.rounds.single()
            val attempt = round.dns.single().attempts.single()
            assertEquals(status, attempt.status)
            assertEquals(3L, attempt.bytes)
            assertEquals(1, result.budget.attempts["dns_doh"])
            assertEquals(result.discovery.sumOf { it.transfer.bytes } + 3, result.budget.bytesReceived)
            assertTrue(transport.questions.isEmpty())
            assertTrue(round.samples.isEmpty())
        }
        val complete = run(FixtureTransport(), selectedProfiles = listOf(profile))
        val cap = complete.discovery.sumOf { it.transfer.bytes } + 3
        val limited = run(FixtureTransport(), standard.copy(execution = standardLimits.copy(maxBytes = cap)),
            selectedProfiles = listOf(profile))
        assertEquals(cap, limited.budget.bytesReceived)
        assertEquals(DnsStatus.BUDGET_LIMITED, limited.rounds.single().dns.single().status)
        assertEquals(RoundStatus.DEFERRED_BUDGET, limited.rounds.single().status)
    }

    @Test fun retainsDnsFailureAndAdmitsOnlyResolvedEndpoints() {
        val transport = FixtureTransport()
        transport.failingResolvers = setOf("hinet")
        val result = run(transport)
        val dns = result.rounds.single().dns.single { it.profile == "hinet/udp/4" }
        assertEquals(DnsStatus.DNS_ERROR, dns.status)
        assertEquals("REFUSED", dns.attempts.single().rcode)
        assertEquals(listOf("chongqing/udp/4"), result.rounds.single().samples.single().job.profiles)
        transport.failingResolvers = setOf("chongqing", "hinet")
        val empty = run(transport).rounds.single()
        assertEquals(RoundStatus.NO_ELIGIBLE_ENDPOINTS, empty.status)
        assertEquals(2, empty.dns.size)
        assertTrue(empty.samples.isEmpty())
    }

    @Test fun distinguishesProvisionalRangesAndCompleteDeclaredRanges() {
        val provisional = run(FixtureTransport(), quick).rounds.single().samples.single()
        assertEquals(ByteSpan(0, 4), provisional.job.span)
        assertEquals(206, provisional.transfer.status)
        assertFalse(provisional.segments.single().complete)
        assertNull(provisional.segments.single().onTime)
        assertNull(provisional.segments.single().downloadToDuration)

        val benchmark = run(FixtureTransport(), sequences = listOf(23L, 24L))
        val samples = benchmark.rounds.single().samples
        assertEquals(listOf(ByteSpan(8, 4), ByteSpan(12, 4)), samples.map { it.job.span })
        assertTrue(samples.all { it.transfer.status == 206 && it.segments.single().complete })
        val wholeRange = run(FixtureTransport(), quick.copy(quickRange = 8)).rounds.single().samples.single()
        assertTrue(wholeRange.segments.single().complete)
        val oversized = run(FixtureTransport(), standard.copy(objectCap = 3, quickRange = 3), listOf(23L))
        assertEquals(Outcome.PAYLOAD_LIMIT, oversized.rounds.single().samples.single().transfer.outcome)
        assertEquals(5, oversized.budget.requestsUsed)
    }

    @Test fun preservesPartialReadsTimeoutAndCancellation() {
        for ((fault, expected) in listOf(
            BodyFault.TRUNCATED to Outcome.INCOMPLETE, BodyFault.TIMEOUT to Outcome.TIMEOUT,
            BodyFault.CANCELLED to Outcome.INTERRUPTED, BodyFault.NETWORK_LOST to Outcome.INTERRUPTED,
        )) {
            val transport = FixtureTransport()
            transport.fault = fault
            val result = run(transport, sequences = listOf(21L, 23L))
            val round = result.rounds.single()
            val failed = round.samples.first()
            assertEquals(expected, failed.transfer.outcome)
            assertEquals(3L, failed.transfer.bytes)
            assertEquals(false, failed.segments.single().onTime)
            assertNull(failed.segments.single().downloadToDuration)
            assertEquals(result.discovery.sumOf { it.transfer.bytes } + round.samples.sumOf { it.transfer.bytes },
                result.budget.bytesReceived)
            if (expected == Outcome.INTERRUPTED) {
                assertEquals(RoundStatus.INTERRUPTED, round.status)
                assertEquals(2, round.jobs.size)
                assertEquals(1, round.samples.size)
                assertEquals(if (fault == BodyFault.CANCELLED) StopKind.CANCELLED else StopKind.NETWORK_LOST, result.stopped?.kind)
            }
        }
    }

    @Test fun preparingResultsCannotTurnACompletedRunIntoACancellation() {
        val control = ProbeControl()
        val result = runBenchmark(FixtureTransport(), programme, AssetSelection(sequences = listOf(21L)), profiles,
            ordinary, control, progress = {
                if (it.stage == BenchmarkStage.RESULTS) control.stop("Cancelled by the user.")
            })
        assertEquals(StopKind.CANCELLED, control.stopped?.kind)
        assertNull(result.stopped)
        assertEquals(RoundStatus.FINISHED, result.rounds.single().status)
        assertEquals(SavedRunStatus.COMPLETED, SavedBenchmark.read(result.report(BuildConfig.VERSION_NAME)).status)
    }

    @Test fun foregroundLossRetainsPartialBytesAndTheSameInterruptionAcrossReports() {
        val reason = "Benchmark cancelled when the app left the foreground."
        val fixture = FixtureTransport().apply { fault = BodyFault.CANCELLED }
        val transport = object : BenchmarkTransport by fixture {
            override fun http(task: HttpTask, limit: Long, timeoutMs: Int, control: ProbeControl, receive: (Int) -> Unit) =
                fixture.http(task, limit, timeoutMs, control) { bytes ->
                    receive(bytes)
                    if (task.kind == "segment") control.stop(reason)
                }
        }
        val result = run(transport, ordinary, listOf(21L, 23L))
        val full = result.exportFixture("foreground-interrupted")
        assertEquals(reason, result.stopped?.reason)
        assertEquals(reason, full.getJSONObject("interruption").getString("reason"))
        assertEquals(SavedRunStatus.FOREGROUND, SavedBenchmark.read(full).status)
        val partial = result.rounds.single().samples.single().transfer
        assertEquals(3L, partial.bytes)
        assertEquals(result.discovery.sumOf { it.transfer.bytes } + partial.bytes, result.budget.bytesReceived)
        assertEquals(1, fixture.http.count { it.kind == "segment" })
    }

    @Test fun countsDiscoveryRedirectsAndRetainsAnExhaustedPayloadBudget() {
        val transport = FixtureTransport()
        transport.redirectMaster = true
        val outcome = run(transport)
        assertEquals(7, outcome.budget.requestsUsed)
        assertEquals(listOf(200, 302, 200, 200), outcome.discovery.map { it.transfer.status })
        assertFalse(outcome.toString().contains("example=redirect"))

        val stopped = run(FixtureTransport(), standard.copy(execution = standardLimits.copy(maxBytes = 10)))
        assertEquals(10L, stopped.budget.bytesReceived)
        assertEquals(1, stopped.budget.requestsUsed)
        assertEquals(Outcome.BUDGET_LIMITED, stopped.discovery.single().transfer.outcome)
        assertEquals(RoundStatus.DISCOVERY_FAILED, stopped.rounds.single().status)
    }

    @Test fun rejectsAnInvalidRangeWithoutReadingTheBody() {
        val transport = FixtureTransport()
        transport.badRange = true
        val result = run(transport, quick)
        val transfer = result.rounds.single().samples.single().transfer
        assertEquals(Outcome.INVALID_RANGE, transfer.outcome)
        assertEquals(0L, transfer.bytes)
        assertFalse(result.rounds.single().samples.single().segments.single().complete)
    }

    @Test fun exportsStandardEvidenceWithOneRecordPerPhysicalJob() {
        val result = run(FixtureTransport(), sequences = listOf(21, 22, 23))
        val report = result.exportFixture("standard")
        assertEquals(3, report.getInt("schema_version"))
        assertEquals("android", report.getString("platform"))
        val settings = report.getJSONObject("settings")
        assertEquals("controlled", settings.getString("execution_policy"))
        assertEquals(80 * MIB, settings.getLong("max_bytes"))
        assertEquals(24 * MIB, settings.getLong("max_segment_bytes"))
        assertEquals(24, settings.getInt("max_requests"))
        assertEquals(75.0, settings.getDouble("run_timeout_s"), 0.0)
        assertTrue(report.hasNull("measurement_plan"))
        assertTrue(report.hasNull("unbound_dns_control"))
        assertEquals("unverified", report.getString("upstream_path"))
        val round = report.getJSONArray("rounds").getJSONObject(0)
        assertEquals(4, round.getJSONArray("comparable_families").getInt(0))
        val samples = round.getJSONArray("samples").objects()
        val shared = samples.first()
        assertEquals(2, samples.size)
        assertEquals(listOf("chongqing/udp/4", "hinet/udp/4"), shared.getJSONArray("profiles").strings())
        assertEquals(2, shared.getJSONArray("segments").length())
        assertEquals(8L, shared.getLong("bytes_received"))
        assertTrue(shared.getBoolean("usable"))
        assertTrue(shared.hasNull("ttfb_s"))
        assertTrue(shared.hasNull("payload_mbps"))
        assertTrue(shared.hasNull("sha256"))
        assertEquals(0.000064, shared.getDouble("payload_mbps_after_headers"), 1e-12)
        val route = shared.getJSONObject("route")
        assertEquals("physical_socket_verified", route.getString("status"))
        assertEquals("unverified", route.getString("upstream"))
        assertTrue(route.hasNull("verified_interface"))
        assertEquals("unverified", report.getJSONArray("discovery_http").getJSONObject(0)
            .getJSONObject("route").getString("status"))
        val selected = round.getJSONArray("selected_segments").objects()
        assertEquals("2026-01-01T00:00+08:00", selected.first().getString("program_date_time"))
        assertEquals("2026-01-01T00:00:09+08:00", selected.last().getString("program_date_time"))
        assertEquals(4L, selected.last().getLong("discontinuity_sequence"))
        assertEquals(8L, selected.last().getJSONObject("byterange").getLong("start"))
        assertEquals(4L, selected.last().getJSONObject("initialisation").getJSONObject("byterange").getLong("length"))
        assertEquals(1, report.getJSONObject("dns_summary").getJSONArray("shared_nodes").length())
        val budget = report.getJSONObject("budget")
        assertEquals(2, budget.getJSONObject("requests").getInt("segment"))
        assertEquals(result.discovery.sumOf { it.transfer.bytes } + samples.sumOf { it.getLong("bytes_received") },
            budget.getLong("bytes_received"))
        assertEquals(report.getJSONObject("rankings").toString(),
            report.getJSONObject("group_rankings").getJSONObject("default").toString())
    }

    @Test fun exportsQuickBudgetAndCancelledResultsWithoutStandardRankings() {
        val quickReport = run(FixtureTransport().apply { redirectMaster = true }, quick, listOf(21, 23))
            .exportFixture("quick")
        for (row in quickReport.getJSONObject("rankings").getJSONArray("4").objects()) {
            assertEquals(1, row.getInt("rank"))
            assertTrue(row.getBoolean("provisional"))
            assertTrue(row.hasNull("real_time_delivery_success_rate"))
            assertTrue(row.hasNull("attempted_segment_slots"))
        }
        val quickSamples = quickReport.getJSONArray("rounds").getJSONObject(0).getJSONArray("samples").objects()
        assertFalse(quickSamples.first().getJSONArray("segments").getJSONObject(0).getBoolean("complete_segment"))
        assertTrue(quickSamples.last().getJSONArray("segments").getJSONObject(0).getBoolean("complete_segment"))

        val deferred = run(FixtureTransport(), standard.copy(execution = standardLimits.copy(maxRequests = 4)))
            .exportFixture("deferred")
        val budgetRound = deferred.getJSONArray("rounds").getJSONObject(0)
        assertEquals("deferred_budget", budgetRound.getJSONArray("admission").getJSONObject(0).getString("status"))
        assertEquals(4, budgetRound.getJSONArray("budget_cut_families").getInt(0))
        assertTrue(budgetRound.getJSONArray("dns").objects().any { it.getString("status") == "budget_limited" })

        val interrupted = run(FixtureTransport().apply { fault = BodyFault.CANCELLED }).exportFixture("interrupted")
        assertTrue(interrupted.getBoolean("interrupted"))
        assertEquals("cancelled", interrupted.getJSONObject("interruption").getString("kind"))
        val cancelledRound = interrupted.getJSONArray("rounds").getJSONObject(0)
        assertEquals("interrupted", cancelledRound.getJSONArray("admission").getJSONObject(0).getString("status"))
        val partial = cancelledRound.getJSONArray("samples").getJSONObject(0)
        assertEquals("interrupted", partial.getString("status"))
        assertEquals(3L, partial.getLong("bytes_received"))
        for (report in listOf(deferred, interrupted)) {
            assertEquals(0, report.getJSONArray("rounds").getJSONObject(0).getJSONArray("comparable_families").length())
            assertTrue(report.getJSONObject("rankings").getJSONArray("4").objects().all { it.hasNull("rank") })
        }
    }

    private fun BenchmarkResult.exportFixture(name: String): JSONObject {
        val source = report(BuildConfig.VERSION_NAME)
        val catalogues = bundledCatalogues()
        val redacted = redactReport(source, catalogues)
        for (key in listOf("settings", "budget", "rankings", "group_rankings")) {
            assertEquals("$name: $key", source.getJSONObject(key).portableValues(), redacted.getJSONObject(key).portableValues())
        }
        val recordedRounds = source.getJSONArray("rounds").objects()
        val exportedRounds = redacted.getJSONArray("rounds").objects()
        assertEquals(recordedRounds.size, exportedRounds.size)
        for ((recorded, exported) in recordedRounds.zip(exportedRounds)) {
            for (key in listOf("status", "number", "group")) assertEquals(recorded.get(key), exported.get(key))
            for (key in listOf("comparable_families", "budget_cut_families")) {
                assertEquals(recorded.getJSONArray(key).portableValues(), exported.getJSONArray(key).portableValues())
            }
            val recordedSamples = recorded.getJSONArray("samples").objects()
            val exportedSamples = exported.getJSONArray("samples").objects()
            assertEquals(recordedSamples.size, exportedSamples.size)
            for ((sample, safe) in recordedSamples.zip(exportedSamples)) {
                for (key in listOf("status", "bytes_received", "family", "end_to_end_mbps", "payload_mbps_after_headers")) {
                    assertEquals(sample.get(key), safe.get(key))
                }
                assertEquals(sample.getJSONArray("segments").portableValues(), safe.getJSONArray("segments").portableValues())
            }
        }
        val encoded = source.toString(2)
        for (privateText in listOf("://", "example=", "body%2Buri", "map%2Buri", "utsk", "redirect.m3u8")) {
            assertFalse(encoded.contains(privateText))
        }
        val directory = File(checkNotNull(System.getProperty("presto.offline.reports")))
        directory.mkdirs()
        directory.resolve("$name.presto.json").writeText(encoded + "\n")
        return JSONObject(encoded)
    }

    private fun JSONObject.hasNull(key: String) = has(key) && isNull(key)
}

private class PlatformFixture(
    val fixture: FixtureTransport = FixtureTransport(),
    typed: Boolean = false,
    answer: (DnsRecordType?) -> PlatformDnsResult,
) : BenchmarkTransport by fixture {
    override val supportsTypedPlatformDns = typed
    val calls = mutableListOf<DnsRecordType?>()
    var cancellations = 0
        private set
    var submit: (DnsRecordType?, (PlatformDnsResult) -> Unit) -> Unit = { type, complete -> complete(answer(type)) }

    override fun platformDns(
        host: String, recordType: DnsRecordType?, timeoutMs: Int, control: ProbeControl, begin: () -> Boolean,
    ): PlatformDnsResult = awaitPlatformDns(timeoutMs, control, begin, cancel = { cancellations++ }) { complete ->
        calls += recordType
        submit(recordType, complete)
    }
}

internal enum class BodyFault { TRUNCATED, TIMEOUT, CANCELLED, NETWORK_LOST }

internal class FixtureTransport(
    private val sharedPeer: Boolean = true,
    private val catalogue: (HttpTask) -> String = { fixture("catalogue.json") },
) : BenchmarkTransport {
    override val measurementRoute = "bound_fixture_network"
    val http = mutableListOf<HttpTask>()
    val dns = mutableListOf<Pair<String, DnsProtocol>>()
    val questions = mutableListOf<Triple<String, DnsProtocol, DnsRecordType>>()
    val dohTimeouts = mutableListOf<Int>()
    var fault: BodyFault? = null
    var dohFault: BodyFault? = null
    var failingResolvers = emptySet<String>()
    var udpTruncates = false
    var unavailable = emptySet<Int>()
    var splitIpv4Only = false
    var redirectMaster = false
    var badRange = false

    override fun unavailableFamily(family: Int) = "No IPv$family route.".takeIf { family in unavailable }

    override fun dns(
        host: String, recordType: DnsRecordType, profile: ResolverProfile, protocol: DnsProtocol,
        timeoutMs: Int, control: ProbeControl,
    ): DnsAttempt {
        dns += profile.resolver to protocol
        questions += Triple(profile.id, protocol, recordType)
        if (udpTruncates && protocol == DnsProtocol.UDP) return DnsAttempt(host, protocol, DnsStatus.TRUNCATED)
        if (profile.resolver in failingResolvers) return DnsAttempt(host, protocol, DnsStatus.DNS_ERROR, rcode = "REFUSED")
        return DnsAttempt(host, protocol, DnsStatus.ANSWERED, elapsedMs = 42,
            addresses = listOf(peer(recordType, sharedPeer || profile.resolver == "chongqing")))
    }

    override fun http(task: HttpTask, limit: Long, timeoutMs: Int, control: ProbeControl, receive: (Int) -> Unit): HttpReply {
        http += task
        val route = if (task.target != null) {
            val peer = task.target.hostAddress.let { if (task.target.family == 6) "[$it]:443" else "$it:443" }
            SocketEvidence(measurementRoute, local = if (task.target.family == 6) "[2001:db8::2]:40000" else "192.0.2.2:40000",
                peer = peer, verifiedBinding = true)
        } else SocketEvidence("app_default_unverified")
        if (task.kind == "master_playlist" && redirectMaster && task.url.encodedPath.endsWith("/master.m3u8")) {
            return HttpReply(Transfer(task.url.host, Outcome.HTTP_ERROR, "HTTP 302.", route, status = 302),
                location = "new-master.m3u8?example=redirect")
        }
        val data = when (task.kind) {
            "catalogue" -> catalogue(task).encodeToByteArray()
            "master_playlist" -> fixture("master.m3u8.txt").encodeToByteArray()
            "media_playlist" -> fixture("media.m3u8.txt").encodeToByteArray()
            "dns_doh" -> {
                dohTimeouts += timeoutMs
                dnsReply(Message(checkNotNull(task.dnsMessage)))
            }
            else -> ByteArray(task.span?.length?.toInt() ?: 8) { it.toByte() }
        }
        val responseStatus = if (task.span == null) 200 else 206
        val headers = mutableMapOf(
            "content-length" to listOf(data.size.toString()), "age" to listOf("12"),
            "x-cache" to listOf("HIT https://vod-ap-aoc.tv.apple.com/fixture/path?example=private"),
        )
        if (task.dnsMessage != null) headers["content-type"] = listOf(DNS_MEDIA_TYPE)
        task.span?.let { span ->
            val size = if (span.start == 0L) 8 else 32
            headers["content-range"] = listOf("bytes ${span.start}-${span.end}/${if (badRange) span.end else size}")
        }
        val payload = HttpPayload(task, limit, receive)
        val scenario = when (task.kind) {
            "segment" -> fault
            "dns_doh" -> dohFault
            else -> null
        }
        val outcome = try {
            payload.read(responseStatus, headers, {
                if (scenario == null) data.inputStream() else brokenStream(scenario, control)
            })
        } catch (_: SocketTimeoutException) {
            Outcome.TIMEOUT
        } catch (_: IOException) {
            Outcome.INTERRUPTED
        }
        return HttpReply(Transfer(task.url.host, outcome, control.stopReason ?: payload.detail, route, responseStatus,
            payload.bytes, payload.expectedBytes, payload.rangeResourceBytes, tlsVerified = true,
            headersSeconds = 1.0, totalSeconds = 2.0, headers = safeHeaders(headers)), payload.body())
    }

    private fun peer(type: DnsRecordType, first: Boolean): InetAddress = when (type) {
        DnsRecordType.A -> if (first) ipv4(17, 253, 117, 135) else ipv4(199, 232, 163, 6)
        DnsRecordType.AAAA -> checkNotNull(parseAddress(if (first || splitIpv4Only) "2606:4700::2" else "2606:4700::10"))
    }

    private fun dnsReply(query: Message): ByteArray = Message(query.header.getID()).apply {
        val question = query.question
        header.setFlag(Flags.QR.toInt())
        addRecord(question, Section.QUESTION)
        val record = if (question.type == Type.AAAA) {
            AAAARecord(question.name, DClass.IN, 45, peer(DnsRecordType.AAAA, sharedPeer))
        } else {
            ARecord(question.name, DClass.IN, 45, peer(DnsRecordType.A, sharedPeer))
        }
        addRecord(record, Section.ANSWER)
    }.toWire()

    private fun brokenStream(fault: BodyFault, control: ProbeControl) = object : InputStream() {
        private var first = true
        override fun read(): Int = error("The payload reader uses bulk reads.")
        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
            if (first) {
                first = false
                return minOf(3, length).also { count -> bytes.fill(1, offset, offset + count) }
            }
            when (fault) {
                BodyFault.TRUNCATED -> return -1
                BodyFault.TIMEOUT -> throw SocketTimeoutException()
                BodyFault.CANCELLED -> control.stop("Cancelled by the user.")
                BodyFault.NETWORK_LOST -> control.stop("The selected network was lost.", StopKind.NETWORK_LOST)
            }
            throw IOException("Fixture stopped.")
        }
    }
}
