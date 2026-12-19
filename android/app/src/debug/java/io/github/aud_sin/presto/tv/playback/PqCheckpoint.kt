package io.github.aud_sin.presto.tv.playback

import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.Uri
import android.os.SystemClock
import android.util.AtomicFile
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.annotation.OptIn
import androidx.lifecycle.Lifecycle
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import io.github.aud_sin.presto.tv.measurement.CataloguePreview
import io.github.aud_sin.presto.tv.measurement.DnsCatalogue
import io.github.aud_sin.presto.tv.measurement.PreviewAvailability
import io.github.aud_sin.presto.tv.measurement.PreviewCatalogueView
import io.github.aud_sin.presto.tv.measurement.PreviewMediaAssets
import io.github.aud_sin.presto.tv.measurement.PreviewMetadata
import io.github.aud_sin.presto.tv.measurement.PreviewRefreshResult
import io.github.aud_sin.presto.tv.measurement.PreviewRefreshStatus
import io.github.aud_sin.presto.tv.measurement.parseHlsManifest
import io.github.aud_sin.presto.tv.measurement.parseIpv4
import io.github.aud_sin.presto.tv.measurement.readPublicMetadata
import io.github.aud_sin.presto.tv.network.AndroidNetworks
import io.github.aud_sin.presto.tv.network.ProbeControl
import io.github.aud_sin.presto.tv.playback.setup.At2Initialisation
import io.github.aud_sin.presto.tv.playback.setup.NativeAt2Assessment
import io.github.aud_sin.presto.tv.playback.setup.PlaybackSetup
import io.github.aud_sin.presto.tv.playback.setup.SetupCompatibility
import io.github.aud_sin.presto.tv.playback.setup.SetupMaterialEvidence
import io.github.aud_sin.presto.tv.playback.setup.SetupMaterialOutcome
import io.github.aud_sin.presto.tv.playback.setup.SetupMediaValidity
import io.github.aud_sin.presto.tv.playback.setup.SetupPreviewCandidate
import io.github.aud_sin.presto.tv.playback.setup.assessPlaybackCompatibility
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject

internal const val PQ_ENTRY = "pq_provenance"
internal const val PQ_VERSION = "pq-v1"
internal const val PQ_HOST = "presto-pq-fixture.apple.com"
internal const val PQ_REQUESTS = 12
internal val PQ_PLAYLISTS = setOf("pattern/index.m3u8", "alternate/index.m3u8", "audio/index.m3u8")
private val pqMaster = "https://$PQ_HOST/$PQ_VERSION/master.m3u8".toHttpUrl()
private const val PQ_WINDOW_MS = 25_000L
private const val PQ_TAG = "PrestoNativeMembers"
private val pqDigest = Regex("[0-9a-f]{64}")

internal class PqFixtureRoute(val sizes: Map<String, Long>)

@OptIn(UnstableApi::class)
internal class PqFailFastLoadPolicy(
    private val onFailure: (LoadErrorHandlingPolicy.LoadErrorInfo) -> Unit,
) : LoadErrorHandlingPolicy {
    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        onFailure(loadErrorInfo)
        return C.TIME_UNSET
    }

    override fun getFallbackSelectionFor(options: LoadErrorHandlingPolicy.FallbackOptions,
        loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): LoadErrorHandlingPolicy.FallbackSelection? {
        onFailure(loadErrorInfo)
        return null
    }

    override fun getMinimumLoadableRetryCount(dataType: Int): Int = 0
}

private fun ByteArray.digest(): String = MessageDigest.getInstance("SHA-256").digest(this)
    .joinToString("") { "%02x".format(it) }

