package io.github.aud_sin.presto.tv.measurement

import java.io.IOException
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.temporal.TemporalQueries
import kotlin.math.round
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

internal class DiscoveryFailure(
    message: String,
    val retryAfter: String? = null,
    val requestFailure: PublicRequestFailure? = null,
) : IOException(message)

private val identifier = Regex("[A-Za-z0-9._-]{1,128}")
private val attribute = Regex("""([A-Z0-9-]+)=("[^"]*"|[^",]+)(?:,|$)""")

internal fun stableId(value: String?): String? = value?.takeIf(identifier::matches)

internal fun appleAsset(url: HttpUrl?): HttpUrl? = url?.takeIf {
    it.isHttps && it.port == 443 && it.username.isEmpty() && it.password.isEmpty() && it.fragment == null &&
        (it.host.endsWith(".apple.com") || it.host.endsWith(".aaplimg.com"))
}

internal data class AssetSelection(
    val preview: String? = null,
    val variant: String? = null,
    val pathway: String? = null,
    val sequences: List<Long> = emptyList(),
    val resolution: Pair<Int, Int>? = null,
    val requiredCodecs: String? = null,
    val videoRange: String? = null,
) {
    init {
        require(listOfNotNull(preview, variant, pathway).all { stableId(it) != null })
        require(sequences.size <= 20 && sequences.distinct() == sequences && sequences.all { it >= 0 })
    }
}

internal class Preview(val id: String, val title: String, val url: HttpUrl)

internal fun cataloguePreviews(json: JSONObject, programme: Programme): List<Preview> {
    val data = json.optJSONObject("data") ?: throw DiscoveryFailure("The public catalogue returned no programme data.")
    val content = data.optJSONObject("content")
    if (content != null && (content.conflicts("id", programme.id) || content.conflicts("type", programme.type.identity))) {
        throw DiscoveryFailure("The public catalogue returned a different programme identity or type.")
    }
    val items = data.optJSONObject("canvas")?.optJSONArray("shelves")?.objects().orEmpty()
        .filter { it.optionalString("id") == "uts.col.Trailers.${programme.id}" }
        .flatMap { it.optJSONArray("items")?.objects().orEmpty() }
    val conflictingIds = items.mapNotNull { item ->
        val id = stableId(item.optionalString("id")) ?: return@mapNotNull null
        id.takeIf {
            item.conflicts("type", "Preview") || item.conflicts("previewId", id) || item.conflictsWithParent(programme)
        }
    }.toSet()
    return items.mapNotNull { item ->
        val id = stableId(item.optionalString("id")) ?: return@mapNotNull null
        if (id in conflictingIds || id == programme.id || item.optionalString("type") != "Preview") return@mapNotNull null
        val title = item.optionalString("title")?.takeIf {
            it.length <= 128 && it.none(Char::isISOControl) && !containsPrivateReportText(it)
        } ?: "Public trailer"
        val url = item.optJSONArray("playables")?.objects().orEmpty().firstNotNullOfOrNull(::publicPreviewHls)
        url?.let { Preview(id, title, it) }
    }.distinctBy(Preview::id)
}

internal fun publicPreviewHls(playable: JSONObject): HttpUrl? =
    appleAsset(playable.optJSONObject("assets")?.optionalString("hlsUrl")?.toHttpUrlOrNull())
        ?.takeIf { it.host == "play-edge.itunes.apple.com" }

internal fun JSONObject.conflictsWithParent(programme: Programme): Boolean =
    conflicts("targetType", programme.type.identity) || conflicts("parentType", programme.type.identity) ||
        conflicts("targetId", programme.id) || conflicts("parentId", programme.id)

internal fun JSONObject.conflicts(field: String, expected: String): Boolean =
    !isNull(field) && opt(field) != expected

internal data class RenditionIdentity(
    val hostname: String,
    val pathway: String?,
    val stableVariant: String?,
    val width: Int,
    val height: Int,
    val codecs: String?,
    val supplementalCodecs: String?,
    val videoRange: String?,
    val averageBandwidth: Long?,
    val peakBandwidth: Long?,
    val frameRate: Double?,
) {
    val selection get() = when (quality(this)) {
        3 -> "4K HEVC Dolby Vision"
        2 -> "4K HEVC"
        1 -> "4K"
        else -> "Video"
    }
}

