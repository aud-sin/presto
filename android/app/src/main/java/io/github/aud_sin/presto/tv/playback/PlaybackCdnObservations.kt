package io.github.aud_sin.presto.tv.playback

import io.github.aud_sin.presto.tv.cdn.CdnProvider
import io.github.aud_sin.presto.tv.cdn.CdnPeerRoute
import io.github.aud_sin.presto.tv.cdn.MappedPop
import io.github.aud_sin.presto.tv.cdn.NativePopUnknownReason
import io.github.aud_sin.presto.tv.geoip.GeoIpAssociation
import io.github.aud_sin.presto.tv.geoip.GeoIpEstimate
import io.github.aud_sin.presto.tv.geoip.GeoIpFoundation
import io.github.aud_sin.presto.tv.geoip.GeoIpGeography
import io.github.aud_sin.presto.tv.geoip.GeoIpVideoDelivery
import io.github.aud_sin.presto.tv.playback.history.ReportCdnEvidence
import java.util.Locale
import kotlinx.coroutines.flow.StateFlow

internal data class PlaybackCdnLocation(val native: MappedPop?, val online: GeoIpGeography?) {
    fun label(locale: Locale): String {
        val chinese = locale.language == "zh"
        val names = if (native != null) {
            listOfNotNull(native.city, native.region, native.country).map { if (chinese) it.zhCn else it.en }
        } else if (online != null) {
            val localCountry = Locale.Builder().setRegion(online.countryCode).build().getDisplayCountry(locale)
            listOfNotNull(online.city, online.region, localCountry.ifBlank { online.countryName ?: online.countryCode })
        } else emptyList()
        return if (chinese) names.distinct().asReversed().joinToString("，") else names.distinct().joinToString(", ")
    }

    internal fun placeKey(): List<String?>? {
        fun key(city: String?, region: String?, country: String) =
            listOf(city?.trim()?.lowercase(Locale.ROOT), region?.trim()?.lowercase(Locale.ROOT), country)
        return when {
            native != null -> key(native.city?.en, native.region?.en, native.countryCode)
            online != null -> key(online.city, online.region, online.countryCode)
            else -> null
        }
    }
}

internal data class PlaybackCdnPair(val provider: CdnProvider?, val location: PlaybackCdnLocation)

internal class PlaybackCdnObservation(
    val loadId: Long,
    val occurrence: PlaybackReadOccurrence,
    val independent: ReportCdnEvidence,
    val association: GeoIpAssociation,
) {
    @Volatile var authority: GeoIpFoundation? = null
    val validityChanges get() = authority?.consentChanges

    fun estimate(): GeoIpEstimate? {
        val estimate = association.estimate()
        val online = estimate?.takeIf { authority?.estimateIsValid(it) == true }
        if (estimate != null && online == null) association.discard(estimate)
        return online
    }

    fun pair() = PlaybackCdnPair(independent.provider,
        PlaybackCdnLocation(independent.native?.geography, estimate()?.geography))

    fun validityMs(): Long? = estimate()?.let { authority?.estimateValidityMs(it) }
}

/** Detached evidence for a recipient with its own lawful terminal and presentation lifecycle. */
internal class PlaybackCdnEvidence(private val observations: List<PlaybackCdnObservation>) {
    val validityChanges: StateFlow<Long>? = observations.firstNotNullOfOrNull { it.validityChanges }

    fun nextExpiryMs(): Long? = observations.mapNotNull(PlaybackCdnObservation::validityMs).minOrNull()

    fun pairs(): List<PlaybackCdnPair> = observations.map(PlaybackCdnObservation::pair)
        .distinctBy { it.provider to it.location.placeKey() }

    fun currentObservations() = observations.mapIndexed { index, item ->
        item.pair() to item.independent.copy(order = index.toLong()).reportObservation()
    }

    fun persistent(): List<ReportCdnEvidence> =
        observations.mapIndexed { index, observation -> observation.independent.copy(order = index.toLong()) }
}

/** Owned by the existing transport evidence recipient and called under its observation lock. */
internal class PlaybackCdnObservations(private val scope: PlaybackEvidenceScope) {
    private val rows = mutableMapOf<Long, PlaybackCdnObservation>()
    private var foundation: GeoIpFoundation? = null
    private var foreground = false
    private var latest: PlaybackDelivery? = null
    private var latestTick: Long? = null
    private var origin: PlaybackDelivery? = null

