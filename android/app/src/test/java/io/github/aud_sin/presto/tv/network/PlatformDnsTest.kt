package io.github.aud_sin.presto.tv.network

import io.github.aud_sin.presto.tv.measurement.DnsStatus
import io.github.aud_sin.presto.tv.measurement.PlatformDnsResult
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlatformDnsTest {
    @Test fun timesOutAndCancelsWithoutAcceptingAStaleCallback() {
        var publish: ((PlatformDnsResult) -> Unit)? = null
        var cancelled = false
        val old = awaitPlatformDns(25, ProbeControl(), begin = { true }, cancel = { cancelled = true }) {
            publish = it
        }
        assertEquals(DnsStatus.TIMEOUT, old.status)
        assertTrue(cancelled)
        assertNotNull(old.startedUtc)
        val stale = PlatformDnsResult(DnsStatus.ANSWERED, listOf(ipv4(17, 253, 117, 135)))
        val fresh = awaitPlatformDns(3_000, ProbeControl(), begin = { true }) {
            checkNotNull(publish).invoke(stale)
            it(PlatformDnsResult(DnsStatus.ANSWERED))
        }
        assertTrue(old.addresses.isEmpty())
        assertEquals(DnsStatus.ANSWERED, fresh.status)
        assertTrue(fresh.addresses.isEmpty())
    }

    @Test fun legacyWaitCanStopWhileTheSingleProcessWorkerRemainsOccupied() {
        val pool = Executors.newSingleThreadExecutor()
        val legacy = LegacyNetworkDns()
        val control = ProbeControl()
        val worker = AtomicReference<Thread>()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val stale = ipv4(17, 253, 117, 135)
        try {
            val wait = pool.submit<PlatformDnsResult> {
                legacy.lookup(15_000, control, begin = { true }) {
                    worker.set(Thread.currentThread())
                    started.countDown()
                    check(release.await(15, TimeUnit.SECONDS))
                    listOf(stale)
                }
            }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            control.stop("The selected network was lost.", StopKind.NETWORK_LOST)
            val interrupted = wait.get(5, TimeUnit.SECONDS)
            assertEquals(DnsStatus.INTERRUPTED, interrupted.status)
            assertNotNull(interrupted.startedUtc)
            assertTrue(interrupted.addresses.isEmpty())
            assertTrue(worker.get().isAlive)

            val blocked = legacy.lookup(3_000, ProbeControl(), begin = { error("Must not charge.") }) {
                error("Must not start a second legacy resolver.")
            }
            assertEquals(DnsStatus.NETWORK_UNAVAILABLE, blocked.status)
            assertNull(blocked.startedUtc)
            release.countDown()
            worker.get().join(5_000)
            assertFalse(worker.get().isAlive)

            val fresh = ipv4(199, 232, 163, 6)
            val next = legacy.lookup(3_000, ProbeControl(), begin = { true }) { listOf(fresh) }
            assertEquals(listOf(fresh), next.addresses)
            assertTrue(interrupted.addresses.isEmpty())
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test fun legacyKeepsUnknownHostSeparateFromAnEmptyAnswerAndDoesNotChargeAStoppedRun() {
        val legacy = LegacyNetworkDns()
        val error = legacy.lookup(3_000, ProbeControl(), begin = { true }) { throw UnknownHostException() }
        assertEquals(DnsStatus.DNS_ERROR, error.status)
        assertNotNull(error.startedUtc)
        val empty = legacy.lookup(3_000, ProbeControl(), begin = { true }) { emptyList() }
        assertEquals(DnsStatus.ANSWERED, empty.status)
        val control = ProbeControl().apply { stop("Cancelled by the user.") }
        val stopped = legacy.lookup(3_000, control, begin = { error("Must not charge.") }) {
            error("Must not submit a stopped lookup.")
        }
        assertEquals(DnsStatus.INTERRUPTED, stopped.status)
        assertNull(stopped.startedUtc)
        val budget = legacy.lookup(3_000, ProbeControl(), begin = { false }) { error("Must not submit.") }
        assertEquals(DnsStatus.BUDGET_LIMITED, budget.status)
        assertNull(budget.startedUtc)
    }
}
