package io.github.aud_sin.presto.tv.measurement

import java.io.InputStream
import kotlin.math.roundToInt
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

internal const val DEFAULT_GROUP = "default"
private val identifiers = Regex("[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}")
private val codecIdentifiers = Regex("[a-zA-Z0-9][a-zA-Z0-9.,/_-]{0,191}")
private val profileIdentifiers = Regex("[a-z0-9][a-z0-9-]{0,63}/(?:udp|tcp|doh|dot)/[46]")
private val pathways = setOf("ap", "fa", "ak")
private val malformed = "Choose a valid version 1 measurement plan."

internal class PlanError(message: String, val programmeUnavailable: Boolean = false) : IllegalArgumentException(message)

internal data class ResolverGroup(val id: String, val profiles: List<String>)

internal data class MeasurementPlan(
    val programmeId: String,
    val selection: AssetSelection,
    val groups: List<ResolverGroup>,
    val controls: List<String>,
    val settings: BenchmarkSettings,
    val steeringTimeout: Double = 8.0,
    val steeringMaxWait: Double = 600.0,
) {
    val limits = settings.controlled
        ?: throw PlanError("Ordinary execution cannot be exported as a version 1 measurement plan.")

    init {
        planCheck(planToken(programmeId) && listOfNotNull(selection.preview, selection.variant).all(::planToken),
            "Use public catalogue and stable variant identifiers.")
        planCheck(selection.pathway == null || selection.pathway in pathways, "Choose ap, fa or ak for the pathway.")
        planCheck(selection.resolution?.let { (w, h) -> w in 1..16_384 && h in 1..16_384 } != false,
            "Use a rendition resolution within 1 to 16384 pixels.")
        planCheck(selection.requiredCodecs?.let { codecs ->
            codecIdentifiers.matches(codecs) && codecs.split(',').none { parseIpv4(it) != null }
        } != false, "Use a comma-separated list of HLS codec identifiers.")
        planCheck(selection.videoRange == null || selection.videoRange in setOf("SDR", "PQ", "HLG"),
            "Use SDR, PQ or HLG for the video range.")
        planCheck(selection.sequences.all { it <= (1L shl 53) - 1 }, "Use media sequence numbers below 2^53.")
        planCheck(CurrentNetworkDns.id !in controls && groups.none { CurrentNetworkDns.id in it.profiles },
            "Current network DNS cannot be exported as a version 1 measurement plan.")
        planCheck(groups.size in 1..30 && groups.map { it.id }.isDistinct() &&
            groups.all { group -> planToken(group.id) && group.profiles.isNotEmpty() &&
                group.profiles.isDistinct() && group.profiles.all(profileIdentifiers::matches) } &&
            controls.isDistinct() && (groups.size == 1 || controls.isNotEmpty()) &&
            groups.all { it.profiles.containsAll(controls) }, "Each named resolver group must include the plan's fixed controls.")
        planCheck(limits.maxBytes in MIB..4096 * MIB && limits.maxRequests in 1..5000 &&
            settings.objectCap in MIB..128 * MIB && settings.seed in 0..0xffffffffL &&
            settings.httpsTimeoutMs in 250..120_000 && settings.dnsTimeoutMs in 250..30_000,
            "Invalid measurement limits or seed.")
        planCheck(settings.mode != BenchmarkMode.QUICK || settings.quickRange in 16_384L..4 * MIB,
            "Use a Quick range between 16 KiB and 4 MiB within the object cap.")
    }

    fun resolve(catalogues: Catalogues): ResolvedPlan {
        val available = catalogues.profiles.associateBy { it.id }
        val resolved = groups.associate { group ->
            group.id to group.profiles.map { available[it] ?: throw PlanError("A resolver profile is unavailable in the bundled catalogue.") }
        }
        val programme = catalogues.programmeCatalogue.find(programmeId)
            ?: throw PlanError("The plan's programme is unavailable in the bundled catalogue.", programmeUnavailable = true)
        return ResolvedPlan(this, programme, resolved, catalogues.dns.revision)
    }

    fun record(): JSONObject = json(
        "schema_version" to 1, "seed" to settings.seed,
        "selection" to json(
            "programme_id" to programmeId, "preview_id" to selection.preview, "stable_variant_id" to selection.variant,
            "resolution" to selection.resolution?.toList(), "codecs" to selection.requiredCodecs,
            "video_range" to selection.videoRange, "pathways" to listOfNotNull(selection.pathway),
            "sequences" to selection.sequences,
        ),
        "groups" to groups.map { json("id" to it.id, "profiles" to it.profiles) }, "controls" to controls,
        "mode" to settings.mode.name.lowercase(), "rounds" to settings.rounds, "segments" to settings.segments,
        "families" to settings.families, "record_types" to settings.recordTypes.map { it.name },
        "order" to settings.order.name.lowercase(),
        "screen_hostname" to null, "max_bytes" to limits.maxBytes, "max_requests" to limits.maxRequests,
        "request_timeout_s" to settings.httpsTimeoutMs / 1000.0, "dns_timeout_s" to settings.dnsTimeoutMs / 1000.0,
        "max_segment_bytes" to settings.objectCap,
        "quick_range_bytes" to settings.quickRange.takeIf { settings.mode == BenchmarkMode.QUICK },
        "pace_s" to settings.paceMs / 1000.0, "verify_hashes" to false,
        "steering" to json("reloads" to 0, "timeout_s" to steeringTimeout, "max_wait_s" to steeringMaxWait,
            "pathway_hint" to null, "throughput_bps" to null, "only" to false),
        "external_attribution" to false,
    )

    fun fixedTo(round: RoundResult): MeasurementPlan {
        val asset = round.asset ?: throw PlanError("A realised media selection is required.")
        val rendition = asset.rendition
        val preview = asset.previewId ?: throw PlanError("The measured preview has no portable identifier.")
        val variant = rendition.stableVariant ?: throw PlanError("The measured rendition has no stable identifier.")
        val pathway = rendition.pathway?.takeIf { it in pathways }
            ?: throw PlanError("The measured rendition has no portable pathway identifier.")
        val codecs = rendition.codecs?.split(',')?.joinToString(",") { it.trim() }
        return copy(selection = AssetSelection(preview, variant, pathway, round.segments.map { it.sequence },
            rendition.width to rendition.height, codecs, rendition.videoRange))
    }

    companion object {
        fun read(input: InputStream): MeasurementPlan {
            val buffer = ByteArray(MIB.toInt() + 1)
            var length = 0
            while (length < buffer.size) {
                val count = input.read(buffer, length, buffer.size - length)
                if (count == -1) break
                length += count
            }
            planCheck(length in 1..MIB.toInt(), "Choose a measurement plan of at most 1 MiB.")
            val text = try {
                buffer.decodeToString(endIndex = length, throwOnInvalidSequence = true).removePrefix("\uFEFF")
            } catch (_: java.nio.charset.CharacterCodingException) {
                throw PlanError(malformed)
            }
            return try {
                val parser = JSONTokener(text)
                val value = parser.nextValue() as? JSONObject ?: throw PlanError(malformed)
                planCheck(parser.nextClean() == '\u0000')
                parse(value)
            } catch (_: JSONException) {
                throw PlanError(malformed)
            }
        }

        private fun parse(value: JSONObject): MeasurementPlan {
            value.fields("schema_version seed selection groups controls mode rounds segments families record_types order " +
                "screen_hostname max_bytes max_requests request_timeout_s dns_timeout_s max_segment_bytes " +
                "quick_range_bytes pace_s verify_hashes steering external_attribution", exact = true)
            planCheck(value.integer("schema_version") == 1L)
            val families = value.list("families").map {
                val family = it.integer()
                planCheck(family == 4L || family == 6L, "Choose IPv4, IPv6 or both media transport families.")
                family.toInt()
            }
            val recordTypes = value.list("record_types").map {
                val name = it.string()
                DnsRecordType.entries.firstOrNull { kind -> kind.name == name }
                    ?: throw PlanError("Choose A, AAAA or both DNS record types.")
            }
            planCheck(families.isNotEmpty() && families.isDistinct() && recordTypes.isDistinct() &&
                families.all { family -> recordTypes.any { it.family == family } },
                "Each distinct media transport family requires its matching DNS record type.")
            planCheck(value.isNull("screen_hostname"), "DNS screening plans are unsupported on Android.")
            planCheck(!value.flag("verify_hashes"), "Object hash verification is unsupported on Android.")
            planCheck(!value.flag("external_attribution"), "External attribution is unsupported on Android.")
            val steering = value.getJSONObject("steering")
            steering.fields("reloads timeout_s max_wait_s pathway_hint throughput_bps only")
            planCheck(steering.integer("reloads", 0) == 0L && !steering.flag("only", false) &&
                steering.isNull("pathway_hint") && steering.isNull("throughput_bps"),
                "Content Steering probes and hints are unsupported on Android.")
            val steeringTimeout = steering.number("timeout_s", 8.0)
            val steeringMaxWait = steering.number("max_wait_s", 600.0)
            planCheck(steeringTimeout in 0.25..30.0 && steeringMaxWait in 0.0..1800.0)

            val source = value.getJSONObject("selection")
            source.fields("programme_id preview_id stable_variant_id resolution codecs video_range pathways sequences")
            val programme = source.stringOrNull("programme_id")
                ?: throw PlanError("Android replay requires a programme ID. Preview, rendition and segment selection can be automatic.")
            val pathways = source.list("pathways", optional = true).map { it.string() }
            planCheck(pathways.size <= 1, "Cross-pathway comparison is unsupported on Android.")
            val resolution = if (source.isNull("resolution")) null else source.list("resolution").let {
                planCheck(it.size == 2)
                it[0].integer().boundedInt(1..16_384) to it[1].integer().boundedInt(1..16_384)
            }
            val sequences = source.list("sequences", optional = true).map { it.integer() }
            planCheck(sequences.size <= 20 && sequences.isDistinct() && sequences.all { it in 0 until (1L shl 53) },
                "Choose at most twenty distinct non-negative media sequences below 2^53.")
            val preview = source.stringOrNull("preview_id")
            val variant = source.stringOrNull("stable_variant_id")
            planCheck(listOfNotNull(preview, variant, pathways.singleOrNull()).all(::planToken),
                "Use portable catalogue, rendition and pathway identifiers.")
            val selection = AssetSelection(preview, variant, pathways.singleOrNull(), sequences,
                resolution, source.stringOrNull("codecs"), source.stringOrNull("video_range"))
            val groups = value.list("groups").map {
                val group = it as? JSONObject ?: throw PlanError(malformed)
                group.fields("id profiles", exact = true)
                ResolverGroup(group.get("id").string(), group.list("profiles").map { member -> member.string() })
            }
            val controls = value.list("controls").map { it.string() }
            val mode = BenchmarkMode.entries.firstOrNull { it.name.lowercase() == value.get("mode") }
                ?: throw PlanError("Invalid measurement mode.")
            val order = CandidateOrder.entries.firstOrNull { it.name.lowercase() == value.get("order") }
                ?: throw PlanError("Invalid candidate order.")
            val requests = value.integer("max_requests").boundedInt(1..5000)
            val cap = value.integer("max_segment_bytes")
            val quickRange = if (value.isNull("quick_range_bytes")) null else value.integer("quick_range_bytes")
            planCheck(cap in MIB..128 * MIB && if (mode == BenchmarkMode.QUICK)
                quickRange != null && quickRange in 16_384L..minOf(4 * MIB, cap) else quickRange == null,
                "The Quick range must fit the per-segment payload limit and applies to Quick mode only.")
            val https = value.milliseconds("request_timeout_s", 0.25..120.0)
            val dns = value.milliseconds("dns_timeout_s", 0.25..30.0)
            val pace = value.milliseconds("pace_s", 0.0..10.0)
            val maxBytes = value.integer("max_bytes")
            planCheck(maxBytes in MIB..4096 * MIB, "Invalid measurement limits.")
            val runTimeout = requests * (maxOf(https, dns) + pace) + controlledDefaults(mode).runTimeoutMs
            val settings = BenchmarkSettings(
                mode, value.integer("rounds").boundedInt(1..30), value.integer("segments").boundedInt(1..20),
                execution = ExecutionPolicy.Controlled(maxBytes, requests, runTimeout), objectCap = cap,
                quickRange = quickRange ?: 128 * 1024L, httpsTimeoutMs = https, dnsTimeoutMs = dns,
                seed = value.integer("seed"), order = order, paceMs = pace, families = families, recordTypes = recordTypes,
            )
            return MeasurementPlan(programme, selection, groups, controls, settings, steeringTimeout, steeringMaxWait)
        }
    }
}

