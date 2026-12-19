package io.github.aud_sin.presto.tv.playback.artwork

import io.github.aud_sin.presto.tv.measurement.ArtworkMetadata
import io.github.aud_sin.presto.tv.measurement.ArtworkRepresentation
import io.github.aud_sin.presto.tv.measurement.PreviewCatalogueView
import java.util.concurrent.ThreadLocalRandom
import kotlin.random.Random

internal data class ArtworkCandidate(val identity: ArtworkIdentity, val reference: ArtworkMetadata.Usable) {
    fun request(representation: ArtworkRepresentation, width: Int) = ArtworkRequest(identity, reference, representation, width)
}

internal fun PreviewCatalogueView.backgroundCandidates(): List<ArtworkCandidate> =
    previews.mapNotNull {
        val metadata = it.metadata
        val reference = metadata.shelfBackground as? ArtworkMetadata.Usable
        if (metadata.programmeId == programmeId && reference != null) {
            ArtworkCandidate(ArtworkIdentity(programmeId, metadata.id), reference)
        } else null
    }

/** One draw per visit. Only a failure of the currently displayed candidate can advance it. */
internal class VisitBackground private constructor(
    val current: ArtworkCandidate?,
    private val alternatives: List<ArtworkCandidate>,
    private val random: Random,
) {
    fun failed(candidate: ArtworkCandidate, eligible: List<ArtworkCandidate>): VisitBackground {
        if (candidate != current || candidate !in eligible) return this
        return VisitBackground(alternatives.filter { it in eligible }.randomOrNull(random), emptyList(), random)
    }

    companion object {
        fun choose(
            candidates: List<ArtworkCandidate>, random: Random = Random(ThreadLocalRandom.current().nextLong()),
        ): VisitBackground {
            val selected = candidates.randomOrNull(random)
            // Two catalogue identities can point to the same image. A fallback must change the image.
            return VisitBackground(selected, candidates.filter { it.reference != selected?.reference }, random)
        }
    }
}

internal fun artworkViewport(itemCount: Int, visible: List<Int>, neighbourCount: Int): Map<Int, ArtworkPriority> {
    val seen = visible.filter { it in 0 until itemCount }.distinct()
    if (seen.isEmpty()) return emptyMap()
    return buildMap {
        seen.forEach { put(it, ArtworkPriority.VISIBLE) }
        for (step in 1..neighbourCount) {
            (seen.first() - step).takeIf { it >= 0 }?.let { put(it, ArtworkPriority.NEARBY) }
            (seen.last() + step).takeIf { it < itemCount }?.let { put(it, ArtworkPriority.NEARBY) }
        }
    }
}
