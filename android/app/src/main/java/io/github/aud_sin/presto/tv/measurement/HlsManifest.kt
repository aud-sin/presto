package io.github.aud_sin.presto.tv.measurement

import java.math.BigDecimal
import java.util.IllformedLocaleException
import java.util.Locale
import okhttp3.HttpUrl

internal enum class HlsAttributeState { MISSING, INVALID, UNKNOWN, VALID }

internal data class HlsAttribute<T>(val state: HlsAttributeState, val raw: String?, val value: T? = null)

internal data class HlsResolution(val width: Int, val height: Int)

internal data class HlsChannels(
    val declaredCount: Int,
    val codingIdentifiers: List<String>,
    val specialUsage: List<String>,
)

// A reference can include a signed query. Keep it out of generated string representations.
internal class HlsReference(val raw: String?, val effectiveUri: HttpUrl?) {
    val state get() = when {
        raw == null -> HlsAttributeState.MISSING
        effectiveUri == null -> HlsAttributeState.INVALID
        else -> HlsAttributeState.VALID
    }
    val hostname get() = effectiveUri?.host
}

internal sealed class HlsStreamDeclaration(
    val ordinal: Int,
    values: Map<String, String>,
    val uri: HlsReference,
) {
    val stableId = values.id("STABLE-VARIANT-ID")
    val resolution = values.read("RESOLUTION", ::resolution)
    val frameRate = values.read("FRAME-RATE", ::frameRate)
    val codecs = values.read("CODECS", ::codecIdentifiers)
    val supplementalCodecs = values.read("SUPPLEMENTAL-CODECS", ::codecIdentifiers)
    val videoRange = values.read("VIDEO-RANGE", unknown = { it.matches(hlsToken) && it !in knownVideoRanges }) {
        it.takeIf(knownVideoRanges::contains)
    }
    val averageBandwidth = values.read("AVERAGE-BANDWIDTH", ::positiveBandwidth)
    val bandwidth = values.read("BANDWIDTH", ::positiveBandwidth)
    val pathway = values.id("PATHWAY-ID")
    val videoGroup = values.read("VIDEO", ::nonEmptyText)
}

internal class HlsVariantDeclaration(
    ordinal: Int, values: Map<String, String>, uri: HlsReference,
) : HlsStreamDeclaration(ordinal, values, uri) {
    val audioGroup = values.read("AUDIO", ::nonEmptyText)
    val subtitlesGroup = values.read("SUBTITLES", ::nonEmptyText)
    val closedCaptions = values.read("CLOSED-CAPTIONS", ::nonEmptyText)
}

internal class HlsIFrameDeclaration(
    ordinal: Int, values: Map<String, String>, uri: HlsReference,
) : HlsStreamDeclaration(ordinal, values, uri) {
    val originalAttributes = values - "URI"
}

internal class HlsAudioDeclaration(
    val ordinal: Int,
    values: Map<String, String>,
    val uri: HlsReference,
) {
    val group = values.read("GROUP-ID", ::nonEmptyText)
    val stableId = values.id("STABLE-RENDITION-ID")
    val name = values.read("NAME", ::nonEmptyText)
    val language = values.language("LANGUAGE")
    val associatedLanguage = values.language("ASSOC-LANGUAGE")
    val default = values.read("DEFAULT", ::yesNo)
    val autoselect = values.read("AUTOSELECT", ::yesNo)
    val characteristics = values.read("CHARACTERISTICS", ::identifiers)
    val channels = values.read("CHANNELS", ::channels)
    val sampleRate = values.read("SAMPLE-RATE") { text ->
        text.takeIf(digits::matches)?.toIntOrNull()?.takeIf { it > 0 }
    }
    val pathway = values.id("PATHWAY-ID")
    val declaresOriginal get() = "public.original-content" in characteristics.value.orEmpty()
    val declaresAudioDescription get() = "public.accessibility.describes-video" in characteristics.value.orEmpty()
    val declaresJoc get() = "JOC" in channels.value?.codingIdentifiers.orEmpty()
}

