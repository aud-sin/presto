package io.github.aud_sin.presto.tv.network

import android.os.Build
import io.github.aud_sin.presto.tv.measurement.BenchmarkTransport
import io.github.aud_sin.presto.tv.measurement.DnsAttempt
import io.github.aud_sin.presto.tv.measurement.DnsProtocol
import io.github.aud_sin.presto.tv.measurement.DnsRecordType
import io.github.aud_sin.presto.tv.measurement.DnsStatus
import io.github.aud_sin.presto.tv.measurement.HttpReply
import io.github.aud_sin.presto.tv.measurement.HttpTask
import io.github.aud_sin.presto.tv.measurement.Outcome
import io.github.aud_sin.presto.tv.measurement.PlatformDnsResult
import io.github.aud_sin.presto.tv.measurement.ResolverProfile
import io.github.aud_sin.presto.tv.measurement.SocketEvidence
import io.github.aud_sin.presto.tv.measurement.Transfer
import java.net.InetSocketAddress

internal class AndroidBenchmarkTransport(
    private val networks: AndroidNetworks,
    private val selected: PhysicalNetwork,
) : BenchmarkTransport {
    override val measurementRoute get() = "selected_android_network · ${selected.label}"
    override val networkIdentity get() = selected.network
    override fun unavailableFamily(family: Int): String? = networks.unavailableFamily(selected.network, family)
    override val supportsTypedPlatformDns get() = Build.VERSION.SDK_INT >= 29

    override fun platformDns(
        host: String, recordType: DnsRecordType?, timeoutMs: Int, control: ProbeControl, begin: () -> Boolean,
    ): PlatformDnsResult {
        checkNetwork(control)
        control.stopReason?.let { return PlatformDnsResult(DnsStatus.INTERRUPTED, detail = it) }
        return if (Build.VERSION.SDK_INT >= 29) {
            queryAndroidDns(selected.network, host, requireNotNull(recordType), timeoutMs, control, begin)
        } else {
            legacyNetworkDns.lookup(timeoutMs, control, begin) { selected.network.getAllByName(host).toList() }
        }
    }

    fun <T> monitored(control: ProbeControl, action: () -> T): T {
        checkNetwork(control)
        if (control.stopped != null) return action()
        val subscription = try {
            networks.observe(
                changed = {},
                physicalLost = { if (it == selected.network) control.stop("The selected network was lost.", StopKind.NETWORK_LOST) },
                defaultLost = { control.stop("Android's default network was lost.", StopKind.NETWORK_LOST) },
                vpnDetected = { control.stop(VPN_PRESENT, StopKind.VPN) },
            )
        } catch (_: RuntimeException) {
            control.stop("Android could not monitor the selected network.", StopKind.NETWORK_LOST)
            return action()
        }
        return subscription.use {
            checkNetwork(control)
            action()
        }
    }

    override fun http(
        task: HttpTask, limit: Long, timeoutMs: Int, control: ProbeControl, receive: (Int) -> Unit,
    ): HttpReply {
        checkNetwork(control)
        val route = if (task.target == null) "app_default_unverified" else measurementRoute
        control.stopReason?.let {
            return HttpReply(Transfer(task.url.host, Outcome.INTERRUPTED, it, SocketEvidence(route)))
        }
        return try {
            httpsExchange(task, task.target?.let { selected.network.socketFactory }, route, limit, timeoutMs, control,
                validSource = ::validSource, receive = receive)
        } catch (_: SecurityException) {
            HttpReply(Transfer(task.url.host, Outcome.NETWORK_ERROR, "Android refused the network socket.", SocketEvidence(route)))
        }
    }

    override fun dns(
        host: String, recordType: DnsRecordType, profile: ResolverProfile, protocol: DnsProtocol,
        timeoutMs: Int, control: ProbeControl,
    ): DnsAttempt {
        checkNetwork(control)
        control.stopReason?.let { return DnsAttempt(host, protocol, DnsStatus.INTERRUPTED, detail = it) }
        return try {
            dnsExchange(InetSocketAddress(requireNotNull(profile.address), protocol.port), host, recordType, protocol, timeoutMs, control,
                ::validSource, selected.network::bindSocket, selected.network.socketFactory::createSocket,
                profile.endpoint.takeIf { protocol == DnsProtocol.DOT })
        } catch (_: SecurityException) {
            DnsAttempt(host, protocol, DnsStatus.NETWORK_ERROR, detail = "Android refused the network socket.")
        }
    }

    private fun validSource(address: InetSocketAddress?): Boolean =
        address?.address in networks.sourceAddresses(selected.network)

    override fun checkNetwork(control: ProbeControl) {
        if (control.stopped != null) return
        val snapshot = networks.snapshot()
        val reason = snapshot.blockedReason
        if (reason != null) {
            control.stop(reason, if (reason == VPN_PRESENT) StopKind.VPN else StopKind.NETWORK_LOST)
        } else if (snapshot.physical.none { it.network == selected.network }) {
            control.stop("The selected network was lost.", StopKind.NETWORK_LOST)
        }
    }
}
