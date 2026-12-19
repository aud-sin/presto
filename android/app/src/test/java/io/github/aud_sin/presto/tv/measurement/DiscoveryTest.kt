package io.github.aud_sin.presto.tv.measurement

import java.io.File
import io.github.aud_sin.presto.tv.BuildConfig
import io.github.aud_sin.presto.tv.network.ProbeControl
import io.github.aud_sin.presto.tv.ui.BenchmarkConfiguration
import io.github.aud_sin.presto.tv.ui.materialProgrammeOptions
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

internal fun fixture(name: String): String = checkNotNull(
    object {}.javaClass.getResource("/phase42/$name"),
).openStream().bufferedReader().use { it.readText() }

internal fun bundledCatalogueAsset(path: String): String {
    val property = when (path) {
        DnsCatalogue.ASSET_PATH -> "presto.dnsCatalogue"
        ProgrammeCatalogue.ASSET_PATH -> "presto.programmeCatalogue"
        BundledPreviewCatalogue.ASSET_PATH -> "presto.previewCatalogue"
        else -> error("Unknown catalogue fixture path.")
    }
    return File(checkNotNull(System.getProperty(property))).readText()
}

internal fun bundledCatalogues() = Catalogues.loadBenchmark(::bundledCatalogueAsset)

internal val fixtureProgramme = Programme("show.fixture", "Fixture programme")

internal fun Catalogues.withLegacyFixtureProgramme(): Catalogues = copy(
    programmeCatalogue = programmeCatalogue.copy(
        programmes = programmeCatalogue.programmes + fixtureProgramme.copy(status = ProgrammeStatus.LEGACY),
    ),
)

internal fun fixtureProgrammeCatalogue(programmes: List<Programme>, automatic: List<String>): ProgrammeCatalogue {
    val ids = programmes.map(Programme::id)
    return ProgrammeCatalogue(1, programmes, mapOf("zh-CN" to ids, "en-GB" to ids.reversed()), automatic)
}

class DiscoveryTest {
    private val masterUrl = "https://play-edge.itunes.apple.com/fixture/master.m3u8?example=one%2Btwo".toHttpUrl()
    private val mediaUrl = "https://vod-ap-aoc.tv.apple.com/fixture/media.m3u8?example=three%2Bfour".toHttpUrl()

    @Test fun loadsTheBundledAndroidCatalogues() {
        val data = bundledCatalogues()
        val hinet = data.resolvers.single { it.id == "hinet" }
        val alidns = data.resolvers.single { it.id == "alidns" }
        assertEquals(parseAddress("2001:b000:168::1"), hinet.primaryAddresses[6])
        assertTrue(hinet.sources.isNotEmpty())
        assertEquals("dns.alidns.com", data.profiles.single { it.id == "alidns/dot/4" }.endpoint)
        assertTrue(data.profiles.single { it.id == "alidns/doh/4" }.endpoint!!.startsWith("https://"))
        assertEquals(listOf("hinet/udp/4", "hinet/udp/6", "hinet/tcp/4", "hinet/tcp/6", "hinet/doh/4", "hinet/doh/6"),
            hinet.profiles.map { it.id })
        assertEquals(
            setOf("udp/4", "udp/6", "tcp/4", "tcp/6", "doh/4", "doh/6", "dot/4", "dot/6"),
            data.profiles.filter { it.resolver == alidns.id }.map { it.id.removePrefix("alidns/") }.toSet(),
        )
        assertTrue(data.programmeCatalogue.programmes.any { it.title == "Foundation" && it.id.startsWith("umc.cmc.") })
    }

