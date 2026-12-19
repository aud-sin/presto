package io.github.aud_sin.presto.tv.measurement

import java.math.BigDecimal
import okhttp3.HttpUrl

internal fun logicalVideoDeclarations(
    rows: List<HlsVariantDeclaration>, previous: Map<HlsVariantDeclaration, HlsLogicalIdentity>,
): List<HlsLogicalVideo> = receiveLogicalGroups(
    rows, previous, resource = { it.uri.effectiveUri?.resourcePath() },
    canEstablish = { group -> group.any { it.uri.effectiveUri != null && it.declaresVideo() } },
    create = ::HlsLogicalVideo,
) { left, right ->
    val stable = sameStableId(left.stableId, right.stableId)
    compatible(left.stableId, right.stableId) &&
        sameResource(left.uri, right.uri, stable && differentPathways(left.pathway.value, right.pathway.value)) &&
        compatible(left.resolution, right.resolution) &&
        compatible(left.frameRate, right.frameRate, BigDecimal::stripTrailingZeros) &&
        compatible(left.videoRange, right.videoRange) &&
        compatible(left.codecs, right.codecs, ::videoCodecs) &&
        compatible(left.supplementalCodecs, right.supplementalCodecs, ::videoCodecs)
}

internal fun audioResourceEvidence(
    rows: List<HlsAudioDeclaration>,
    variantsByGroup: Map<String, List<HlsVariantDeclaration>>,
    groupCodecs: Map<String, Set<String>>,
): Map<HlsAudioDeclaration, HlsAudioResourceEvidence> = rows.associateWith { row ->
    val variants = variantsByGroup[row.group.value].orEmpty()
    val pathways = variants.filter { it.uri.hostname == row.uri.hostname }
        .mapNotNull { it.pathway.value }.distinct()
    HlsAudioResourceEvidence(pathways.singleOrNull(), variants.mapNotNull { it.uri.effectiveUri }.toSet(),
        groupCodecs[row.group.value].orEmpty())
}

internal fun logicalAudioDeclarations(
    rows: List<HlsAudioDeclaration>,
    evidence: Map<HlsAudioDeclaration, HlsAudioResourceEvidence>,
    previous: Map<HlsAudioDeclaration, HlsLogicalIdentity>,
): List<HlsLogicalAudio> = receiveLogicalGroups(
    rows, previous, resource = { row ->
        when (row.uri.state) {
            HlsAttributeState.VALID -> row.uri.effectiveUri?.resourcePath()
            HlsAttributeState.MISSING -> row.stableId.value
            else -> null
        }
    },
    canEstablish = { group -> group.any { it.uri.effectiveUri != null && it.group.value != null } },
    create = ::HlsLogicalAudio,
    newIdentity = { group ->
        HlsLogicalIdentity(audioComparisonKey(group))
    },
) { left, right ->
    val first = evidence.getValue(left)
    val second = evidence.getValue(right)
    val stable = sameStableId(left.stableId, right.stableId)
    val hasResource = if (left.uri.state == HlsAttributeState.MISSING && right.uri.state == HlsAttributeState.MISSING) {
        stable && first.variants.any { it in second.variants }
    } else {
        val distinctPathways = differentPathways(left.pathway.value, right.pathway.value) ||
            differentPathways(first.associatedPathway, second.associatedPathway)
        sameResource(left.uri, right.uri, stable && distinctPathways)
    }
    val sameLanguage = left.language.value != null && left.language.value == right.language.value
    val continuingGroup = (left in previous) != (right in previous) &&
        left.group.value != null && left.group.value == right.group.value &&
        first.codecs.size == 1 && first.codecs == second.codecs && first.variants.any { it in second.variants }
    hasResource && compatible(left.stableId, right.stableId) &&
        (stable || sameLanguage || continuingGroup) &&
        compatible(left.language, right.language) && compatible(left.associatedLanguage, right.associatedLanguage) &&
        compatible(left.characteristics, right.characteristics, ::roleEvidence) &&
        compatible(left.channels, right.channels) &&
        (first.codecs.isEmpty() || second.codecs.isEmpty() || first.codecs.any { it in second.codecs })
}

private fun audioComparisonKey(rows: List<HlsAudioDeclaration>): String? {
    val stableId = rows.mapNotNull { it.stableId.value }.distinct().singleOrNull()
    if (stableId != null) return stableId
    val fields = listOf(
        rows.mapNotNull { it.language.value }.distinct().singleOrNull(),
        rows.mapNotNull { it.associatedLanguage.value }.distinct().singleOrNull(),
    )
    if (fields.all { it == null }) return null
    // A prefix outside the Stable Rendition ID alphabet keeps the two key forms separate.
    // The existing resource and declaration evidence continues to govern identity equality.
    return fields.joinToString(separator = "", prefix = ":") { value ->
        if (value == null) "-" else "${value.length}:$value"
    }
}

internal fun associatedAudioCodec(row: HlsVariantDeclaration): String? {
    val base = row.codecs.value ?: return null
    val supplemental = row.supplementalCodecs.value.orEmpty()
    if (row.supplementalCodecs.state == HlsAttributeState.INVALID) return null
    val codecs = (base + supplemental).map(String::lowercase)
    if (codecs.any { it.family() !in audioFamilies && it.family() !in videoFamilies }) return null
    return codecs.filter { it.family() in audioFamilies }.distinct().singleOrNull()
}

internal class HlsAudioResourceEvidence(
    val associatedPathway: String?,
    val variants: Set<HttpUrl>,
    val codecs: Set<String>,
)

private data class ResourcePath(val path: String, val query: String?)

