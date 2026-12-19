package io.github.aud_sin.presto.tv.playback.history

import io.github.aud_sin.presto.tv.cdn.AttributionSource
import io.github.aud_sin.presto.tv.cdn.CdnProvider
import io.github.aud_sin.presto.tv.cdn.EvidenceConfidence
import io.github.aud_sin.presto.tv.cdn.NativePopEvidence
import io.github.aud_sin.presto.tv.cdn.NativePopLocation
import io.github.aud_sin.presto.tv.cdn.NativePopUnknownReason
import io.github.aud_sin.presto.tv.cdn.PopDeliveryRole
import io.github.aud_sin.presto.tv.cdn.PopGranularity
import io.github.aud_sin.presto.tv.cdn.PopLocationScope
import io.github.aud_sin.presto.tv.cdn.PopName
import io.github.aud_sin.presto.tv.cdn.PopNamespace
import io.github.aud_sin.presto.tv.measurement.family
import io.github.aud_sin.presto.tv.measurement.parseAddress
import io.github.aud_sin.presto.tv.network.addressIssue
import io.github.aud_sin.presto.tv.playback.MediaBitrateBasis
import io.github.aud_sin.presto.tv.playback.MediaTrackComposition
import java.util.UUID

internal enum class PlaybackReportOutcome { COMPLETED, STOPPED, SKIPPED_TO_END, FAILED, INTERRUPTED }
internal enum class ReportState { EXACT, LOWER_BOUND, UNKNOWN, NOT_APPLICABLE, NOT_STARTED, INSUFFICIENT_DATA }
internal enum class ReportSource {
    FIRST_FRAME, PLAYING_INTENT, DECODER_COUNTER, RENDERER_INPUT, AUDIO_OUTPUT, ORIGINAL_DECLARATION,
    LOGICAL_MEDIA, ASSOCIATED_EXCHANGE, TERMINAL_DECISION,
}
internal enum class ReportUnit { MICROSECONDS, COUNT, DECIMAL, TEXT }

// Each field has a fixed domain. Runtime metadata and new diagnostics have no implicit route to disk.
internal enum class ReportField(val unit: ReportUnit) {
    START_UP(ReportUnit.MICROSECONDS), REBUFFERING_EVENTS(ReportUnit.COUNT),
    REBUFFERING_DURATION(ReportUnit.MICROSECONDS), DROPPED_FRAMES(ReportUnit.COUNT),
    VIDEO_QUALITY(ReportUnit.TEXT), VIDEO_WIDTH(ReportUnit.COUNT), VIDEO_HEIGHT(ReportUnit.COUNT),
    VIDEO_FRAME_RATE(ReportUnit.DECIMAL), VIDEO_DYNAMIC_RANGE(ReportUnit.TEXT),
    VIDEO_CODEC(ReportUnit.TEXT), VIDEO_PROFILE(ReportUnit.TEXT), VIDEO_BITRATE_BPS(ReportUnit.DECIMAL),
    VIDEO_AUDIO_BITRATE_BPS(ReportUnit.DECIMAL),
    VARIANT_AVERAGE_BPS(ReportUnit.COUNT), VARIANT_PEAK_BPS(ReportUnit.COUNT),
    AUDIO_TRACK(ReportUnit.TEXT), AUDIO_LANGUAGE(ReportUnit.TEXT), AUDIO_ROLE(ReportUnit.TEXT),
    AUDIO_CODEC(ReportUnit.TEXT), AUDIO_PROFILE(ReportUnit.TEXT), AUDIO_LAYOUT(ReportUnit.TEXT),
    AUDIO_BITRATE_BPS(ReportUnit.DECIMAL), AUDIO_SAMPLE_RATE_HZ(ReportUnit.COUNT),
    AUDIO_OUTPUT_MODE(ReportUnit.TEXT), AUDIO_OUTPUT_ENCODING(ReportUnit.TEXT),
    AUDIO_OUTPUT_LAYOUT(ReportUnit.TEXT), AUDIO_OUTPUT_SAMPLE_RATE_HZ(ReportUnit.COUNT),
    TERMINAL_MEDIA_POSITION(ReportUnit.MICROSECONDS), MEDIA_DURATION(ReportUnit.MICROSECONDS),
}

internal data class ReportFact(
    val state: ReportState,
    val value: ReportValue? = null,
    val source: ReportSource? = null,
    val association: Long? = null,
) {
    init {
        require((state == ReportState.EXACT || state == ReportState.LOWER_BOUND) == (value != null))
        require(value == null || source != null)
        require(association == null || association >= 0)
    }

    companion object {
        val Unknown = ReportFact(ReportState.UNKNOWN)
    }
}

internal sealed interface ReportValue {
    data class Whole(val number: Long) : ReportValue {
        init { require(number >= 0) }
    }
    data class Decimal(val number: Double) : ReportValue {
        init { require(number.isFinite() && number >= 0) }
    }
    data class Text(val text: String) : ReportValue {
        init { requireReportText(text) }
    }
}

