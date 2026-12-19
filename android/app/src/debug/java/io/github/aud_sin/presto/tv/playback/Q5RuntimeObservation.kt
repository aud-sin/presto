package io.github.aud_sin.presto.tv.playback

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.upstream.BandwidthMeter
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicLong

/** Lower bounds from native emissions. Zero-duration ends can be absent from the public callback stream. */
internal class Q5NativeSamples {
    var count = 0
        private set
    var elapsedMs = 0L
        private set
    var bytes = 0L
        private set
    var installed = false
        private set
    var removed = false
        private set
    private var sealed = false
    private var removeListener: (() -> Unit)? = null

    fun install(remove: () -> Unit) {
        check(!installed && !sealed)
        installed = true
        removeListener = remove
    }

    fun record(at: Long, cutOff: Long?, elapsed: Int, transferred: Long): Boolean? {
        if (sealed || cutOff != null && at >= cutOff) return null
        count++
        elapsedMs += elapsed
        bytes += transferred
        // Media3 1.11.1 assigns the sliding percentile on positive-duration ends after either
        // warm-up threshold. This observation neither reconstructs nor sets the estimate.
        return elapsed > 0 && (elapsedMs >= 2_000 || bytes >= 524_288)
    }

    fun seal() {
        sealed = true
        val remove = removeListener ?: return
        removeListener = null
        remove()
        removed = true
    }
}

/** Only weak references cross Runtime boundaries, including when the earlier objects have been collected. */
internal class Q5RuntimeIdentities {
    private var window: String? = null
    private val prior = mutableListOf<List<WeakReference<Any>>>()

    @Synchronized
    fun separate(window: String, player: Any, presentation: Any, meter: Any, transport: Any): Boolean {
        if (this.window != window) {
            this.window = window
            prior.clear()
        }
        val owned = listOf(player, presentation, meter, transport)
        val distinct = owned.indices.all { i -> owned.take(i).none { it === owned[i] } } &&
            prior.none { earlier -> earlier.any { ref -> owned.any { it === ref.get() } } }
        if (distinct) prior += owned.map(::WeakReference)
        return distinct
    }
}

