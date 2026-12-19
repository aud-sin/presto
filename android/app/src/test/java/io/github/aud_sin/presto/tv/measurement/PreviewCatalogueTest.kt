package io.github.aud_sin.presto.tv.measurement

import io.github.aud_sin.presto.tv.AtomicPreviewCatalogueStorage
import io.github.aud_sin.presto.tv.network.DefaultDnsOwner
import io.github.aud_sin.presto.tv.network.ProbeControl
import java.io.IOException
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PreviewCatalogueTest {
    @get:Rule val folder = TemporaryFolder()

    private val programmes = ProgrammeCatalogue.load(::bundledCatalogueAsset)
    private val bundled = BundledPreviewCatalogue.load(programmes, ::bundledCatalogueAsset)
    private val show = programmes.automaticCandidates().first()
    private val movie = programmes.programmes.single { it.type == ProgrammeType.MOVIE }
    private val start = Instant.parse("2026-12-01T12:00:00Z")

    @Test fun artworkUsesTheVerifiedIdentityAndPurposeWithoutChangingMaterialCompleteness() {
        val id = "new.preview"
        val base = "https://is1-ssl.mzstatic.com/image/thumb"
        val poster = "$base/poster-fixture/{w}x{h}CA.TVA23C01.{f}"
        val shelf = "$base/shelf-fixture/{w}x{h}.{f}"
        fun images(field: String, url: String) = JSONObject().put(field, JSONObject().put("url", url))
        fun preview(url: String) = row(id, "Trailer").put("images", images("shelfImageBackground", url))

        val response = collection(show, preview(shelf))
        response.getJSONObject("data").getJSONObject("content").put("images", images("posterArt", poster))
        val discovered = previewCollection(response, show)
        assertTrue(discovered.complete)
        assertTrue(discovered.assets.isEmpty())
        val reference = discovered.previews.single().shelfBackground as ArtworkMetadata.Usable
        assertEquals("/image/thumb/shelf-fixture/1920x1080.jpg", reference.url(ArtworkRepresentation.HERO)?.encodedPath)
        assertEquals("/image/thumb/shelf-fixture/640x360.jpg", reference.url(ArtworkRepresentation.THUMBNAIL)?.encodedPath)
        assertNull(reference.url(ArtworkRepresentation.POSTER))
        assertEquals("/image/thumb/poster-fixture/600x900CA.TVA23C01.jpg",
            (discovered.poster as ArtworkMetadata.Usable).url(ArtworkRepresentation.POSTER)?.encodedPath)

        val (reconciled, complete) = PreviewCatalogueState().reconcile(bundled, programmes, discovered, start)
        assertTrue(complete)
        val view = reconciled.view(bundled, show.id)
        assertEquals(reference, view.selectable.single().metadata.shelfBackground)
        assertEquals(discovered.poster, view.poster)
        assertFalse(reconciled.encode().contains("mzstatic.com"))
        val restarted = PreviewCatalogueState.decode(reconciled.encode(), bundled, programmes).view(bundled, show.id)
        assertEquals(ArtworkMetadata.Missing, restarted.selectable.single().metadata.shelfBackground)
        assertEquals(ArtworkMetadata.Missing, restarted.poster)

        val invalid = previewCollection(collection(show, preview("$shelf?token=[redacted]")), show)
        assertTrue(invalid.complete)
        assertEquals(ArtworkMetadata.Invalid, invalid.previews.single().shelfBackground)
        val absent = previewCollection(collection(show, row(id, "Trailer").put("images", images("shelfItemImage", shelf))), show)
        assertEquals(ArtworkMetadata.Missing, absent.previews.single().shelfBackground)
        val duplicate = previewCollection(collection(show, preview(shelf), preview(shelf.replace("shelf-fixture", "other"))), show)
        assertTrue(duplicate.complete)
        assertEquals(ArtworkMetadata.Conflicting, duplicate.previews.single().shelfBackground)
        val foreign = previewCollection(collection(show, preview(shelf).put("parentId", movie.id)), show)
        assertFalse(foreign.complete)
        assertTrue(foreign.previews.isEmpty())

        for (unsafe in listOf(shelf.replace("https:", "http:"), shelf.replace("is1-ssl.", "is2-ssl."),
            shelf.replace("shelf-fixture", ".."), "$shelf#fragment", "$shelf?signature=fixture", poster)) {
            assertEquals(ArtworkMetadata.Invalid, ArtworkMetadata.Usable.parse(unsafe, ArtworkSource.SHELF_BACKGROUND))
        }
    }

    @Test fun bundledRevisionMatchesApprovedDataAndExactChineseExceptions() {
        val asset = bundledCatalogueAsset(BundledPreviewCatalogue.ASSET_PATH)
        val materialData = asset.replace("\r\n", "\n").replace(
            Regex(""",\n      "artwork": \{"shelfImageBackground": "[^"]+"}"""), "",
        )
        val hash = MessageDigest.getInstance("SHA-256").digest(materialData.toByteArray())
            .joinToString("") { "%02x".format(it) }
        assertEquals("0ea689056de14e4baf5e7c37fa28869f3aab3733930420e9cbd3043005262826", hash)
        assertEquals(1, bundled.revision)
        assertEquals(1, programmes.revision)
        assertEquals(65, bundled.records.size)
        assertTrue(bundled.records.values.all { it.shelfBackground is ArtworkMetadata.Usable })
        assertEquals(programmes.programmes.map(Programme::id).toSet(), bundled.records.values.map { it.programmeId }.toSet())
        val direct = bundled.records.values.filter { it.chineseTitleSource == "official_apple_zh_cn" }
        assertEquals(62, direct.size)
        assertTrue(direct.all { it.approvedChineseTitle == it.officialChineseTitle && it.durationSeconds != null })

        val exceptions = mapOf(
            "umc.cmc.36ektckv3m3agsgnaivcvxb9e" to ("之前导预告" to "威胁：第二季前导预告"),
            "umc.cmc.2r77ppxjftil84lr2vsm61l0c" to ("不详之事：第一季" to "不祥之事：第一季"),
            "umc.cmc.33bgin2m8i25o11dp1pbncaah" to ("预告片" to "预告片1"),
        )
        assertEquals(exceptions, bundled.records.values.filter { it !in direct }.associate {
            it.id to (it.officialChineseTitle to it.approvedChineseTitle)
        })
        for ((id, titles) in exceptions) {
            val record = bundled.records.getValue(id)
            val entry = CataloguePreview(record, PreviewAvailability.UNCHECKED, titles.first)
            assertEquals(titles.second, entry.displayTitle(true))
            assertEquals(titles.second, entry.copy(observedOfficialChineseTitle = null).displayTitle(true))
            assertEquals(titles.second, entry.copy(observedOfficialChineseTitle = " ").displayTitle(true))
            assertEquals("新标题", entry.copy(observedOfficialChineseTitle = "新标题").displayTitle(true))
            assertEquals(record.title, entry.displayTitle(false))
            val another = PreviewMetadata("another.fixture", record.programmeId, "A trailer", null, null, null, null)
            assertEquals(titles.first, entry.copy(metadata = another).displayTitle(true))
        }

        fun reject(mutate: (JSONArray) -> Unit) {
            val invalid = JSONObject(asset).apply { mutate(getJSONArray("previews")) }
            assertThrows(IllegalArgumentException::class.java) {
                BundledPreviewCatalogue.load(programmes) { invalid.toString() }
            }
        }
        reject { it.put(it.getJSONObject(0)) }
        reject { it.getJSONObject(0).put("programme_id", "other.programme") }
    }

    @Test fun completeAndPartialDiscoveryPreserveMetadataAndOnlyCompleteEvidenceRemoves() = runBlocking {
        val original = bundled.records.values.first { it.programmeId == show.id }
        val foreign = bundled.records.values.first { it.programmeId == movie.id }
        val store = AtomicPreviewCatalogueStorage(folder.newFile())
        var time = start
        var response = collection(show, row("new.preview", "New trailer?").put("duration", 52)
            .put("title_zh_cn", "新预告"))
        var status = 200
        val scope = repositoryScope()
        try {
            val repository = repository(store, scope, { time }) { task, _ ->
                assertEquals(PUBLIC_CATALOGUE_STOREFRONT, task.url.queryParameter("sf"))
                assertEquals(PUBLIC_CATALOGUE_LOCALE, task.url.queryParameter("locale"))
                assertEquals("shows", task.url.pathSegments[2])
                reply(task, response.toString(), status)
            }
            assertTrue(repository.local(show.id).selectable.all { it.availability == PreviewAvailability.UNCHECKED })
            val new = repository.refresh(show.id)
            assertEquals(PreviewRefreshStatus.COMPLETE, new.status)
            assertEquals(listOf("new.preview"), new.catalogue.selectable.map { it.metadata.id })
            assertEquals(52L, new.catalogue.selectable.single().metadata.durationSeconds)
            assertEquals("新预告", new.catalogue.selectable.single().displayTitle(true))
            assertTrue(new.assets.isEmpty())
            val removed = new.catalogue.previews.single { it.metadata.id == original.id }
            assertEquals(CataloguePreview(original, PreviewAvailability.UNAVAILABLE), removed)
            assertEquals(start, new.catalogue.lastCompleteSuccess)

            time = start.plusSeconds(10)
            response = collection(show, row(original.id, original.title), row(foreign.id, foreign.title))
            val partial = repository.refresh(show.id, explicit = true)
            assertEquals(PreviewRefreshStatus.PARTIAL, partial.status)
            assertEquals(start, partial.catalogue.lastCompleteSuccess)
            assertEquals(setOf("new.preview", original.id), partial.catalogue.selectable.map { it.metadata.id }.toSet())
            assertEquals(original.approvedChineseTitle, partial.catalogue.selectable.first().displayTitle(true))
            assertTrue(repository.local(movie.id).selectable.all { it.availability == PreviewAvailability.UNCHECKED })

            status = 502
            response = collection(show)
            assertEquals(PreviewRefreshStatus.FAILED, repository.refresh(show.id, explicit = true).status)
            assertEquals(partial.catalogue, repository.local(show.id))
            status = 200
            val empty = repository.refresh(show.id, explicit = true)
            assertEquals(PreviewRefreshStatus.COMPLETE, empty.status)
            assertEquals(time, empty.catalogue.lastCompleteSuccess)
            assertTrue(empty.catalogue.selectable.isEmpty())
            assertEquals(original.approvedChineseTitle, empty.catalogue.previews.first { it.metadata.id == original.id }.displayTitle(true))

            val restarted = repository(store, scope, { time }) { _, _ -> error("Unexpected discovery request.") }
            assertEquals(empty.catalogue, restarted.local(show.id))
        } finally {
            scope.cancel()
        }
    }

    @Test fun malformedAndPaginatedCollectionsNeverSupplyRemovalEvidence() {
        val valid = row("new.movie", "Trailer")
        val conflict = row("conflict", "Trailer")
        val collection = collection(movie, valid, conflict, row("conflict", "Other").put("parentId", show.id))
        assertFalse(previewCollection(collection, movie).complete)
        assertEquals(listOf("new.movie"), previewCollection(collection, movie).previews.map { it.id })
        val paginated = collection(movie, valid).apply {
            getJSONObject("data").getJSONObject("canvas").getJSONArray("shelves").getJSONObject(0)
                .put("pagination", JSONObject().put("totalCount", 2).put("nextPageToken", "fixture"))
        }
        assertFalse(previewCollection(paginated, movie).complete)
        val wrongParent = collection(movie).apply { getJSONObject("data").getJSONObject("content").put("type", "Show") }
        assertThrows(DiscoveryFailure::class.java) { previewCollection(wrongParent, movie) }
        val missing = collection(movie).apply { getJSONObject("data").remove("canvas") }
        assertThrows(DiscoveryFailure::class.java) { previewCollection(missing, movie) }
        val malformed = collection(movie).apply {
            getJSONObject("data").getJSONObject("canvas").getJSONArray("shelves").getJSONObject(0).put("items", JSONObject())
        }
        assertFalse(previewCollection(malformed, movie).complete)
    }

    @Test fun upgradeAndAtomicStoragePreserveDynamicRecordsAndUseSafeFallback() = runBlocking {
        val file = folder.newFile()
        val store = AtomicPreviewCatalogueStorage(file)
        val old = bundled.records.values.first { it.programmeId == show.id }
        val scope = repositoryScope()
        try {
            val response = collection(show, row("dynamic.preview", "Dynamic"))
            val original = repository(store, scope) { task, _ -> reply(task, response.toString()) }
            assertEquals(PreviewRefreshStatus.COMPLETE, original.refresh(show.id).status)
            val payload = file.readText()
            file.resolveSibling(file.name + ".new").writeText("interrupted")
            val upgraded = BundledPreviewCatalogue.load(programmes) {
                JSONObject(bundledCatalogueAsset(BundledPreviewCatalogue.ASSET_PATH)).apply {
                    put("catalogue_revision", 2)
                    getJSONArray("previews").objects().single { record -> record.getString("id") == old.id }.apply {
                        put("display_title_zh_cn", "更新标题")
                        put("title", "Updated title")
                    }
                }.toString()
            }
            val reopened = PreviewCatalogueRepository(programmes, upgraded, store,
                PublicPreviewDiscovery { _, _ -> error("Unexpected request.") }, scope) { start }
            val entries = reopened.local(show.id).previews.associateBy { it.metadata.id }
            assertEquals("更新标题", entries.getValue(old.id).displayTitle(true))
            assertEquals("Updated title", entries.getValue(old.id).displayTitle(false))
            assertEquals(PreviewAvailability.UNAVAILABLE, entries.getValue(old.id).availability)
            assertEquals(PreviewAvailability.AVAILABLE, entries.getValue("dynamic.preview").availability)
            assertEquals(payload, store.read())

            for (invalid in listOf("{", JSONObject(payload).put("schema_version", 2).toString())) {
                file.writeText(invalid)
                val fallback = repository(store, scope) { _, _ -> error("Unexpected request.") }.local(show.id)
                assertTrue(fallback.selectable.all { it.availability == PreviewAvailability.UNCHECKED })
                assertNull(fallback.lastCompleteSuccess)
                assertFalse(fallback.previews.any { it.metadata.id == "dynamic.preview" })
            }
            val failing = object : PreviewCatalogueStorage {
                override fun read() = payload
                override fun stage(text: String) = throw IOException("Fixture interrupted write.")
            }
            val repository = repository(failing, scope) { task, _ -> reply(task, collection(show).toString()) }
            val before = repository.local(show.id)
            assertEquals(PreviewRefreshStatus.STORAGE_FAILED, repository.refresh(show.id, explicit = true).status)
            assertEquals(before, repository.local(show.id))
        } finally {
            scope.cancel()
        }
    }

    @Test fun ttlFailureCooldownAndServerRetryAfterControlOnlyRequests() = runBlocking {
        val scope = repositoryScope()
        val requests = AtomicInteger()
        var time = start
        var status = 200
        var retryAfter: String? = null
        try {
            val store = AtomicPreviewCatalogueStorage(folder.newFile())
            val repository = repository(store, scope, { time }) { task, _ ->
                requests.incrementAndGet()
                reply(task, collection(show).toString(), status, retryAfter)
            }
            assertEquals(PreviewRefreshStatus.COMPLETE, repository.refresh(show.id).status)
            time = start.plusSeconds(24 * 3600 - 1)
            assertEquals(PreviewRefreshStatus.FRESH_LOCAL, repository.refresh(show.id).status)
            assertEquals(1, requests.get())
            time = time.plusSeconds(1)
            status = 502
            assertEquals(PreviewRefreshStatus.FAILED, repository.refresh(show.id).status)
            time = time.plusSeconds(59)
            assertEquals(PreviewRefreshStatus.COOLDOWN, repository.refresh(show.id).status)
            time = time.plusSeconds(1)
            status = 429
            retryAfter = "120"
            assertEquals(PreviewRefreshStatus.FAILED, repository.refresh(show.id).status)
            assertEquals(time.plusSeconds(120), repository.refresh(movie.id, explicit = true).retryAt)
            assertEquals(PreviewRefreshStatus.RATE_LIMITED, repository.refresh(show.id, explicit = true).status)
            assertEquals(3, requests.get())
            time = time.plusSeconds(120)
            status = 503
            retryAfter = "Wed, 2 Dec 2026 12:05:00 GMT"
            assertEquals(Instant.parse("2026-12-02T12:05:00Z"), repository.refresh(show.id, explicit = true).retryAt)
            time = Instant.parse("2026-12-02T12:05:00Z")
            status = 200
            assertEquals(PreviewRefreshStatus.COMPLETE, repository.refresh(show.id, explicit = true).status)
            assertEquals(PreviewRefreshStatus.COMPLETE, repository.refresh(show.id, explicit = true).status)
            assertEquals(6, requests.get())
        } finally {
            scope.cancel()
        }
    }

    @Test fun coalescesRequestsStopsObsoleteWorkAndKeepsAssetsRuntimeOnly() = runBlocking {
        val scope = repositoryScope()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val requests = AtomicInteger()
        val running = AtomicInteger()
        val store = AtomicPreviewCatalogueStorage(folder.newFile())
        try {
            val url = "https://play-edge.itunes.apple.com/fixture/master.m3u8?example=runtime%2Bonly"
            val row = row("fresh.movie", "Movie trailer").put("playables",
                JSONArray().put(JSONObject().put("assets", JSONObject().put("hlsUrl", url))))
            val repository = repository(store, scope) { task, control ->
                assertEquals(1, running.incrementAndGet())
                try {
                    if (requests.incrementAndGet() == 1) {
                        control.during(release::countDown) {
                            entered.countDown()
                            assertTrue(release.await(5, TimeUnit.SECONDS))
                        }
                        reply(task, collection(show).toString())
                    } else {
                        assertEquals("movies", task.url.pathSegments[2])
                        reply(task, collection(movie, row).toString())
                    }
                } finally {
                    running.decrementAndGet()
                }
            }
            val first = async(start = CoroutineStart.UNDISPATCHED) { repository.refresh(show.id) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val cancelledWaiter = async(start = CoroutineStart.UNDISPATCHED) { repository.refresh(show.id, explicit = true) }
            cancelledWaiter.cancelAndJoin()
            val second = async(start = CoroutineStart.UNDISPATCHED) { repository.refresh(show.id, explicit = true) }
            assertEquals(1, requests.get())
            val replacement = repository.refresh(movie.id)
            assertEquals(PreviewRefreshStatus.CANCELLED, first.await().status)
            assertEquals(PreviewRefreshStatus.CANCELLED, second.await().status)
            assertNull(repository.local(show.id).lastCompleteSuccess)
            assertEquals(PreviewRefreshStatus.COMPLETE, replacement.status)
            assertEquals(url, replacement.assets.getValue("fresh.movie").hlsMasters.single().toString())
            assertEquals(2, requests.get())
            assertTrue(repository.refresh(movie.id).assets.isEmpty())
            val persisted = checkNotNull(store.read())
            assertFalse(listOf("runtime", "example=", "playables", "m3u8", "canvas").any(persisted::contains))
        } finally {
            release.countDown()
            scope.cancel()
        }
    }

    @Test fun cancellationDuringWritePreparationDiscardsTheStagedUpdate() = runBlocking {
        val scope = repositoryScope()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closing = CountDownLatch(1)
        val allowClose = CountDownLatch(1)
        val file = folder.newFile()
        val store = AtomicPreviewCatalogueStorage(file)
        val paused = object : PreviewCatalogueStorage by store {
            override fun stage(text: String): PendingPreviewCatalogueWrite {
                val pending = store.stage(text)
                entered.countDown()
                assertTrue(release.await(5, TimeUnit.SECONDS))
                return object : PendingPreviewCatalogueWrite by pending {
                    override fun close() {
                        closing.countDown()
                        assertTrue(allowClose.await(5, TimeUnit.SECONDS))
                        pending.close()
                    }
                }
            }
        }
        try {
            val repository = repository(paused, scope) { task, _ -> reply(task, collection(show).toString()) }
            val before = repository.local(show.id)
            val consumer = DefaultDnsOwner()
            val refresh = async(start = CoroutineStart.UNDISPATCHED) {
                repository.refresh(show.id, demandOwner = consumer)
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertEquals(before, repository.local(show.id))
            val original = repository.cessation.outstanding.single()
            assertEquals(mapOf(consumer to 1), original.demand)
            assertEquals(PreviewSettlement.PENDING, original.settlement)
            val replacement = async(start = CoroutineStart.UNDISPATCHED) { repository.refresh(movie.id) }
            val (retiring, queued) = repository.cessation.outstanding
            assertSame(original.operation, retiring.operation)
            assertFalse(retiring.acceptingDemand)
            assertTrue(retiring.running)
            assertTrue(retiring.cancellationRequested)
            assertTrue(queued.acceptingDemand)
            assertFalse(queued.running)
            // Withdraw the queued demand so only the obsolete staged write can touch storage.
            replacement.cancelAndJoin()
            release.countDown()
            assertTrue(closing.await(5, TimeUnit.SECONDS))
            assertEquals(PreviewSettlement.PENDING,
                repository.cessation.outstanding.single { it.operation === original.operation }.settlement)
            allowClose.countDown()
            assertEquals(PreviewRefreshStatus.CANCELLED, refresh.await().status)
            assertTrue(repository.cessation.outstanding.none { it.operation === original.operation })
            assertNull(repository.cessation.unconfirmedSettlement)
            assertEquals(before, repository.local(show.id))
            assertEquals("", store.read())
            assertFalse(file.resolveSibling(file.name + ".new").exists())
        } finally {
            release.countDown()
            allowClose.countDown()
            scope.cancel()
        }
    }

    @Test fun aFailedStagingCloseRemainsUnconfirmedAfterTheRefreshReturns() = runBlocking {
        val scope = repositoryScope()
        val store = object : PreviewCatalogueStorage {
            override fun read(): String? = null
            override fun stage(text: String) = object : PendingPreviewCatalogueWrite {
                override fun commit() = Unit
                override fun close() = throw IOException("Fixture could not confirm staging cleanup.")
            }
        }
        try {
            lateinit var owner: DefaultDnsOwner
            val repository = repository(store, scope) { task, control ->
                owner = control.defaultDnsOwner
                reply(task, collection(show).toString())
            }
            assertEquals(PreviewRefreshStatus.COMPLETE, repository.refresh(show.id).status)
            assertTrue(repository.cessation.outstanding.isEmpty())
            assertSame(owner, repository.cessation.unconfirmedSettlement)
        } finally {
            scope.cancel()
        }
    }

    @Test fun qualifiedSetupDemandDoesNotSupersedeAnIndependentProgrammeRefresh() = runBlocking {
        val scope = repositoryScope()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            lateinit var independentControl: ProbeControl
            val repository = repository(AtomicPreviewCatalogueStorage(folder.newFile()), scope) { task, control ->
                val programme = programmes.programmes.single { it.id == task.url.pathSegments.last() }
                if (programme == show) {
                    independentControl = control
                    entered.countDown()
                    assertTrue(release.await(5, TimeUnit.SECONDS))
                }
                reply(task, collection(programme).toString())
            }
            val independent = async(start = CoroutineStart.UNDISPATCHED) { repository.refresh(show.id) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val setup = async(start = CoroutineStart.UNDISPATCHED) {
                repository.refresh(movie.id, explicit = true, demandOwner = DefaultDnsOwner())
            }
            assertNull(independentControl.stopped)
            assertEquals(mapOf(null to 1), repository.cessation.outstanding.single().demand)
            release.countDown()
            assertEquals(PreviewRefreshStatus.COMPLETE, independent.await().status)
            assertEquals(PreviewRefreshStatus.COMPLETE, setup.await().status)
        } finally {
            release.countDown()
            scope.cancel()
        }
    }

    @Test fun playbackDemandKeepsTheBackgroundProgrammeAndHonoursRuntimeFreshness() = runBlocking {
        val scope = repositoryScope()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val requests = AtomicInteger()
        val store = AtomicPreviewCatalogueStorage(folder.newFile())
        fun preview(programme: Programme) = row("${programme.id}.playing.preview", "Trailer").put("playables", JSONArray().put(JSONObject().put("assets",
            JSONObject().put("hlsUrl", "https://play-edge.itunes.apple.com/master.m3u8?runtime=private"))))
        var time = start
        var expiry: Instant? = time.plusSeconds(30)
        try {
            val repository = repository(store, scope, { time }) { task, control ->
                val programme = programmes.programmes.single { it.id == task.url.pathSegments.last() }
                if (requests.incrementAndGet() == 1) {
                    entered.countDown()
                    assertTrue(release.await(5, TimeUnit.SECONDS))
                    assertNull(control.stopped)
                }
                val response = reply(task, collection(programme, preview(programme)).toString())
                HttpReply(response.transfer, response.body, freshUntilUtc = expiry)
            }
            val background = async(start = CoroutineStart.UNDISPATCHED) {
                repository.refresh(show.id, runtimeAssets = true, route = "network")
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val selected = async(start = CoroutineStart.UNDISPATCHED) {
                repository.refresh(show.id, runtimeAssets = true, route = "network")
            }
            val other = async(start = CoroutineStart.UNDISPATCHED) {
                repository.refresh(movie.id, runtimeAssets = true, route = "network")
            }
            release.countDown()
            assertSame(background.await(), selected.await())
            assertEquals(PreviewRefreshStatus.COMPLETE, other.await().status)
            assertSame(selected.await(), repository.refresh(show.id, runtimeAssets = true, route = "network"))
            assertEquals(2, requests.get())

            time = time.plusSeconds(30)
            expiry = null
            assertEquals(PreviewRefreshStatus.FRESH_LOCAL, repository.refresh(show.id).status)
            repeat(2) { assertTrue(repository.refresh(show.id, runtimeAssets = true, route = "network").assets.isNotEmpty()) }
            assertEquals(4, requests.get())
            assertFalse(checkNotNull(store.read()).contains("runtime=private"))
        } finally {
            release.countDown()
            scope.cancel()
        }
    }

    private fun repository(
        store: PreviewCatalogueStorage, scope: CoroutineScope, clock: () -> Instant = { start },
        fetch: (HttpTask, ProbeControl) -> HttpReply,
    ) = PreviewCatalogueRepository(programmes, bundled, store, PublicPreviewDiscovery(fetch), scope, clock)

    private fun repositoryScope() = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun reply(task: HttpTask, body: String, status: Int = 200, retryAfter: String? = null) =
        HttpReply(Transfer(task.url.host, if (status == 200) Outcome.COMPLETE else Outcome.HTTP_ERROR,
            null, SocketEvidence("app_default_unverified"), status = status), body.encodeToByteArray(), retryAfter = retryAfter)

    private fun row(id: String, title: String) = JSONObject().put("id", id).put("title", title).put("type", "Preview")

    private fun collection(programme: Programme, vararg rows: JSONObject): JSONObject {
        val shelf = JSONObject().put("id", "uts.col.Trailers.${programme.id}").put("items", JSONArray(rows.toList()))
        val data = JSONObject()
            .put("content", JSONObject().put("id", programme.id).put("type", programme.type.identity))
            .put("canvas", JSONObject().put("shelves", JSONArray().put(shelf)))
        return JSONObject().put("data", data)
    }
}