internal class HlsTextDeclaration(
    val type: String,
    values: Map<String, String>,
    val uri: HlsReference,
) {
    val group = values.read("GROUP-ID", ::nonEmptyText)
    val name = values.read("NAME", ::nonEmptyText)
    val language = values.language("LANGUAGE")
    val forced = values.read("FORCED", ::yesNo)
    val characteristics = values.read("CHARACTERISTICS", ::identifiers)
    val inStreamId = values.read("INSTREAM-ID", ::nonEmptyText)
}

internal enum class HlsAverageEvidence { UNIQUE, COMMON, UNKNOWN }

internal data class HlsDeclaredAverage(val evidence: HlsAverageEvidence, val bitsPerSecond: ULong? = null)

/** In-process identity backed by unambiguous declaration evidence for one Preview. */
internal class HlsLogicalIdentity(val audioComparisonKey: String? = null)

internal class HlsLogicalVideo(
    val declarations: List<HlsVariantDeclaration>,
    val ambiguous: Boolean,
    val identity: HlsLogicalIdentity?,
) {
    fun declaredAverage(applicable: Collection<HlsVariantDeclaration> = declarations): HlsDeclaredAverage {
        val rows = applicable.toSet()
        require(rows.all { it in declarations }) { "The applicable rows must belong to this logical video." }
        val values = rows.map { it.averageBandwidth.value }
        val common = values.distinct().singleOrNull() ?: return HlsDeclaredAverage(HlsAverageEvidence.UNKNOWN)
        val evidence = if (rows.size == 1) HlsAverageEvidence.UNIQUE else HlsAverageEvidence.COMMON
        return HlsDeclaredAverage(evidence, common)
    }
}

internal class HlsLogicalAudio(
    val declarations: List<HlsAudioDeclaration>,
    val ambiguous: Boolean,
    val identity: HlsLogicalIdentity?,
)

internal sealed interface HlsAudioAssociation {
    data object Unspecified : HlsAudioAssociation
    data object Unknown : HlsAudioAssociation
    class Declared(val group: String, val declarations: List<HlsAudioDeclaration>) : HlsAudioAssociation
}

