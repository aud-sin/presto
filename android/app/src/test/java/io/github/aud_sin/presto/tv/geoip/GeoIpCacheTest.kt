package io.github.aud_sin.presto.tv.geoip

import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GeoIpCacheTest {
    @get:Rule val directory = TemporaryFolder()
    private val clock = ManualGeoIpClock()
    private val disk by lazy { AtomicGeoIpStorage(directory.root) }

    @Test
    fun C01_C02_numericIpNormalisation() {
        assertEquals(testAddress(TEST_IPV6), testAddress("2600:140E:0003:001B:0000:0000:B81C:07AE"))
        assertEquals(TEST_IPV6, testAddress(TEST_IPV6).text)
        assertEquals(6, testAddress(TEST_IPV6).family)
        assertEquals(testAddress(), testAddress("::FFFF:93.184.216.34"))
        assertEquals(testAddress(), testAddress("0:0:0:0:0:ffff:5db8:d822"))
        assertEquals(4, testAddress("::ffff:93.184.216.34").family)
        for (raw in listOf("", "name.example", "93.184.216.034", "+93.184.216.34", "[${TEST_IPV6}]", "$TEST_IPV6%12")) {
            assertNull(raw, GeoIpAddress.parse(raw))
        }
    }

    @Test
    fun C03_fullIdentityWithoutSubnetGeneralisation() = GeoIpTestWorker().use { worker ->
        val counts = AtomicInteger()
        val foundation = worker.open(disk, clock, testLookup {
            counts.incrementAndGet()
            GeoIpOutcome.Success(testGeography.copy(city = it.text))
        })
        foundation.activate()
        for (ip in listOf(TEST_IP, TEST_IP_2, TEST_IP_3, TEST_IPV6)) {
            foundation.setDelivery(testDelivery(ip))
            assertNull(foundation.estimate())
            foundation.requestLocation()
            worker.drain()
            assertEquals(ip, foundation.estimate()?.geography?.city)
            clock.advance(2_000)
        }
        foundation.setDelivery(testDelivery("::ffff:$TEST_IP"))
        foundation.requestLocation()
        worker.drain()
        assertEquals(TEST_IP, foundation.estimate()?.geography?.city)
        assertEquals(4, counts.get())
    }

    @Test
    fun C04_C05_expiryBoundaryAndNonExtendingHits() = GeoIpTestWorker().use { worker ->
        val foundation = worker.open(disk, clock)
        foundation.activate()
        foundation.requestLocation()
        worker.drain()
        val initial = requireNotNull(foundation.estimate())
        repeat(3) {
            clock.advance(POSITIVE_TTL_MS / 4)
            assertEquals(initial, foundation.estimate())
        }
        clock.advance(POSITIVE_TTL_MS / 4 - 1)
        assertEquals(initial, foundation.estimate())
        clock.advance(1)
        assertNull(foundation.estimate())
    }

    @Test
    fun C06_C08_sharedCapacityAndLru() = GeoIpTestWorker().use { worker ->
        seedConsent(disk, clock, GeoIpConsentState.GRANTED)
        val ips = cacheIps()
        seedCache(disk, *ips.map { testRecord(it, clock) }.toTypedArray())
        val foundation = worker.open(disk, clock)
        foundation.activate(ips.first(), grant = false)
        assertNotNull(foundation.estimate())
        foundation.setDelivery(testDelivery(TEST_IPV6))
        foundation.requestLocation()
        worker.drain()
        assertNotNull(foundation.estimate())
        foundation.setDelivery(testDelivery(ips.first()))
        assertNotNull(foundation.estimate())
        foundation.setDelivery(testDelivery(ips[1]))
        assertNull(foundation.estimate())
        val entries = JSONObject(disk.read(GeoIpFile.CACHE)!!).getJSONArray("entries")
        assertEquals(GEO_IP_CAPACITY, entries.length())
        assertEquals(TEST_IPV6, entries.getJSONObject(entries.length() - 1).getString("ip"))
    }

    @Test
    fun C07_expiredMostRecentlyUsedEntryIsPrunedBeforeEviction() = GeoIpTestWorker().use { worker ->
        seedConsent(disk, clock, GeoIpConsentState.GRANTED)
        val ips = cacheIps()
        seedCache(disk, *ips.mapIndexed { index, ip ->
            testRecord(ip, clock, if (index == 0) POSITIVE_TTL_MS - 1 else 0)
        }.toTypedArray())
        val foundation = worker.open(disk, clock)
        foundation.activate(ips.first(), grant = false)
        assertNotNull(foundation.estimate())
        clock.advance(1)
        foundation.setDelivery(testDelivery(TEST_IPV6))
        foundation.requestLocation()
        worker.drain()
        foundation.setDelivery(testDelivery(ips.first()))
        assertNull(foundation.estimate())
        foundation.setDelivery(testDelivery(ips[1]))
        assertNotNull(foundation.estimate())
    }

    @Test
    fun C09_C10_badSnapshotsAndPartialRecovery() {
        seedConsent(disk, clock, GeoIpConsentState.GRANTED)
        for (text in listOf("{", """{"schema_version":2,"entries":[]}""", """{"schema_version":1,"entries":{}}""")) {
            disk.stage(GeoIpFile.CACHE, text).use { it.commit() }
            GeoIpTestWorker().use { worker ->
                val foundation = worker.open(disk, clock)
                foundation.activate(grant = false)
                assertNull(foundation.estimate())
            }
        }
        val snapshot = JSONObject(GeoIpSnapshots(disk, TEST_NOTICE).encodeRecords(listOf(testRecord(TEST_IP, clock))))
        snapshot.getJSONArray("entries")
            .put("bad row")
            .put(JSONObject().put("ip", "198.18.0.1"))
            .put(JSONObject(snapshot.getJSONArray("entries").getJSONObject(0).toString()).put("queried_at", -1))
        disk.stage(GeoIpFile.CACHE, snapshot.toString()).use { it.commit() }
        GeoIpTestWorker().use { worker ->
            val foundation = worker.open(disk, clock)
            foundation.activate(grant = false)
            assertNotNull(foundation.estimate())
            foundation.setDelivery(testDelivery(TEST_IP_2))
            assertNull(foundation.estimate())
        }
    }

    @Test
    fun C11_cacheWriteFailureLeavesInMemoryResultAvailable() = GeoIpTestWorker().use { worker ->
        seedConsent(disk, clock, GeoIpConsentState.GRANTED)
        val failing = object : GeoIpStorage by disk {
            override fun stage(file: GeoIpFile, text: String): GeoIpStagedWrite {
                if (file == GeoIpFile.CACHE) throw IOException("Simulated write failure.")
                return disk.stage(file, text)
            }
        }
        val foundation = worker.open(failing, clock)
        foundation.activate(grant = false)
        foundation.requestLocation()
        worker.drain()
        assertNotNull(foundation.estimate())
        assertNull(disk.read(GeoIpFile.CACHE))
    }

    @Test
    fun C12_cacheHitsDoNotWriteDisk() = GeoIpTestWorker().use { worker ->
        seedConsent(disk, clock, GeoIpConsentState.GRANTED)
        val stages = AtomicInteger()
        val counted = object : GeoIpStorage by disk {
            override fun stage(file: GeoIpFile, text: String): GeoIpStagedWrite {
                if (file == GeoIpFile.CACHE) stages.incrementAndGet()
                return disk.stage(file, text)
            }
        }
        val foundation = worker.open(counted, clock)
        foundation.activate(grant = false)
        foundation.requestLocation()
        worker.drain()
        val initial = disk.read(GeoIpFile.CACHE)
        assertEquals(1, stages.get())
        repeat(100) {
            clock.advance(1)
            foundation.requestLocation()
            assertNotNull(foundation.estimate())
        }
        worker.drain()
        assertEquals(1, stages.get())
        assertEquals(initial, disk.read(GeoIpFile.CACHE))
    }

    @Test
    fun C13_restartRestoresOnlyValidEntriesAndRemainingTtl() {
        seedConsent(disk, clock, GeoIpConsentState.GRANTED)
        seedCache(disk, testRecord(TEST_IP, clock, 12), testRecord(TEST_IP_2, clock, -1),
            testRecord(TEST_IPV6, clock, POSITIVE_TTL_MS))
        clock.elapsed = 17
        GeoIpTestWorker().use { worker ->
            val foundation = worker.open(disk, clock)
            foundation.activate(grant = false)
            assertEquals(17 + POSITIVE_TTL_MS - 12, foundation.estimate()?.expiresAtElapsedMs)
            foundation.setDelivery(testDelivery(TEST_IP_2))
            assertNull(foundation.estimate())
            foundation.setDelivery(testDelivery(TEST_IPV6))
            assertNull(foundation.estimate())
        }
    }

    @Test
    fun C14_utcAdvanceCanExpireAndRollbackCannotExtendElapsedDeadline() = GeoIpTestWorker().use { worker ->
        seedConsent(disk, clock, GeoIpConsentState.GRANTED)
        seedCache(disk, testRecord(TEST_IP, clock), testRecord(TEST_IPV6, clock, 2_000))
        val foundation = worker.open(disk, clock)
        foundation.activate(TEST_IPV6, grant = false)
        clock.wall += POSITIVE_TTL_MS - 2_000
        assertNull(foundation.estimate())
        clock.wall -= POSITIVE_TTL_MS
        foundation.setDelivery(testDelivery(TEST_IP))
        assertNotNull(foundation.estimate())
        clock.elapsed += POSITIVE_TTL_MS
        assertNull(foundation.estimate())
        foundation.setDelivery(testDelivery(TEST_IPV6))
        assertNull(foundation.estimate())
    }

    private fun cacheIps() = List(GEO_IP_CAPACITY) { "93.184.${it / 250}.${it % 250 + 1}" }
}
