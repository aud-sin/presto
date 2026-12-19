package io.github.aud_sin.presto.tv.playback.history

import io.github.aud_sin.presto.tv.cdn.AttributionSource
import io.github.aud_sin.presto.tv.cdn.CdnProvider
import io.github.aud_sin.presto.tv.cdn.EvidenceConfidence
import io.github.aud_sin.presto.tv.cdn.NativePopEvidence
import io.github.aud_sin.presto.tv.cdn.NativePopUnknownReason
import io.github.aud_sin.presto.tv.cdn.PopDeliveryRole
import io.github.aud_sin.presto.tv.cdn.PopGranularity
import io.github.aud_sin.presto.tv.cdn.PopName
import io.github.aud_sin.presto.tv.cdn.PopNamespace
import io.github.aud_sin.presto.tv.playback.MediaTrackComposition
import java.util.UUID
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

internal class UnsupportedPlaybackReport : Exception("Unsupported Playback Report schema.")

internal object PlaybackReportJson {
    private const val LEGACY_SCHEMA = 1L
    private const val TRACK_SCHEMA = 2L

    private val legacyFields = ReportField.entries - ReportField.VIDEO_AUDIO_BITRATE_BPS

    fun encode(report: PlaybackReport): String = document(
        "schema" to if (report.videoBitrateTracks.isEmpty()) LEGACY_SCHEMA else TRACK_SCHEMA,
        "session_id" to report.id.toString(),
        "programme" to report.content.programme,
        "trailer" to report.content.trailer,
        "programme_id" to report.content.programmeId,
        "trailer_id" to report.content.trailerId,
        "terminal_utc_ms" to report.terminalUtcMs,
        "outcome" to report.outcome,
        "facts" to JSONObject().apply {
            val fields = if (report.videoBitrateTracks.isEmpty()) legacyFields else ReportField.entries
            for (field in fields) put(field.name, encodeFact(report.facts.getValue(field)))
        },
        "network" to report.network?.let(::encodeNetwork),
        "cdn" to JSONArray(report.cdn.map(::encodeCdn)),
        "events" to JSONArray(report.events.map(::encodeEvent)),
    ).apply {
        if (report.videoBitrateTracks.isNotEmpty()) {
            put("video_bitrate_tracks", JSONArray(report.videoBitrateTracks.sorted().map { it.name }))
        }
    }.toString()

    fun decode(text: String): PlaybackReport {
        val parser = JSONTokener(text)
        val root = parser.nextValue() as? JSONObject ?: throw JSONException("Invalid Playback Report.")
        require(parser.nextClean() == '\u0000' && '\u0000' !in text)
        val schema = root.whole("schema")
        val fields = when (schema) {
            LEGACY_SCHEMA -> legacyFields
            TRACK_SCHEMA -> ReportField.entries
            else -> throw UnsupportedPlaybackReport()
        }
        val keys = listOf("schema", "session_id", "programme", "trailer", "programme_id", "trailer_id", "terminal_utc_ms",
            "outcome", "facts", "network", "cdn", "events")
        val tracks = if (schema == TRACK_SCHEMA) {
            root.only(*(keys + "video_bitrate_tracks").toTypedArray())
            val entries = root.getJSONArray("video_bitrate_tracks")
            List(entries.length()) { MediaTrackComposition.valueOf(entries.getString(it)) }.also {
                require(it.isNotEmpty() && it.distinct().size == it.size)
            }.toSet()
        } else {
            root.only(*keys.toTypedArray())
            emptySet()
        }
        val id = root.text("session_id")
        val facts = root.getJSONObject("facts")
        facts.only(*fields.map { it.name }.toTypedArray())
        return PlaybackReport.receive(
            id = UUID.fromString(id).also { require(it.toString() == id) },
            content = ReportContent(root.text("programme"), root.text("trailer"),
                root.optionalText("programme_id"), root.optionalText("trailer_id")),
            terminalUtcMs = root.optionalWhole("terminal_utc_ms"),
            outcome = root.enum("outcome"),
            facts = fields.associateWith { decodeFact(it, facts.getJSONObject(it.name)) },
            network = if (root.isNull("network")) null else decodeNetwork(root.getJSONObject("network")),
            cdn = root.getJSONArray("cdn").objects(::decodeCdn),
            events = root.getJSONArray("events").objects(::decodeEvent),
            videoBitrateTracks = tracks,
        )
    }

