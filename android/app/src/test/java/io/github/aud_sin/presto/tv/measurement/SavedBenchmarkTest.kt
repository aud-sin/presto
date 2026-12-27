package io.github.aud_sin.presto.tv.measurement

import io.github.aud_sin.presto.tv.BenchmarkReportStore
import io.github.aud_sin.presto.tv.BuildConfig
import io.github.aud_sin.presto.tv.HistoryRecord
import io.github.aud_sin.presto.tv.ReportExport
import io.github.aud_sin.presto.tv.ReportProblem
import io.github.aud_sin.presto.tv.reportDocument
import io.github.aud_sin.presto.tv.storedBenchmarkReport
import io.github.aud_sin.presto.tv.network.ProbeControl
import io.github.aud_sin.presto.tv.network.ipv4
import io.github.aud_sin.presto.tv.ui.BenchmarkConfiguration
import io.github.aud_sin.presto.tv.ui.HistoryReplay
import io.github.aud_sin.presto.tv.ui.MediaFamilies
import io.github.aud_sin.presto.tv.ui.PhysicalPreference
import io.github.aud_sin.presto.tv.clash.ClashConfig
import io.github.aud_sin.presto.tv.ui.ResultPresentation
import io.github.aud_sin.presto.tv.ui.historyGroups
import io.github.aud_sin.presto.tv.ui.replay
import io.github.aud_sin.presto.tv.ui.uniqueConnection
import java.io.File
import java.io.IOException
import java.time.LocalDate
import java.time.ZoneId
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SavedBenchmarkTest {
    @get:Rule val temp = TemporaryFolder()
    private val catalogues = bundledCatalogues().withLegacyFixtureProgramme()
    private val plan = File(checkNotNull(System.getProperty("presto.contract.fixture"))).let {
        JSONObject(it.readText()).getJSONObject("measurement_plan").toString().byteInputStream().use(MeasurementPlan::read)
    }
    private val profiles = catalogues.profiles.filter { it.id in listOf("chongqing/udp/4", "hinet/udp/4") }

    @Test fun groupsThePrivateFilesByLocalDateAndPreservesUnreadableEvidence() {
        val store = BenchmarkReportStore(temp.root)
        assertTrue(store.history().isEmpty())
        val folder = temp.newFolder("benchmark-reports")
        val standard = fixture()
        fun save(name: String, finish: String) =
            folder.resolve("$name.presto.json").apply { writeText(standard.put("finished_utc", finish).toString()) }
        val first = save("first", "2026-11-29T17:00:00Z")
        val second = save("second", "2026-11-29T16:00:00Z")
        val third = save("third", "2026-11-29T15:59:59Z")
        val corrupt = folder.resolve("corrupt.presto.json").apply { writeText("{broken") }
        val unsupported = folder.resolve("other.presto.json").apply { writeText("""{"schema_version":7,"platform":"android"}""") }
        val trailing = folder.resolve("trailing.presto.json").apply { writeText("$standard {}") }
        val unrelated = folder.resolve("other.txt").apply { writeText("Unrelated local file") }
        val reports = store.history()
        assertEquals(listOf(first.name, second.name, third.name), reports.take(3).map { it.id })
        val groups = historyGroups(reports, ZoneId.of("Asia/Shanghai"))
        assertEquals(listOf(first.name, second.name), groups.getValue(LocalDate.of(2026, 11, 30)).map { it.id })
        assertEquals(listOf(third.name), groups.getValue(LocalDate.of(2026, 11, 29)).map { it.id })
        assertEquals(mapOf(corrupt.name to ReportProblem.CORRUPT, unsupported.name to ReportProblem.UNSUPPORTED,
            trailing.name to ReportProblem.CORRUPT), groups.getValue(null).associate { it.id to it.problem })
        assertEquals("{broken", corrupt.readText())
        assertTrue(unsupported.exists())
        assertTrue(store.delete(reports.filter { it.file == second }))
        assertFalse(second.exists())
        assertTrue(first.exists())
        assertTrue(store.delete(store.history()))
        assertTrue(store.history().isEmpty())
        assertTrue(unrelated.exists())
    }

    @Test fun clashExportUsesHistoricalProfileInsteadOfCurrentCatalogue() {
        val report = fixture()
        val saved = report.getJSONArray("resolver_profiles").objects().first { it.getString("id") == "chongqing/udp/4" }
        saved.put("address", "192.0.2.53")
        val presentation = ResultPresentation(read(report), catalogues)
        val config = requireNotNull(ClashConfig.from(presentation.profile("chongqing/udp/4"), "Chongqing"))
        assertEquals("udp://192.0.2.53:53", config.nameserver)
    }
    @Test fun preservesSavedOrderTiesProvisionalMetricsAndFamilyEvidence() {
        val report = fixture()
        val group = report.getJSONObject("group_rankings").getJSONObject(DEFAULT_GROUP)
        val rows = group.getJSONArray("4").objects().reversed()
        rows.first().getJSONObject("end_to_end_mbps").put("median", 123.456)
        rows.first().put("rank", 1).put("provisional", true)
        rows.last().put("rank", 1)
        group.put("4", JSONArray(rows))
        val saved = read(report)
        val comparison = ResultPresentation(saved, catalogues).comparisons.single()
        assertEquals(BenchmarkMode.STANDARD, comparison.mode)
        assertEquals(4, comparison.family)
        assertEquals(rows.map { it.getString("profile") }, comparison.rows.map { it.profile })
        assertTrue(comparison.tiedFirst)
        assertTrue(comparison.leaders.first().provisional)
        assertEquals(123.456, comparison.leaders.first().endToEndMbps.median!!, 0.0)
        assertEquals(rows.first().getDouble("real_time_delivery_success_rate"), comparison.rows.first().onTimeRate!!, 0.0)
        val round = comparison.savedRounds.single()
        val profile = saved.profiles.first { it.id == comparison.rows.first().profile }
        assertTrue(round.samples(4, profile.id).isNotEmpty())
        assertTrue(round.samples(6, profile.id).isEmpty())
        assertTrue(round.lookups(profile).isNotEmpty())
        assertTrue(round.evidence(4, profile, profile.id).contains("selected_segments"))
    }

    @Test fun keepsQuickAndFailureCancellationAndUnknownStatusesDistinct() {
        val quick = read(fixture(BenchmarkSettings(BenchmarkMode.QUICK, quickRange = 4)))
        val row = quick.comparisons.single().rows.first()
        assertEquals(BenchmarkMode.QUICK, quick.mode)
        assertEquals(SavedRunStatus.COMPLETED, quick.status)
        assertEquals(1.0, row.successRate!!, 0.0)
        assertNull(row.onTimeRate)
        assertTrue(row.provisional)
        val failed = read(fixture(transport = FixtureTransport().apply { failingResolvers = profiles.map { it.resolver }.toSet() }))
        assertEquals(SavedRunStatus.FAILED, failed.status)
        assertTrue(failed.comparisons.single().rows.all { it.rank == null })
        val cancelled = read(fixture(transport = FixtureTransport().apply { fault = BodyFault.CANCELLED }))
        assertEquals(SavedRunStatus.CANCELLED, cancelled.status)
        assertTrue(cancelled.bytes!! > 0)
        val unknown = read(fixture().put("interrupted", true).put("interruption", JSONObject("""{"kind":"future_value"}""")))
        assertEquals(SavedRunStatus.UNKNOWN, unknown.status)
        assertTrue(unknown.configurationEvidence.contains("future_value"))
    }

    @Test fun restoresTheEmbeddedPlanAndExactRecordedDeadline() {
        val document = plannedFixture()
        document.remove("dns_catalogue_revision")
        for (profile in document.getJSONArray("resolver_profiles").objects()) {
            for (field in listOf("endpoint_family", "port", "bootstrap_strategy", "tls_hostname")) profile.remove(field)
        }
        document.getJSONObject("settings").put("run_timeout_s", 72.125)
        val saved = read(document)
        assertEquals(plan.groups.map { it.id }, saved.comparisons.map { it.group })
        val replay = saved.replay(catalogues) as SavedReplay.Ready
        assertEquals(ProgrammeStatus.LEGACY, replay.plan.programme.status)
        assertEquals("selected_android_network · Wi-Fi · network 42", replay.route)
        assertEquals(plan.selection, replay.plan.plan.selection)
        assertEquals(plan.groups, replay.plan.plan.groups)
        assertEquals(plan.settings.copy(execution = plan.limits.copy(runTimeoutMs = 72_125)), replay.plan.plan.settings)
        assertEquals(plan.groups.associate { it.id to it.profiles }, replay.plan.groups.mapValues { it.value.map { p -> p.id } })
        assertEquals(HistoryReplay.Ready.Controlled(replay), HistoryRecord(File("controlled"), saved).replay(catalogues))
        assertEquals(SavedReplay.Unavailable(ReplayLimit.PROGRAMME), saved.replay(bundledCatalogues()))
        assertTrue(assertThrows(PlanError::class.java) { plan.resolve(bundledCatalogues()) }.programmeUnavailable)
    }

    @Test fun presentsCurrentProgrammeNamesWhileKeepingSavedReportNamesAndIdentity() {
        val document = fixture()
        val asset = document.getJSONArray("rounds").getJSONObject(0).getJSONObject("asset")
        asset.put("catalogue_id", f1ProgrammeId).put("programme", "Historical title")
        val before = document.toString()
        val result = ResultPresentation(read(document), catalogues)
        assertEquals(listOf("F1：狂飙飞车"), result.materialTitles(true))
        assertEquals(listOf("F1 The Movie"), result.materialTitles(false))
        assertEquals(before, document.toString())
        assertEquals("preview.fixture", asset.getString("preview_id"))
        assertEquals("Historical title", asset.getString("programme"))

        asset.put("catalogue_id", fixtureProgramme.id)
        assertEquals(listOf(fixtureProgramme.title), ResultPresentation(read(document), catalogues).materialTitles(true))
        asset.put("catalogue_id", "unknown.programme")
        assertEquals(listOf("Historical title"), ResultPresentation(read(document), catalogues).materialTitles(true))
        asset.remove("programme")
        assertEquals(listOf("unknown.programme"), ResultPresentation(read(document), catalogues).materialTitles(true))
    }

    @Test fun keepsPlanGroupsAndMediaFamiliesSeparateInTheSharedResults() {
        val dual = plan.copy(settings = plan.settings.copy(families = listOf(6, 4),
            recordTypes = listOf(DnsRecordType.A, DnsRecordType.AAAA)))
        val report = runMeasurementPlan(FixtureTransport(), dual.resolve(catalogues), ProbeControl())
            .report(BuildConfig.VERSION_NAME)
        val saved = read(report)
        val comparisons = ResultPresentation(saved, catalogues).comparisons
        assertEquals(dual.groups.flatMap { group -> listOf(group.id to 6, group.id to 4) },
            comparisons.map { it.group to it.family })
        for (comparison in comparisons) {
            assertTrue(comparison.savedRounds.all { it.group == comparison.group })
            assertTrue(comparison.savedRounds.any { round ->
                comparison.rows.any { round.samples(comparison.family, it.profile).isNotEmpty() }
            })
        }
        val redacted = redactReport(report, catalogues)
        val redactedGroups = redacted.getJSONObject("measurement_plan").getJSONArray("groups").objects()
        assertEquals(listOf("group-1", "group-2"), redactedGroups.map { it.getString("id") })
        for ((group, redactedGroup) in dual.groups.zip(redactedGroups)) {
            assertEquals(group.profiles, redactedGroup.getJSONArray("profiles").strings())
            val id = redactedGroup.getString("id")
            assertEquals(report.getJSONObject("group_rankings").getJSONObject(group.id).portableValues(),
                redacted.getJSONObject("group_rankings").getJSONObject(id).portableValues())
            assertEquals(report.getJSONArray("rounds").objects().count { it.getString("group") == group.id },
                redacted.getJSONArray("rounds").objects().count { it.getString("group") == id })
        }
    }

    @Test fun refusesUnavailableSettingsAndDifferentResolverEndpoints() {
        val ordinary = fixture(BenchmarkSettings(BenchmarkMode.STANDARD, execution = ExecutionPolicy.Ordinary))
        assertEquals(SavedReplay.Unavailable(ReplayLimit.ORDINARY_SELECTION), read(ordinary).replay(catalogues))
        assertEquals(HistoryReplay.Unavailable(ReplayLimit.ORDINARY_SELECTION),
            HistoryRecord(File("legacy"), read(ordinary)).replay(catalogues))
        assertEquals(SavedReplay.Unavailable(ReplayLimit.NO_PLAN), read(fixture()).replay(catalogues))
        val report = plannedFixture()
        val altered = catalogues.dns.copy(services = catalogues.resolvers.map { service ->
            if (service.id != "hinet") service else service.copy(profiles = service.profiles.map {
                if (it.family != 4) it else it.copy(endpoint = CatalogueDnsEndpoint.Traditional(ipv4(192, 0, 2, 1)))
            })
        })
        assertEquals(SavedReplay.Unavailable(ReplayLimit.PROFILES), read(report).replay(catalogues.copy(dns = altered)))
        report.getJSONObject("settings").put("max_requests", 100)
        assertEquals(SavedReplay.Unavailable(ReplayLimit.SETTINGS), read(report).replay(catalogues))
        val missingDeadline = plannedFixture().apply { getJSONObject("settings").remove("run_timeout_s") }
        assertEquals(SavedReplay.Unavailable(ReplayLimit.SETTINGS), read(missingDeadline).replay(catalogues))
        val withoutRoute = plannedFixture().put("network", JSONObject())
        assertEquals(SavedReplay.Unavailable(ReplayLimit.NETWORK), read(withoutRoute).replay(catalogues))
        val withLedger = plannedFixture().apply {
            getJSONObject("budget").put("shared", LedgerBalance(MIB, 40, 2, 100, 0).record())
        }
        assertEquals(SavedReplay.Unavailable(ReplayLimit.SHARED_BUDGET), read(withLedger).replay(catalogues))
        assertEquals(HistoryReplay.Unavailable(ReplayLimit.SHARED_BUDGET),
            HistoryRecord(File("shared"), read(withLedger)).replay(catalogues))
    }

    @Test fun restoresOrdinaryAutoAndFixedChoicesWithoutUsingTheRealisedMedia() {
        val programme = Programme(plan.programmeId, "Fixture programme")
        val available = catalogues.copy(
            programmeCatalogue = fixtureProgrammeCatalogue(listOf(programme), listOf(programme.id)),
        )
        val automatic = BenchmarkConfiguration(
            dns = setOf("chongqing/udp/4", CurrentNetworkDns.id, "hinet/udp/4"), media = MediaFamilies.BOTH,
            rounds = 2, segments = 1, order = CandidateOrder.ALTERNATING, paceMs = 1,
        )
        val fixed = automatic.copy(network = PhysicalPreference.WIFI, programme = programme.id,
            preview = "preview.fixture", resolution = 3840 to 1600, media = MediaFamilies.IPV6, extraRecords = true)
        val store = BenchmarkReportStore(temp.root)
        val folder = temp.newFolder("benchmark-reports")
        for ((name, configuration) in listOf("automatic" to automatic, "fixed" to fixed)) {
            val selected = configuration.resolveDns(available, history = true)
            val result = if (configuration.programme == null) {
                runAutomaticBenchmark(FixtureTransport(), available, configuration.selection(), selected,
                    configuration.settings(), ProbeControl())
            } else runBenchmark(FixtureTransport(), programme, configuration.selection(), selected,
                configuration.settings(), ProbeControl())
            assertEquals("preview.fixture", result.rounds.first().asset?.previewId)
            val report = result.copy(measurementRoute = "selected_android_network · Wi-Fi · network 42")
                .report(BuildConfig.VERSION_NAME)
            val stored = storedBenchmarkReport(name, report, configuration.originalRecord(result.profiles))
            val file = folder.resolve(stored.name).apply { writeText(stored.contents) }
            val record = store.history().single { it.file == file }
            val replay = record.replay(available) as HistoryReplay.Ready.Ordinary
            if (configuration.programme != null) {
                assertEquals(HistoryReplay.Unavailable(ReplayLimit.PROGRAMME), record.replay(catalogues))
                assertEquals(HistoryReplay.Unavailable(ReplayLimit.PROGRAMME), record.replay(bundledCatalogues()))
            }
            assertEquals(configuration, replay.configuration)
            assertEquals(configuration.selection(), replay.configuration.selection())
            assertEquals(result.settings, replay.configuration.settings())
            assertEquals(PhysicalPreference.WIFI, replay.transport)
            val before = file.readText()
            val portable = JSONObject(reportDocument(file, ReportExport.FULL, available).contents)
            assertEquals(report.portableValues(), portable.portableValues())
            assertFalse(portable.has("ordinary_configuration"))
            assertFalse(portable.has("local_version"))
            assertFalse(portable.toString().contains("example=private"))
            val redacted = JSONObject(reportDocument(file, ReportExport.REDACTED, available).contents)
            assertEquals(1, redacted.getInt("schema_version"))
            assertEquals("ordinary", redacted.getJSONObject("settings").getString("execution_policy"))
            assertFalse(redacted.has("ordinary_configuration"))
            assertThrows(UnsupportedReport::class.java) { SavedBenchmark.read(redacted) }
            assertEquals(before, file.readText())
            val changed = JSONObject(report.toString()).apply { getJSONObject("settings").put("seed", 27) }
            assertEquals(HistoryReplay.Unavailable(ReplayLimit.SETTINGS), record.copy(result = read(changed)).replay(available))
            val wrongTransport = configuration.copy(network = PhysicalPreference.ETHERNET).originalRecord(result.profiles)
            assertEquals(HistoryReplay.Unavailable(ReplayLimit.NETWORK),
                record.copy(ordinaryConfiguration = wrongTransport).replay(available))
        }
        val records = store.history()
        assertTrue(store.delete(records.filter { it.id == "automatic.local.presto.json" }))
        assertEquals(listOf("fixed.local.presto.json"), folder.list().orEmpty().toList())
        assertTrue(store.delete(store.history()))
        assertTrue(folder.list().orEmpty().isEmpty())
    }

    @Test fun redactionProjectsTheRecordedEvidenceAndAliasesPrivateValuesWithinTheReport() {
        val source = plannedFixture()
        val network = source.getJSONObject("network").apply {
            put("configured_dns", JSONArray(listOf("192.168.1.1", "fe80::53%wlan-fixture")))
            put("gateway", "192.168.1.1")
            put("interface_name", "wlan-fixture")
            put("handle", 971)
            put("private_dns_hostname", "resolver.home.invalid")
        }
        source.put("finished_utc", "2026-11-30T20:15:37.123456789+08:00")
        source.put("future_root", json("hidden" to "test-only-secret"))
        val round = source.getJSONArray("rounds").getJSONObject(0)
        val groupName = round.getString("group")
        val groupKey = "private-group-name"
        source.getJSONArray("rounds").objects().filter { it.getString("group") == groupName }
            .forEach { it.put("group", groupKey) }
        source.getJSONObject("group_rankings").apply { put(groupKey, remove(groupName)) }
        val selection = source.getJSONObject("measurement_plan")
        selection.getJSONArray("groups").getJSONObject(0).put("id", groupKey)
        selection.getJSONObject("selection").put("preview_id", "television.home.arpa")
        val doh = catalogues.profiles.first { it.protocol == DnsProtocol.DOH && it.resolver == "google" }
        source.getJSONArray("resolver_profiles").put(json("id" to doh.id, "resolver" to doh.resolver,
            "transport" to "doh", "address" to requireNotNull(doh.address).hostAddress, "endpoint" to doh.endpoint))
        val lookup = round.getJSONArray("dns").getJSONObject(0)
        val attempt = lookup.getJSONArray("attempts").getJSONObject(0)
        val publicHost = "vod-ap-aoc.tv.apple.com"
        val privateHost = "unlisted.apple.com"
        val records = JSONArray(listOf(
            json("name" to publicHost, "type" to "CNAME", "value" to privateHost, "ttl" to 30),
            json("name" to privateHost, "type" to "CNAME", "value" to "apple.map.fastly.net", "ttl" to 20),
            json("name" to privateHost, "type" to "A", "value" to "198.18.0.9", "ttl" to 1,
                "issue" to "possible_fake_ip", "future_answer" to "test-only-secret"),
            json("name" to privateHost, "type" to "AAAA", "value" to "2001:2::10", "ttl" to 2),
            json("name" to privateHost, "type" to "A", "value" to "10.3.2.1", "ttl" to 3),
        ))
        attempt.put("records", records)
        attempt.getJSONObject("route").put("peer_ip", "192.168.1.1")
        val programmeTimes = listOf("2026-11-30T20:15:37.123456789", "2026-11-30T20:15:41.123456789+08:00")
        round.getJSONArray("selected_segments").objects().zip(programmeTimes).forEach { (segment, time) ->
            segment.put("program_date_time", time)
        }
        val sample = round.getJSONArray("samples").getJSONObject(0)
        sample.put("hostname", publicHost).put("status", "timeout").put("detail", "Token=fictional")
            .put("future_sample", json("hidden" to "test-only-secret"))
        sample.put("headers", json("x-cache" to "TCP_HIT from internal.cache, MISS", "age" to "21",
            "x-cache-hits" to "2, 0", "via" to "private.via", "x-served-by" to "private.edge",
            "set-cookie" to "fake=fictional"))
        sample.getJSONObject("route").put("source_ip", "fd01::1234").put("source_port", 43210)
            .put("peer_ip", "2606:4700::2").put("sni_hostname", publicHost)
            .put("socket_source", "10.5.6.7").put("future_route", "test-only-secret")
        val secondTransfer = source.getJSONArray("discovery_http").getJSONObject(0)
        secondTransfer.getJSONObject("route").put("source_ip", "10.5.6.7").put("peer_ip", "17.253.117.135")
        val before = source.toString()
        val redacted = redactReport(source, catalogues)
        val text = redacted.toString()
        assertEquals(before, source.toString())
        assertEquals("presto-redacted", redacted.getString("report_type"))
        assertEquals(1, redacted.getInt("schema_version"))
        assertEquals(3, redacted.getInt("source_schema_version"))
        assertEquals("android", redacted.getString("platform"))
        assertEquals(source.getString("finished_utc"), redacted.getString("finished_utc"))
        assertEquals("Wi-Fi", redacted.getJSONObject("network").getString("connection_type"))
        assertEquals(listOf(network.getJSONArray("configured_dns").getString(0), "fe80::53"),
            redacted.getJSONObject("network").getJSONArray("configured_dns").strings())
        for (privateValue in listOf("fd01::1234", "10.5.6.7", "source_ip", "source_port", "gateway", "wlan-fixture",
            "network 42", "handle", "resolver.home.invalid", "test-only-secret", "future_", privateHost, groupKey,
            "fictional", "internal.cache", "private.via", "private.edge", "\"headers\"", "198.18.0.9", "2001:2::10",
            "10.3.2.1", "television.home.arpa")) {
            assertFalse(privateValue, text.contains(privateValue))
        }
        val redRound = redacted.getJSONArray("rounds").getJSONObject(0)
        assertEquals("group-1", redRound.getString("group"))
        assertEquals(programmeTimes,
            redRound.getJSONArray("selected_segments").objects().map { it.getString("program_date_time") })
        val redPlan = redacted.getJSONObject("measurement_plan")
        assertTrue(redPlan.getJSONObject("selection").isNull("preview_id"))
        assertEquals("group-1", redPlan.getJSONArray("groups").getJSONObject(0).getString("id"))
        assertEquals(selection.getJSONArray("controls").strings(), redPlan.getJSONArray("controls").strings())
        val publicResolver = redacted.getJSONArray("resolver_profiles").objects().single { it.getString("id") == doh.id }
        assertEquals(doh.endpoint, publicResolver.getString("endpoint"))
        assertEquals(requireNotNull(doh.address).hostAddress, publicResolver.getString("address"))
        val redAttempt = redRound.getJSONArray("dns").getJSONObject(0).getJSONArray("attempts").getJSONObject(0)
        assertEquals(attempt.get("elapsed_ms"), redAttempt.get("elapsed_ms"))
        assertEquals("192.168.1.1", redAttempt.getJSONObject("route").getString("peer_ip"))
        val answers = redAttempt.getJSONArray("records").objects()
        assertEquals(publicHost, answers[0].getString("name"))
        assertEquals(answers[0].getString("value"), answers[1].getString("name"))
        assertEquals("apple.map.fastly.net", answers[1].getString("value"))
        assertEquals("possible_fake_ip", answers[2].getJSONObject("value").getString("kind"))
        assertEquals(6, answers[3].getJSONObject("value").getInt("family"))
        assertEquals("non_public_address", answers[4].getJSONObject("value").getString("kind"))
        assertEquals(30, answers[0].getInt("ttl"))
        val redSample = redRound.getJSONArray("samples").getJSONObject(0)
        assertEquals("timeout", redSample.getJSONObject("detail").getString("code"))
        assertEquals("2606:4700::2", redSample.getJSONObject("route").getString("peer_ip"))
        assertEquals("17.253.117.135", redacted.getJSONArray("discovery_http").getJSONObject(0)
            .getJSONObject("route").getString("peer_ip"))
        assertEquals(listOf("hit", "miss"), redSample.getJSONObject("cache").getJSONArray("x_cache").strings())
        assertEquals(sample.get("bytes_received"), redSample.get("bytes_received"))
        assertEquals(sample.get("ttfb_s"), redSample.get("ttfb_s"))
        assertEquals(sample.get("payload_mbps"), redSample.get("payload_mbps"))
        assertEquals(sample.get("payload_mbps_after_headers"), redSample.get("payload_mbps_after_headers"))
        assertEquals(source.getJSONObject("group_rankings").getJSONObject(groupKey).portableValues(),
            redacted.getJSONObject("group_rankings").getJSONObject("group-1").portableValues())
    }

    @Test fun exportsUseMeasurementNamesAndFailClosedForUnsupportedOrUnsafeSources() {
        val source = fixture().put("finished_utc", "2026-11-30T12:15:37.123456789Z")
        val file = temp.newFile("private-filename.presto.json").apply { writeText(source.toString()) }
        val zone = ZoneId.of("Asia/Shanghai")
        assertEquals("presto-20261130-201537.presto.json", reportDocument(file, ReportExport.FULL, catalogues, zone).name)
        assertEquals("presto-20261130-201537.redacted.json", reportDocument(file, ReportExport.REDACTED, catalogues, zone).name)

        val unsafe = source.put("future_field", json("request" to "https://example.invalid/a?signature=fictional",
            "token" to "fictional")).toString()
        file.writeText(unsafe)
        assertThrows(IOException::class.java) { reportDocument(file, ReportExport.FULL, catalogues, zone) }
        assertFalse(reportDocument(file, ReportExport.REDACTED, catalogues, zone).contents.contains("fictional"))
        assertEquals(unsafe, file.readText())

        val badType = source.remove("future_field").let { source.put("dns_summary", "malformed").toString() }
        file.writeText(badType)
        assertThrows(ClassCastException::class.java) { reportDocument(file, ReportExport.REDACTED, catalogues, zone) }
        assertEquals(badType, file.readText())

        val unsupported = source.put("schema_version", 9).toString()
        file.writeText(unsupported)
        for (kind in ReportExport.entries) {
            assertThrows(UnsupportedReport::class.java) { reportDocument(file, kind, catalogues, zone) }
            assertEquals(unsupported, file.readText())
        }
    }

    @Test fun clearsOnlyHistoryAndSignalsPartialDeletionFailures() {
        val store = BenchmarkReportStore(temp.root)
        val folder = temp.newFolder("benchmark-reports")
        val external = listOf("measurement-plans/plan.json", "benchmark-ledgers/example.sqlite",
            "shared_prefs/preferences.xml", "Download/Presto/Reports/export.presto.json").map {
            temp.root.resolve(it).apply {
                checkNotNull(parentFile).mkdirs()
                writeText("fixture")
            }
        }
        for (status in listOf("finished", "discovery_failed", "interrupted")) {
            val source = fixture()
            source.getJSONArray("rounds").getJSONObject(0).put("status", status)
            val stored = storedBenchmarkReport(status, source, json("snapshot" to "fictional"))
            folder.resolve(stored.name).writeText(stored.contents)
        }
        folder.resolve("corrupt.presto.json").writeText("{broken")
        folder.resolve("unsupported.presto.json").writeText("""{"schema_version":5,"platform":"android"}""")
        val selected = store.history().single { it.id == "finished.local.presto.json" }
        val interruptedWrite = folder.resolve(selected.id + ".new").apply {
            mkdir()
            resolve("blocked").writeText("fixture")
        }
        val backup = folder.resolve(selected.id + ".bak").apply { writeText("fixture") }
        assertFalse(store.delete(listOf(selected)))
        assertFalse(selected.file.exists())
        assertFalse(backup.exists())
        assertTrue(interruptedWrite.isDirectory)
        assertEquals(4, store.history().size)
        assertTrue(store.hasHistoryData())
        assertTrue(store.clearHistory())
        assertFalse(store.hasHistoryData())
        assertTrue(store.history().isEmpty())
        assertTrue(external.all { it.readText() == "fixture" })
        assertTrue(store.clearHistory())
    }

    @Test fun recoversOnlyAUniqueConnectionOfTheRecordedTransportAcrossHandleChanges() {
        data class Connection(val transport: String, val handle: Long)
        val wired = Connection("Ethernet", 2)
        val available = Connection("Wi-Fi", 172)
        assertEquals(available,
            PhysicalPreference.WIFI.uniqueConnection(listOf(wired, available), Connection::transport))
        assertNull(PhysicalPreference.WIFI.uniqueConnection(listOf(wired), Connection::transport))
        assertNull(PhysicalPreference.WIFI.uniqueConnection(
            listOf(available, available.copy(handle = 185)), Connection::transport))
    }

    private fun fixture(
        settings: BenchmarkSettings = BenchmarkSettings(BenchmarkMode.STANDARD),
        transport: FixtureTransport = FixtureTransport(),
    ): JSONObject = runBenchmark(transport, Programme(plan.programmeId, "Fixture programme"),
        plan.selection.copy(sequences = listOf(21L)), profiles, settings, ProbeControl()).report(BuildConfig.VERSION_NAME)

    private fun plannedFixture(): JSONObject =
        runMeasurementPlan(FixtureTransport(), plan.resolve(catalogues), ProbeControl())
            .copy(measurementRoute = "selected_android_network · Wi-Fi · network 42").report(BuildConfig.VERSION_NAME)

    private fun read(report: JSONObject) = SavedBenchmark.read(report.toString())
}

internal fun Any.portableValues(): Any = when (this) {
    is JSONObject -> keys().asSequence().associateWith { get(it).portableValues() }
    is JSONArray -> entries().map { it.portableValues() }
    is Number -> toDouble()
    else -> this
}