/** Declaration evidence within one effective master. The model contains runtime media addresses. */
internal class HlsManifest(
    val effectiveUri: HttpUrl,
    val variants: List<HlsVariantDeclaration>,
    val audio: List<HlsAudioDeclaration>,
    val iFrames: List<HlsIFrameDeclaration>,
    val declaresSessionEncryption: Boolean,
    previous: HlsManifest? = null,
    val text: List<HlsTextDeclaration> = emptyList(),
) {
    private val audioGroups = audio.mapNotNull { row -> row.group.value?.let { it to row } }
        .groupBy({ it.first }, { it.second })
    private val variantsByGroup = variants.mapNotNull { row -> row.audioGroup.value?.let { it to row } }
        .groupBy({ it.first }, { it.second })
    private val groupCodecs = variantsByGroup.mapValues { (_, declarations) ->
        declarations.mapNotNull(::associatedAudioCodec).toSet()
    }
    private val audioEvidence = audioResourceEvidence(audio, variantsByGroup, groupCodecs)

    val logicalVideos: List<HlsLogicalVideo> = logicalVideoDeclarations(variants, previous?.videoIdentities.orEmpty())
    val logicalAudio: List<HlsLogicalAudio> = logicalAudioDeclarations(
        audio, previous?.audioEvidence?.plus(audioEvidence) ?: audioEvidence, previous?.audioIdentities.orEmpty(),
    )
    private val videoByDeclaration = logicalVideos.flatMap { video -> video.declarations.map { it to video } }.toMap()
    private val audioByDeclaration = logicalAudio.flatMap { track -> track.declarations.map { it to track } }.toMap()
    private val videoIdentities: Map<HlsVariantDeclaration, HlsLogicalIdentity>
        get() = videoByDeclaration.mapNotNull { (row, video) -> video.identity?.let { row to it } }.toMap()
    private val audioIdentities: Map<HlsAudioDeclaration, HlsLogicalIdentity>
        get() = audioByDeclaration.mapNotNull { (row, track) -> track.identity?.let { row to it } }.toMap()

    fun logicalVideoFor(declaration: HlsVariantDeclaration): HlsLogicalVideo = videoByDeclaration.getValue(declaration)

    fun logicalAudioFor(declaration: HlsAudioDeclaration): HlsLogicalAudio = audioByDeclaration.getValue(declaration)

    fun audioFor(variant: HlsVariantDeclaration): HlsAudioAssociation {
        require(variant in videoByDeclaration)
        if (variant.audioGroup.state == HlsAttributeState.MISSING) return HlsAudioAssociation.Unspecified
        val group = variant.audioGroup.value ?: return HlsAudioAssociation.Unknown
        val matches = audioGroups[group].orEmpty()
        if (matches.isEmpty()) return HlsAudioAssociation.Unknown
        return HlsAudioAssociation.Declared(group, matches)
    }

    fun variantsFor(track: HlsAudioDeclaration): List<HlsVariantDeclaration> {
        require(track in audioByDeclaration)
        return variantsByGroup[track.group.value].orEmpty()
    }

    fun compatibleAudio(video: HlsLogicalVideo): List<HlsLogicalAudio> {
        require(video in logicalVideos)
        return video.declarations.flatMap { variant ->
            (audioFor(variant) as? HlsAudioAssociation.Declared)?.declarations.orEmpty()
        }.map(audioByDeclaration::getValue).distinct()
    }

    fun compatibleVideo(track: HlsLogicalAudio): List<HlsLogicalVideo> {
        require(track in logicalAudio)
        return track.declarations.flatMap(::variantsFor).map(videoByDeclaration::getValue).distinct()
    }

    fun declaredCodec(track: HlsAudioDeclaration): String? {
        require(track in audioByDeclaration)
        return groupCodecs[track.group.value]?.singleOrNull()
    }
}

internal fun parseHlsManifest(text: String, effectiveUri: HttpUrl, previous: HlsManifest? = null,
    debugFixtureResource: ((HttpUrl) -> Boolean)? = null): HlsManifest {
    val video = mutableListOf<HlsVariantDeclaration>()
    val audio = mutableListOf<HlsAudioDeclaration>()
    val textTracks = mutableListOf<HlsTextDeclaration>()
    val iFrames = mutableListOf<HlsIFrameDeclaration>()
    var sessionEncryption = false
    fun manifestReference(raw: String?) = reference(effectiveUri, raw, debugFixtureResource)
    readMasterDeclarations(text, onSessionKey = { line ->
        if (declaresEncryption(line)) sessionEncryption = true
    }, onMedia = { ordinal, values ->
        when (val type = values["TYPE"]) {
            "AUDIO" -> audio += HlsAudioDeclaration(ordinal, values, manifestReference(values["URI"]))
            "SUBTITLES", "CLOSED-CAPTIONS" ->
                textTracks += HlsTextDeclaration(type, values, manifestReference(values["URI"]))
        }
    }, onIFrame = { ordinal, values ->
        iFrames += HlsIFrameDeclaration(ordinal, values, manifestReference(values["URI"]))
    }) { ordinal, values, uri ->
        video += HlsVariantDeclaration(ordinal, values, manifestReference(uri))
    }
    if (video.isEmpty() && audio.isEmpty() && iFrames.isEmpty()) {
        throw DiscoveryFailure("The HLS master has no stream or audio declarations.")
    }
    return HlsManifest(effectiveUri, video.toList(), audio.toList(), iFrames.toList(), sessionEncryption, previous, textTracks.toList())
}