    private fun encodeFact(fact: ReportFact) = document(
        "state" to fact.state, "source" to fact.source, "association" to fact.association,
        "value" to when (val value = fact.value) {
            is ReportValue.Whole -> value.number
            is ReportValue.Decimal -> value.number
            is ReportValue.Text -> value.text
            null -> null
        },
    )

    private fun decodeFact(field: ReportField, json: JSONObject): ReportFact {
        json.only("state", "value", "source", "association")
        val value = if (json.isNull("value")) null else when (field.unit) {
            ReportUnit.MICROSECONDS, ReportUnit.COUNT -> ReportValue.Whole(json.whole("value"))
            ReportUnit.DECIMAL -> ReportValue.Decimal((json.get("value") as? Number)?.toDouble()
                ?: throw JSONException("Invalid Playback Report number."))
            ReportUnit.TEXT -> ReportValue.Text(json.text("value"))
        }
        return ReportFact(json.enum("state"), value, json.optionalEnum<ReportSource>("source"), json.optionalWhole("association"))
    }

    private fun encodeNetwork(network: ReportNetwork) = document(
        "observation" to network.observation, "dns_service" to network.dnsService,
        "dns_transport" to network.dnsTransport, "dns_family" to network.dnsFamily,
        "socket_family" to network.socketFamily, "network_type" to network.networkType, "cdn_peer" to network.cdnPeer,
    )

    private fun decodeNetwork(json: JSONObject): ReportNetwork {
        json.only("observation", "dns_service", "dns_transport", "dns_family", "socket_family", "network_type", "cdn_peer")
        return ReportNetwork(json.whole("observation"), json.optionalText("dns_service"),
            json.optionalEnum<ReportDnsTransport>("dns_transport"), json.optionalEnum<ReportAddressFamily>("dns_family"),
            json.optionalEnum<ReportAddressFamily>("socket_family"), json.optionalEnum<ReportNetworkType>("network_type"),
            json.optionalText("cdn_peer"))
    }

    private fun encodeCdn(observation: ReportCdnObservation) = document(
        "order" to observation.order, "provider" to observation.provider,
        "provider_confidence" to observation.providerConfidence,
        "provider_sources" to JSONArray(observation.providerSources.map { it.name }),
        "native_pop" to observation.pop?.let(::encodePop), "native_unknown" to observation.nativeUnknown,
        "native_evidence" to JSONArray(observation.nativeEvidence.map {
            document("namespace" to it.code.namespace, "code" to it.code.value, "role" to it.role)
        }),
    )

    private fun decodeCdn(json: JSONObject): ReportCdnObservation {
        json.only("order", "provider", "provider_confidence", "provider_sources", "native_pop", "native_unknown", "native_evidence")
        val sources = json.getJSONArray("provider_sources")
        return ReportCdnObservation(json.whole("order"), json.optionalEnum<CdnProvider>("provider"),
            json.optionalEnum<EvidenceConfidence>("provider_confidence"),
            List(sources.length()) { enumValueOf<AttributionSource>(sources.get(it) as? String
                ?: throw JSONException("Invalid Playback Report source.")) },
            if (json.isNull("native_pop")) null else decodePop(json.getJSONObject("native_pop")),
            json.optionalEnum<NativePopUnknownReason>("native_unknown"),
            json.getJSONArray("native_evidence").objects {
                it.only("namespace", "code", "role")
                val code = it.enum<PopNamespace>("namespace").code(it.text("code"))
                    ?: throw JSONException("Invalid Playback Report POP code.")
                NativePopEvidence(code, it.enum<PopDeliveryRole>("role"))
            })
    }

