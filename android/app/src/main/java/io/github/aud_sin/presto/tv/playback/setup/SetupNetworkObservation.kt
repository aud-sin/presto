package io.github.aud_sin.presto.tv.playback.setup

import android.os.Build
import android.os.Handler
import android.os.Looper
import io.github.aud_sin.presto.tv.network.AndroidNetworks
import io.github.aud_sin.presto.tv.network.LocalLinkDetails
import io.github.aud_sin.presto.tv.network.VpnObservation
import java.io.Closeable

internal data class SetupObservedNetwork<T : Any>(
    val connection: T,
    val transport: String,
    val isDefault: Boolean,
    val link: LocalLinkDetails?,
)

internal data class SetupNetworkSnapshot<T : Any>(
    val vpn: VpnObservation,
    val physical: List<SetupObservedNetwork<T>>,
)

/** Receives the shared observer on the Setup owner thread and scopes identities to observed connections. */
internal class SetupNetworkObservation<T : Any>(
    private val read: () -> SetupNetworkSnapshot<T>,
    private val post: (() -> Unit) -> Unit,
    private val canObservePrivateDns: Boolean,
    private val receive: (VpnObservation, List<SetupNetworkEvidence>) -> Unit,
) : Closeable {
    private val targets = mutableMapOf<T, ExplicitPlaybackNetwork>()
    private val lost = mutableSetOf<T>()
    private var vpn = VpnObservation.UNAVAILABLE
    private var evidence = emptyList<SetupNetworkEvidence>()
    private var subscription: Closeable? = null
    private var queued = false
    private var closed = false

    val isSettled: Boolean get() = !closed && subscription != null && !queued

    fun connection(target: ExplicitPlaybackNetwork): T? =
        targets.entries.singleOrNull { it.value === target }?.key

    fun start(observe: (() -> Unit, (T) -> Unit, (T) -> Unit, () -> Unit) -> Closeable) {
        subscription = try {
            observe(::changed, ::physicalLost, ::physicalAvailable, ::vpnDetected)
        } catch (_: RuntimeException) {
            close()
            publish(VpnObservation.UNAVAILABLE, emptyList())
            return
        }
        refresh()
    }

    private fun changed() {
        if (closed || queued) return
        queued = true
        publish(vpn, evidence)
        post(::settlePending)
    }

    fun settlePending() {
        if (closed || !queued) return
        queued = false
        refresh()
    }

    fun revalidate() {
        if (closed || subscription == null) return
        queued = false
        refresh()
    }

    private fun physicalLost(connection: T) {
        if (closed) return
        lost.add(connection)
        val target = targets.remove(connection) ?: return
        publish(vpn, evidence.filterNot { it.target === target })
    }

    private fun physicalAvailable(connection: T) {
        if (!closed) lost.remove(connection)
    }

    private fun vpnDetected() {
        if (!closed) publish(VpnObservation.DETECTED, evidence)
    }

    private fun refresh() {
        val snapshot = try {
            read()
        } catch (_: RuntimeException) {
            publish(VpnObservation.UNAVAILABLE, emptyList())
            return
        }
        val physical = snapshot.physical.associateBy { it.connection }
        lost.retainAll(physical.keys)
        targets.keys.retainAll(physical.keys)
        val current = physical.values.filterNot { it.connection in lost }.map { observed ->
            val target = targets[observed.connection]?.takeIf { it.transport == observed.transport }
                ?: ExplicitPlaybackNetwork(observed.transport).also { targets[observed.connection] = it }
            SetupNetworkEvidence(target, observed.isDefault, observed.link, canObservePrivateDns)
        }
        publish(snapshot.vpn, current)
    }

    private fun publish(vpn: VpnObservation, evidence: List<SetupNetworkEvidence>) {
        this.vpn = vpn
        this.evidence = evidence
        receive(vpn, evidence)
    }

    override fun close() {
        if (closed) return
        closed = true
        targets.clear()
        lost.clear()
        evidence = emptyList()
        subscription?.close()
        subscription = null
    }
}

internal fun PlaybackSetup.observeAndroidNetworks(networks: AndroidNetworks) {
    val handler = Handler(Looper.getMainLooper())
    check(Looper.myLooper() == handler.looper)
    observeNetworks(read = {
        val snapshot = networks.snapshot()
        SetupNetworkSnapshot(snapshot.vpn, snapshot.physical.map { physical ->
            val link = if (snapshot.vpn == VpnObservation.NOT_DETECTED) {
                try {
                    networks.selectedLink(physical.network)
                } catch (_: RuntimeException) {
                    null
                }
            } else null
            SetupObservedNetwork(physical.network, physical.transport, physical.isDefault, link)
        })
    }, post = { work -> handler.post { work() } }, canObservePrivateDns = Build.VERSION.SDK_INT >= 28,
        observe = { changed, lost, available, vpn ->
            networks.observe(changed, physicalLost = lost, vpnDetected = vpn, handler = handler,
                physicalAvailable = available)
        })
}