/** Runs only from the separately provisioned, one-shot Debug fixture directory. */
@OptIn(UnstableApi::class)
internal suspend fun ComponentActivity.runPqCheckpoint() {
    val folder = File(noBackupFilesDir, PQ_VERSION)
    var transport: PlaybackSessionTransport? = null
    var native: NativePlaybackAttempt? = null
    var meterAdmission: PlaybackMeterAdmission<androidx.media3.exoplayer.upstream.DefaultBandwidthMeter>? = null
    var account: CheckpointAdmission? = null
    val resources = SupplementaryResources()
    try {
        withTimeout(3_000) { while (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) delay(20) }
        val (plan, manifest) = withContext(Dispatchers.IO) {
            val plan = JSONObject(File(folder, "go.json").readBounded(4096).decodeToString())
            val id = plan.getString("attempt")
            require(plan.getString("version") == PQ_VERSION && UUID.fromString(id).toString() == id &&
                listOf("authority", "apk", "ca", "fixture").all { pqDigest.matches(plan.getString(it)) })
            val bytes = File(folder, "fixture.json").readBounded(8192)
            require(bytes.digest() == plan.getString("fixture") && File(folder, "ca.pem").sha256() == plan.getString("ca") &&
                File(applicationInfo.sourceDir).sha256() == plan.getString("apk"))
            check(File(folder, "spent").createNewFile())
            plan to JSONObject(bytes.decodeToString())
        }
        val attemptId = plan.getString("attempt")
        fun emit(event: String) { Log.i(PQ_TAG, "$attemptId $event") }
        val peer = requireNotNull(parseIpv4(plan.getString("peer"))).also { require(it.isSiteLocalAddress) }
        val television = requireNotNull(parseIpv4(plan.getString("television"))).also { require(it.isSiteLocalAddress && it != peer) }
        val objectNames = setOf("master.m3u8") + PQ_PLAYLISTS.flatMap { playlist ->
            listOf(playlist, playlist.replace("index.m3u8", "init.mp4"), playlist.replace("index.m3u8", "part-00.m4s"))
        }
        val inventory = manifest.getJSONObject("files")
        require(manifest.getString("version") == PQ_VERSION && inventory.keys().asSequence().toSet() == objectNames)
        val sizes = objectNames.associate { name ->
            val item = inventory.getJSONObject(name)
            require(pqDigest.matches(item.getString("sha256")))
            "/$PQ_VERSION/$name" to item.getLong("bytes").also { require(it in 1..256 * 1024L) }
        }
        val admission = CheckpointAdmission(CheckpointScenario.BASIC, peer, 24, 2 * 1024 * 1024, PQ_WINDOW_MS,
            trace = ::emit, pq = PqFixtureRoute(sizes)) { operations, bytes, ms ->
            val outcome = JSONObject().put("attempt", attemptId).put("operations", operations).put("charged", bytes).put("ms", ms)
            val record = AtomicFile(File(folder, "client-settled.json"))
            val stream = record.startWrite()
            try {
                stream.write(outcome.toString().encodeToByteArray())
                record.finishWrite(stream)
            } catch (failure: Exception) {
                record.failWrite(stream)
                throw failure
            }
        }.also { account = it }
        val networks = AndroidNetworks(requireNotNull(getSystemService(ConnectivityManager::class.java)))
        val setup = PlaybackSetup.open(DnsCatalogue.load { assets.open(it).bufferedReader().use { reader -> reader.readText() } }, networks)
        val material = try {
            setup.confirmCurrentNetworkDns()
            val binding = requireNotNull(setup.receiveAutomaticNetwork(setup.state.value))
            val bound = withContext(NonCancellable + Dispatchers.IO) {
                PlaybackSessionTransport.open(this@runPqCheckpoint, networks, binding.dns, PlaybackTransportRoute(
                    resolve = { name, _ -> admission.resolve(name) }, tls = fixtureTrust(File(folder, "ca.pem")),
                    admission = admission, retirement = resources,
                    eligible = { link -> link.addresses.any { it.address == television &&
                        IpPrefix(it.address, it.prefixLength).contains(peer) } },
                    loadErrorHandlingPolicy = PqFailFastLoadPolicy { failure ->
                        if (admission.reportPqLoadFailure()) {
                            emit("pqLoadError type=${failure.mediaLoadData.dataType} count=${failure.errorCount} " +
                                "failure=${failure.exception.javaClass.simpleName}")
                        }
                    },
                    singleExchangeMediaCalls = true,
                ), expected = binding).also { transport = it }
            }
            val masterDigest = inventory.getJSONObject("master.m3u8").getString("sha256")
            withTimeout(8_000) { preparePqMaterial(setup, bound, masterDigest) }
        } finally { setup.close() }
        emit("ownerPrepared=true at2=exact cfat=two-compatible-video-members")
        val bound = checkNotNull(transport)
        val meter = receiveCheckpointMeter(
            request = { playbackMeterAdmission(this, admission.deadline) },
            qualified = { lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && bound.isCurrent() },
            register = { meterAdmission = it }, settled = { }, closeTransport = bound::close,
        ) ?: error("The fixture Meter was not admitted.")
        val observer = PqNativeObservation(emit = ::emit)
        val playback = NativePlaybackAttempt.create(this, bound, Uri.parse(pqMaster.toString()), meter,
            initiallyPlaying = false, observeRetirement = true, preparedMaterial = material, observation = observer)
        native = playback
        observer.attempt = playback
        playback.attempt.attachHost(this)
        playback.attempt.prepare()
        fun active() = SystemClock.elapsedRealtime() < admission.deadline && admission.cutOffAt() == null &&
            playback.attempt.state.value.let { it.terminal == null && it.failure == null }
        while (active() && observer.selectionObserved == null) delay(20)
        if (active() && observer.selectionObserved == true) {
            observer.removeMedia()
            while (active() && observer.releaseObserved == null) delay(20)
        }
        emit("observations selector=${observer.selectionObserved} release=${observer.releaseObserved}")
    } catch (failure: Exception) {
        if (failure is CancellationException && failure !is kotlinx.coroutines.TimeoutCancellationException) throw failure
        Log.i(PQ_TAG, "attemptIncomplete failure=${failure.javaClass.simpleName}")
    } finally {
        withContext(NonCancellable) {
            native?.attempt?.stop()
            transport?.close()
            meterAdmission?.cancel()
            val admission = account
            if (admission != null) {
                if (transport == null) { admission.closeAdmission(); admission.retired() }
                fun retired() = resources.retired() && admission.ownedSocketsRetired() &&
                    admission.retirement.value == "HTTP Calls retired; client balance settled." &&
                    native?.let { it.playbackWorker?.isAlive == false && it.attempt.state.value.release == PlayerRelease.RETURNED &&
                        it.presentation.player.value == null } != false && meterAdmission?.retired() != false
                val deadline = (admission.cutOffAt() ?: SystemClock.elapsedRealtime()) + admission.retirementMs
                while (!retired() && SystemClock.elapsedRealtime() < deadline) delay(20)
                Log.i(PQ_TAG, "physicalRetirement=${retired()} ${resources.status()} ${admission.status()}")
                admission.finishSocketObservation()
            }
            finish()
        }
    }
}