internal data class ResolvedPlan(
    val plan: MeasurementPlan,
    val programme: Programme,
    val groups: Map<String, List<ResolverProfile>>,
    val catalogueRevision: Int? = null,
)

private fun planToken(value: String) = identifiers.matches(value) && parseIpv4(value) == null
private fun List<*>.isDistinct() = size == toSet().size
private fun planCheck(condition: Boolean, message: String = malformed) {
    if (!condition) throw PlanError(message)
}

private fun JSONObject.fields(names: String, exact: Boolean = false) {
    val allowed = names.split(' ').toSet()
    val present = keys().asSequence().toSet()
    planCheck(allowed.containsAll(present) && (!exact || present.size == allowed.size))
}

private fun JSONObject.list(key: String, optional: Boolean = false): List<Any> {
    if (optional && !has(key)) return emptyList()
    val array = get(key) as? JSONArray ?: throw PlanError(malformed)
    return List(array.length(), array::get)
}

private fun Any.string() = this as? String ?: throw PlanError(malformed)
private fun Any.integer(): Long = when (this) {
    is Int -> toLong()
    is Long -> this
    else -> throw PlanError(malformed)
}
private fun Long.boundedInt(range: IntRange): Int {
    planCheck(this in range.first.toLong()..range.last.toLong())
    return toInt()
}
private fun JSONObject.stringOrNull(key: String) = if (isNull(key)) null else get(key).string()
private fun JSONObject.integer(key: String, default: Int? = null) = (if (!has(key) && default != null) default else get(key)).integer()
private fun JSONObject.flag(key: String, default: Boolean? = null) =
    (if (!has(key) && default != null) default else get(key)) as? Boolean ?: throw PlanError(malformed)
private fun JSONObject.number(key: String, default: Double? = null) =
    ((if (!has(key) && default != null) default else get(key)) as? Number)?.toDouble() ?: throw PlanError(malformed)
private fun JSONObject.milliseconds(key: String, range: ClosedFloatingPointRange<Double>): Int {
    val seconds = number(key)
    planCheck(seconds in range, "Invalid timeout or pacing interval.")
    val millis = (seconds * 1000).roundToInt()
    planCheck(millis / 1000.0 == seconds, "Use timeout and pacing intervals in whole milliseconds on Android.")
    return millis
}