private fun HttpUrl.resourcePath() = ResourcePath(encodedPath, encodedQuery)

private fun sameResource(left: HlsReference, right: HlsReference, permitPathwayCopy: Boolean): Boolean {
    val first = left.effectiveUri ?: return false
    val second = right.effectiveUri ?: return false
    return first == second ||
        (permitPathwayCopy && first.host != second.host && first.resourcePath() == second.resourcePath())
}

private fun sameStableId(left: HlsAttribute<String>, right: HlsAttribute<String>) =
    left.value != null && left.value == right.value

private fun differentPathways(first: String?, second: String?) =
    first != null && second != null && first != second

private fun <T> compatible(left: HlsAttribute<T>, right: HlsAttribute<T>): Boolean = compatible(left, right) { it }

private fun <T, K> compatible(left: HlsAttribute<T>, right: HlsAttribute<T>, normalise: (T) -> K): Boolean = when {
    left.state == HlsAttributeState.INVALID || right.state == HlsAttributeState.INVALID -> false
    left.state == HlsAttributeState.MISSING || right.state == HlsAttributeState.MISSING -> true
    left.state == HlsAttributeState.UNKNOWN || right.state == HlsAttributeState.UNKNOWN ->
        left.state == right.state && left.raw == right.raw
    else -> left.value?.let(normalise) == right.value?.let(normalise)
}

private fun roleEvidence(values: List<String>) = values.filterNot { it == "com.apple.amp.tv.is-default" }.toSet()

private val audioFamilies = setOf("mp4a", "ac-3", "ec-3", "ac-4", "alac", "flac", "opus", "mha1", "mha2",
    "mhm1", "mhm2", "lpcm", "dtsc", "dtse", "dtsh", "dtsl", "dtsx", "iamf")
private val videoFamilies = setOf("avc1", "avc3", "hvc1", "hev1", "dvh1", "dvhe", "dva1", "dvav",
    "dav1", "av01", "vp08", "vp09", "mp4v", "vvc1", "vvi1", "hvc2", "hev2")

internal fun HlsVariantDeclaration.declaresVideo() = resolution.value != null ||
    codecs.value.orEmpty().any { it.lowercase().family() in videoFamilies } ||
    supplementalCodecs.value.orEmpty().any { it.lowercase().family() in videoFamilies }

private fun String.family() = substringBefore('/').substringBefore('.')

private fun videoCodecs(values: List<String>): Set<String> =
    values.map(String::lowercase).filterNot { it.family() in audioFamilies }.toSet()

private class HlsDeclarationGroup<T>(val rows: List<T>, val ambiguous: Boolean = false)

private fun <T, G> receiveLogicalGroups(
    rows: List<T>,
    previous: Map<T, HlsLogicalIdentity>,
    resource: (T) -> Any?,
    canEstablish: (List<T>) -> Boolean,
    create: (List<T>, Boolean, HlsLogicalIdentity?) -> G,
    newIdentity: (List<T>) -> HlsLogicalIdentity = { HlsLogicalIdentity() },
    agrees: (T, T) -> Boolean,
): List<G> {
    val groups = groupDeclarations(rows, resource, agrees)
    val established = groups.filter { !it.ambiguous && canEstablish(it.rows) }.toSet()
    val retained = if (previous.isEmpty()) emptyMap() else {
        val byRow = established.flatMap { current -> current.rows.map { it to current } }.toMap()
        // Compare only resource buckets with an established group on both sides of the refresh.
        val sharedResources = byRow.keys.mapNotNull(resource).toSet().intersect(previous.keys.mapNotNull(resource).toSet())
        val comparable = (previous.keys + rows).filter { resource(it) in sharedResources }
        val matches = groupDeclarations(comparable, resource, agrees).filterNot { it.ambiguous }.flatMap { combined ->
            val earlier = combined.rows.mapNotNull(previous::get).distinct()
            combined.rows.mapNotNull(byRow::get).distinct().flatMap { current -> earlier.map { current to it } }
        }.distinct()
        // A split or merge cannot give two groups the same confirmed identity.
        val byCurrent = matches.groupBy({ it.first }, { it.second })
        val byEarlier = matches.groupBy({ it.second }, { it.first })
        byCurrent.mapNotNull { (current, earlier) ->
            earlier.singleOrNull()?.takeIf { byEarlier.getValue(it).size == 1 }?.let { current to it }
        }.toMap()
    }
    return groups.map { current ->
        val identity = if (current in established) retained[current] ?: newIdentity(current.rows) else null
        create(current.rows, current.ambiguous, identity)
    }
}

private fun <T> groupDeclarations(
    rows: List<T>, resource: (T) -> Any?, agrees: (T, T) -> Boolean,
): List<HlsDeclarationGroup<T>> {
    val groups = mutableMapOf<Int, HlsDeclarationGroup<T>>()
    val candidates = rows.indices.groupBy { resource(rows[it]) }
    for ((key, indices) in candidates) {
        if (key == null) {
            indices.forEach { groups[it] = HlsDeclarationGroup(listOf(rows[it])) }
            continue
        }
        val neighbours = indices.associateWith { index ->
            indices.filter { it == index || agrees(rows[index], rows[it]) }.toSet()
        }
        // Rows with the same compatible neighbours agree with one another. A row that could
        // match two conflicting identities has a different set and remains independent.
        for ((matches, group) in indices.groupBy(neighbours::getValue)) {
            val ambiguous = matches.any { !neighbours.getValue(it).containsAll(matches) }
            groups[group.first()] = HlsDeclarationGroup(group.map(rows::get), ambiguous)
        }
    }
    return groups.toSortedMap().values.toList()
}