    private fun encodePop(pop: ReportPop) = document(
        "namespace" to pop.namespace, "code" to pop.code, "city" to pop.city?.let(::encodeName),
        "region" to pop.region?.let(::encodeName), "country" to encodeName(pop.country),
        "country_code" to pop.countryCode, "granularity" to pop.granularity,
        "mapping_schema" to pop.mappingSchema, "mapping_revision" to pop.mappingRevision, "confidence" to pop.confidence,
    )

    private fun decodePop(json: JSONObject): ReportPop {
        json.only("namespace", "code", "city", "region", "country", "country_code", "granularity",
            "mapping_schema", "mapping_revision", "confidence")
        return ReportPop(json.enum<PopNamespace>("namespace"), json.text("code"),
            if (json.isNull("city")) null else decodeName(json.getJSONObject("city")),
            if (json.isNull("region")) null else decodeName(json.getJSONObject("region")),
            decodeName(json.getJSONObject("country")), json.text("country_code"), json.enum<PopGranularity>("granularity"),
            json.integer("mapping_schema"),
            json.integer("mapping_revision"), json.enum("confidence"))
    }

    private fun encodeName(name: PopName) = document("en" to name.en, "zh_cn" to name.zhCn)

    private fun decodeName(json: JSONObject): PopName {
        json.only("en", "zh_cn")
        return PopName(json.text("en"), json.text("zh_cn"))
    }

    private fun encodeEvent(event: ReportEvent) = document(
        "kind" to event.kind, "source" to event.source, "position_us" to event.positionUs,
        "elapsed_us" to event.elapsedUs, "duration_us" to event.durationUs, "interrupted" to event.interrupted,
        "previous" to event.previous, "current" to event.current, "error_code" to event.errorCode,
    )

    private fun decodeEvent(json: JSONObject): ReportEvent {
        json.only("kind", "source", "position_us", "elapsed_us", "duration_us", "interrupted", "previous", "current", "error_code")
        return ReportEvent(json.enum("kind"), json.enum("source"), json.optionalWhole("position_us"),
            json.optionalWhole("elapsed_us"), json.optionalWhole("duration_us"), json.get("interrupted") as? Boolean
                ?: throw JSONException("Invalid Playback Report event state."), json.optionalText("previous"),
            json.optionalText("current"), if (json.isNull("error_code")) null else json.integer("error_code"))
    }
}

private fun document(vararg entries: Pair<String, Any?>) = JSONObject().apply {
    for ((key, value) in entries) put(key, when (value) {
        null -> JSONObject.NULL
        is Enum<*> -> value.name
        else -> value
    })
}

private fun JSONObject.only(vararg fields: String) {
    val allowed = fields.toSet()
    require(keys().asSequence().all { it in allowed } && allowed.all(::has))
}

private fun JSONObject.text(key: String): String =
    get(key) as? String ?: throw JSONException("Invalid Playback Report text.")

private fun JSONObject.optionalText(key: String): String? = if (isNull(key)) null else text(key)

private fun JSONObject.whole(key: String): Long = when (val number = get(key)) {
    is Long -> number
    is Int -> number.toLong()
    else -> throw JSONException("Invalid Playback Report integer.")
}

private fun JSONObject.optionalWhole(key: String): Long? = if (isNull(key)) null else whole(key)
private fun JSONObject.integer(key: String): Int = whole(key).also { require(it in Int.MIN_VALUE..Int.MAX_VALUE) }.toInt()
private inline fun <reified T : Enum<T>> JSONObject.enum(key: String): T = enumValueOf<T>(text(key))
private inline fun <reified T : Enum<T>> JSONObject.optionalEnum(key: String): T? =
    if (isNull(key)) null else enum<T>(key)

private fun <T> JSONArray.objects(decode: (JSONObject) -> T): List<T> = List(length()) { decode(getJSONObject(it)) }