    @Test fun selectsAnonymousPreviewsAndUsesTheWindowsRenditionOrder() {
        val previews = cataloguePreviews(JSONObject(fixture("catalogue.json")), fixtureProgramme)
        assertEquals(listOf("preview.fixture"), previews.map { it.id })
        assertEquals(masterUrl, previews.single().url)
        val all = masterRenditions(fixture("master.m3u8.txt"), masterUrl)
        val best = selectRendition(all, AssetSelection())
        assertEquals(mediaUrl, best.url)
        assertEquals("video.fixture", best.identity.stableVariant)
        assertEquals("PQ", best.identity.videoRange)
        assertEquals("hvc1.2.4,ec-3", best.identity.codecs)
        assertEquals("dvh1.05.06", best.identity.supplementalCodecs)
        assertEquals(19_000_000L, best.identity.averageBandwidth)
        assertEquals(29_000_000L, best.identity.peakBandwidth)
        assertEquals("other", selectRendition(all, AssetSelection(pathway = "fa")).identity.stableVariant)
        assertEquals("unlabelled", selectRendition(all.filter { it.identity.pathway != "ap" }, AssetSelection()).identity.stableVariant)
        assertEquals("hevc", selectRendition(all, AssetSelection(variant = "hevc")).identity.stableVariant)
        assertThrows(DiscoveryFailure::class.java) { selectRendition(all, AssetSelection(pathway = "absent")) }
    }

    @Test fun acceptsMovieIdentityAndKeepsTheFirstValidPreviewAndItsOriginalTitle() {
        val movie = checkNotNull(bundledCatalogues().programmeCatalogue.find(f1ProgrammeId))
        val catalogue = JSONObject(fixture("catalogue-movie.json"))
        val items = catalogue.items()
        val first = items.getJSONObject(0)
        items.put(JSONObject(first.toString()).put("title", "Duplicate title"))
        items.put(JSONObject(first.toString()).put("id", movie.id))
        items.put(JSONObject(first.toString()).put("id", "https://example.invalid/preview"))
        items.put(JSONObject(first.toString()).put("id", "wrong-preview.fixture").put("previewId", "other.preview"))
        items.put(JSONObject(first.toString()).put("id", "other-parent.fixture").put("parentId", "other.programme"))
        items.put(JSONObject(first.toString()).put("id", "other-target.fixture").put("targetId", "other.programme"))
        items.put(JSONObject(first.toString()).put("id", "other-type.fixture").put("targetType", "Show"))
        val previews = cataloguePreviews(catalogue, movie)
        assertEquals(listOf("preview.movie.fixture", "preview.movie.teaser.fixture"), previews.map(Preview::id))
        assertEquals(listOf("Trailer 2", "Teaser"), previews.map(Preview::title))
        assertEquals(masterUrl, previews.first().url)

        items.put(JSONObject(first.toString()).put("parentType", "Show"))
        assertEquals(listOf("preview.movie.teaser.fixture"), cataloguePreviews(catalogue, movie).map(Preview::id))
        assertThrows(DiscoveryFailure::class.java) { cataloguePreviews(catalogue, movie.copy(type = ProgrammeType.SHOW)) }
        assertThrows(DiscoveryFailure::class.java) { cataloguePreviews(catalogue, movie.copy(id = "other.programme")) }
    }