@OptIn(UnstableApi::class)
internal class Q5RuntimeObservation(
    private val input: Q5Input,
    private val admission: CheckpointAdmission,
    private val emit: (String) -> Unit,
) : NativePlaybackObservation {
    private val runtime = runtimes.incrementAndGet()
    private val samples = Q5NativeSamples()
    private var meter: DefaultBandwidthMeter? = null
    private var transport: WeakReference<PlaybackTransportEvidence>? = null
    private var priorBps: Long? = null
    var playerReleased = false
        private set
    private var firstSampleInformedAt: Long? = null
    private val listener = BandwidthMeter.EventListener(::sample)

    fun meterConstructed(at: Long) {
        // Runs on the shared serial executor after the Observer-processed non-Unknown check.
        log("meterConstructed elapsed=$at observerKnown=true resetOnNetworkTypeChange=false")
    }

    fun meterAdmitted(owned: DefaultBandwidthMeter) {
        check(meter == null)
        meter = owned
        priorBps = owned.bitrateEstimate
        log("meterAdmitted initialPriorBps=$priorBps samples=0 beforePrepare=true elapsed=${now()}")
    }

    override fun constructed(player: ExoPlayer, presentation: Player, builderMeter: DefaultBandwidthMeter,
        transport: PlaybackSessionTransport) {
        check(builderMeter === meter && player !== presentation)
        check(identities.separate(input.window, player, presentation, builderMeter, transport))
        this.transport = WeakReference(transport.evidence)
        builderMeter.addEventListener(Handler(Looper.getMainLooper()), listener)
        samples.install { builderMeter.removeEventListener(listener) }
        log("playerConstructed player=$runtime presentation=$runtime-wrapper distinctPresentation=true " +
            "transport=${transport.evidence.snapshot().scope.session} builderOwnsMeter=true separateFromPrior=true " +
            "listenerInstalled=true elapsed=${now()}")
    }

    override fun releasing() {
        val wasRemoved = samples.removed
        samples.seal()
        meter = null
        if (!wasRemoved && samples.removed) {
            log("listenerRemoved=true samples=${samples.count} elapsed=${now()}")
        }
    }

    override fun released(released: Boolean, presentationDetached: Boolean) {
        playerReleased = released && presentationDetached
        log("actualPlayerReleased=$released presentationDetached=$presentationDetached elapsed=${now()}")
    }

    fun command(name: String, apply: () -> Boolean) {
        log("command=$name phase=before estimateBps=${meter?.bitrateEstimate} elapsed=${now()}")
        val applied = apply()
        log("command=$name phase=after applied=$applied estimateBps=${meter?.bitrateEstimate} elapsed=${now()}")
    }

    fun reportSeal(before: PlaybackEvidenceSnapshot, after: PlaybackEvidenceSnapshot): Boolean {
        val stable = before.cutOffMs != null && before == after
        val witness = firstSampleInformedAt
        val media = before.bodyIncrements.count { it.isMediaBefore(witness) }
        log("sealStable=$stable cutOff=${before.cutOffMs} samples=${samples.count} " +
            "nativeSampleInformedAt=$witness mediaBodyIncrementsBeforeWitness=$media " +
            "bodyEvidenceLostThrough=${before.bodyEvidenceLostThroughMs} " +
            "listenerInstalled=${samples.installed} listenerRemoved=${samples.removed}")
        transport = null
        return stable && samples.installed && samples.removed
    }

    private fun sample(elapsedMs: Int, transferred: Long, estimate: Long) {
        val received = now()
        val evidence = transport?.get()
        val cutOff = listOfNotNull(admission.cutOffAt(), evidence?.sealedCutOffMs).minOrNull()
        val informed = samples.record(received, cutOff, elapsedMs, transferred)
        if (informed == null) {
            log("sampleRejected received=$received cutOff=$cutOff")
            return
        }
        val mediaAvailable = evidence?.snapshot()?.bodyIncrements?.any { it.isMediaBefore(received) }
        if (informed && transferred > 0 && firstSampleInformedAt == null) firstSampleInformedAt = received
        log("nativeSample sequence=${samples.count} received=$received elapsedMs=$elapsedMs bytes=$transferred " +
            "estimateBps=$estimate observedElapsedMs=${samples.elapsedMs} observedBytes=${samples.bytes} " +
            "nativePercentileBranchSupported=$informed actualMediaBodyObserved=$mediaAvailable")
    }

    private fun PlaybackBodyIncrement.isMediaBefore(at: Long?) =
        at != null && occurredAtMs <= at && (mediaBytes ?: 0) > 0 && role in mediaRoles

    private fun log(message: String) = emit("process=$q5Process slot=${input.slot} runtime=$runtime meter=$runtime-meter $message")

    private companion object {
        val runtimes = AtomicLong()
        val identities = Q5RuntimeIdentities()
        val mediaRoles = setOf(PlaybackLoadRole.VIDEO, PlaybackLoadRole.VIDEO_CONTAINING, PlaybackLoadRole.AUDIO)
        fun now() = SystemClock.elapsedRealtime()
    }
}

/** Covers factory failure and cancellation before a native owner can take over the Transport. */
internal suspend fun <T : Any> receiveCheckpointMeter(
    request: () -> PlaybackMeterAdmission<T>,
    qualified: suspend () -> Boolean,
    register: (PlaybackMeterAdmission<T>) -> Unit,
    settled: (PlaybackMeterAdmission<T>) -> Unit,
    closeTransport: () -> Unit,
): T? {
    var accepted: T? = null
    try {
        val pending = request()
        try {
            register(pending)
            accepted = pending.receive(qualified)
            return accepted
        } finally {
            pending.cancel()
            settled(pending)
        }
    } finally {
        if (accepted == null) closeTransport()
    }
}
