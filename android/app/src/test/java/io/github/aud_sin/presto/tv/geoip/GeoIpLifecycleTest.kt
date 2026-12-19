package io.github.aud_sin.presto.tv.geoip

import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GeoIpLifecycleTest {
    @get:Rule val directory = TemporaryFolder()
    private val clock = ManualGeoIpClock()
    private val disk by lazy { AtomicGeoIpStorage(directory.root) }

    @Test fun playbackRetirementClosesOnlyTheAssociatedContextWithoutDemand() {
        val requests = AtomicInteger()
        GeoIpTestWorker().use { worker ->
            val foundation = worker.open(disk, clock, testLookup { requests.incrementAndGet(); GeoIpOutcome.Success(countryOnly) })
            foundation.activate()
            foundation.setSession(2)
            foundation.setNetwork(3)
            foundation.setDelivery(testDelivery(TEST_IP))
            foundation.retireContext(1, 1)
            foundation.retireContext(2, 2)
            assertNotNull(foundation.currentLocation().delivery)
            foundation.retireContext(2, 3)
            assertNull(foundation.currentLocation().delivery)
            foundation.requestLocation()
            worker.drain()
            assertEquals(0, requests.get())
        }
    }

    @Test
    fun P01_P02_P03_missingDeniedAndInapplicableConsentFailClosed() {
        val requests = AtomicInteger()
        val client = testLookup {
            requests.incrementAndGet()
            GeoIpOutcome.Success(countryOnly)
        }
        GeoIpTestWorker().use { worker ->
            seedCache(disk, testRecord(TEST_IP, clock))
            val foundation = worker.open(disk, clock, client)
            foundation.activate(grant = false)
            assertEquals(GeoIpConsentState.UNDECIDED, foundation.consentState())
            foundation.requestLocation()
            assertNull(foundation.estimate())
            foundation.withdrawConsent()
            foundation.requestLocation()
            worker.drain()
            assertEquals(GeoIpConsentState.DENIED, foundation.consentState())
        }
        GeoIpTestWorker().use { worker ->
            val foundation = worker.open(disk, clock, client)
            assertEquals(GeoIpConsentState.DENIED, foundation.consentState())
            foundation.activate(grant = false)
            foundation.requestLocation()
            assertNull(foundation.estimate())
            worker.drain()
        }
        val valid = GeoIpSnapshots(disk, TEST_NOTICE).encodeConsent(GeoIpConsent(GeoIpConsentState.GRANTED, clock.wall))
        for (record in listOf("{", valid.replace(TEST_NOTICE, "old-notice"), valid.replace(GEO_IP_PROVIDER, "other"),
            valid.replace(clock.wall.toString(), (clock.wall + 1).toString()), valid.replace("granted", "invalid"),
            """{"\u0073tate":"denied",${valid.drop(1)}""")) {
            disk.stage(GeoIpFile.CONSENT, record).use { it.commit() }
            seedCache(disk, testRecord(TEST_IP, clock))
            GeoIpTestWorker().use { worker ->
                val foundation = worker.open(disk, clock, client)
                foundation.activate(grant = false)
                assertEquals(GeoIpConsentState.UNDECIDED, foundation.consentState())
                foundation.requestLocation()
                assertNull(foundation.estimate())
                worker.drain()
            }
        }
        assertEquals(0, requests.get())
    }

    @Test
    fun CR04_aPriorRefusalRemainsEffectiveAfterTheNoticeChanges() {
        seedConsent(disk, clock, GeoIpConsentState.DENIED)
        seedCache(disk, testRecord(TEST_IP, clock))
        clock.wall--
        GeoIpTestWorker().use { worker ->
            val upgraded = worker.open(disk, clock, notice = "2")
            assertEquals(GeoIpConsentState.DENIED, upgraded.consentState())
            upgraded.activate(grant = false)
            upgraded.requestLocation()
            worker.drain()
            assertNull(upgraded.estimate())
            assertNull(disk.read(GeoIpFile.CACHE))
        }
    }

    @Test
    fun P04_withdrawalRemovesCacheAndItsSidecarsAndInvalidatesRetainedEstimate() = GeoIpTestWorker().use { worker ->
        seedConsent(disk, clock, GeoIpConsentState.GRANTED)
        seedCache(disk, testRecord(TEST_IP, clock))
        val sidecars = listOf("cache.json.new", "cache.json.bak").map { File(directory.root, it).apply { writeText("{}") } }
        val requests = AtomicInteger()
        val foundation = worker.open(disk, clock, testLookup {
            when (requests.incrementAndGet()) {
                1 -> GeoIpOutcome.Failure(GeoIpFailure.INVALID_RESPONSE)
                else -> GeoIpOutcome.Success(countryOnly)
            }
        })
        foundation.activate(grant = false)
        val initial = requireNotNull(foundation.estimate())
        foundation.setDelivery(testDelivery(TEST_IP_2))
        foundation.requestLocation()
        worker.drain()
        foundation.withdrawConsent()
        assertFalse(foundation.estimateIsValid(initial))
        assertNull(foundation.estimate())
        worker.drain()
        assertNull(disk.read(GeoIpFile.CACHE))
        assertTrue(sidecars.none(File::exists))
        assertEquals(GeoIpConsentState.DENIED, GeoIpSnapshots(disk, TEST_NOTICE).consent(clock.wall)?.state)
        clock.advance(2_000)
        foundation.grantConsent()
        foundation.requestLocation()
        worker.drain()
        assertNotNull(foundation.estimate())
        assertEquals(2, requests.get())
    }

    @Test(timeout = 12_000)
    fun P05_withdrawalDuringStartedLookupRejectsItsLateResult() = GeoIpTestWorker().use { worker ->
        val late = LateQuery()
        val foundation = worker.open(disk, clock, late.client)
        foundation.activate()
        foundation.requestLocation()
        val response = late.take()
        foundation.withdrawConsent()
        response.resume(GeoIpOutcome.Success(testGeography))
        worker.drain()
        assertEquals(GeoIpConsentState.DENIED, foundation.consentState())
        assertNull(foundation.estimate())
        assertNull(disk.read(GeoIpFile.CACHE))
    }

    @Test(timeout = 12_000)
    fun P06_withdrawalFencesAnActuallyStagedAtomicWrite() = GeoIpTestWorker().use { worker ->
        seedConsent(disk, clock, GeoIpConsentState.GRANTED)
        val staged = CountDownLatch(1)
        val release = CountDownLatch(1)
        val durableGrant = CountDownLatch(1)
        val committed = AtomicBoolean()
        val paused = object : GeoIpStorage by disk {
            override fun stage(file: GeoIpFile, text: String): GeoIpStagedWrite {
                val real = disk.stage(file, text)
                if (file == GeoIpFile.CONSENT && "\"granted\"" in text) {
                    return object : GeoIpStagedWrite by real {
                        override fun commit() {
                            real.commit()
                            durableGrant.countDown()
                        }
                    }
                }
                if (file != GeoIpFile.CACHE) return real
                staged.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                return object : GeoIpStagedWrite by real {
                    override fun commit() {
                        committed.set(true)
                        real.commit()
                    }
                }
            }
        }
        val foundation = worker.open(paused, clock)
        foundation.activate(grant = false)
        foundation.requestLocation()
        try {
            assertTrue(staged.await(5, TimeUnit.SECONDS))
            assertTrue(File(directory.root, "cache.json.new").isFile)
            assertNotNull(foundation.estimate())
            foundation.withdrawConsent()
            assertNull(foundation.estimate())
            foundation.grantConsent()
            assertNull(foundation.estimate())
        } finally {
            release.countDown()
        }
        assertTrue("The writer did not commit the latest grant.", durableGrant.await(5, TimeUnit.SECONDS))
        assertFalse(committed.get())
        assertNull(disk.read(GeoIpFile.CACHE))
        assertFalse(File(directory.root, "cache.json.new").exists())
        assertEquals(GeoIpConsentState.GRANTED, GeoIpSnapshots(disk, TEST_NOTICE).consent(clock.wall)?.state)
    }

    @Test(timeout = 12_000)
    fun P07_P14_rapidReauthorisationNeverResumesAnObsoleteDemandOrResponse() = GeoIpTestWorker().use { worker ->
        val late = LateQuery()
        val foundation = worker.open(disk, clock, late.client)
        foundation.activate()
        foundation.requestLocation()
        val obsolete = late.take()
        foundation.setDelivery(testDelivery(TEST_IP_2))
        foundation.requestLocation()
        foundation.withdrawConsent()
        foundation.grantConsent()
        obsolete.resume(GeoIpOutcome.Success(testGeography))
        clock.advance(2_000)
        worker.drain()
        assertEquals(1, late.started.get())
        assertNull(foundation.estimate())
        foundation.setDelivery(testDelivery())
        assertNull(foundation.estimate())
        assertNull(disk.read(GeoIpFile.CACHE))
        foundation.requestLocation()
        late.take().resume(GeoIpOutcome.Success(countryOnly))
        worker.drain()
        assertEquals(countryOnly, foundation.estimate()?.geography)
        assertEquals(2, late.started.get())
    }

    @Test
    fun P08_deletionFailureCannotReauthoriseResidualDataAcrossRestart() {
        seedConsent(disk, clock, GeoIpConsentState.GRANTED)
        seedCache(disk, testRecord(TEST_IP, clock))
        val deletionFails = object : GeoIpStorage by disk {
            override fun delete(file: GeoIpFile) {
                if (file == GeoIpFile.CACHE) throw IOException("Simulated deletion failure.")
                disk.delete(file)
            }
        }
        GeoIpTestWorker().use { worker ->
            val foundation = worker.open(deletionFails, clock)
            foundation.activate(grant = false)
            assertNotNull(foundation.estimate())
            foundation.withdrawConsent()
            foundation.grantConsent()
            worker.drain()
            assertNull(foundation.estimate())
            assertNotNull(disk.read(GeoIpFile.CACHE))
            assertTrue(foundation.withdrawalStorageFailed.value)
            assertEquals(GeoIpConsentState.DENIED, GeoIpSnapshots(disk, TEST_NOTICE).consent(clock.wall)?.state)
        }
        GeoIpTestWorker().use { worker ->
            val foundation = worker.open(disk, clock)
            foundation.activate(grant = false)
            assertEquals(GeoIpConsentState.DENIED, foundation.consentState())
            assertNull(foundation.estimate())
            worker.drain()
            assertNull(disk.read(GeoIpFile.CACHE))
        }
    }

    @Test(timeout = 12_000)
    fun P09_P10_P13_sessionNetworkAndForegroundCancelStartedWork() {
        val invalidate = listOf<(GeoIpFoundation) -> Unit>(
            { it.setSession(null) },
            { it.setNetwork(2) },
            { it.setForeground(false) },
            { it.cancel() },
        )
        for (cancel in invalidate) GeoIpTestWorker().use { worker ->
            val waiting = CompletableDeferred<GeoIpOutcome>()
            val started = CountDownLatch(1)
            val cancelled = CountDownLatch(1)
            val foundation = worker.open(disk, clock, testLookup {
                started.countDown()
                try {
                    waiting.await()
                } finally {
                    cancelled.countDown()
                }
            })
            foundation.activate()
            foundation.requestLocation()
            assertTrue(started.await(2, TimeUnit.SECONDS))
            cancel(foundation)
            assertTrue(cancelled.await(2, TimeUnit.SECONDS))
            worker.drain()
            assertNull(foundation.estimate())
            assertNull(disk.read(GeoIpFile.CACHE))
        }
    }

    @Test(timeout = 12_000)
    fun P11_P12_sameContextOldPeerRefinesOnlyItsObservationAndKeepsPendingWork() = GeoIpTestWorker().use { worker ->
        val late = LateQuery()
        val foundation = worker.open(disk, clock, late.client)
        foundation.activate()
        val original = GeoIpAssociation()
        foundation.setDelivery(testDelivery(), original)
        foundation.requestLocation()
        val oldPeer = late.take()
        val next = GeoIpAssociation()
        foundation.setDelivery(testDelivery(TEST_IP_2), next)
        foundation.requestLocation()
        clock.advance(2_000)
        oldPeer.resume(GeoIpOutcome.Success(testGeography))
        val newPeer = late.take()
        assertNull(foundation.estimate())
        assertEquals(testGeography, original.estimate()?.geography)
        assertNull(next.estimate())
        newPeer.resume(GeoIpOutcome.Success(countryOnly))
        worker.drain()
        assertEquals(countryOnly, next.estimate()?.geography)
        assertEquals(2, late.started.get())
    }

    @Test
    fun P15_withdrawalRetainsOnlyTargetFreeApplicableCooldown() = GeoIpTestWorker().use { worker ->
        val requests = AtomicInteger()
        val foundation = worker.open(disk, clock, testLookup {
            requests.incrementAndGet()
            GeoIpOutcome.Failure(GeoIpFailure.HTTP, 429, "200")
        })
        foundation.activate()
        foundation.requestLocation()
        worker.drain()
        val cooldown = requireNotNull(disk.read(GeoIpFile.COOLDOWN))
        assertFalse(cooldown.contains(TEST_IP))
        foundation.withdrawConsent()
        foundation.grantConsent()
        foundation.setNetwork(2)
        foundation.setDelivery(testDelivery(TEST_IP_2))
        clock.advance(199_999)
        foundation.requestLocation()
        worker.drain()
        assertEquals(1, requests.get())
        assertEquals(cooldown, disk.read(GeoIpFile.COOLDOWN))
        clock.advance(1)
        foundation.requestLocation()
        worker.drain()
        assertEquals(2, requests.get())
    }

    private class LateQuery {
        private val responses = LinkedBlockingQueue<Continuation<GeoIpOutcome>>()
        val started = AtomicInteger()
        // Emulate an already running response-processing callback which cannot be interrupted.
        val client = testLookup {
            started.incrementAndGet()
            suspendCoroutine { responses.add(it) }
        }

        fun take(): Continuation<GeoIpOutcome> = requireNotNull(responses.poll(5, TimeUnit.SECONDS))
    }
}