    @Test fun languageAndDisplayOrderLeaveDiscoveryAndMeasurementUnchanged() {
        val catalogues = bundledCatalogues()
        val catalogue = catalogues.programmeCatalogue
        val automatic = catalogue.automaticCandidates()
        val show = automatic[1]
        val selections = listOf(
            Triple(null, null, false),
            Triple(show.id, "preview.fixture", false),
            Triple(f1ProgrammeId, "preview.movie.fixture", false),
            Triple(f1ProgrammeId, "preview.absent.fixture", false),
            Triple(show.id, "preview.fixture", true),
            Triple(f1ProgrammeId, "preview.movie.fixture", true),
            Triple(f1ProgrammeId, "preview.absent.fixture", true),
        )
        val profile = catalogues.profiles.single { it.id == "alidns/udp/4" }
        for ((id, preview, controlled) in selections) {
            val observations = listOf(true, false).map { chinese ->
                val initial = BenchmarkConfiguration(dns = setOf(profile.id), programme = id, preview = preview, rounds = 2)
                val option = materialProgrammeOptions(catalogue, chinese).single { it?.id == initial.programme }
                val configuration = initial.selectProgramme(option?.id)
                val backing = FixtureTransport { task ->
                    when (task.url.pathSegments.last()) {
                        f1ProgrammeId -> fixture("catalogue-movie.json")
                        show.id -> fixture("catalogue.json").replace(fixtureProgramme.id, show.id)
                        else -> """{"data":{"canvas":{"shelves":[]}}}"""
                    }
                }
                val http = mutableListOf<RequestObservation>()
                val transport = object : BenchmarkTransport by backing {
                    override fun http(task: HttpTask, limit: Long, timeoutMs: Int, control: ProbeControl,
                        receive: (Int) -> Unit): HttpReply {
                        http += RequestObservation(task.kind, task.url.toString(), limit, timeoutMs)
                        return backing.http(task, limit, timeoutMs, control, receive)
                    }
                }
                val settings = if (controlled) BenchmarkSettings(BenchmarkMode.STANDARD, configuration.rounds)
                    else configuration.settings()
                val profiles = configuration.resolveDns(catalogues)
                val result = when {
                    option == null -> runAutomaticBenchmark(transport, catalogues, configuration.selection(), profiles,
                        settings, ProbeControl())
                    controlled -> {
                        val plan = MeasurementPlan(option.id, configuration.selection(),
                            listOf(ResolverGroup(DEFAULT_GROUP, profiles.map { it.id })), emptyList(), settings)
                        runMeasurementPlan(transport, plan.resolve(catalogues), ProbeControl())
                    }
                    else -> runBenchmark(transport, option, configuration.selection(), profiles, settings, ProbeControl())
                }
                val discoveryRequests = backing.http.filter { it.kind == "catalogue" }
                val expectedIds = when {
                    id == null -> listOf(automatic[0].id, show.id, show.id)
                    controlled && preview == "preview.absent.fixture" -> listOf(id)
                    else -> List(2) { id }
                }
                assertEquals(expectedIds, discoveryRequests.map { it.url.pathSegments.last() })
                for (task in discoveryRequests) {
                    val expectedPath = if (id == f1ProgrammeId) "movies" else "shows"
                    assertEquals(expectedPath, task.url.pathSegments[2])
                    assertEquals("143441", task.url.queryParameter("sf"))
                    assertEquals("en-US", task.url.queryParameter("locale"))
                    assertEquals("web", task.url.queryParameter("caller"))
                    assertEquals("https://tv.apple.com", task.origin)
                }
                if (preview == "preview.absent.fixture") {
                    assertTrue(result.rounds.all { it.error == "The fixed public preview is unavailable." })
                    assertTrue(backing.http.all { it.kind == "catalogue" })
                    assertTrue(backing.dns.isEmpty())
                } else {
                    assertEquals(List(2) { id ?: show.id }, result.rounds.map { it.asset?.programme?.id })
                    assertEquals(List(2) { preview ?: "preview.fixture" }, result.rounds.map { it.asset?.previewId })
                    assertEquals(List(2) { option?.type ?: ProgrammeType.SHOW }, result.rounds.map { it.asset?.programme?.type })
                    val report = result.report(BuildConfig.VERSION_NAME)
                    for (document in listOf(report, redactReport(report, catalogues))) {
                        assertFalse(document.toString().contains("example="))
                        assertFalse(document.toString().contains("utsk"))
                        assertFalse(document.toString().contains(".m3u8"))
                    }
                    if (id == f1ProgrammeId) assertEquals("Trailer 2", result.rounds.first().asset?.previewTitle)
                }
                assertEquals(settings.controlled?.maxBytes, result.budget.maxBytes)
                assertEquals(settings.controlled?.maxRequests, result.budget.maxRequests)
                assertEquals(settings, result.settings)
                DiscoveryObservation(result.settings, result.rounds.map { it.asset }, result.rounds.map { it.error },
                    result.previewChoices, result.budget, http)
            }
            assertEquals(observations[0], observations[1])
        }
    }

