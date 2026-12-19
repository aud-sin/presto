package io.github.aud_sin.presto.tv.playback

import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlinx.coroutines.runBlocking
import okhttp3.Headers.Companion.headersOf
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class Q5RuntimeEvidenceTest {
    private val peer = InetAddress.getByAddress(byteArrayOf(10, 0, 0, 2)) as Inet4Address
    private val target = InetSocketAddress(peer, CHECKPOINT_PORT)
    private val entry = "https://one.checkpoint.test:18443/basic/entry.m3u8".toHttpUrl()

    @Test fun ownershipUsesReferenceIdentityForTheWholeWindow() {
        val identities = Q5RuntimeIdentities()
        val oldMeter = Any()
        val actual = Any()
        assertFalse(identities.separate("one", actual, actual, oldMeter, Any()))
        assertTrue(identities.separate("one", actual, Any(), oldMeter, Any()))
        assertTrue(identities.separate("one", Any(), Any(), Any(), Any()))
        assertFalse(identities.separate("one", Any(), Any(), oldMeter, Any()))
        assertFalse(identities.separate("one", actual, Any(), Any(), Any()))
        assertTrue(identities.separate("one", Any(), Any(), Any(), Any()))
    }

    @Test fun thresholdNeedsNativeHistoryAndSealingRemovesTheListenerOnce() {
        val old = Q5NativeSamples()
        var removals = 0
        old.install {
            removals++
            assertNull(old.record(30, null, 1, 100))
        }
        assertEquals(false, old.record(10, null, 1, 524_287))
        assertEquals(true, old.record(11, null, 1, 1))
        assertNull(old.record(12, 12, 2_000, 1_000))
        old.seal()
        old.seal()
        assertTrue(old.removed)
        assertEquals(1, removals)
        assertEquals(524_288L, old.bytes)
        assertEquals(2, old.count)
        val successor = Q5NativeSamples()
        assertEquals(false, successor.record(29, null, 1_999, 1))
        assertNull(old.record(30, null, 1_000, 1))
        assertEquals(true, successor.record(30, null, 1, 1))
        assertEquals(2L, successor.bytes)
    }

    @Test fun factoryFailureClosesTransportBeforeAnyAdmissionCanBeRegistered() = runBlocking {
        var closures = 0
        val failure = PlaybackMeterAdmissionException(PlaybackMeterFailure.FAILED)
        val result = runCatching {
            receiveCheckpointMeter<Any>(
                request = { throw failure },
                qualified = { error("Unexpected qualification.") },
                register = { error("Unexpected registration.") },
                settled = { error("Unexpected settlement.") },
                closeTransport = { closures++ },
            )
        }
        assertSame(failure, result.exceptionOrNull())
        assertEquals(1, closures)
    }

    @Test fun anExtraHttpsRequestIsRefusedBeforeDispatchEvenOnTheSameCall() {
        val gate = admission(Q5Limits(1, 5, 524_288, 60_000, 15_000))
        val call = gate.register(entry)
        call.connect(target)
        call.connectFinished(true)
        val body = call.exchange(entry)
        assertEquals(336L, body.length(headersOf("Content-Length", "336")))
        assertThrows(IOException::class.java) { call.exchange(entry) }
        assertThrows(IOException::class.java) { body.checkRead() }
        assertTrue(gate.status().contains("exchanges=1"))
    }

    @Test fun concurrentBodiesAndConnectsConsumeTheirReservationsBeforeDispatch() {
        val bytes = 262_144L
        val bodyGate = admission(Q5Limits(60, 60, bytes, 60_000, 15_000))
        val first = bodyGate.register(entry)
        assertThrows(IOException::class.java) { bodyGate.register(entry) }
        assertThrows(IOException::class.java) { first.exchange(entry) }
        val operationGate = admission(Q5Limits(60, 1, 2 * bytes, 60_000, 15_000))
        val call = operationGate.register(entry)
        call.connect(target)
        assertThrows(IOException::class.java) { call.exchange(entry) }
        assertTrue(operationGate.status().contains("exchanges=0"))
    }

    @Test fun expiryAndRetirementDoNotReopenOrReleaseAnUnsettledReservation() {
        var elapsed = 1_000L
        var settlements = 0
        val gate = admission(Q5Limits(60, 60, 524_288, 10, 5), { elapsed }) { _, _, _ -> settlements++ }
        val call = gate.register(entry)
        elapsed += 11
        assertThrows(IOException::class.java) { call.exchange(entry) }
        assertEquals(1_010L, gate.cutOffAt())
        gate.retired()
        elapsed += 4
        call.callTerminal("callFailed")
        call.finish()
        assertEquals(0, settlements)
        assertNull(gate.retirement.value)
    }

    private fun admission(limits: Q5Limits, clock: () -> Long = { 0L },
        settle: (Int, Long, Long) -> Unit = { _, _, _ -> }): CheckpointAdmission {
        val input = Q5Input("window", Q5Slot.A, "attempt", "session", "apk", "authority", "grant", limits)
        return CheckpointAdmission(CheckpointScenario.BASIC, peer, limits.operations, limits.bytes, limits.ms,
            clock, q5 = input, settle = settle)
    }
}
