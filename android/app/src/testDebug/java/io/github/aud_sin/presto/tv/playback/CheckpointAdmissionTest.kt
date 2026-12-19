package io.github.aud_sin.presto.tv.playback

import io.github.aud_sin.presto.tv.measurement.DnsProtocol
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import okhttp3.Headers.Companion.headersOf
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CheckpointAdmissionTest {
    private val peer = InetAddress.getByAddress(byteArrayOf(10, 0, 0, 2)) as Inet4Address
    private val entry = "https://one.checkpoint.test:18443/basic/entry.m3u8".toHttpUrl()

    @Test
    fun supplementaryExtrasCannotBorrowUnusedBaseIdentities() {
        val quota = SupplementaryQuota(SupplementaryScene.S2)
        val target = "/dns/video/part-00.m4s"
        assertEquals(30, supplementaryResources.size)
        assertEquals(1_751_369L, supplementaryResources.values.sum())
        repeat(4) { assertTrue(quota.take(target)) }
        assertFalse(quota.take(target))
        assertFalse(quota.take("/dns/video/part-01.m4s"))
        assertTrue(quota.take("/dns/audio/part-00.m4s"))
        assertFalse(quota.take("/dns/master.m3u8"))
    }

    @Test
    fun supplementaryConnectRefusalClosesAllFurtherAdmission() {
        val scene = SupplementaryScene.S1
        val identity = SupplementaryAttempt("window", "S1", "attempt", "session", "apk", scene, "")
        val gate = CheckpointAdmission(CheckpointScenario.DNS, peer, scene.operations, scene.bytes, scene.activeMs,
            { 100L }, supplementary = identity) { _, _, _ -> }
        val url = entry.newBuilder().encodedPath(SUPPLEMENTARY_ENTRY).build()
        val target = InetSocketAddress(peer, CHECKPOINT_PORT)
        val permit = gate.register(url)
        val second = gate.register(url)
        permit.connect(target)
        second.connect(target)
        assertThrows(IOException::class.java) { gate.register(url).connect(target) }
        assertThrows(IOException::class.java) { permit.exchange(url) }
        assertThrows(IOException::class.java) { gate.register(url) }
    }

    @Test
    fun supplementaryExpiredObservationLeavesTheAtomicReservationUnsettled() {
        val scene = SupplementaryScene.S1
        var now = 100L
        val identity = SupplementaryAttempt("window", "S1", "attempt", "session", "apk", scene, "")
        val gate = CheckpointAdmission(CheckpointScenario.DNS, peer, scene.operations, scene.bytes, scene.activeMs,
            { now }, supplementary = identity) { _, _, _ -> error("Settled after the observation deadline.") }
        val permit = gate.register(entry.newBuilder().encodedPath(SUPPLEMENTARY_ENTRY).build())
        gate.closeAdmission()
        gate.retired()
        now += 15_000
        permit.finish()
        assertNull(gate.retirement.value)
    }

    @Test
    fun fixtureDnsUsesTheCallBudgetAndAdmitsOnlyTheExactTcpRoute() {
        var now = 0L
        var balance: Triple<Int, Long, Long>? = null
        val gate = CheckpointAdmission(CheckpointScenario.DNS, peer, 3, 256 * 1024L, 30_000, { now }) {
                operations, bytes, ms -> balance = Triple(operations, bytes, ms)
        }
        val url = entry.newBuilder().encodedPath("/dns/entry.m3u8").build()
        val permit = gate.register(url) as PlaybackDnsPermit
        val endpoint = InetSocketAddress(peer, 53)
        assertThrows(IOException::class.java) {
            permit.dns(url.host, endpoint, DnsProtocol.UDP, 3_000) { error("Unexpected dispatch.") }
        }
        now = 19_200
        permit.dns(url.host, endpoint, DnsProtocol.TCP, 3_000) {
            assertEquals(800, it)
            now += 200
        }
        assertThrows(IOException::class.java) {
            permit.dns(url.host, endpoint, DnsProtocol.TCP, 3_000) { error("Unexpected dispatch.") }
        }
        permit.finish()
        gate.retired()
        assertEquals(Triple(2, 0L, 200L), balance)
    }

    @Test
    fun settlesWhenTheLastCallEndsAfterTransportRetirement() {
        var now = 0L
        var balance: Triple<Int, Long, Long>? = null
        val gate = CheckpointAdmission(CheckpointScenario.DNS, peer, 6, 256 * 1024L, 30_000, { now }) {
                operations, bytes, ms -> balance = Triple(operations, bytes, ms)
        }
        val url = entry.newBuilder().encodedPath("/dns/entry.m3u8").build()
        val permit = gate.register(url) as PlaybackDnsPermit
        permit.dns(url.host, InetSocketAddress(peer, 53), DnsProtocol.TCP, 3_000) { }
        now = 200
        gate.closeAdmission()
        gate.retired()
        assertNull(balance)
        permit.finish()
        assertEquals(Triple(2, 0L, 200L), balance)
    }

    @Test
    fun okHttpRouteSelectionAdmitsTheOriginWithoutAdmittingAnOriginOnlyRequest() {
        var resolved: String? = null
        val gate = CheckpointAdmission(CheckpointScenario.BASIC, peer, 4, 512 * 1024L, 60_000, { 0 }) { _, _, _ -> }
        PlaybackHttpSession(bind = { error("The test resolution supplies no addresses.") }, resolve = { host, _ ->
            resolved = host
            PlaybackResolution(emptyList())
        }, elapsedMs = { 0 }, cancelOn = { it.run() }, admission = gate).use { session ->
            val root = entry.newBuilder().encodedPath("/").build()
            assertThrows(IOException::class.java) { session.newCall(Request.Builder().url(root).build()) }
            val call = session.newCall(Request.Builder().url(entry).build())
            assertThrows(IOException::class.java) { call.execute() }
            assertEquals(entry.host, resolved)
        }
    }

    @Test
    fun reservesAtRegistrationAndTransfersTheReservationToTheFirstExchange() {
        var now = 0L
        var balance: Triple<Int, Long, Long>? = null
        val gate = CheckpointAdmission(CheckpointScenario.BASIC, peer, 6, 256 * 1024L, 30_000, { now }) {
                operations, bytes, ms -> balance = Triple(operations, bytes, ms)
        }
        val call = gate.register(entry)
        now = 2_000
        call.connect(InetSocketAddress(peer, 18_443))
        val body = call.exchange(entry)
        assertEquals(4L, body.length(headersOf("Content-Length", "4")))
        body.checkRead()
        body.consumed(2)
        now = 2_300
        call.finish()
        now = 6_000
        gate.closeAdmission()
        assertNull(balance)
        gate.retired()
        assertEquals(Triple(2, 4L, 300L), balance)
    }

    @Test
    fun courseOfCallCannotLeaveTheFixtureOrAdmitAfterTheDeadline() {
        var now = 0L
        val gate = CheckpointAdmission(CheckpointScenario.BASIC, peer, 4, 512 * 1024L, 60_000, { now }) { _, _, _ -> }
        val invalid = entry.newBuilder().host("unrelated.test").build()
        assertThrows(IOException::class.java) { gate.register(invalid) }
        val call = gate.register(entry)
        assertThrows(IOException::class.java) { call.check(invalid) }
        assertThrows(IOException::class.java) { call.connect(InetSocketAddress(peer, 443)) }
        val body = call.exchange(entry)
        assertEquals(4L, body.length(headersOf("Content-Length", "4")))
        now = 20_000
        assertThrows(IOException::class.java) { body.checkRead() }
        assertThrows(IOException::class.java) { call.exchange(entry) }
    }

    @Test
    fun refusesUnframedBodiesAndSubsequentCallsAfterAnAdmissionStop() {
        val gate = CheckpointAdmission(CheckpointScenario.BASIC, peer, 4, 512 * 1024L, 60_000, { 0 }) { _, _, _ -> }
        val body = gate.register(entry).exchange(entry)
        assertThrows(IOException::class.java) { body.length(headersOf("Transfer-Encoding", "chunked")) }
        assertThrows(IOException::class.java) { gate.register(entry) }
    }

    @Test
    fun aPreHeaderFailureStaysChargedAcrossAFollowUpAndRetirement() {
        val cap = 256 * 1024L
        var settled: Pair<Int, Long>? = null
        val gate = CheckpointAdmission(CheckpointScenario.BASIC, peer, 3, 2 * cap, 30_000, { 0 }) {
            operations, bytes, _ -> settled = operations to bytes
        }
        val call = gate.register(entry)
        call.connect(InetSocketAddress(peer, 18_443))
        call.exchange(entry)
        val followUp = call.exchange(entry)
        assertEquals(1024L, followUp.length(headersOf("Content-Length", "1024")))
        followUp.consumed(1024)
        assertThrows(IOException::class.java) { call.exchange(entry) }
        gate.closeAdmission()
        call.finish()
        gate.retired()
        assertEquals(3 to (cap + 1024), settled)
    }
}
