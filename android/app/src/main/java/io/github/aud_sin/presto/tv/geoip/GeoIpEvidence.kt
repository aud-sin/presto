package io.github.aud_sin.presto.tv.geoip

import io.github.aud_sin.presto.tv.cdn.CdnAttribution
import io.github.aud_sin.presto.tv.cdn.CdnPeerRoute
import io.github.aud_sin.presto.tv.cdn.NativePopLocation
import io.github.aud_sin.presto.tv.cdn.NativePopResolver
import io.github.aud_sin.presto.tv.cdn.NativePopUnknownReason
import io.github.aud_sin.presto.tv.measurement.parseAddress
import io.github.aud_sin.presto.tv.network.addressIssue
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.Locale
import okhttp3.HttpUrl

internal const val GEO_IP_PROVIDER = "freeipapi"

@ConsistentCopyVisibility
internal data class GeoIpAddress private constructor(val text: String, val family: Int) {
    companion object {
        fun parse(text: String): GeoIpAddress? {
            if (text.length !in 1..45 || text.any { it !in "0123456789abcdefABCDEF:." }) return null
            if ('.' in text) {
                val parts = text.substringAfterLast(':').split('.')
                if (parts.size != 4 || parts.any { it.length > 1 && it.startsWith('0') }) return null
            }
            return parseAddress(text)?.let(::from)
        }

        fun from(address: InetAddress): GeoIpAddress? {
            // getByAddress collapses mapped IPv6 to IPv4 and discards names and scope IDs.
            val numeric = InetAddress.getByAddress(address.address)
            if (addressIssue(numeric) != null) return null
            val canonical = requireNotNull(numeric.hostAddress)
            val bytes = numeric.address
            if (bytes.size == 4) {
                val (a, b, c) = bytes.map { it.toInt() and 255 }
                if (a == 192 && (b to c) in specialIpv4Prefixes) return null
                return GeoIpAddress(canonical, 4)
            }
            val prefix = ByteBuffer.wrap(bytes)
            val first = prefix.short.toInt() and 0xffff
            val second = prefix.short.toInt() and 0xffff
            val third = prefix.short.toInt() and 0xffff
            if (first == 0x2001 && second < 0x200 || first == 0x2620 && second == 0x4f && third == 0x8000) return null
            val host = HttpUrl.Builder().scheme("https").host(canonical).build().host
            return GeoIpAddress(host, 6)
        }

        // Publicly routed special-purpose IPv4 ranges under 192/8 are ineligible too.
        private val specialIpv4Prefixes = setOf(88 to 99, 31 to 196, 52 to 193, 175 to 48)
    }
}

internal data class GeoIpKey(val provider: String, val address: GeoIpAddress)

/**
 * Supply only an actual exchange at the start of valid video media body delivery (N3).
 * The caller owns the association of attribution, peer and classifications to that exchange.
 */
internal data class GeoIpVideoDelivery(
    val attribution: CdnAttribution,
    val anycast: Boolean? = null,
    val proxy: Boolean? = null,
) {
    internal fun eligibleAddress(): GeoIpAddress? {
        val peer = attribution.socketPeer ?: return null
        if (peer.route != CdnPeerRoute.DIRECT || anycast == true || proxy == true) return null
        return GeoIpAddress.from(peer.address)
    }
}

internal data class GeoIpGeography(
    val countryCode: String,
    val countryName: String?,
    val region: String?,
    val city: String?,
    val isProxy: Boolean?,
)

private val countryCodes = Locale.getISOCountries().toSet()

internal fun geoIpCountryCode(value: Any?): String? =
    (value as? String)?.takeIf { it.length == 2 && it.all { c -> c in 'A'..'Z' || c in 'a'..'z' } }
        ?.uppercase(Locale.ROOT)?.takeIf { it in countryCodes }

internal fun geoIpPlace(value: Any?): String? =
    (value as? String)?.takeIf {
        it.length in 1..128 && it.isNotBlank() && it.none(Char::isISOControl) &&
            it.trim().lowercase(Locale.ROOT) !in missingPlaceNames
    }

private val missingPlaceNames = setOf("-", "n/a", "null", "unknown")

internal data class GeoIpEstimate(
    val geography: GeoIpGeography,
    val source: String,
    val acquiredAtUtcMs: Long,
    val expiresAtUtcMs: Long,
    val expiresAtElapsedMs: Long,
    val anycast: Boolean?,
    internal val consentGeneration: Long,
)

/** This delivery owns its result independently of the provider cache and the current peer. */
internal class GeoIpAssociation {
    @Volatile var eligible = true
        private set
    private var value: GeoIpEstimate? = null

    @Synchronized
    fun receive(estimate: GeoIpEstimate?) {
        if (eligible && estimate != null) value = estimate
    }

    @Synchronized
    fun estimate() = value

    /** Fence future admissions and receipts while allowing a terminal reader to retain the value. */
    @Synchronized
    fun seal() {
        eligible = false
    }

    @Synchronized
    fun whileEligible(action: () -> Unit): Boolean {
        if (!eligible) return false
        action()
        return true
    }

    @Synchronized
    fun discard(estimate: GeoIpEstimate) {
        if (value === estimate) value = null
    }

    @Synchronized
    fun invalidate() {
        eligible = false
        value = null
    }
}

internal fun GeoIpRecord.estimate(anycast: Boolean?, generation: Long): GeoIpEstimate? =
    if (geography.isProxy == true) null else GeoIpEstimate(
        geography, key.provider, acquiredUtcMs, expiresUtcMs, expiresElapsedMs, anycast, generation,
    )

internal sealed interface GeoIpLocation {
    data class Native(val location: NativePopLocation) : GeoIpLocation
    data class Estimated(val estimate: GeoIpEstimate) : GeoIpLocation
    data class Unknown(val nativeEvidence: NativePopLocation?) : GeoIpLocation
}

internal data class GeoIpResolution(
    val delivery: GeoIpVideoDelivery?,
    val nativeEvidence: NativePopLocation?,
    val location: GeoIpLocation,
)

internal class GeoIpLocationResolver(private val native: NativePopResolver) {
    fun native(delivery: GeoIpVideoDelivery?): NativePopLocation? = delivery?.attribution?.let(native::resolve)

    fun target(delivery: GeoIpVideoDelivery?, location: NativePopLocation?): GeoIpKey? =
        delivery?.eligibleAddress()?.takeIf {
            location?.geography == null && location?.unknownReason != NativePopUnknownReason.CONFLICTING_DELIVERY_CODES
        }?.let { GeoIpKey(GEO_IP_PROVIDER, it) }
}