internal enum class ReportEventKind {
    STARTED, REBUFFERING, VIDEO_QUALITY_CHANGED, AUDIO_TRACK_CHANGED, AUDIO_FORMAT_CHANGED,
    AUDIO_OUTPUT_CHANGED, ENDED, ERROR,
}

internal data class ReportEvent(
    val kind: ReportEventKind,
    val source: ReportSource,
    val positionUs: Long?,
    val elapsedUs: Long?,
    val durationUs: Long? = null,
    val interrupted: Boolean = false,
    val previous: String? = null,
    val current: String? = null,
    val errorCode: Int? = null,
) {
    init {
        require(listOfNotNull(positionUs, elapsedUs, durationUs).all { it >= 0 })
        previous?.let(::requireReportText)
        current?.let(::requireReportText)
        require(errorCode == null || kind == ReportEventKind.ERROR && errorCode >= 0)
        require(!interrupted || kind == ReportEventKind.REBUFFERING)
    }
}

internal data class ReportContent(val programme: String, val trailer: String, val programmeId: String?, val trailerId: String?) {
    init {
        requireReportText(programme)
        requireReportText(trailer)
        require(listOfNotNull(programmeId, trailerId).all { it.matches(Regex("[A-Za-z0-9._-]+")) })
    }
}

internal enum class ReportDnsTransport { SYSTEM, UDP, TCP, DOH, DOT }
internal enum class ReportAddressFamily { IPV4, IPV6 }
internal enum class ReportNetworkType { WIFI, ETHERNET, OTHER }

/** Fields share a positively associated media observation. No resolver address or user network identifier is accepted. */
internal data class ReportNetwork(
    val observation: Long,
    val dnsService: String?,
    val dnsTransport: ReportDnsTransport?,
    val dnsFamily: ReportAddressFamily?,
    val socketFamily: ReportAddressFamily?,
    val networkType: ReportNetworkType?,
    val cdnPeer: String?,
) {
    init {
        require(observation >= 0)
        dnsService?.let(::requireReportText)
        cdnPeer?.let { require(isReportPeer(it, socketFamily)) }
    }
}

internal data class ReportPop(
    val namespace: PopNamespace,
    val code: String,
    val city: PopName?,
    val region: PopName?,
    val country: PopName,
    val countryCode: String,
    val granularity: PopGranularity,
    val mappingSchema: Int,
    val mappingRevision: Int,
    val confidence: EvidenceConfidence,
) {
    init {
        require(namespace.code(code)?.value == code && mappingSchema > 0 && mappingRevision > 0)
        require(countryCode.matches(Regex("[A-Z]{2}")))
        require(confidence == EvidenceConfidence.HIGH || confidence == EvidenceConfidence.MEDIUM)
        listOfNotNull(city, region, country).forEach {
            requireReportText(it.en)
            requireReportText(it.zhCn)
        }
    }
}

internal data class ReportCdnObservation(
    val order: Long,
    val provider: CdnProvider?,
    val providerConfidence: EvidenceConfidence?,
    val providerSources: List<AttributionSource>,
    val pop: ReportPop?,
    val nativeUnknown: NativePopUnknownReason?,
    val nativeEvidence: List<NativePopEvidence>,
) {
    init {
        require(order >= 0)
        require(pop == null || nativeUnknown == null)
        require(provider == null || providerConfidence != null)
        require(nativeEvidence.all { it.isDeliveryCode() })
    }
}

/** Inputs are detached, qualified same-observation facts from the future formal Report receiver. */
internal data class ReportCdnEvidence(
    val order: Long,
    val provider: CdnProvider?,
    val providerConfidence: EvidenceConfidence?,
    val providerSources: List<AttributionSource>,
    val native: NativePopLocation?,
) {
    fun reportObservation(): ReportCdnObservation? {
        val pop = native?.persistentPop()
        val reason = native?.unknownReason.takeIf { pop == null }
        if (provider == null && pop == null && reason != NativePopUnknownReason.CONFLICTING_DELIVERY_CODES) return null
        return ReportCdnObservation(order, provider, providerConfidence,
            providerSources, pop, reason, native?.evidence.orEmpty().filter { it.isDeliveryCode() })
    }
}