private fun reference(base: HttpUrl, raw: String?, debugFixture: ((HttpUrl) -> Boolean)?): HlsReference {
    val resolved = raw?.takeIf { it.isNotBlank() && "{\$" !in it && it.none(Char::isWhitespace) }
        ?.let(base::resolve)?.let { address ->
            appleAsset(address) ?: address.takeIf {
                io.github.aud_sin.presto.tv.BuildConfig.DEBUG && debugFixture?.invoke(it) == true
            }
        }
    return HlsReference(raw, resolved)
}

private val digits = Regex("[0-9]+")
private val pixels = Regex("([0-9]+)x([0-9]+)")
private val decimal = Regex("[0-9]+(\\.[0-9]+)?")
private val hlsId = Regex("[A-Za-z0-9+/_=.-]+")
private val hlsToken = Regex("[A-Z0-9-]+")
private val identifierToken = Regex("[A-Za-z0-9._-]+")
private val codecToken = Regex("[A-Za-z0-9._-]+(/[A-Za-z0-9._-]+)*")
private val knownVideoRanges = setOf("SDR", "PQ", "HLG")
private val unknownLanguages = setOf("und", "zxx", "mul", "mis")

private fun nonEmptyText(text: String): String? = text.takeIf { it.isNotBlank() && it.none(Char::isISOControl) }

private fun positiveBandwidth(text: String): ULong? =
    text.takeIf(digits::matches)?.toULongOrNull()?.takeIf { it > 0u }

private fun resolution(text: String): HlsResolution? {
    val match = pixels.matchEntire(text) ?: return null
    val width = match.groupValues[1].toIntOrNull()?.takeIf { it > 0 } ?: return null
    val height = match.groupValues[2].toIntOrNull()?.takeIf { it > 0 } ?: return null
    return HlsResolution(width, height)
}

private fun frameRate(text: String): BigDecimal? =
    text.takeIf(decimal::matches)?.toBigDecimalOrNull()?.takeIf { it.signum() > 0 }

private fun codecIdentifiers(text: String): List<String>? =
    text.split(',').map(String::trim).takeIf { list -> list.all(codecToken::matches) }

private fun identifiers(text: String): List<String>? =
    text.split(',').map(String::trim).takeIf { list -> list.all(identifierToken::matches) }

private fun channels(text: String): HlsChannels? {
    val values = text.split('/')
    if (values.size > 3) return null
    val count = values[0].takeIf(digits::matches)?.toIntOrNull()?.takeIf { it > 0 } ?: return null
    val codecs = values.getOrNull(1)?.let { identifiers(it) ?: return null }.orEmpty()
    val use = values.getOrNull(2)?.let { identifiers(it) ?: return null }.orEmpty()
    return HlsChannels(count, codecs, use)
}

private fun yesNo(text: String): Boolean? = when (text) {
    "YES" -> true
    "NO" -> false
    else -> null
}

private fun Map<String, String>.id(key: String) = read(key, { it.takeIf(hlsId::matches) })

private fun Map<String, String>.language(key: String) = read(key, unknown = {
    it.substringBefore('-').lowercase() in unknownLanguages && languageTag(it) != null
}, parse = ::languageTag)

private fun languageTag(text: String): String? = try {
    nonEmptyText(text)?.let { Locale.Builder().setLanguageTag(it).build().toLanguageTag() }
} catch (_: IllformedLocaleException) {
    null
}

private fun <T> Map<String, String>.read(
    key: String, parse: (String) -> T?,
): HlsAttribute<T> = read(key, unknown = { false }, parse = parse)

private fun <T> Map<String, String>.read(
    key: String, unknown: (String) -> Boolean, parse: (String) -> T?,
): HlsAttribute<T> {
    val raw = this[key] ?: return HlsAttribute(HlsAttributeState.MISSING, null)
    if (unknown(raw)) return HlsAttribute(HlsAttributeState.UNKNOWN, raw)
    val value = parse(raw) ?: return HlsAttribute(HlsAttributeState.INVALID, raw)
    return HlsAttribute(HlsAttributeState.VALID, raw, value)
}