    @Test fun distinguishesAFixedPreviewMissingFromAnEmptyShelfAndACatalogueRequestFailure() {
        val catalogues = bundledCatalogues()
        val movie = checkNotNull(catalogues.programmeCatalogue.find(f1ProgrammeId))
        val profile = catalogues.profiles.single { it.id == "alidns/udp/4" }
        val selection = AssetSelection(preview = "preview.movie.fixture")
        val settings = BenchmarkSettings(BenchmarkMode.STANDARD)
        val empty = FixtureTransport { JSONObject(fixture("catalogue-movie.json")).apply { shelf().put("items", emptyList<Any>()) }.toString() }
        val missing = runBenchmark(empty, movie, selection, listOf(profile), settings, ProbeControl())
        assertEquals("The fixed public preview is unavailable.", missing.rounds.single().error)
        assertEquals(listOf("catalogue"), empty.http.map { it.kind })
        assertEquals(Outcome.COMPLETE, missing.discovery.single().transfer.outcome)
        val failed = object : BenchmarkTransport by empty {
            override fun http(task: HttpTask, limit: Long, timeoutMs: Int, control: ProbeControl,
                receive: (Int) -> Unit): HttpReply {
                assertEquals("catalogue", task.kind)
                assertEquals(settings.httpsTimeoutMs, timeoutMs)
                assertEquals(DISCOVERY_LIMIT, limit)
                receive(3)
                return HttpReply(Transfer(task.url.host, Outcome.TIMEOUT, "The catalogue request timed out.",
                    SocketEvidence("app_default_unverified"), bytes = 3))
            }
        }
        val timeout = runBenchmark(failed, movie, selection, listOf(profile), settings, ProbeControl())
        assertEquals("The catalogue request timed out.", timeout.rounds.single().error)
        assertEquals(Outcome.TIMEOUT, timeout.discovery.single().transfer.outcome)
        assertEquals(3L, timeout.budget.bytesReceived)
        assertEquals(1, timeout.budget.requestsUsed)
        assertEquals(settings.controlled?.maxBytes, timeout.budget.maxBytes)
        assertEquals(settings.controlled?.maxRequests, timeout.budget.maxRequests)
        assertEquals("preview.movie.fixture", selection.preview)
    }

    private fun JSONObject.shelf() = getJSONObject("data").getJSONObject("canvas").getJSONArray("shelves").getJSONObject(0)

    private fun JSONObject.items() = shelf().getJSONArray("items")

    private data class RequestObservation(val kind: String, val url: String, val limit: Long, val timeoutMs: Int)

    private data class DiscoveryObservation(
        val settings: BenchmarkSettings,
        val assets: List<AssetIdentity?>,
        val errors: List<String?>,
        val previews: List<PreviewChoice>,
        val budget: BudgetUsage,
        val requests: List<RequestObservation>,
    )

    @Test fun preservesRelativeUrisRangesTimelineAndInitialisation() {
        val items = mediaTimeline(fixture("media.m3u8.txt"), mediaUrl, "ap")
        assertEquals(listOf(21L, 22L, 23L, 24L, 25L), items.map { it.identity.sequence })
        assertEquals("https://vod-ap-aoc.tv.apple.com/fixture/objects/shared.m4s?example=body%2Buri", items[0].resource.url.toString())
        assertNull(items[0].resource.span)
        assertEquals(ObjectIdentity(mediaUrl.host, ByteSpan(0, 4)), items[0].identity.initialisation)
        assertEquals(ByteSpan(8, 4), items[2].resource.span)
        assertEquals(ByteSpan(12, 4), items[3].resource.span)
        assertEquals(9.0, items[2].identity.startSeconds, 0.0)
        assertEquals(4L, items[2].identity.discontinuitySequence)
        assertTrue(items[2].identity.discontinuity)
        assertFalse(items[3].identity.discontinuity)
        assertTrue(items[4].identity.gap)
        assertNull(items[3].resource.url.encodedQuery)
    }

    @Test fun rejectsEncryptionLiveIFrameAndInvalidImplicitRanges() {
        val media = fixture("media.m3u8.txt")
        val master = fixture("master.m3u8.txt")
        assertThrows(DiscoveryFailure::class.java) {
            masterRenditions(master.replace("#EXTM3U", "#EXTM3U\n#EXT-X-SESSION-KEY:METHOD=AES-128,URI=\"key\""), masterUrl)
        }
        for (unsupported in listOf(
            media.replace("#EXT-X-ENDLIST", ""),
            media.replace("#EXTM3U", "#EXTM3U\n#EXT-X-I-FRAMES-ONLY"),
            media.replace("#EXTM3U", "#EXTM3U\n#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"key\""),
            media.replace("#EXT-X-BYTERANGE:4@8", "#EXT-X-BYTERANGE:4"),
        )) {
            assertThrows(DiscoveryFailure::class.java) { mediaTimeline(unsupported, mediaUrl, "ap") }
        }
    }
}