private suspend fun ComponentActivity.preparePqMaterial(setup: PlaybackSetup, transport: PlaybackSessionTransport,
    masterDigest: String): SetupMaterialEvidence = coroutineScope {
    val metadata = PreviewMetadata("pq-preview", "pq-programme", "Native member fixture", null, null, null, 3)
    val row = CataloguePreview(metadata, PreviewAvailability.AVAILABLE)
    val candidate = requireNotNull(SetupPreviewCandidate.receive(metadata.programmeId,
        PreviewRefreshResult(PreviewRefreshStatus.COMPLETE, PreviewCatalogueView(metadata.programmeId, listOf(row), null),
            mapOf(metadata.id to PreviewMediaAssets(listOf(pqMaster)))), row))
    val operation = setup.beginMaterialOperation(coroutineContext.job, null)
    try {
        check(setup.beginCandidate(operation, candidate))
        val (text, uri) = withContext(Dispatchers.IO) {
            readPublicMetadata(pqMaster, "master_playlist") { task ->
                transport.readPreparation(task, ProbeControl(), 3_000) { null }.reply.also { reply ->
                    check(reply.transfer.tlsVerified && reply.body.digest() == masterDigest)
                }
            }
        }
        val manifest = parseHlsManifest(text, uri)
        val evidence = SetupMaterialEvidence(pqMaster, manifest, text)
        check(setup.commitMaterial(operation, candidate, evidence) == SetupMaterialOutcome.COMMITTED)
        val assessment = async(start = CoroutineStart.LAZY) {
            withTimeoutOrNull(4_000) { assessPlaybackCompatibility(text, manifest, NativeAt2Assessment(applicationContext)) }
                ?: SetupCompatibility.Insufficient
        }
        val reception = requireNotNull(setup.beginAt2Reception(operation, evidence, assessment, null))
        check(setup.receiveCompatibility(reception, assessment.await()))
    } finally { setup.endMaterialOperation(operation) }
    val expected = setup.state.value
    check(expected.at2Initialisation is At2Initialisation.ExactRequest && expected.mediaOptions.validity == SetupMediaValidity.SUPPORTED &&
        expected.mediaOptions.automatic && expected.mediaOptions.video.size == 2 && expected.mediaOptions.audio.size == 1)
    requireNotNull(setup.receivePreparedMaterial(expected))
}
