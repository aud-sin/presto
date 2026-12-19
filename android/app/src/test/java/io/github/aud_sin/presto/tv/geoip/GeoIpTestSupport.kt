package io.github.aud_sin.presto.tv.geoip

import io.github.aud_sin.presto.tv.cdn.CdnDeliveryExchange
import io.github.aud_sin.presto.tv.cdn.CdnPeerRoute
import io.github.aud_sin.presto.tv.cdn.CdnProviderAttribution
import io.github.aud_sin.presto.tv.cdn.NativePopResolver
import io.github.aud_sin.presto.tv.cdn.ObservedCdnPeer
import io.github.aud_sin.presto.tv.cdn.PopMappings
import io.github.aud_sin.presto.tv.measurement.parseAddress
import java.io.File
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

internal const val TEST_IP = "93.184.216.34"
internal const val TEST_IP_2 = "93.184.216.35"
internal const val TEST_IP_3 = "93.184.217.34"
internal const val TEST_IPV6 = "2600:140e:3:1b::b81c:7ae"
internal const val TEST_NOTICE = "test-notice-1"
internal val testGeography = GeoIpGeography("JP", "Japan", "Tōkyō", "Chiyoda City", false)
internal val countryOnly = GeoIpGeography("JP", null, null, null, null)

internal class ManualGeoIpClock : GeoIpClock {
    @Volatile var wall = 1_800_000_000_000L
    @Volatile var elapsed = 8_000L

    override fun utcMs() = wall
    override fun elapsedMs() = elapsed

    fun advance(ms: Long) {
        wall += ms
        elapsed += ms
    }
}

internal fun testAddress(ip: String = TEST_IP) = requireNotNull(GeoIpAddress.parse(ip))

internal fun testDelivery(
    ip: String? = TEST_IP,
    anycast: Boolean? = null,
    proxy: Boolean? = null,
    route: CdnPeerRoute = CdnPeerRoute.DIRECT,
    exchange: CdnDeliveryExchange = CdnDeliveryExchange(),
): GeoIpVideoDelivery {
    val peer = ip?.let(::parseAddress)?.let { ObservedCdnPeer(it, route) }
    return GeoIpVideoDelivery(CdnProviderAttribution.identify(exchange.copy(socketPeer = peer)), anycast, proxy)
}

internal fun testNative(readAsset: ((String) -> String)? = null): NativePopResolver {
    return NativePopResolver(PopMappings.load(readAsset ?: { path ->
        val fixtures = File(requireNotNull(System.getProperty("presto.popMappings")))
        File(fixtures, File(path).name).readText()
    }))
}

internal class GeoIpTestWorker : AutoCloseable {
    private val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    fun open(
        store: GeoIpStorage,
        clock: GeoIpClock,
        lookup: GeoIpLookup = testLookup(),
        resolver: NativePopResolver = testNative(),
        notice: String = TEST_NOTICE,
        waitForInterval: suspend (Long) -> Unit = { delay(it) },
    ) = GeoIpFoundation(GeoIpLocationResolver(resolver), lookup, store, clock, notice, scope, waitForInterval)

    // With one worker, previously signalled state transitions and disk commits precede this barrier.
    fun drain() = runBlocking { withContext(dispatcher) { yield() } }

    override fun close() {
        scope.cancel()
        dispatcher.close()
    }
}

internal fun testLookup(
    receive: suspend (GeoIpAddress) -> GeoIpOutcome = { GeoIpOutcome.Success(testGeography) },
) = GeoIpLookup { address, start -> if (start {}) receive(address) else GeoIpOutcome.Cancelled }

internal fun GeoIpFoundation.activate(ip: String? = TEST_IP, grant: Boolean = true) {
    if (grant) grantConsent()
    setSession(1)
    setNetwork(1)
    setForeground(true)
    setDelivery(testDelivery(ip))
}

internal fun GeoIpFoundation.estimate(): GeoIpEstimate? =
    (currentLocation().location as? GeoIpLocation.Estimated)?.estimate

internal fun seedConsent(storage: GeoIpStorage, clock: ManualGeoIpClock, state: GeoIpConsentState) {
    val snapshot = GeoIpSnapshots(storage, TEST_NOTICE).encodeConsent(GeoIpConsent(state, clock.wall))
    storage.stage(GeoIpFile.CONSENT, snapshot).use { it.commit() }
}

internal fun seedCache(storage: GeoIpStorage, vararg records: GeoIpRecord) {
    val snapshot = GeoIpSnapshots(storage, TEST_NOTICE).encodeRecords(records.toList())
    storage.stage(GeoIpFile.CACHE, snapshot).use { it.commit() }
}

internal fun testRecord(ip: String, clock: ManualGeoIpClock, age: Long = 0, geography: GeoIpGeography = testGeography) =
    GeoIpRecord(GeoIpKey(GEO_IP_PROVIDER, testAddress(ip)), geography, clock.wall - age, clock.elapsed + POSITIVE_TTL_MS - age)