internal data class AssetIdentity(
    val programme: Programme,
    val previewId: String?,
    val previewTitle: String,
    val rendition: RenditionIdentity,
)

internal class Rendition(val url: HttpUrl, val identity: RenditionIdentity)

internal class MediaObject(val url: HttpUrl, val span: ByteSpan?)

internal data class ObjectIdentity(val hostname: String, val span: ByteSpan?)

internal data class SegmentIdentity(
    val sequence: Long,
    val durationSeconds: Double,
    val startSeconds: Double,
    val discontinuitySequence: Long,
    val discontinuity: Boolean,
    val gap: Boolean,
    val pathway: String?,
    val resource: ObjectIdentity,
    val initialisation: ObjectIdentity?,
    val programmeDateTime: String? = null,
)

internal class MediaSegment(val identity: SegmentIdentity, val resource: MediaObject)

internal fun masterRenditions(text: String, url: HttpUrl): List<Rendition> {
    val renditions = mutableListOf<Rendition>()
    readMasterDeclarations(text, onSessionKey = ::rejectEncryption) { _, values, reference ->
        val resolution = values["RESOLUTION"]?.split('x')?.mapNotNull(String::toIntOrNull)
        if (resolution?.size != 2 || resolution.any { it <= 0 }) return@readMasterDeclarations
        val source = resolveAsset(url, reference)
        renditions += Rendition(source, RenditionIdentity(
            source.host, stableId(values["PATHWAY-ID"]), stableId(values["STABLE-VARIANT-ID"]),
            resolution[0], resolution[1], codecs(values["CODECS"]), codecs(values["SUPPLEMENTAL-CODECS"]),
            values["VIDEO-RANGE"]?.takeIf { it in setOf("SDR", "PQ", "HLG") },
            values["AVERAGE-BANDWIDTH"]?.toLongOrNull()?.takeIf { it > 0 },
            values["BANDWIDTH"]?.toLongOrNull()?.takeIf { it > 0 },
            values["FRAME-RATE"]?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 },
        ))
    }
    if (renditions.isEmpty()) throw DiscoveryFailure("The HLS master has no regular video rendition with a resolution.")
    return renditions
}

internal fun readMasterDeclarations(
    text: String,
    onSessionKey: (String) -> Unit = {},
    onMedia: ((Int, Map<String, String>) -> Unit)? = null,
    onIFrame: ((Int, Map<String, String>) -> Unit)? = null,
    onVariant: (Int, Map<String, String>, String) -> Unit,
) {
    var ordinal = 0
    var pending: Map<String, String>? = null
    for ((index, line) in playlistLines(text).withIndex()) {
        when {
            line.startsWith("#EXT-X-SESSION-KEY:") -> onSessionKey(line)
            onMedia != null && line.startsWith("#EXT-X-MEDIA:") -> onMedia(index, attributes(line))
            onIFrame != null && line.startsWith("#EXT-X-I-FRAME-STREAM-INF:") -> onIFrame(index, attributes(line))
            line.startsWith("#EXT-X-STREAM-INF:") -> {
                if (pending != null) throw DiscoveryFailure("A video variant is missing its URI.")
                pending = attributes(line)
                ordinal = index
            }
            !line.startsWith('#') -> {
                val values = pending ?: continue
                pending = null
                onVariant(ordinal, values, line)
            }
        }
    }
    if (pending != null) throw DiscoveryFailure("A video variant is missing its URI.")
}

internal fun selectRendition(renditions: List<Rendition>, selection: AssetSelection): Rendition {
    val required = selection.requiredCodecs.codecSet()
    val matching = renditions.filter { rendition ->
        val video = rendition.identity
        (selection.variant == null || video.stableVariant == selection.variant) &&
            (selection.resolution == null || selection.resolution == (video.width to video.height)) &&
            (selection.videoRange == null || selection.videoRange == video.videoRange) &&
            (video.codecs.codecSet() + video.supplementalCodecs.codecSet()).containsAll(required)
    }
    val eligible = if (selection.pathway != null) matching.filter { it.identity.pathway == selection.pathway }
        else matching.filter { it.identity.pathway == "ap" }.ifEmpty {
            matching.filter { it.identity.pathway == null }.ifEmpty { matching }
        }
    return eligible.maxWithOrNull(compareBy<Rendition> { quality(it.identity) }.thenBy {
        it.identity.averageBandwidth ?: it.identity.peakBandwidth ?: 0
    }.thenBy { it.identity.peakBandwidth ?: 0 })
        ?: throw DiscoveryFailure("No video rendition matches the requested pathway and rendition attributes.")
}