/** Schema 1 payload. The construction boundary receives facts; terminal and eligibility decisions stay upstream. */
internal class PlaybackReport private constructor(
    val id: UUID,
    val content: ReportContent,
    val terminalUtcMs: Long?,
    val outcome: PlaybackReportOutcome,
    val facts: Map<ReportField, ReportFact>,
    val network: ReportNetwork?,
    val cdn: List<ReportCdnObservation>,
    val events: List<ReportEvent>,
    val videoBitrateTracks: Set<MediaTrackComposition>,
) {
    val videoBitrateField get() = videoBitrateTracks.firstOrNull()?.basis.videoBitrateReportField()

    companion object {
        fun project(
            id: UUID,
            content: ReportContent,
            terminalUtcMs: Long?,
            outcome: PlaybackReportOutcome,
            facts: Map<ReportField, ReportFact>,
            network: ReportNetwork?,
            cdn: List<ReportCdnEvidence>,
            events: List<ReportEvent>,
            videoBitrateTracks: Set<MediaTrackComposition> = emptySet(),
        ): PlaybackReport = receive(id, content, terminalUtcMs, outcome, facts, network,
            cdn.mapNotNull(ReportCdnEvidence::reportObservation), events, videoBitrateTracks)

        fun receive(
            id: UUID,
            content: ReportContent,
            terminalUtcMs: Long?,
            outcome: PlaybackReportOutcome,
            facts: Map<ReportField, ReportFact>,
            network: ReportNetwork?,
            cdn: List<ReportCdnObservation>,
            events: List<ReportEvent>,
            videoBitrateTracks: Set<MediaTrackComposition> = emptySet(),
        ): PlaybackReport {
            val allowed = ReportField.entries.associateWith { field ->
                val fact = facts[field] ?: ReportFact.Unknown
                require(when (fact.value) {
                    null -> true
                    is ReportValue.Whole -> field.unit in setOf(ReportUnit.COUNT, ReportUnit.MICROSECONDS)
                    is ReportValue.Decimal -> field.unit == ReportUnit.DECIMAL
                    is ReportValue.Text -> field.unit == ReportUnit.TEXT && fact.state == ReportState.EXACT
                })
                fact
            }
            require(cdn.map { it.order }.distinct().size == cdn.size)
            val observations = cdn.sortedBy { it.order }
                .map { it.copy(providerSources = it.providerSources.distinct().sorted(), nativeEvidence = it.nativeEvidence.distinct()) }
                .distinctBy { it.copy(order = 0) }
            val basis = videoBitrateTracks.firstOrNull()?.basis
            val measuredField = basis.videoBitrateReportField()
            val otherField = if (measuredField == ReportField.VIDEO_BITRATE_BPS) ReportField.VIDEO_AUDIO_BITRATE_BPS
                else ReportField.VIDEO_BITRATE_BPS
            require(allowed.getValue(otherField) == ReportFact.Unknown)
            if (basis != null) {
                require(basis != MediaBitrateBasis.AUDIO_SEGMENT_BODY && videoBitrateTracks.all { it.basis == basis })
                val fact = allowed.getValue(measuredField)
                require(fact.state == ReportState.EXACT && fact.source == ReportSource.LOGICAL_MEDIA)
            }
            return PlaybackReport(id, content, terminalUtcMs, outcome, allowed, network, observations, events.toList(),
                videoBitrateTracks.toSet())
        }
    }
}

internal fun MediaBitrateBasis?.videoBitrateReportField() =
    if (this == MediaBitrateBasis.VIDEO_AUDIO_SEGMENT_BODY) ReportField.VIDEO_AUDIO_BITRATE_BPS else ReportField.VIDEO_BITRATE_BPS

/** Preserve first lawful pair order, while the record keeps the individual supporting observations. */
internal fun PlaybackReport.cdnPairs(): List<ReportCdnObservation> = cdnPairGroups().map { it.first() }

internal fun PlaybackReport.cdnPairGroups(): List<List<ReportCdnObservation>> = cdn.groupBy {
    val geography = it.pop?.let { pop -> listOf(pop.city, pop.region, pop.country) }
    it.provider to geography
}.values.toList()

private fun NativePopLocation.persistentPop(): ReportPop? {
    val mappedCode = code ?: return null
    val place = geography ?: return null
    val version = mappingVersion ?: return null
    if (unknownReason != null || scope != PopLocationScope.REPORTED_DELIVERY_POP || place.mediaNamespaceUnverified ||
        confidence !in setOf(EvidenceConfidence.HIGH, EvidenceConfidence.MEDIUM) ||
        evidence.none { it.code == mappedCode && it.isDeliveryCode() }
    ) return null
    return ReportPop(mappedCode.namespace, mappedCode.value, place.city, place.region, place.country, place.countryCode, place.granularity,
        version.schemaVersion, version.dataRevision, confidence)
}

private fun NativePopEvidence.isDeliveryCode(): Boolean =
    code.namespace.code(code.value) == code && when (code.namespace) {
        PopNamespace.FASTLY -> role == PopDeliveryRole.FASTLY_DELIVERY
        PopNamespace.APPLE -> role == PopDeliveryRole.APPLE_PEER_DELIVERY
    }

private val requestText = Regex("://|[?&][^\\s=]+\\s*=|(?i)\\b(authorization|cookie|token|ssid|bssid)\\s*[:=]")

private fun requireReportText(text: String) {
    require(text.isNotBlank() && text.none(Char::isISOControl) && !requestText.containsMatchIn(text))
}

private fun isReportPeer(text: String, family: ReportAddressFamily?): Boolean {
    val address = parseAddress(text) ?: return false
    val expected = if (address.family == 4) ReportAddressFamily.IPV4 else ReportAddressFamily.IPV6
    return expected == family && addressIssue(address) == null
}