    fun attach(authority: GeoIpFoundation, requalified: PlaybackDelivery?) {
        val network = scope.networkHandle ?: return
        check(foundation == null)
        foundation = authority
        authority.attachContext(scope.session, network)
        authority.playbackForeground(scope.session, network, foreground)
        if (foreground) requalify(requalified)
    }

    fun foreground(value: Boolean, requalified: PlaybackDelivery?) {
        if (foreground == value) return
        foreground = value
        val network = scope.networkHandle ?: return
        foundation?.playbackForeground(scope.session, network, value)
        if (value) requalify(requalified)
    }

    private fun requalify(delivery: PlaybackDelivery?) {
        if (delivery?.exchangeId != latest?.exchangeId) return
        val original = origin?.takeIf { delivery != null && it.compatibleWith(delivery) }
        publish(original ?: delivery, demand = true)
    }

    fun receive(delivery: PlaybackDelivery) {
        val attribution = delivery.attribution
        val observation = PlaybackCdnObservation(delivery.loadId, delivery.occurrence,
            ReportCdnEvidence(0, attribution.provider, attribution.confidence,
                attribution.evidence.filter { it.provider == attribution.provider }.map { it.source }.distinct(),
                delivery.nativePop),
            GeoIpAssociation())
        if (rows.putIfAbsent(delivery.exchangeId, observation) != null) return
        val previous = latest
        if (previous == null && latestTick?.let { delivery.occurrence.tick <= it } == true) return
        val ambiguous = previous != null && !previous.occurrence.isAfter(delivery.occurrence) &&
            !delivery.occurrence.isAfter(previous.occurrence)
        if (ambiguous) {
            latest = null
            origin = null
            publish(null, demand = false)
        } else if (previous == null || delivery.occurrence.isAfter(previous.occurrence)) {
            latest = delivery
            latestTick = delivery.occurrence.tick
            val changed = previous == null || previous.connectionId != delivery.connectionId || previous.peer != delivery.peer
            if (changed) origin = delivery
            if (origin?.compatibleWith(delivery) == false) origin = null
            publish(delivery, demand = changed)
        }
    }

    fun retract(exchangeId: Long) {
        rows.remove(exchangeId)?.association?.invalidate()
        if (origin?.exchangeId == exchangeId) origin = null
        if (latest?.exchangeId == exchangeId) {
            latest = null
            publish(null, demand = false)
        }
    }

    fun retractLoad(loadId: Long) {
        rows.filterValues { it.loadId == loadId }.keys.forEach(::retract)
    }

    private fun publish(delivery: PlaybackDelivery?, demand: Boolean) {
        if (!foreground) return
        val network = scope.networkHandle ?: return
        val authority = foundation ?: return
        val row = delivery?.let { rows[it.exchangeId] }
        row?.authority = authority
        authority.receivePlaybackDelivery(scope.session, network,
            delivery?.let { GeoIpVideoDelivery(it.attribution) },
            row?.association, demand, delivery?.firstReadAtMs)
    }

    fun observation(exchangeId: Long) = rows[exchangeId]

    fun networkObservation(delivery: PlaybackDelivery): PlaybackCdnObservation? {
        val current = rows[delivery.exchangeId] ?: return null
        if (current.estimate() != null) return current
        return origin?.takeIf { it.compatibleWith(delivery) }?.let { rows[it.exchangeId] }
            ?.takeIf { it.estimate() != null } ?: current
    }

    private fun PlaybackDelivery.compatibleWith(current: PlaybackDelivery): Boolean =
        connectionId == current.connectionId && peer == current.peer &&
            attribution.provider == current.attribution.provider &&
            current.attribution.socketPeer?.route == CdnPeerRoute.DIRECT &&
            current.nativePop?.geography == null &&
            current.nativePop?.unknownReason != NativePopUnknownReason.CONFLICTING_DELIVERY_CODES

    fun evidence() = PlaybackCdnEvidence(rows.values.sortedWith(compareBy({ it.occurrence.tick }, { it.occurrence.order })))

    fun retire(cutOff: Long) {
        rows.values.forEach { it.association.seal() }
        rows.values.removeAll {
            (it.occurrence.atMs > cutOff).also { excluded -> if (excluded) it.association.invalidate() }
        }
        scope.networkHandle?.let { foundation?.retirePlaybackContext(scope.session, it) }
        foundation = null
        foreground = false
        latest = null
        origin = null
    }
}