private fun String?.codecSet(): Set<String> = orEmpty().split(',').map(String::trim).filter(String::isNotEmpty).toSet()

private fun quality(rendition: RenditionIdentity): Int {
    if (rendition.width < 3840) return 0
    val base = rendition.codecs.orEmpty().split(',', ' ').filter(String::isNotEmpty)
    val enhanced = rendition.supplementalCodecs.orEmpty().split(',', ' ')
    return when {
        (base + enhanced).any { it.startsWith("dvh1.") || it.startsWith("dvhe.") } -> 3
        base.any { it.startsWith("hvc1.") || it.startsWith("hev1.") } -> 2
        else -> 1
    }
}

private val codecList = Regex("[A-Za-z0-9.,/_ -]{1,256}")
private fun codecs(value: String?): String? = value?.takeIf(codecList::matches)

internal fun mediaTimeline(text: String, url: HttpUrl, pathway: String?): List<MediaSegment> {
    var ended = false
    var sequence = 0L
    var discontinuitySequence = 0L
    var discontinuity = false
    var gap = false
    var duration: Double? = null
    var range: String? = null
    var initialisation: MediaObject? = null
    var dateTime: LocalDateTime? = null
    var dateOffset: ZoneOffset? = null
    var start = 0.0
    val segments = mutableListOf<MediaSegment>()
    for (line in playlistLines(text)) {
        when {
            line == "#EXT-X-ENDLIST" -> ended = true
            line == "#EXT-X-I-FRAMES-ONLY" || line.startsWith("#EXT-X-STREAM-INF:") ||
                line.startsWith("#EXT-X-I-FRAME-STREAM-INF:") || line.startsWith("#EXT-X-SKIP:") ||
                line.startsWith("#EXT-X-PART:") || line.startsWith("#EXT-X-PRELOAD-HINT:") ->
                throw DiscoveryFailure("Expected a complete, on-demand HLS video media playlist.")
            line.startsWith("#EXT-X-PLAYLIST-TYPE:") && line.substringAfter(':') !in setOf("VOD", "EVENT") ->
                throw DiscoveryFailure("The media playlist type is unsupported.")
            line.startsWith("#EXT-X-KEY:") || line.startsWith("#EXT-X-SESSION-KEY:") -> rejectEncryption(line)
            line.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> sequence = mediaCounter(line, segments.isEmpty())
            line.startsWith("#EXT-X-DISCONTINUITY-SEQUENCE:") ->
                discontinuitySequence = mediaCounter(line, segments.isEmpty())
            line == "#EXT-X-DISCONTINUITY" -> discontinuity = true
            line == "#EXT-X-GAP" -> gap = true
            line.startsWith("#EXT-X-PROGRAM-DATE-TIME:") -> {
                val date = try {
                    DateTimeFormatter.ISO_DATE_TIME.parse(line.substringAfter(':'))
                } catch (_: DateTimeParseException) {
                    throw DiscoveryFailure("The media playlist has an invalid programme date-time.")
                }
                dateTime = date.query(TemporalQueries.localDate()).atTime(date.query(TemporalQueries.localTime()))
                dateOffset = date.query(TemporalQueries.offset())
            }
            line.startsWith("#EXT-X-BYTERANGE:") -> range = line.substringAfter(':')
            line.startsWith("#EXT-X-MAP:") -> {
                val map = attributes(line)
                val source = resolveAsset(url, map["URI"] ?: throw DiscoveryFailure("An initialisation URI is missing."))
                initialisation = MediaObject(source, byteSpan(map["BYTERANGE"], source, initialisation))
            }
            line.startsWith("#EXTINF:") -> {
                if (duration != null) throw DiscoveryFailure("A media segment is missing its URI.")
                duration = line.substringAfter(':').substringBefore(',').toDoubleOrNull()
                    ?.takeIf { it > 0 && it.isFinite() }
                    ?: throw DiscoveryFailure("The media playlist has an invalid segment duration.")
            }
            !line.startsWith('#') -> {
                val seconds = duration ?: throw DiscoveryFailure("A media segment is missing EXTINF.")
                if (ended || sequence > Long.MAX_VALUE - segments.size ||
                    (discontinuity && discontinuitySequence == Long.MAX_VALUE)) {
                    throw DiscoveryFailure("The media playlist has an invalid timeline.")
                }
                val source = resolveAsset(url, line)
                val span = byteSpan(range, source, segments.lastOrNull()?.resource)
                if (discontinuity) discontinuitySequence++
                val identity = SegmentIdentity(sequence + segments.size, seconds, start, discontinuitySequence,
                    discontinuity, gap, pathway, ObjectIdentity(source.host, span),
                    initialisation?.let { ObjectIdentity(it.url.host, it.span) },
                    dateTime?.let { if (dateOffset == null) it.toString() else it.atOffset(dateOffset).toString() })
                segments += MediaSegment(identity, MediaObject(source, span))
                start += seconds
                if (!start.isFinite()) throw DiscoveryFailure("The media playlist has an invalid timeline.")
                dateTime = dateTime?.let {
                    try {
                        it.plusSeconds(seconds.toLong()).plusNanos(round((seconds % 1) * 1_000_000).toLong() * 1_000)
                    } catch (_: java.time.DateTimeException) {
                        throw DiscoveryFailure("The media playlist has an invalid programme date-time timeline.")
                    }
                }
                duration = null
                range = null
                discontinuity = false
                gap = false
            }
        }
    }
    if (!ended || segments.isEmpty() || duration != null || range != null) {
        throw DiscoveryFailure("Expected a complete, on-demand HLS video media playlist.")
    }
    return segments
}

