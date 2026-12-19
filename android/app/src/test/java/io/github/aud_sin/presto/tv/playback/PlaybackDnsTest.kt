package io.github.aud_sin.presto.tv.playback

import io.github.aud_sin.presto.tv.measurement.BootstrapEvidence
import io.github.aud_sin.presto.tv.measurement.CurrentNetworkDns
import io.github.aud_sin.presto.tv.measurement.DnsBootstrap
import io.github.aud_sin.presto.tv.measurement.DnsProtocol
import io.github.aud_sin.presto.tv.measurement.DnsStatus
import io.github.aud_sin.presto.tv.measurement.ResolverProfile
import io.github.aud_sin.presto.tv.measurement.parseAddress
import io.github.aud_sin.presto.tv.network.LocalLinkDetails
import io.github.aud_sin.presto.tv.network.LocalPrivateDns
import io.github.aud_sin.presto.tv.network.ProbeControl
import io.github.aud_sin.presto.tv.network.VpnObservation
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackDnsTest {
    private val address = checkNotNull(parseAddress("192.0.2.1"))
    private val alternate = checkNotNull(parseAddress("192.0.2.2"))
    private val hostname = "resolver.example"

    @Test fun privateDnsChecksNamedAndActiveAutomaticPolicyAgainstActualEndpoint() {
        val encrypted = ResolverProfile("fixture", "Fixture", address, DnsProtocol.DOT, hostname)
        val plain = ResolverProfile("fixture", "Fixture", address, DnsProtocol.UDP)
        val dynamic = encrypted.copy(address = null, bootstrap = DnsBootstrap.Dynamic)
        val named = link(LocalPrivateDns(false, hostname))
        val compatible = PlaybackDnsValidity.POLICY_COMPATIBLE
        val incompatible = PlaybackDnsValidity.INCOMPATIBLE
        assertEquals(compatible, playbackDnsValidity(named, encrypted, true))
        assertEquals(compatible, playbackDnsValidity(named, dynamic, true))
        assertEquals(incompatible, playbackDnsValidity(named, plain, true))
        assertEquals(incompatible, playbackDnsValidity(named, encrypted.copy(endpoint = "other.example"), true))
        val opportunistic = link(LocalPrivateDns(true))
        assertEquals(compatible, playbackDnsValidity(opportunistic, encrypted, true))
        assertEquals(incompatible, playbackDnsValidity(opportunistic, plain, true))
        assertEquals(PlaybackDnsValidity.PENDING, playbackDnsValidity(opportunistic, dynamic, true))
        assertEquals(compatible, playbackDnsValidity(opportunistic, dynamic, true, address))
        assertEquals(incompatible, playbackDnsValidity(opportunistic, encrypted, true, alternate))
        assertFalse(playbackNetworkDnsAdmitted(VpnObservation.NOT_DETECTED, opportunistic, dynamic, true))
    }

    @Test fun runtimeAdmissionRequiresVerifiedVpnStatusAndApplicablePrivateDnsEvidence() {
        val unobserved = link(LocalPrivateDns(null))
        val plain = ResolverProfile("fixture", "Fixture", address, DnsProtocol.UDP)
        for (vpn in VpnObservation.entries.filter { it != VpnObservation.NOT_DETECTED }) {
            assertFalse(playbackNetworkDnsAdmitted(vpn, unobserved, CurrentNetworkDns, false))
            assertFalse(playbackNetworkDnsAdmitted(vpn, link(LocalPrivateDns(false)), plain, true))
        }
        val clear = VpnObservation.NOT_DETECTED
        assertFalse(playbackNetworkDnsAdmitted(clear, null, CurrentNetworkDns, true))
        assertTrue(playbackNetworkDnsAdmitted(clear, unobserved, CurrentNetworkDns, true))
        assertTrue(playbackNetworkDnsAdmitted(clear, unobserved, plain, false))
        assertFalse(playbackNetworkDnsAdmitted(clear, unobserved, plain, true))
        assertTrue(playbackNetworkDnsAdmitted(clear, link(LocalPrivateDns(false)), plain, true))
    }

    @Test fun bootstrapSharesWorkAndDoesNotCacheAcrossClosure() {
        val starts = AtomicInteger()
        val waiting = CountDownLatch(1)
        val answer = CountDownLatch(1)
        val first = ProbeControl()
        val second = ProbeControl()
        PlaybackBootstrap(worker = { runnable -> Thread(runnable).apply { isDaemon = true }.start() }) {
            starts.incrementAndGet()
            waiting.countDown()
            assertTrue(answer.await(2, TimeUnit.SECONDS))
            BootstrapEvidence(hostname, DnsStatus.RESOLVED, address)
        }.use { bootstrap ->
            val (_, left) = background { assertThrows(IOException::class.java) { bootstrap.await(first) } }
            assertTrue(waiting.await(2, TimeUnit.SECONDS))
            val (requester, right) = background { bootstrap.await(second) }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (requester.state != Thread.State.TIMED_WAITING && System.nanoTime() < deadline) {
                LockSupport.parkNanos(100_000)
            }
            assertEquals(Thread.State.TIMED_WAITING, requester.state)
            first.stop("The first waiter departed.")
            left.get(2, TimeUnit.SECONDS)
            answer.countDown()
            assertEquals(address, right.get(3, TimeUnit.SECONDS).address)
            assertTrue(bootstrap.await(ProbeControl()).cacheHit)
            bootstrap.close()
            assertThrows(IOException::class.java) { bootstrap.await(ProbeControl()) }
            assertEquals(1, starts.get())
        }
    }

    private fun link(policy: LocalPrivateDns) = LocalLinkDetails(null, emptyList(), listOf(checkNotNull(address.hostAddress)), policy, emptyList())

    private fun <T> background(block: () -> T): Pair<Thread, FutureTask<T>> {
        val task = FutureTask(block)
        val thread = Thread(task).apply { isDaemon = true; start() }
        return thread to task
    }
}
