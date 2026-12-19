package io.github.aud_sin.presto.tv.network

import java.io.IOException

internal class ProbeFailure(message: String) : IOException(message)

internal enum class StopKind { CANCELLED, NETWORK_LOST, VPN, DEADLINE }
internal data class ProbeStop(val reason: String, val kind: StopKind)

/** An opaque operation identity. The group identifies its owner without retaining the owner object. */
internal class DefaultDnsOwner(val group: Any = Any())

internal class ProbeControl(val defaultDnsOwner: DefaultDnsOwner = DefaultDnsOwner()) {
    private var cancellation: (() -> Unit)? = null

    @Volatile
    var stopped: ProbeStop? = null
        private set
    val stopReason get() = stopped?.reason

    @Synchronized
    fun stop(reason: String, kind: StopKind = StopKind.CANCELLED) {
        if (stopped != null) return
        stopped = ProbeStop(reason, kind)
        cancellation?.invoke()
    }

    @Synchronized
    private fun attach(cancel: () -> Unit) {
        stopReason?.let { throw ProbeFailure(it) }
        cancellation = cancel
    }

    @Synchronized
    private fun detach() {
        cancellation = null
    }

    fun <T> during(cancel: () -> Unit, action: () -> T): T {
        attach(cancel)
        try {
            return action()
        } finally {
            detach()
        }
    }
}