private fun mediaCounter(line: String, beforeSegments: Boolean): Long =
    line.substringAfter(':').toLongOrNull()?.takeIf { beforeSegments && it >= 0 }
        ?: throw DiscoveryFailure("The media playlist has an invalid sequence number.")

private fun byteSpan(value: String?, url: HttpUrl, previous: MediaObject?): ByteSpan? {
    if (value == null) return null
    val fields = value.split('@', limit = 2)
    val length = fields[0].toLongOrNull()
    val start = if (fields.size == 2) fields[1].toLongOrNull()
        else previous?.takeIf { it.url == url }?.span?.end?.takeIf { it < Long.MAX_VALUE }?.plus(1)
    if (start == null || length == null || start < 0 || length <= 0 || length - 1 > Long.MAX_VALUE - start) {
        throw DiscoveryFailure("The media playlist contains an invalid implicit or explicit byte range.")
    }
    return ByteSpan(start, length)
}

private fun playlistLines(text: String): List<String> {
    val lines = text.removePrefix("\uFEFF").lineSequence().map(String::trim).filter(String::isNotEmpty).toList()
    if (lines.firstOrNull() != "#EXTM3U") throw DiscoveryFailure("The response is not an HLS playlist.")
    return lines.drop(1)
}

internal fun attributes(line: String): Map<String, String> {
    val input = line.substringAfter(':')
    var position = 0
    val values = linkedMapOf<String, String>()
    for (match in attribute.findAll(input)) {
        if (match.range.first != position || values.put(match.groupValues[1], match.groupValues[2].removeSurrounding("\"")) != null) {
            throw DiscoveryFailure("The HLS attribute list is invalid.")
        }
        position = match.range.last + 1
    }
    if (values.isEmpty() || position != input.length || input.endsWith(',')) throw DiscoveryFailure("The HLS attribute list is invalid.")
    return values
}

private fun rejectEncryption(line: String) {
    if (declaresEncryption(line)) throw DiscoveryFailure("The HLS playlist declares encrypted media.")
}

internal fun declaresEncryption(line: String) = attributes(line)["METHOD"] != "NONE"

private fun resolveAsset(base: HttpUrl, reference: String): HttpUrl {
    if ("{$" in reference) throw DiscoveryFailure("HLS URI variable substitution is unsupported.")
    return appleAsset(base.resolve(reference)) ?: throw DiscoveryFailure("Expected an anonymous Apple HTTPS media URI.")
}
