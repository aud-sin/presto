package io.github.aud_sin.presto.tv.playback

import android.graphics.Bitmap
import io.github.aud_sin.presto.tv.PUBLIC_PREVIEW_TIMEOUT_MS
import io.github.aud_sin.presto.tv.measurement.ArtworkMetadata
import io.github.aud_sin.presto.tv.measurement.ArtworkRepresentation
import io.github.aud_sin.presto.tv.measurement.DiscoveryFailure
import io.github.aud_sin.presto.tv.measurement.PreviewCatalogueRepository
import io.github.aud_sin.presto.tv.measurement.PreviewCatalogueView
import io.github.aud_sin.presto.tv.measurement.PreviewRefreshResult
import io.github.aud_sin.presto.tv.measurement.Programme
import io.github.aud_sin.presto.tv.playback.artwork.ArtworkCandidate
import io.github.aud_sin.presto.tv.playback.artwork.ArtworkIdentity
import io.github.aud_sin.presto.tv.playback.artwork.ArtworkLoader
import io.github.aud_sin.presto.tv.playback.artwork.ArtworkPriority
import io.github.aud_sin.presto.tv.playback.artwork.ArtworkRequest
import io.github.aud_sin.presto.tv.playback.artwork.ArtworkResult
import io.github.aud_sin.presto.tv.playback.artwork.backgroundCandidates
import io.github.aud_sin.presto.tv.playback.setup.PlaybackPreparationCache
import io.github.aud_sin.presto.tv.playback.setup.SetupMaterialIdentity
import io.github.aud_sin.presto.tv.playback.setup.SetupPreviewCandidate
import io.github.aud_sin.presto.tv.playback.setup.ownedPreparationExchange
import java.io.Closeable
import java.io.IOException
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONException

/** Playback prepares metadata and Artwork on the ordinary app route before any Session exists. */
internal class PlaybackPreload(
    private val openCatalogue: suspend () -> PreviewCatalogueRepository,
    private val metadata: PlaybackMetadataHttp,
    private val cache: PlaybackPreparationCache,
    private val route: () -> Any?,
    val artwork: ArtworkLoader<Bitmap>.Admission?,
    private val observeRoute: (() -> Unit) -> Closeable,
) {
    private var catalogue: PreviewCatalogueRepository? = null
    private var preferredProgramme: String? = null
    private var preferredPreview: SetupMaterialIdentity? = null
    private var host: Any? = null
    private var routeObserver: Closeable? = null
    private var observedRoute: Any? = null
    private var sweepRoute: Any? = null
    private val visited = mutableSetOf<String>()
    private val warmedPreviews = mutableSetOf<SetupMaterialIdentity>()
    private val warmedArtwork = mutableSetOf<ArtworkRequest>()
    private val lifecycle = PlaybackPreparationLifecycle(CoroutineScope(SupervisorJob() + Dispatchers.Main),
        prepare = ::sweep, suspendArtwork = { artwork?.suspendDemand() }, resumeArtwork = { artwork?.resumeDemand() },
        awaitNetworkRelease = {
            catalogue?.awaitWithdrawnRefreshes()
            artwork?.awaitWithdrawnWorkers()
            withContext(Dispatchers.IO) { metadata.retireIdleConnections() }
            catalogue?.cessation?.let {
                it.outstanding.isEmpty() && it.unconfirmedSettlement == null
            } != false && artwork?.cessation()?.activeResourcesReleased != false
        })

    fun foreground(owner: Any, visible: Boolean) {
        if (visible) {
            host = owner
            if (routeObserver == null) {
                observedRoute = route()
                routeObserver = runCatching { observeRoute(::routeChanged) }.getOrNull()
            }
        } else if (host === owner) {
            host = null
            routeObserver?.close()
            routeObserver = null
        }
        lifecycle.foreground(host != null)
    }

    private fun routeChanged() {
        val current = route()
        if (host != null && current != observedRoute) {
            observedRoute = current
            lifecycle.restart()
        }
    }

    fun prioritise(programmeId: String, preview: SetupMaterialIdentity? = null) {
        preferredProgramme = programmeId
        preferredPreview = preview
    }

    fun hold() = lifecycle.hold()
    suspend fun awaitRelease() = lifecycle.awaitRelease()

    private suspend fun sweep() = coroutineScope {
        val repository = try {
            openCatalogue().also { catalogue = it }
        } catch (_: IOException) {
            return@coroutineScope
        } catch (_: JSONException) {
            return@coroutineScope
        } catch (_: IllegalArgumentException) {
            return@coroutineScope
        }
        val context = route() ?: return@coroutineScope
        if (sweepRoute != context) {
            sweepRoute = context
            visited.clear()
            warmedPreviews.clear()
        }
        val programmes = repository.programmes.displayed(simplifiedChinese = false)
        val artworkJob = launch {
            // Bundled and persisted Artwork can warm while public discovery is in progress.
            val remaining = programmes.toMutableList()
            while (remaining.isNotEmpty()) {
                val programme = nextProgramme(remaining)
                remaining.remove(programme)
                warmArtwork(repository.local(programme.id))
            }
        }
        val ready = Channel<PreviewRefreshResult>(capacity = 1)
        val discovery = launch {
            try {
                val remaining = programmes.filterNot { it.id in visited }.toMutableList()
                while (remaining.isNotEmpty() && route() == context) {
                    val programme = nextProgramme(remaining)
                    remaining.remove(programme)
                    ready.send(refresh(repository, programme, context))
                }
            } finally {
                ready.close()
            }
        }
        for (result in ready) {
            if (route() != context) break
            val programmeId = result.catalogue.programmeId
            coroutineScope {
                launch { warmArtwork(result.catalogue) }
                val previews = result.catalogue.selectable.toMutableList()
                while (previews.isNotEmpty() && route() == context) {
                    val row = previews.firstOrNull { it.metadata.id == preferredPreview?.previewId } ?: previews.first()
                    previews.remove(row)
                    val candidate = SetupPreviewCandidate.receive(programmeId, result, row) ?: continue
                    if (candidate.identity !in warmedPreviews) {
                        warmPreview(candidate)
                        warmedPreviews += candidate.identity
                    }
                }
            }
            if (route() == context) visited += programmeId
        }
        discovery.cancel()
        ready.cancel()
        artworkJob.join()
    }

    private fun nextProgramme(programmes: List<Programme>) =
        programmes.firstOrNull { it.id == preferredProgramme } ?: programmes.first()

    private suspend fun refresh(repository: PreviewCatalogueRepository, programme: Programme,
        context: Any): PreviewRefreshResult {
        suspend fun read() = repository.refresh(programme.id, preserveOtherDemand = true, runtimeAssets = true, route = context)
        val first = read()
        val retryAt = first.retryAt ?: return first
        val wait = Duration.between(Instant.now(), retryAt)
        delay(runCatching(wait::toMillis).getOrDefault(Long.MAX_VALUE).coerceAtLeast(0))
        return if (route() == context) read() else first
    }

    private suspend fun warmArtwork(view: PreviewCatalogueView) {
        val owner = artwork ?: return
        val poster = (view.poster as? ArtworkMetadata.Usable)?.let {
            ArtworkCandidate(ArtworkIdentity(view.programmeId), it).request(ArtworkRepresentation.POSTER, 0)
        }
        val requests = listOfNotNull(poster) + view.backgroundCandidates().flatMap {
            listOf(it.request(ArtworkRepresentation.THUMBNAIL, 0), it.request(ArtworkRepresentation.HERO, 0))
        }
        for (request in requests) {
            if (request in warmedArtwork) continue
            val lease = owner.demand(request, ArtworkPriority.PRELOAD) ?: continue
            try {
                if (lease.result.first { it != ArtworkResult.Pending } == ArtworkResult.Prepared) warmedArtwork += request
            } finally {
                lease.close()
            }
        }
    }

    private suspend fun warmPreview(candidate: SetupPreviewCandidate) {
        try {
            withTimeoutOrNull(PUBLIC_PREVIEW_TIMEOUT_MS.toLong()) {
                val evidence = cache.master(candidate.masters.first()) { task ->
                    ownedPreparationExchange { metadata.read(task, it, PUBLIC_PREVIEW_TIMEOUT_MS) }
                }
                val manifest = evidence.declarations
                if (io.github.aud_sin.presto.tv.BuildConfig.DEBUG) {
                    android.util.Log.d("PrestoPreparation", "declarations video=${manifest.variants.size} " +
                        "audio=${manifest.audio.size} text=${manifest.text.size}")
                }

            }
        } catch (_: DiscoveryFailure) {
            // The ordinary selection path retains its own retry and failure presentation.
        } catch (_: IOException) {
            // A later Preview can still prepare when a single resource fails.
        }
    }
}

/** Main-thread ownership shared by Benchmark and Formal Playback. */
internal class PlaybackPreparationLifecycle(
    private val scope: CoroutineScope,
    private val prepare: suspend () -> Unit,
    private val suspendArtwork: () -> Unit,
    private val resumeArtwork: () -> Unit,
    private val awaitNetworkRelease: suspend () -> Boolean,
) {
    private var visible = false
    private val holds = mutableSetOf<Any>()
    private var worker: Job? = null
    private var enabled = false

    fun foreground(visible: Boolean) {
        this.visible = visible
        update()
    }

    fun hold(): Closeable {
        val token = Any()
        holds += token
        update()
        return Closeable {
            if (holds.remove(token)) update()
        }
    }

    suspend fun awaitRelease(): Boolean {
        check(holds.isNotEmpty())
        worker?.join()
        return awaitNetworkRelease()
    }

    fun restart() {
        if (enabled) {
            worker?.cancel()
            start()
        }
    }

    private fun update() {
        val next = visible && holds.isEmpty()
        if (next == enabled) return
        enabled = next
        if (!next) {
            suspendArtwork()
            worker?.cancel()
            return
        }
        resumeArtwork()
        start()
    }

    private fun start() {
        val previous = worker
        worker = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            withContext(NonCancellable) { previous?.join() }
            currentCoroutineContext().ensureActive()
            yield()
            prepare()
        }
    }
}
